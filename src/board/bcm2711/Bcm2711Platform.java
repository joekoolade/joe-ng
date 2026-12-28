/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-19
 */
package board.bcm2711;

import board.Flight;
import board.Irq;
import board.Platform;
import board.Board;
import board.Uart;
import board.usb.UsbStorage;
import board.usb.Xhci;
import board.arm.Gic;
import board.cyw43.Cyw43;
import board.cyw43.Supplicant;
import compiler.Target;
import magic.Address;
import magic.Magic;
import magic.ObjectReference;
import net.NetStats;
import objectmodel.ObjectModel;
import vm.VMStats;

/**
 * The Raspberry Pi 4 (BCM2711) platform: the {@link Platform#OPS} over the VideoCore mailbox, the PM watchdog,
 * EMMC2 and the RNG200. Bound into a {@code --board pi4} image by the writer; nothing calls it by name.
 */
public final class Bcm2711Platform implements magic.Uninterruptible
{
    private Bcm2711Platform()
    {
    }

    /** The generic timer the tick and counter use ({@code compiler.Target}): the EL1 physical timer (PPI 30 on the GIC-400). */
    public static final long GENERIC_TIMER = Target.TIMER_PHYS;

    /** RAM is at physical 0: the map is the identity ({@code board.Board.ramPhys}). */
    public static final long RAM_PHYS = 0L;

    /** {@code MetalBoard.boardId0()}. */
    public static long boardId()
    {
        return Platform.BOARD_BCM2711;
    }

    /**
     * {@code /threads}' board health, asked of the firmware: the MEASURED ARM clock in MHz (bits 0..15), the SoC
     * temperature in degrees C (bits 16..31) and the throttle flags (bits 32..51: bit 0 under-voltage now, 1 ARM
     * frequency capped now, 2 throttled now, 3 soft temperature limit now; bits 16..19 the same, since boot). A
     * benchmark that slows uniformly is first a clock question, and this is the only place to read the answer.
     */
    public static long boardHealth()
    {
        long mhz = (long) Mailbox.measuredClockHz(Bcm2711.CLOCK_ID_ARM) / 1_000_000L;
        int[] t = new int[2];
        t[0] = 0;
        t[1] = 0;
        long tempC = Mailbox.tag(Bcm2711.TAG_GET_TEMPERATURE, t) ? (long) t[1] / 1000L : 0L;
        int[] f = new int[1];
        f[0] = 0;
        long flags = Mailbox.tag(Bcm2711.TAG_GET_THROTTLED, f) ? (long) f[0] & 0xFFFF_FFFFL : 0L;
        // Bits 52..63: the VPU core clock measured NOW, in MHz. The mini-UART's baud is this clock over the divisor
        // the boot computed, so a value that differs from the boot's means the console is off its baud rate.
        long coreMhz = (long) Mailbox.coreClockHz() / 1_000_000L;
        return (mhz & 0xFFFFL) | ((tempC & 0xFFFFL) << 16) | ((flags & 0xFFFFFL) << 32) | ((coreMhz & 0xFFFL) << 52);
    }

    /**
     * {@code MetalBoard.setRebootFlags0(int)}: firmware property SET_REBOOT_FLAGS ({@code 0x00038064}). Value 1
     * makes the NEXT boot a tryboot -- the firmware reads {@code tryboot.txt} instead of {@code config.txt} -- and
     * the flag is one-shot. 0 = the firmware answered, -1 = it did not.
     */
    public static long setRebootFlags(long flags)
    {
        int[] w = new int[1];
        w[0] = (int) flags;
        return Mailbox.tag(Bcm2711.TAG_SET_REBOOT_FLAGS, w) ? 0L : -1L;
    }

    /** {@code MetalBoard.reboot0()}: drain the console, then the PM watchdog reset. Never returns. */
    public static void reboot()
    {
        Uart.flush();
        Flight.global(Flight.G_ENDED).store(1L);           // the next boot's flight report: this reset was asked for
        // A reset does not write the caches back, and the watchdog bites about 150 us from here. MEASURED 2026-12-17,
        // Pi: after a requested reboot the next boot printed "it did NOT ask for the reset". Clean the line to RAM.
        Magic.dsb();
        Magic.dcCVAC(Flight.BASE);
        Magic.dsb();
        Reset.reboot();
    }

