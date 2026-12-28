/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-27
 */
package board.usb;

import board.Board;
import board.Irq;
import board.Uart;
import magic.Address;
import magic.DataReference;
import magic.Magic;
import vm.Heap;
import vm.VM;
import vm.VMScheduler;

/**
 * An xHCI host controller driving one CHAIN of devices: a device on a root-hub port, or hubs and the device behind
 * them ({@link #MAX_DEVICES} deep). One device of the chain is selected at a time ({@link #select}); control
 * transfers go to it, and bulk transfers to the two endpoints {@link #bulkEndpoints} opened. Enough for a memory
 * stick. A command or a transfer is queued, the doorbell rung, and the event ring read until its completion shows
 * up or a deadline passes. Until the board calls {@link #interrupts} the caller spins on the ring, like the SD
 * driver ({@code board.bcm2711.Emmc}); after it, the caller sleeps on a semaphore the controller's interrupt
 * posts, whenever it is allowed to sleep, and still spins when it is not (before the scheduler, IRQs masked).
 *
 * <p>What it does not do: two devices side by side, isochronous endpoints, transfers on a hub's interrupt endpoint
 * (it is opened because that is how a slot is told it is a hub, and never read), streams, power management,
 * hot-plug after {@link #init}.
 *
 * <p>All memory the controller reads or writes (the device-context array, the rings, the contexts, the transfer
 * buffer) is one heap data block that never moves, reached by the controller at {@link #bus}. On a board whose RAM
 * is cached and whose controller is not cache-coherent ({@link #cached}), every structure is cleaned to RAM after
 * the driver writes it and dropped from the cache before the driver reads what the controller wrote.
 *
 * <p>Source: eXtensible Host Controller Interface for USB, revision 1.2 -- section 4.2 (initialization), 4.3
 * (device attach to configured), 4.6 (commands), 4.9 and 4.11 (rings and TRBs), 5.3 to 5.6 (registers), 6.2
 * (contexts; 6.2.2 the slot context's route string, hub and transaction-translator fields), 6.4 (TRB layouts and
 * completion codes), 8.3 (the route string).
 */
public final class Xhci
{
    private Xhci()
    {
    }

    /** The transfer buffer's size: one TRB's data may not cross a 64 KiB boundary, so it is aligned to that too. */
    public static final int BUF_BYTES = 0x1_0000;

    /** Set by a board whose RAM is cached and whose controller reads RAM behind the cache (the Pi). */
    public static boolean cached;

    /** Added to a physical address to make the address the controller uses on its bus (0 where they agree). */
    public static long dmaOffset;

    // Capability registers.
    private static final long CAP_LENGTH = 0x00L;
    private static final long CAP_HCSPARAMS1 = 0x04L;
    private static final long CAP_HCSPARAMS2 = 0x08L;
    private static final long CAP_HCCPARAMS1 = 0x10L;
    private static final long CAP_DBOFF = 0x14L;
    private static final long CAP_RTSOFF = 0x18L;

    // Operational registers (from base + CAPLENGTH).
    private static final long OP_USBCMD = 0x00L;
    private static final long OP_USBSTS = 0x04L;
    private static final long OP_CRCR = 0x18L;
    private static final long OP_DCBAAP = 0x30L;
    private static final long OP_CONFIG = 0x38L;
    private static final long OP_PORTSC = 0x400L;       // + 0x10 * (port - 1)

    private static final int CMD_RUN = 1;
    private static final int CMD_RESET = 1 << 1;
    private static final int CMD_INTERRUPTS = 1 << 2;
    private static final int STS_HALTED = 1;
    private static final int STS_EVENT = 1 << 3;        // an interrupter has an event; write 1 to clear
    private static final int STS_NOT_READY = 1 << 11;

    private static final int PORT_CONNECT = 1;
    private static final int PORT_ENABLED = 1 << 1;
    private static final int PORT_RESET = 1 << 4;
    private static final int PORT_POWER = 1 << 9;
    private static final int PORT_CHANGES = 0x00FE_0000;    // the write-1-to-clear change bits, 17..23

    // Interrupter 0 (from base + RTSOFF + 0x20).
    private static final long IR_IMAN = 0x00L;          // bit 0 pending (write 1 to clear), bit 1 enable
    private static final long IR_IMOD = 0x04L;          // least time between interrupts, in 250 ns units
    private static final long IR_ERSTSZ = 0x08L;
    private static final long IR_ERSTBA = 0x10L;
    private static final long IR_ERDP = 0x18L;

    // TRB types (the control word's bits 15:10).
    private static final int TRB_NORMAL = 1;
    private static final int TRB_SETUP = 2;
    private static final int TRB_DATA = 3;
    private static final int TRB_STATUS = 4;
    private static final int TRB_LINK = 6;
    private static final int TRB_ENABLE_SLOT = 9;
    private static final int TRB_DISABLE_SLOT = 10;
    private static final int TRB_ADDRESS_DEVICE = 11;
    private static final int TRB_CONFIGURE_ENDPOINT = 12;
    private static final int TRB_EVALUATE_CONTEXT = 13;
    private static final int TRB_RESET_ENDPOINT = 14;
    private static final int TRB_SET_DEQUEUE = 16;
    private static final int EV_TRANSFER = 32;
    private static final int EV_COMMAND = 33;