    /** True once {@link #blockInit} chose the USB memory stick; false = the microSD card. */
    private static boolean usb;

    /**
     * {@code MetalBlock.init0()}: bring the boot device up; 0 or a negative step. Which device is {@code /etc/init}'s
     * {@code bootdev=}: {@code sd} the microSD card (EMMC2), {@code usb} the memory stick ({@link PiUsb}), and with
     * no key the card if there is one, else the stick -- the order the bootloader itself tries by default.
     */
    public static long blockInit()
    {
        int want = board.Block.bootDev;
        if (want == board.Block.DEV_USB)
        {
            usb = true;
            return PiUsb.init();
        }
        long sd = Emmc.init();
        if (sd == 0L || want == board.Block.DEV_SD)
        {
            usb = false;
            return sd;
        }
        if (PiUsb.init() == 0L)
        {
            usb = true;
            return 0L;
        }
        return sd;
    }

    /** {@code MetalBlock.read0(long,byte[],int,int)}: bounds and alignment checked by the guest. 0 = ok. */
    public static long blockRead(long lba, ObjectReference arr, long off, long n)
    {
        if (arr.isNull() || n <= 0L)
        {
            return n == 0L ? 0L : -1L;
        }
        if (usb)
        {
            return UsbStorage.readArray(lba, arr, off, (int) n) ? 0L : -1L;
        }
        long dst = arr.toLong() + ObjectModel.ARRAY_BASE_OFFSET + off;
        return Emmc.readBlocks(lba, dst, (int) n) ? 0L : -1L;
    }

    /** {@code board.Block.read}: {@code n} sectors from {@code lba} into memory at {@code dst}. 0 = ok. */
    public static long sectorRead(long lba, long dst, long n)
    {
        if (usb)
        {
            return UsbStorage.readBlocks(lba, dst, (int) n) ? 0L : -1L;
        }
        return Emmc.readBlocks(lba, dst, (int) n) ? 0L : -1L;
    }

    /** {@code board.Block.write}: {@code n} sectors to {@code lba} from memory at {@code src}. 0 = ok. */
    public static long sectorWrite(long lba, long src, long n)
    {
        if (usb)
        {
            return UsbStorage.writeBlocks(lba, src, (int) n) ? 0L : -1L;
        }
        return Emmc.writeBlocks(lba, src, (int) n) ? 0L : -1L;
    }

    /** {@code MetalBlock.write0(long,byte[],int,int)}: as {@link #blockRead}, the other way. */
    public static long blockWrite(long lba, ObjectReference arr, long off, long n)
    {
        if (arr.isNull() || n <= 0L)
        {
            return n == 0L ? 0L : -1L;
        }
        if (usb)
        {
            return UsbStorage.writeArray(lba, arr, off, (int) n) ? 0L : -1L;
        }
        long src = arr.toLong() + ObjectModel.ARRAY_BASE_OFFSET + off;
        return Emmc.writeBlocks(lba, src, (int) n) ? 0L : -1L;
    }

    /** {@code MetalRamfs.hwEntropy0(byte[],int)}: up to {@code len} bytes from the RNG200; how many it gave. */
    public static long entropy(ObjectReference arr, long len)
    {
        if (arr.isNull() || len <= 0L)
        {
            return 0L;
        }
        long cap = arr.toAddress().plus(ObjectModel.ARRAY_LENGTH_OFFSET).loadLong();
        long n = len < cap ? len : cap;
        return Rng.fill(arr.toLong() + ObjectModel.ARRAY_BASE_OFFSET, (int) n);
    }

    /** The boot "hw rng:" line. */
    public static void entropyReport()
    {
        Rng.report();
    }

    // ----- the console: the mini-UART ------------------------------------------------------------------------