    private static final int TRB_IOC = 1 << 5;          // interrupt (here: post an event) on completion
    private static final int TRB_ISP = 1 << 2;          // ... and on a short packet
    private static final int TRB_IDT = 1 << 6;          // a Setup TRB carries its 8 bytes itself
    private static final int TRB_DIR_IN = 1 << 16;

    /** Completion codes. */
    public static final int CC_SUCCESS = 1;
    public static final int CC_STALL = 6;
    public static final int CC_SHORT = 13;

    private static final int EP_CONTROL = 4;
    private static final int EP_BULK_OUT = 2;
    private static final int EP_BULK_IN = 6;
    private static final int EP_INTERRUPT_IN = 7;

    /** The longest chain: USB allows five hubs between the root port and a device (USB 2.0 4.1.1). */
    public static final int MAX_DEVICES = 6;

    private static final int RING_TRBS = 256;           // one 4 KiB page; the last TRB of a producer ring is its link
    private static final long PAGE = 0x1000L;

    // The layout of the data block, from its 64 KiB-aligned start.
    private static final long AT_DCBAA = BUF_BYTES;
    private static final long AT_CMD_RING = AT_DCBAA + PAGE;
    private static final long AT_EVENT_RING = AT_CMD_RING + PAGE;
    private static final long AT_ERST = AT_EVENT_RING + PAGE;       // the segment table, then the ring records
    private static final long AT_INPUT = AT_ERST + PAGE;
    private static final long AT_OUT_RING = AT_INPUT + PAGE;
    private static final long AT_IN_RING = AT_OUT_RING + PAGE;
    private static final long AT_CONTROL = AT_IN_RING + PAGE;       // control-transfer data, CBW and CSW
    private static final long AT_DEVICES = AT_CONTROL + PAGE;       // DEVICE_PAGES for each device of the chain

    // A device's pages: its device context, endpoint 0's ring, and (a hub) the interrupt endpoint's ring.
    private static final long DEVICE_PAGES = 3 * PAGE;
    private static final long DP_CONTEXT = 0L;
    private static final long DP_EP0_RING = PAGE;
    private static final long DP_HUB_RING = 2 * PAGE;

    private static final long AT_SCRATCH = AT_DEVICES + MAX_DEVICES * DEVICE_PAGES;    // the scratchpad array, its pages

    // A producer ring's record (in the ERST page): base address (long), enqueue index (int), cycle state (int).
    private static final long RS_CMD = 0x100L;
    private static final long RS_OUT = 0x120L;
    private static final long RS_IN = 0x130L;

    // A device's record (in the ERST page, DEVICE_RECORD bytes each): what select() restores, and its two rings.
    private static final long RS_DEVICES = 0x200L;
    private static final long DEVICE_RECORD = 0x40L;
    private static final long DR_SLOT = 0x00L;
    private static final long DR_SPEED = 0x04L;
    private static final long DR_ROUTE = 0x08L;
    private static final long DR_TT = 0x0CL;
    private static final long DR_EP0 = 0x20L;
    private static final long DR_HUB = 0x30L;

    private static DataReference block;                 // kept for the collector
    private static long mem;                            // the aligned start inside it
    private static long op;                             // operational registers
    private static long ir;                             // interrupter 0
    private static long db;                             // doorbell array
    private static int ctx;                             // context size: 32 or 64
    private static int maxPorts;
    private static int evDeq;                           // event ring: next TRB to read, and the cycle bit that
    private static int evCycle;                         // marks a TRB the controller has written
    private static long evParam;                        // the last event read
    private static int evStatus;
    private static int evControl;

    /** The root port the chain hangs off. */
    public static int port;

    /** The selected device: its place in the chain (0 = on the root port), its slot, its speed (PORTSC encoding:
     *  1 full, 2 low, 3 high, 4 super), its route string (xHCI 8.3: four bits per hub passed, the port taken on
     *  it, nearest the root lowest; 0 on the root port). */
    public static int device;
    public static int slot;
    public static int speed;
    public static int route;
    /** The selected device's transaction translator, as the slot context holds it: the slot of the high-speed hub
     *  that carries a full- or low-speed device, and that hub's port shifted left 8. 0 when there is none. */
    private static int tt;
    private static int dciOut;
    private static int dciIn;

    /** The controller's interrupt number once {@link #interrupts} has enabled it; 0 while the driver only polls. */
    public static int intid;
    private static int sem;                             // posted by the interrupt (through Irq.DEV_POST)
    private static boolean asleep;                      // waits sleep on it (off again once an interrupt went missing)