    /**
     * Pin the ARM clock at its maximum, then bring up the mini-UART. Nothing else asks the firmware for an ARM rate
     * -- on Linux the cpufreq driver does, over this same mailbox -- and without a request the firmware let the clock
     * fall from 1,500 to 600 MHz partway through a boot, throttle flags 0 at 60 C (2026-11-30: FrameBench fib 69.9 ->
     * 162.5 ms in one boot). The request comes first so the UART's divisor is computed from the core clock as it is
     * after any change the ARM request makes to it.
     */
    public static void consoleInit()
    {
        int max = Mailbox.maxClockRate(Bcm2711.CLOCK_ID_ARM);
        if (max > 0)
        {
            Mailbox.setClockRate(Bcm2711.CLOCK_ID_ARM, max);
        }
        Uart.armHz = Mailbox.measuredClockHz(Bcm2711.CLOCK_ID_ARM);
        MiniUart.init();
    }

    public static long consoleTxReady()
    {
        return MiniUart.txReady() ? 1L : 0L;
    }

    public static long consoleRxReady()
    {
        return MiniUart.rxReady() ? 1L : 0L;
    }

    public static long consoleGet()
    {
        return MiniUart.get();
    }

    public static void consolePut(long c)
    {
        MiniUart.put((int) c);
    }

    public static void consoleSetIrq(long want)
    {
        MiniUart.setIrq((int) want);
    }

    /** The AUX interrupt, SPI 125. */
    public static long consoleSpi()
    {
        return Bcm2711.AUX_SPI;
    }

    /** The tick: the non-secure EL1 physical timer, PPI 30, through the GIC-400. */
    public static long irqInitTimer()
    {
        Gic.init(Bcm2711.GICD, Bcm2711.GICC, Gic.PPI_CNTPNS);
        return Gic.PPI_CNTPNS;
    }

    public static long irqAck()
    {
        int id = Gic.acknowledge(Bcm2711.GICC);
        if (id == Gic.SPURIOUS)
        {
            return Irq.NONE;
        }
        return id;
    }

    public static void irqEnd(long id)
    {
        Gic.end(Bcm2711.GICC, (int) id);
    }

    public static void irqEnable(long id)
    {
        Gic.initSpi(Bcm2711.GICD, Bcm2711.GICC, (int) id);
    }

    public static void irqMask(long id)
    {
        Gic.disable(Bcm2711.GICD, (int) id);
    }

    public static void irqUnmask(long id)
    {
        Gic.enable(Bcm2711.GICD, (int) id);
    }

    public static long irqState(long id)
    {
        return Gic.state(Bcm2711.GICD, (int) id);
    }

    public static long irqDiag(long which)
    {
        return Gic.diag(Bcm2711.GICD, Bcm2711.GICC, (int) which);
    }

    public static void watchdog(long secs)
    {
        Reset.watchdog((int) secs);
    }

    /** The Pi's device interrupts: the WiFi chip's SDIO card interrupt (SPI 158) wakes the net RX task. */
    public static long irqDevice(long id)
    {
        if (id == Bcm2711.SDIO_SPI)
        {
            if (Cyw43.onIrq())
            {
                return Irq.DEV_WAKE_NET;
            }
            return Irq.DEV_DONE;
        }
        if (Xhci.intid != 0 && id == Xhci.intid)
        {
            return Xhci.onIrq() ? Irq.DEV_POST + Xhci.semaphore() : Irq.DEV_DONE;
        }
        return Irq.DEV_UNKNOWN;
    }

    /** The WiFi chip is there on a real Pi only: QEMU raspi4b has none (its mailbox reports no core clock). */
    public static long netPresent()
    {
        return Uart.coreHz > 10000000 ? 1L : 0L;
    }

    /** Join the configured network, then DHCP and ARP; then the built-in HTTP demo only if {@code demo} is 1. */
    public static void netUp(long demo)
    {
        Cyw43.runDemo = demo != 0L;
        Cyw43.irq = Bcm2711.SDIO_SPI;                     // the chip's SDIO card interrupt: EMMC's SPI 158
        Cyw43.sdio = new Bcm2711SdioHost();               // ... and the host it hangs off (legacy EMMC)
        Wifi.bringUp();
    }

    public static void netSend(long frame, long len)
    {
        Cyw43.txData(Address.fromLong(frame), (int) len);
    }

    public static long netMac()
    {
        return Cyw43.mac().toLong();
    }

    public static long netWaitFrame(long dst, long cap, long ms)
    {
        return Cyw43.waitFrameIrq(Address.fromLong(dst), (int) cap, (int) ms);
    }

    public static long netChannel(long rx, long len)
    {
        return Cyw43.rxChannel(Address.fromLong(rx), (int) len);
    }