    /** Counted since {@link #interrupts}: interrupts taken; waits a post ended; waits that had to spin because the
     *  caller could not sleep; events found on the ring after a sleep ran to its deadline with no post. */
    public static long irqCount;
    public static long irqWoken;
    public static long irqSpun;
    public static long irqLate;
    private static long irqNextReport = 1L;

    /** The 64 KiB transfer buffer (virtual). */
    public static long buffer()
    {
        return mem;
    }

    /** One page for control-transfer data and the storage wrappers (virtual). */
    public static long controlBuffer()
    {
        return mem + AT_CONTROL;
    }

    /** The address the controller uses for RAM at virtual {@code va}. */
    private static long bus(long va)
    {
        return Board.phys(va) + dmaOffset;
    }

    // ----- the chain -------------------------------------------------------------------------------------------

    private static Address record()
    {
        return Address.fromLong(mem + AT_ERST + RS_DEVICES + device * DEVICE_RECORD);
    }

    private static long devicePages()
    {
        return mem + AT_DEVICES + device * DEVICE_PAGES;
    }

    private static long rsEp0()
    {
        return RS_DEVICES + device * DEVICE_RECORD + DR_EP0;
    }

    private static void save()
    {
        Address r = record();
        r.plus(DR_SLOT).store(slot);
        r.plus(DR_SPEED).store(speed);
        r.plus(DR_ROUTE).store(route);
        r.plus(DR_TT).store(tt);
    }

    /** Make device {@code index} of the chain the one control transfers and slot commands go to. */
    public static void select(int index)
    {
        device = index;
        Address r = record();
        slot = r.plus(DR_SLOT).loadInt();
        speed = r.plus(DR_SPEED).loadInt();
        route = r.plus(DR_ROUTE).loadInt();
        tt = r.plus(DR_TT).loadInt();
    }

    /**
     * The selected device is a hub and something of {@code childSpeed} sits on its port {@code hubPort}: select
     * that as the next device of the chain, not yet addressed. False when the chain is already at its longest.
     */
    public static boolean child(int hubPort, int childSpeed)
    {
        if (device + 1 >= MAX_DEVICES)
        {
            return false;
        }
        int childRoute = route | ((hubPort > 15 ? 15 : hubPort) << (4 * device));
        int childTt = 0;
        if (childSpeed == 1 || childSpeed == 2)
        {
            // A full- or low-speed device is reached through the nearest high-speed hub's translator: this hub
            // when it is high speed, else the one this hub itself goes through (xHCI 6.2.2, TT Hub Slot ID).
            childTt = speed == 3 ? slot | (hubPort << 8) : tt;
        }
        device += 1;
        slot = 0;
        speed = childSpeed;
        route = childRoute;
        tt = childTt;
        save();
        return true;
    }

    // ----- time ------------------------------------------------------------------------------------------------

    private static long deadline(int ms)
    {
        return Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * ms / 1000L;
    }

    private static boolean before(long deadline)
    {
        return Magic.readCNTPCT_EL0() - deadline < 0L;
    }

    public static void delay(int ms)
    {
        long d = deadline(ms);
        while (before(d))
        {
        }
    }

    // ----- the cache (boards with `cached` only) ---------------------------------------------------------------

    /** The driver wrote {@code [va, va + len)}: make RAM hold it before the controller reads. */
    public static void toDevice(long va, long len)
    {
        if (cached)
        {
            long a = va & ~63L;
            long end = va + len;
            while (a < end)
            {
                Magic.dcCVAC(a);
                a += 64L;
            }
        }
        Magic.dsb();
    }

    /** The controller wrote {@code [va, va + len)}: drop the cache's copy before the driver reads. */
    public static void fromDevice(long va, long len)
    {
        if (cached)
        {
            long a = va & ~63L;
            long end = va + len;
            while (a < end)
            {
                Magic.dcCIVAC(a);
                a += 64L;
            }
            Magic.dsb();
        }
    }

    // ----- registers -------------------------------------------------------------------------------------------

    private static int r32(long a)
    {
        return Address.fromLong(a).loadInt();
    }

    private static void w32(long a, int v)
    {
        Address.fromLong(a).store(v);
    }

    /** A 64-bit register, written as two 32-bit halves, low first (xHCI 5.1). */
    private static void w64(long a, long v)
    {
        Address.fromLong(a).store((int) v);
        Address.fromLong(a + 4L).store((int) (v >>> 32));
    }

    private static boolean waitClear(long a, int bits, int ms)
    {
        long d = deadline(ms);
        while ((r32(a) & bits) != 0)
        {
            if (!before(d))
            {
                return false;
            }
        }
        return true;
    }

    private static boolean waitSet(long a, int bits, int ms)
    {
        long d = deadline(ms);
        while ((r32(a) & bits) != bits)
        {
            if (!before(d))
            {
                return false;
            }
        }
        return true;
    }

    private static void say(byte[] s)
    {
        Uart.write(s);
    }

    // ----- rings -----------------------------------------------------------------------------------------------

    private static void zero(long va, long len)
    {
        long a = va;
        long end = va + len;
        while (a < end)
        {
            Address.fromLong(a).store(0L);
            a += 8L;
        }
    }

    private static void ringInit(long rs, long base)
    {
        Address r = Address.fromLong(mem + AT_ERST + rs);
        zero(base, PAGE);
        r.store(base);
        r.plus(8L).store(0);
        r.plus(12L).store(1);
        toDevice(base, PAGE);
    }

    /**
     * Put one TRB on the producer ring whose record is {@code rs} and return its virtual address. When the TRB
     * before the link TRB is filled, the link is given to the controller too and the ring wraps.
     */
    private static long ringPut(long rs, long param, int status, int control)
    {
        Address r = Address.fromLong(mem + AT_ERST + rs);
        long base = r.loadLong();
        int enq = r.plus(8L).loadInt();
        int cycle = r.plus(12L).loadInt();
        long at = base + enq * 16L;
        Address t = Address.fromLong(at);
        t.store(param);
        t.plus(8L).store(status);
        t.plus(12L).store(control | cycle);
        toDevice(at, 16L);
        enq += 1;
        if (enq == RING_TRBS - 1)
        {
            long linkAt = base + enq * 16L;
            Address link = Address.fromLong(linkAt);
            link.store(bus(base));
            link.plus(8L).store(0);
            link.plus(12L).store((TRB_LINK << 10) | 2 | cycle);     // 2 = toggle cycle
            toDevice(linkAt, 16L);
            cycle = cycle ^ 1;
            enq = 0;
        }
        r.plus(8L).store(enq);
        r.plus(12L).store(cycle);
        return at;
    }

    /** Where the ring's next TRB will go, as the controller addresses it, with the cycle state in bit 0. */
    private static long ringDequeue(long rs)
    {
        Address r = Address.fromLong(mem + AT_ERST + rs);
        return bus(r.loadLong() + r.plus(8L).loadInt() * 16L) | r.plus(12L).loadInt();
    }

    /** Read the next event if the controller has written one: its TRB type, or 0 when the ring is empty. */
    private static int nextEvent()
    {
        long at = mem + AT_EVENT_RING + evDeq * 16L;
        fromDevice(at, 16L);
        Address t = Address.fromLong(at);
        int control = t.plus(12L).loadInt();
        if ((control & 1) != evCycle)
        {
            return 0;
        }
        evParam = t.loadLong();
        evStatus = t.plus(8L).loadInt();
        evControl = control;
        evDeq += 1;
        if (evDeq == RING_TRBS)
        {
            evDeq = 0;
            evCycle = evCycle ^ 1;
        }
        w64(ir + IR_ERDP, bus(mem + AT_EVENT_RING + evDeq * 16L) | 8L);     // 8 = clear "event handler busy"
        return (control >>> 10) & 63;
    }

    /**
     * Wait for the event of {@code type} that answers the TRB at virtual {@code trb} (0 = any of that type for
     * endpoint {@code dci}). Returns its completion code, or 0 on a timeout. Other events are read and dropped.
     */
    private static int waitEvent(int type, long trb, int dci, int ms)
    {
        long want = trb == 0L ? 0L : bus(trb);
        long d = deadline(ms);
        boolean late = false;
        while (true)
        {
            int got = nextEvent();
            if (got == 0)
            {
                if (!before(d))
                {
                    return 0;
                }
                if (asleep)
                {
                    late = sleep(d);
                }
                continue;
            }
            if (late)
            {
                // The sleep ran out, and yet an event is here: its interrupt never posted. With only the deadline
                // to wake it, every transfer would take its whole timeout and still "work" -- so say so and go
                // back to spinning on the ring.
                irqLate += 1L;
                asleep = false;
                say(Magic.bytes("usb: an event arrived without its interrupt; polling from here\n"));
                late = false;
            }
            if (got != type)
            {
                continue;
            }
            int code = evStatus >>> 24;
            if (type == EV_TRANSFER)
            {
                if (((evControl >>> 16) & 31) != dci || (evControl >>> 24) != slot)
                {
                    continue;
                }
                if (evParam == want || (code != CC_SUCCESS && code != CC_SHORT))
                {
                    return code;
                }
                continue;
            }
            if (evParam == want)
            {
                return code;
            }
        }
    }

    /**
     * The event ring is empty: sleep until the interrupt posts or {@code deadline} (a counter value) passes. True
     * when the deadline ended it. A caller that may not sleep returns at once (it spins, as before interrupts).
     * A post left over from an event already read ends a sleep early; the caller reads the ring and comes back.
     */
    private static boolean sleep(long deadline)
    {
        if (!VMScheduler.canBlock())
        {
            irqSpun += 1L;
            return false;
        }
        long left = (deadline - Magic.readCNTPCT_EL0()) * 1000L / Magic.readCNTFRQ_EL0() + 1L;
        if (VMScheduler.semWaitTimeout(sem, left))
        {
            irqWoken += 1L;
            if (irqWoken == irqNextReport)
            {
                irqNextReport = irqNextReport * 4L;     // at 1, 4, 16, ...: a few lines over any run
                report();
            }
            return false;
        }
        return true;
    }