    public static long netEthOffset(long rx, long len)
    {
        return Cyw43.rxEthOffset(Address.fromLong(rx));
    }

    public static void netEvent(long rx, long len)
    {
        Cyw43.logRxEvent(Address.fromLong(rx), (int) len);
    }

    /** An EAPOL key frame (ethertype 0x888E) goes to the WPA2 supplicant: a re-handshake must be answered. */
    public static void netLinkFrame(long eth, long len)
    {
        Address e = Address.fromLong(eth);
        int et = (e.plus(12).loadUnsignedByte() & 0xFF) << 8 | (e.plus(13).loadUnsignedByte() & 0xFF);
        if (et == 0x888E)
        {
            Supplicant.input(e, (int) len);
        }
    }

    /** The WiFi driver's counters, after {@code NetStats}'s on the {@code /net} page. */
    public static long netLinkStats(long arr, long len, long at)
    {
        int i = (int) at;
        i = VMStats.put(arr, len, i, Cyw43.rxEvents);                  // WiFi: firmware events received
        i = VMStats.put(arr, len, i, Cyw43.txQueued);                  // ... frames that waited to send
        i = VMStats.put(arr, len, i, Cyw43.txForced);                  // ... sent past the credit window
        i = VMStats.put(arr, len, i, Cyw43.txDropped);                 // ... dropped, queue full
        i = VMStats.put(arr, len, i, NetStats.ms(Cyw43.txqWaitTicks)); // ... summed queue wait, ms
        i = VMStats.put(arr, len, i, NetStats.ms(Cyw43.txqWaitMax * 1000L));   // ... longest wait, us
        i = VMStats.put(arr, len, i, Cyw43.txqFlushes);                // ... flushes that sent something
        i = VMStats.put(arr, len, i, Cyw43.txqWaitsOver100);           // ... frames that waited >= 100 ms
        i = VMStats.put(arr, len, i, Cyw43.txqLongAcrossGc);           // ... long waits spanning a GC
        i = VMStats.put(arr, len, i, Cyw43.wpaJoinMs);                 // boot join: SET_SSID to keys, ms
        i = VMStats.put(arr, len, i, Cyw43.wpaMsg1);                   // ... EAPOL msg1s received
        i = VMStats.put(arr, len, i, Cyw43.wpaMsg2);                   // ... msg2s sent
        i = VMStats.put(arr, len, i, Cyw43.wpaHeld);                   // ... EAPOL kept from a non-EAPOL wait
        i = VMStats.put(arr, len, i, Cyw43.wpaAttempts);               // ... associations tried
        i = VMStats.put(arr, len, i, Cyw43.netRounds);                 // ... join + DHCP rounds
        return i;
    }

    /**
     * The map for the 2 MiB block at virtual {@code a}: identity but for {@link Board#PI_PCI_MEM}, RAM Normal Inner-Shareable Write-Back (attr 0),
     * the peripheral window from 0xFC00_0000 (UART, mailbox, ARM-local, GIC) Device-nGnRnE (attr 1) and never
     * executable (UXN and PXN, bits 54 and 53). Without those bits the CPU may fetch instructions from the window
     * speculatively, and a read of the GIC's acknowledge register is an acknowledge. MEASURED on the Pi,
     * 2026-12-15: interrupts found active with no acknowledge recorded -- 24 in 18 stressed AWFY runs without the
     * bits (3 boots), 0 in 36 with them (4 boots). See {@code VMScheduler.irqOrphanCheck}.
     */
    public static long pageBlock(long a)
    {
        if (a >= 0xFC00_0000L)
        {
            return a | 0x0060_0000_0000_0405L;             // block | AF | AttrIdx=1 (Device) | UXN | PXN: never executable
        }
        if (a == Board.PI_PCI_MEM)
        {
            return BrcmPcie.MEM_PHYS | 0x0060_0000_0000_0405L;     // the USB controller's registers: not an identity
        }
        return a | 0x701L;                                 // block | AF | SH=inner | AttrIdx=0 (Normal WB)
    }

    /** Cores 1-3 wait in the armstub's spin loop: {@link SpinTable}. */
    public static void startSecondaries(long entry)
    {
        SpinTable.start(entry);
    }
}