    /**
     * The interrupt handler, called from the VM's interrupt entry with IRQs masked: drop the controller's
     * (level) interrupt. True when it was this controller's, and the waiter is to be woken. Pending is cleared
     * here and "handler busy" by the waiter's next ERDP write, so an event that arrives in between raises no
     * second interrupt -- and is not lost, because the waiter reads the ring until it is empty.
     */
    public static boolean onIrq()
    {
        if ((r32(ir + IR_IMAN) & 1) == 0)
        {
            return false;
        }
        w32(op + OP_USBSTS, STS_EVENT);
        w32(ir + IR_IMAN, 3);
        irqCount += 1L;
        return true;
    }

    /** The semaphore {@link #onIrq}'s caller posts. */
    public static int semaphore()
    {
        return sem;
    }

    /**
     * Turn the controller's interrupt on: {@code id} is the board's interrupt number for its PCI interrupt pin
     * (the legacy INTx line; MSI is left off). Call after {@link #init}. From here waits sleep when they can.
     */
    public static void interrupts(int id)
    {
        sem = VMScheduler.newSem(0);
        w32(op + OP_USBSTS, STS_EVENT);
        w32(ir + IR_IMAN, 3);                           // clear pending, enable interrupter 0
        // 40 us between interrupts, the value Linux's xhci driver sets. The reset value is 4000 (1 ms), and a
        // storage command is three transfers of which two finish within a microframe or two. MEASURED on the Pi,
        // 43 MB read back from a USB 2 stick: 2.5 to 2.7 s at the reset value, 1.5 to 1.6 s at 160 -- the same as
        // spinning on the ring with no interrupt (1.5 s).
        w32(ir + IR_IMOD, 160);
        w32(op + OP_USBCMD, r32(op + OP_USBCMD) | CMD_INTERRUPTS);
        intid = id;
        asleep = true;
        Irq.enableOther(id);
        say(Magic.bytes("usb: interrupt "));
        VM.printDec(id);
        say(Magic.bytes(" enabled\n"));
    }

    /** One line of the counters: the board prints it when the stick is up, and the driver as waits add up. */
    public static void report()
    {
        if (intid != 0)
        {
            say(Magic.bytes("usb: so far "));
            VM.printDec((int) irqCount);
            say(Magic.bytes(" interrupts, "));
            VM.printDec((int) irqWoken);
            say(Magic.bytes(" waits woken by one, "));
            VM.printDec((int) irqSpun);
            say(Magic.bytes(" spun, "));
            VM.printDec((int) irqLate);
            say(Magic.bytes(" events with no interrupt\n"));
        }
    }

    /** Queue a command, ring the controller's doorbell and wait for its completion code (0 = timeout). */
    private static int command(long param, int control)
    {
        long trb = ringPut(RS_CMD, param, 0, control);
        w32(db, 0);
        return waitEvent(EV_COMMAND, trb, 0, 2000);
    }

    // ----- bring-up --------------------------------------------------------------------------------------------

    /**
     * Reset the controller whose registers are mapped at virtual {@code base}, give it its data structures and
     * start it. False (with a line saying which step) when it does not come up.
     */
    public static boolean init(long base)
    {
        int capLength = r32(base + CAP_LENGTH) & 0xFF;
        int hcs1 = r32(base + CAP_HCSPARAMS1);
        int hcs2 = r32(base + CAP_HCSPARAMS2);
        int hcc1 = r32(base + CAP_HCCPARAMS1);
        op = base + capLength;
        db = base + (r32(base + CAP_DBOFF) & ~3);
        ir = base + (r32(base + CAP_RTSOFF) & ~31) + 0x20L;
        ctx = (hcc1 & 4) != 0 ? 64 : 32;
        maxPorts = hcs1 >>> 24;
        int maxSlots = hcs1 & 0xFF;
        int scratch = (((hcs2 >>> 21) & 31) << 5) | (hcs2 >>> 27);
        say(Magic.bytes("usb: xhci version "));
        VM.printHex((r32(base + CAP_LENGTH) >>> 16) & 0xFFFFL);
        say(Magic.bytes(" ports "));
        VM.printDec(maxPorts);
        say(Magic.bytes(" slots "));
        VM.printDec(maxSlots);
        say(Magic.bytes(" context "));
        VM.printDec(ctx);
        say(Magic.bytes(" scratchpad "));
        VM.printDec(scratch);
        say(Magic.bytes("\n"));

        if (!waitClear(op + OP_USBSTS, STS_NOT_READY, 1000))
        {
            say(Magic.bytes("usb: xhci never became ready\n"));
            return false;
        }
        w32(op + OP_USBCMD, r32(op + OP_USBCMD) & ~CMD_RUN);
        if (!waitSet(op + OP_USBSTS, STS_HALTED, 100))
        {
            say(Magic.bytes("usb: xhci did not halt\n"));
            return false;
        }
        w32(op + OP_USBCMD, CMD_RESET);
        if (!waitClear(op + OP_USBCMD, CMD_RESET, 1000) || !waitClear(op + OP_USBSTS, STS_NOT_READY, 1000))
        {
            say(Magic.bytes("usb: xhci reset did not finish\n"));
            return false;
        }

        long bytes = AT_SCRATCH + PAGE + scratch * PAGE;
        block = Heap.allocData((int) bytes + BUF_BYTES);
        mem = (block.toLong() + BUF_BYTES - 1L) & ~(BUF_BYTES - 1L);
        zero(mem + AT_DCBAA, bytes - AT_DCBAA);

        w32(op + OP_CONFIG, maxSlots);
        if (scratch != 0)
        {
            int i = 0;
            while (i < scratch)
            {
                Address.fromLong(mem + AT_SCRATCH + i * 8L).store(bus(mem + AT_SCRATCH + PAGE + i * PAGE));
                i += 1;
            }
            Address.fromLong(mem + AT_DCBAA).store(bus(mem + AT_SCRATCH));
        }
        toDevice(mem + AT_DCBAA, bytes - AT_DCBAA);
        w64(op + OP_DCBAAP, bus(mem + AT_DCBAA));

        ringInit(RS_CMD, mem + AT_CMD_RING);
        w64(op + OP_CRCR, bus(mem + AT_CMD_RING) | 1L);             // 1 = the ring's cycle state

        Address erst = Address.fromLong(mem + AT_ERST);
        erst.store(bus(mem + AT_EVENT_RING));
        erst.plus(8L).store(RING_TRBS);
        erst.plus(12L).store(0);
        toDevice(mem + AT_ERST, 16L);
        evDeq = 0;
        evCycle = 1;
        w32(ir + IR_ERSTSZ, 1);
        w64(ir + IR_ERDP, bus(mem + AT_EVENT_RING));
        w64(ir + IR_ERSTBA, bus(mem + AT_ERST));

        w32(op + OP_USBCMD, CMD_RUN);
        if (!waitClear(op + OP_USBSTS, STS_HALTED, 100))
        {
            say(Magic.bytes("usb: xhci did not start\n"));
            return false;
        }
        return true;
    }

    /**
     * Find the first root port with a device on it within {@code ms}, passing over the ports whose bit is set in
     * {@code skip} (bit n = port n), and bring the port to Enabled: a USB 3 port gets there by itself once its link
     * trains, a USB 2 port needs a reset. The device becomes device 0 of the chain, selected, not yet addressed.
     */
    public static boolean attach(int ms, int skip)
    {
        long d = deadline(ms);
        int found = 0;
        while (found == 0)
        {
            int p = 1;
            while (p <= maxPorts && found == 0)
            {
                if ((skip & (1 << p)) == 0 && (r32(op + OP_PORTSC + 0x10L * (p - 1)) & PORT_CONNECT) != 0)
                {
                    found = p;
                }
                p += 1;
            }
            if (found == 0 && !before(d))
            {
                say(skip == 0 ? Magic.bytes("usb: no device on any root port\n")
                    : Magic.bytes("usb: no device on any other root port\n"));
                return false;
            }
        }
        long sc = op + OP_PORTSC + 0x10L * (found - 1);
        if (!waitSet(sc, PORT_ENABLED, 300))
        {
            w32(sc, PORT_POWER | PORT_RESET);
            if (!waitClear(sc, PORT_RESET, 1000) || !waitSet(sc, PORT_ENABLED, 300))
            {
                say(Magic.bytes("usb: port "));
                VM.printDec(found);
                say(Magic.bytes(" did not enable, PORTSC "));
                VM.printHex(r32(sc) & 0xFFFF_FFFFL);
                say(Magic.bytes("\n"));
                return false;
            }
        }
        w32(sc, PORT_POWER | (r32(sc) & PORT_CHANGES));
        delay(20);                                      // reset recovery (USB 2.0 7.1.7.5 asks for 10 ms)
        port = found;
        device = 0;
        slot = 0;
        speed = (r32(sc) >>> 10) & 15;
        route = 0;
        tt = 0;
        save();
        return true;
    }

    private static Address inputContext(int index)
    {
        return Address.fromLong(mem + AT_INPUT + (long) index * ctx);
    }

    /** The input slot context of the selected device, {@code entries} being its highest endpoint context. */
    private static Address slotContext(int entries)
    {
        Address s = inputContext(1);
        s.store((entries << 27) | (speed << 20) | route);
        s.plus(4L).store(port << 16);
        s.plus(8L).store(tt);
        return s;
    }

    private static void endpointContext(int dci, int type, int maxPacket, int burst, long rs)
    {
        Address e = inputContext(dci + 1);
        e.store(0);
        e.plus(4L).store((3 << 1) | (type << 3) | (burst << 8) | (maxPacket << 16));    // 3 = retry count
        e.plus(8L).store(ringDequeue(rs));
        e.plus(16L).store(maxPacket);                   // average TRB length: an estimate the controller may use
    }

    /**
     * Give the selected device a slot and an address, with endpoint 0 at {@code maxPacket0}. After this the device
     * answers control transfers.
     */
    public static boolean address(int maxPacket0)
    {
        if (command(0L, TRB_ENABLE_SLOT << 10) != CC_SUCCESS)
        {
            say(Magic.bytes("usb: enable slot failed\n"));
            return false;
        }
        slot = evControl >>> 24;
        save();
        long pages = devicePages();
        zero(pages + DP_CONTEXT, PAGE);                 // an earlier device of this place in the chain may have used it
        toDevice(pages + DP_CONTEXT, PAGE);
        Address.fromLong(mem + AT_DCBAA + slot * 8L).store(bus(pages + DP_CONTEXT));
        toDevice(mem + AT_DCBAA + slot * 8L, 8L);

        ringInit(rsEp0(), pages + DP_EP0_RING);
        zero(mem + AT_INPUT, PAGE);
        inputContext(0).plus(4L).store(3);              // add: the slot context and endpoint 0
        slotContext(1);
        endpointContext(1, EP_CONTROL, maxPacket0, 0, rsEp0());
        toDevice(mem + AT_INPUT, PAGE);
        int code = command(bus(mem + AT_INPUT), (TRB_ADDRESS_DEVICE << 10) | (slot << 24));
        if (code != CC_SUCCESS)
        {
            say(Magic.bytes("usb: address device failed, code "));
            VM.printDec(code);
            say(Magic.bytes("\n"));
            return false;
        }
        return true;
    }

    /** Give up the selected device: the slot {@link #address} took goes back to the controller. */
    public static void release()
    {
        if (slot != 0)
        {
            command(0L, (TRB_DISABLE_SLOT << 10) | (slot << 24));
            Address.fromLong(mem + AT_DCBAA + slot * 8L).store(0L);
            toDevice(mem + AT_DCBAA + slot * 8L, 8L);
            slot = 0;
            save();
        }
    }

    /** Endpoint 0's real packet size, once the device descriptor has said it (full-speed devices only differ). */
    public static boolean maxPacket0(int maxPacket0)
    {
        zero(mem + AT_INPUT, (long) ctx);
        inputContext(0).plus(4L).store(2);              // evaluate: endpoint 0's context
        endpointContext(1, EP_CONTROL, maxPacket0, 0, rsEp0());
        toDevice(mem + AT_INPUT, PAGE);
        return command(bus(mem + AT_INPUT), (TRB_EVALUATE_CONTEXT << 10) | (slot << 24)) == CC_SUCCESS;
    }

    /**
     * Add the selected device's two bulk endpoints. {@code epOut} and {@code epIn} are endpoint NUMBERS (1..15); the packet
     * sizes and bursts are the descriptors'.
     */
    public static boolean bulkEndpoints(int epOut, int maxOut, int burstOut, int epIn, int maxIn, int burstIn)
    {
        dciOut = epOut * 2;
        dciIn = epIn * 2 + 1;
        int last = dciOut > dciIn ? dciOut : dciIn;
        ringInit(RS_OUT, mem + AT_OUT_RING);
        ringInit(RS_IN, mem + AT_IN_RING);
        zero(mem + AT_INPUT, (long) ctx);
        inputContext(0).plus(4L).store(1 | (1 << dciOut) | (1 << dciIn));
        slotContext(last);
        endpointContext(dciOut, EP_BULK_OUT, maxOut, burstOut, RS_OUT);
        endpointContext(dciIn, EP_BULK_IN, maxIn, burstIn, RS_IN);
        toDevice(mem + AT_INPUT, PAGE);
        int code = command(bus(mem + AT_INPUT), (TRB_CONFIGURE_ENDPOINT << 10) | (slot << 24));
        if (code != CC_SUCCESS)
        {
            say(Magic.bytes("usb: configure endpoint failed, code "));
            VM.printDec(code);
            say(Magic.bytes("\n"));
            return false;
        }
        return true;
    }

    /**
     * Tell the controller the selected device is a hub with {@code ports} downstream ports, and open its
     * status-change endpoint (number {@code ep}, an interrupt IN endpoint with the descriptor's {@code maxPacket}
     * and {@code interval}). {@code thinkTime} is the hub descriptor's two-bit translator think time. After this the
     * controller routes to devices behind the hub.
     */
    public static boolean hub(int ports, int thinkTime, int ep, int maxPacket, int interval)
    {
        int dci = ep * 2 + 1;
        long rs = RS_DEVICES + device * DEVICE_RECORD + DR_HUB;
        ringInit(rs, devicePages() + DP_HUB_RING);
        zero(mem + AT_INPUT, PAGE);
        inputContext(0).plus(4L).store(1 | (1 << dci));
        Address s = slotContext(dci);
        s.store(s.loadInt() | (1 << 26));               // Hub
        s.plus(4L).store(s.plus(4L).loadInt() | (ports << 24));
        if (speed == 3)
        {
            s.plus(8L).store(s.plus(8L).loadInt() | (thinkTime << 16));
        }
        endpointContext(dci, EP_INTERRUPT_IN, maxPacket, 0, rs);
        Address e = inputContext(dci + 1);
        e.store(pollExponent(interval) << 16);
        e.plus(16L).store(maxPacket | (maxPacket << 16));       // average TRB length, most bytes per service interval
        toDevice(mem + AT_INPUT, PAGE);
        int code = command(bus(mem + AT_INPUT), (TRB_CONFIGURE_ENDPOINT << 10) | (slot << 24));
        if (code != CC_SUCCESS)
        {
            say(Magic.bytes("usb: configure hub failed, code "));
            VM.printDec(code);
            say(Magic.bytes("\n"));
            return false;
        }
        return true;
    }

    /**
     * An interrupt endpoint's bInterval as the endpoint context wants it: the period is 125 us times two to the
     * power returned (xHCI 6.2.3.6). A high- or super-speed descriptor already holds that exponent plus one; a full-
     * or low-speed one holds milliseconds, rounded down here to a power of two between 1 ms and 128 ms.
     */
    private static int pollExponent(int interval)
    {
        if (speed == 3 || speed == 4)
        {
            int e = interval - 1;
            return e < 0 ? 0 : e > 15 ? 15 : e;
        }
        int e = 3;
        while (e < 10 && (1 << (e - 2)) <= interval)
        {
            e += 1;
        }
        return e;
    }

    // ----- transfers -------------------------------------------------------------------------------------------

    /** After a stall or an error: restart the endpoint's ring from where the driver will write next. */
    private static void recover(int dci, long rs)
    {
        command(0L, (TRB_RESET_ENDPOINT << 10) | (dci << 16) | (slot << 24));
        command(ringDequeue(rs), (TRB_SET_DEQUEUE << 10) | (dci << 16) | (slot << 24));
    }

    /**
     * A control transfer on the selected device's endpoint 0. Up to one page of data goes to or comes from {@link #controlBuffer}
     * (direction is bit 7 of {@code requestType}). True when the device completed it.
     */
    public static boolean control(int requestType, int request, int value, int index, int length)
    {
        boolean in = (requestType & 0x80) != 0;
        long setup = (requestType & 0xFFL) | ((request & 0xFFL) << 8) | ((value & 0xFFFFL) << 16)
            | ((index & 0xFFFFL) << 32) | ((length & 0xFFFFL) << 48);
        int transferType = length == 0 ? 0 : in ? 3 : 2;
        ringPut(rsEp0(), setup, 8, (TRB_SETUP << 10) | TRB_IDT | (transferType << 16));
        if (length != 0)
        {
            if (!in)
            {
                toDevice(mem + AT_CONTROL, length);
            }
            else
            {
                fromDevice(mem + AT_CONTROL, length);   // no dirty line may be written back over what arrives
            }
            ringPut(rsEp0(), bus(mem + AT_CONTROL), length, (TRB_DATA << 10) | (in ? TRB_DIR_IN : 0));
        }
        boolean statusIn = length == 0 || !in;
        long last = ringPut(rsEp0(), 0L, 0, (TRB_STATUS << 10) | TRB_IOC | (statusIn ? TRB_DIR_IN : 0));
        w32(db + 4L * slot, 1);
        int code = waitEvent(EV_TRANSFER, last, 1, 2000);
        if (code != CC_SUCCESS)
        {
            if (code != 0)
            {
                recover(1, rsEp0());
            }
            return false;
        }
        if (in)
        {
            fromDevice(mem + AT_CONTROL, length);
        }
        return true;
    }

    /**
     * One bulk transfer of {@code length} bytes at virtual {@code va} (inside the driver's block). Returns the bytes
     * moved, -1 on an error or a timeout, -2 when the endpoint stalled (the ring is restarted; the caller clears the
     * device's halt).
     */
    public static int bulk(boolean in, long va, int length)
    {
        int dci = in ? dciIn : dciOut;
        long rs = in ? RS_IN : RS_OUT;
        if (in)
        {
            fromDevice(va, length);                     // no dirty line may be written back over what arrives
        }
        else
        {
            toDevice(va, length);
        }
        long trb = ringPut(rs, bus(va), length, (TRB_NORMAL << 10) | TRB_IOC | TRB_ISP);
        w32(db + 4L * slot, dci);
        int code = waitEvent(EV_TRANSFER, trb, dci, 10_000);
        if (code == CC_SUCCESS || code == CC_SHORT)
        {
            int moved = length - (evStatus & 0x00FF_FFFF);
            if (in)
            {
                fromDevice(va, moved);
            }
            return moved;
        }
        if (code != 0)
        {
            recover(dci, rs);
        }
        return code == CC_STALL ? -2 : -1;
    }

    /** The endpoint ADDRESS (number, with bit 7 for IN) of the bulk endpoint in that direction. */
    public static int endpointAddress(boolean in)
    {
        return in ? (dciIn / 2) | 0x80 : dciOut / 2;
    }
}
