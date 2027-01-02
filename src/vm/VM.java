/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-07-18
 */
package vm;

import asm.A64Enc;
import board.Board;
import board.Irq;
import board.Uart;
import classfile.ClassReader;
import compiler.Baseline;
import magic.Address;
import magic.DataReference;
import magic.Magic;
import magic.ObjectReference;
import magic.ObjectReferenceArray;
import objectmodel.ObjectModel;

/**
 * The runtime entry points, written as ordinary Java and compiled to A64 by our
 * own baseline compiler (the metacircular point — PLAN.md §1). The seed JVM
 * never runs these on metal; the writer parses this class's bytecode and
 * compiles it into {@code kernel8.img}.
 *
 * Methods are added here as the baseline compiler's bytecode coverage grows,
 * milestone by milestone (CLAUDE.md working agreements).
 */
public final class VM
{
    /** Collections run so far (for counters outside {@code vm}, e.g. what a network wait spanned). */
    public static long gcCollections()
    {
        return VMGc.collections;
    }

    private VM() {}

    /**
     * Park loop — the first method compiled from real Java bytecode by our own
     * compiler (M1c step 1). Compiles to {@code wfe; b .-4}, identical to the M0
     * hand-emitted spin image.
     */
    public static void spin()
    {
        while (true)
        {
            Magic.wfe();
        }
    }

    /**
     * M1c: the full first-light boot, compiled from this Java by our own baseline
     * compiler (the metacircular goal). Equivalent to the hand-emitted
     * {@code board.bcm2711.EmitBoot}: drop EL2→EL1, enable FP, set a stack, bring up the AUX
     * mini-UART, print the boot message, then park.
     */
    public static void boot()
    {
        // FIRST OP OF THE IMAGE ENTRY, and the order is load-bearing. x16 is the assembler's scratch register
        // and every compiled dispatch does `blr x16`, so after a wild branch it still holds the target that was
        // branched TO -- the one fact the branch itself destroys. Anything executed before this can clobber it.
        // On a normal boot the value is meaningless and unused.
        // x0 is the RECEIVER of the dispatch that wild-branched. Read FIRST as the safer form -- though
        // MEASURED, it does not matter here: reading it before and after readX16 both give the same value,
        // so x0 survives the branch. That control is the reason the value below can be trusted at all.
        // x19 FIRST, ahead of everything: this VM keeps locals in x19..x28, so the first local assignment
        // in this method destroys it. A baked callee that opens `mov x19, x0` leaves a callee-saved copy of
        // the receiver there -- the control on whether x0 itself survived the firmware low-memory shim.
        long recvSaved = Magic.readX19();
        long recv = Magic.readX0();
        // AND THE CALLER, which is the question the receiver alone cannot answer: "who handed it that?".
        // SP still points at the faulting method's frame -- the reset below happens after these reads -- and
        // this VM's frame convention puts the saved LR at [sp+0] (see VM.unwind, which pops frames exactly
        // that way). One word is all it takes to name the frame above.
        long sp0 = Magic.readSP();
        long tgt = Magic.readX16();
        // The yieldpoint request word, before the first framed call: every framed method's prologue polls it, and
        // RAM is not zeroed at power-on. A stale nonzero byte would only send polls to the helper (which ignores a
        // request before the scheduler exists), but there is no reason to run the boot through that path.
        Address.fromLong(Heap.YIELD_CELL).store(0L);
        // Every board's start-up routine (writer.Bcm2711Prelude, writer.VirtPrelude) enters here once, at EL1,
        // after putting back the image's word 0. A SECOND entry did not come from a reset -- execution wild-branched
        // back to the image entry (a corrupted return address / vtable-or-itable slot resolving to 0x80000).
        // Silently re-running boot then looks like an endless reboot loop with no diagnostic. Catch it: reset SP
        // (the wild branch may have trashed it), name the branch source from x30, and halt. The UART is already
        // up from the first boot, so the message renders. bootEntered is set once the first entry is past here.
        if (bootEntered != 0L)
        {
            long src = Magic.readLR();
            Magic.writeSP(0x80000L);
            Uart.write(Magic.bytes("\n*** BOOT RE-ENTERED at EL1: wild branch to the image entry (not a reset). x30=0x"));
            printHex(src);
            Uart.write(Magic.bytes("\n    branch source: "));
            Loader.reportMethodAt(Address.fromLong(src));
            Loader.reportReceiverAt(ObjectReference.fromLong(recv));
            Uart.write(Magic.bytes("    x19 (callee-saved copy of the receiver): 0x"));
            printHex(recvSaved);
            Uart.putc(0x0A);
            Loader.reportReceiverAt(ObjectReference.fromLong(recvSaved));
            Uart.write(Magic.bytes("    caller (saved LR at [sp]): "));
            if (sp0 >= 0x1000L)
            {
                long up = Address.fromLong(sp0).loadLong();
                printHex(up);
                Uart.putc(0x20);
                Loader.reportMethodAt(Address.fromLong(up));

                // ... and the SOURCE LINE. A "+0xNNNN" offset cannot say WHICH call site it is when a method
                // holds several of the same shape (LispDemo.main makes FOUR String.valueOf(Object) calls),
                // and the line table the printStackTrace walker already reads answers that in one boot.
                Uart.write(Magic.bytes("\n    caller frame: "));
                StackTrace.printFrameAt(Address.fromLong(up));
                Uart.putc(0x0A);

                // AND THE CALLER'S OWN CODE. The line names the STATEMENT; only the words that marshal x0
                // name the VALUE's origin -- whether the argument is the callee's return register untouched, or
                // was reloaded from an operand slot holding something else. The call is at up-4.
                if (up > 0x80000L && up < 0x3000000L)
                {
                    Uart.write(Magic.bytes("    caller insns (call at up-4):"));
                    long cw = up - 64L;
                    while (cw < up)
                    {
                        Uart.write(Magic.bytes(" 0x"));
                        printHex(Address.fromLong(cw).loadInt() & 0xFFFFFFFFL);
                        cw += 4L;
                    }
                    Uart.putc(0x0A);

                    // ... and WHERE each of those two calls actually went. The cell is the only handle:
                    // the source names `run`, the cell says which body the site was bound to.
                    Uart.write(Magic.bytes("    call targets:\n"));
                    Loader.reportCallCells(Address.fromLong(up));
                }
            }
            else
            {
                Uart.write(Magic.bytes("<SP implausible: 0x"));
                printHex(sp0);
                Uart.putc(0x3E);
            }
            Uart.putc(0x0A);
            // THE INSTRUCTION THAT BRANCHED. x30 is the return address, so the call is at x30-4, and its
            // ENCODING says which of two very different bugs this is:
            //   0x94000000            -> `bl 0`: an UNPATCHED RELOCATION. patchRelocs never resolved the
            //                            site, so it still holds the placeholder displacement.
            //   0xD63F0000|(Rn<<5)    -> `blr xN`: a DISPATCH through a register that held 0 -- a pruned
            //                            vtable/itable slot in code whose guard did not catch it.
            //   0xD61F0000|(Rn<<5)    -> `br xN`: the same, from a tail-branching stub or thunk.
            // Without this the report names a method (unreliably -- the frame walk guesses nearest-body-below)
            // and says nothing about WHAT went wrong, which is the difference between chasing the linker and
            // chasing dispatch.
            Uart.write(Magic.bytes("\n    branched TO x16=0x"));
            printHex(tgt);
            Uart.write(Magic.bytes(" (image entry=0x"));
            printHex(0x80000L);
            Uart.write(Magic.bytes(", code arena base=0x"));
            printHex(Heap.CODE_BASE);
            Uart.putc(0x29);
            Uart.write(Magic.bytes("\n    call site x30-4=0x"));
            printHex(src - 4L);
            Uart.write(Magic.bytes(" insn=0x"));
            printHex(Address.fromLong(src).minus(4L).loadInt() & 0xFFFFFFFFL);
            Uart.write(Magic.bytes("\n    preceding: "));
            long w = src - 96L;
            while (w < src)
            {
                Uart.write(Magic.bytes(" 0x"));
                printHex(Address.fromLong(w).loadInt() & 0xFFFFFFFFL);
                w += 4L;
            }
            // AND WHAT FOLLOWS. A hand-emitted thunk is identifiable by its shape: a lambda/method-ref
            // boxing thunk has `blr x16` followed by its boxing epilogue and a frame teardown, while a
            // compiled body continues with ordinary code. Hand-emitted stubs carry NO dispatchTargetGuard,
            // which is the difference between "the guard let a bad target through" and "there was no guard".
            // WHICH PATH WROTE x16. Scanning back for the instructions that can set it answers the one
            // question the raw dump cannot: a `movz x16` is the miss path materialising a trampoline address
            // (which SKIPS the dispatch guard by design -- "x16 is already a call"), an `ldr x16,[xN,#imm]` is
            // the found path loading an itable/vtable slot (which the guard then checks), and a `mov x16,x0`
            // is a helper's result being taken. Whichever appears LAST before the branch is the path taken.
            Uart.write(Magic.bytes("\n    x16 written at:"));
            long p2 = src - 4L;
            long stop = src - 520L;
            while (p2 > stop)
            {
                long insn = Address.fromLong(p2).loadInt() & 0xFFFFFFFFL;
                // MASKS MUST NOT KEEP THE VARIABLE FIELDS. The first cut of this scan kept `hw` in the movk
                // mask and `Rn` in the ldr mask, so BOTH silently never matched and the scan reported only
                // movz -- which read as "x16 is only ever set by an immediate", a conclusion the instrument
                // had manufactured. mask out hw (bits 22-21) and imm12/Rn (bits 21-5).
                boolean movz = (insn & 0xFF80001FL) == 0xD2800010L;   // movz x16, #imm16, lsl #hw
                boolean movk = (insn & 0xFF80001FL) == 0xF2800010L;   // movk x16, #imm16, lsl #hw
                boolean ldr  = (insn & 0xFFC0001FL) == 0xF9400010L;   // ldr  x16, [xN, #imm]
                boolean movr = (insn & 0xFFE0FFFFL) == 0xAA0003F0L;   // mov  x16, xN
                if (movz || movk || ldr || movr)
                {
                    Uart.write(Magic.bytes(" -"));
                    VM.printDec((int) ((src - p2) / 4L));
                    Uart.putc(0x3A);
                    if (movz) { Uart.write(Magic.bytes("movz")); }
                    else if (movk) { Uart.write(Magic.bytes("movk")); }
                    else if (ldr) { Uart.write(Magic.bytes("ldr")); }
                    else { Uart.write(Magic.bytes("mov")); }
                    Uart.write(Magic.bytes("=0x"));
                    printHex(insn);
                }
                p2 -= 4L;
            }
            // IS THE GUARD THERE AT ALL? dispatchTargetGuard's null arm is `cbz x16 -> resolve`, and it is
            // the only thing that can stop a zero target reaching the blr. If no `cbz x16` sits between the
            // slot load and the branch, the site was lowered WITHOUT a guard -- which is a different bug from
            // a guard that let 0 through, and the two are indistinguishable from the target value alone.
            // Also report the slot load itself, since `ldr x16,[x17,#imm]` is itableDispatch's own
            // `ldr x16,[itable + slot*8]` -- x17 is a runtime pointer there, not an immediate.
            Uart.write(Magic.bytes("\n    guard: "));
            long cbzAt = 0L;
            long ldrAt = 0L;
            long q = src - 8L;
            while (q > src - 520L)
            {
                long i2 = Address.fromLong(q).loadInt() & 0xFFFFFFFFL;
                if (cbzAt == 0L && (i2 & 0xFF00001FL) == 0xB4000010L)     // cbz x16, <off>
                {
                    cbzAt = q;
                }
                if (ldrAt == 0L && (i2 & 0xFFC003FFL) == 0xF9400230L)     // ldr x16,[x17,#imm]
                {
                    ldrAt = q;
                }
                q -= 4L;
            }
            if (cbzAt == 0L)
            {
                Uart.write(Magic.bytes("NO `cbz x16` within 130 words -- SITE LOWERED WITHOUT A GUARD"));
            }
            else
            {
                Uart.write(Magic.bytes("`cbz x16` at -"));
                VM.printDec((int) ((src - cbzAt) / 4L));
            }
            if (ldrAt != 0L)
            {
                Uart.write(Magic.bytes("   slot load at -"));
                VM.printDec((int) ((src - ldrAt) / 4L));
                Uart.write(Magic.bytes(" slot#"));
                VM.printDec((int) (((Address.fromLong(ldrAt).loadInt() >> 10) & 0xFFFL)));
            }
            Uart.write(Magic.bytes("\n    following:  "));
            w = src;
            while (w < src + 32L)
            {
                Uart.write(Magic.bytes(" 0x"));
                printHex(Address.fromLong(w).loadInt() & 0xFFFFFFFFL);
                w += 4L;
            }

            Uart.write(Magic.bytes("\n    Halting (was an endless silent reboot loop). ***\n"));
            while (true)
            {
                Magic.wfe();
            }
        }
        bootEntered = 1L;                  // already at EL1: the board's start-up routine dropped there
        Magic.writeCPACR_EL1(0x300000L);   // CPACR_EL1.FPEN = 0b11 (no FP trap)
        Magic.writeTPIDR_EL1(0L);          // no stack limit for the boot flow (StackGuard); its reset value is UNKNOWN
        Magic.writeTPIDR_EL0(1L);          // the boot flow is task 0 (thin locks: the register is the task's id + 1)
        Magic.isb();
        Magic.writeSP(0x80000L);           // stack below the image (needed before any call)
        // The MMU goes on FIRST, before any compiled code that could store a reference (S7-4d'''). The write
        // barrier sets its log bit with an exclusive ldxr/stxr pair, and with the MMU off every data access is
        // Device memory, where the Pi's stxr does not complete: the first barrier spun for ever. ScratchMap.check's
        // `lo = new long[MAX]`, a putstatic of a heap reference, ran before the old enable point in run(), and the
        // Pi's trial boot never answered. The mailbox the UART init calibrates through cache-maintains its buffer,
        // so it is correct with the MMU on (Mailbox.tag); the tables need nothing but the stack.
        VMScheduler.buildPageTables();
        VMScheduler.enableMmuThisCore();

        Heap.init();
        Uart.init();
        ScratchMap.check();                // halt loudly if two fixed-scratch tables overlap -- four bugs in
                                           //   one session came from hand-picked addresses colliding
        installFaultVectors();             // turn a CPU fault into a printed report, not a silent hang
        initClasses();                     // run static initializers (writer-generated body)
        run();
        Uart.flush();                      // the last lines may still be queued for the TX interrupt

        while (true)
        {
            Magic.wfe();
        }
    }

    /**
     * Install a minimal EL1 exception vector table so a CPU fault prints a report instead
     * of hanging silently (the failure mode when the boot path faults with no vectors set).
     * Each of the 16 architectural entries branches to {@link #reportFault}; a 2 KiB-aligned
     * Heap buffer holds the table, published for instruction fetch before {@code VBAR_EL1}
     * points at it. Diagnostic aid — harmless when nothing faults.
     */
    static void installFaultVectors()
    {
        // Never taken (reportFaultAddr is the writer-stashed address, always nonzero); the
        // dead call makes reportFault reachable so the writer compiles it and fills the static.
        if (reportFaultAddr == 0L)
        {
            reportFault();
        }
        if (denylistTrapAddr == 0L)                        // same trick: force denylistTrap compiled (#43)
        {
            denylistTrap();
        }
        if (nativeMissingAddr == 0L)                       // ... and nativeMissing, reached only from a minted thunk
        {
            nativeMissing(-1);
        }
        if (throwFromFaultAddr == 0L)                      // force throwFromFault compiled (fault -> exception)
        {
            throwFromFault(0L);
        }
        // The table MUST live outside the demand-load data heap: the Loader's between-batch reclaim rewinds
        // core 0's arena back to BASE, and a later allocation would overwrite a heap-resident vector table --
        // then the next timer IRQ vectors into clobbered/zeroed memory and the CPU spins on undefined
        // instructions (looked like a "reset" during the long regex/split compile). The JIT code arena is
        // never reclaimed, so allocate there (same rationale as the #43 code arena for JIT buffers).
        long raw = Heap.allocCode(0x1000).toLong();
        Heap.pinCodeAt(Address.fromLong(raw));             // pinned: VBAR_EL1 names it (frames/GC arc S6d)
        long table = (raw + 0x7FFL) & ~0x7FFL;             // VBAR_EL1 requires 2 KiB alignment
        int i = 0;
        while (i < 16)
        {
            long entry = table + i * 0x80L;                // 16 entries, 0x80 bytes apart
            if (i == 0 || i == 4)                          // synchronous exception (Current EL SP0 / SPx): the sync
            {                                              // faults (data/instruction abort) -> a Java exception.
                Address.fromLong(entry).store(A64Enc.movFromSp(0)); // mov x0, sp (the faulting SP -- raw, no frame here)
                Address.fromLong(entry).plus(4L).store(A64Enc.bl((int) ((throwFromFaultAddr - (entry + 4L)) / 4L)));  // throwFromFault(sp)
            }
            else
            {
                Address.fromLong(entry).store(A64Enc.b((int) ((reportFaultAddr - entry) / 4L)));   // IRQ/FIQ/SError -> report+halt
            }
            i += 1;
        }
        Heap.publishCode(Address.fromLong(table), Address.fromLong(table + 0x800L));
        vbarBase = table;                                  // kept so startTimerTick can install the IRQ entry
        Magic.writeVBAR_EL1(table);
        Magic.isb();                                       // the new vector base takes effect
    }

    static long vbarBase;              // base of the installed EL1 vector table
    static long bootEntered;           // 1 once boot has started (a second entry is a wild branch)
    static long timerReload;           // CNTP_TVAL reload for a periodic tick

    /**
     * EL1 IRQ handler — reached (context saved) from the IRQ vector for a taken interrupt. Acknowledge
     * it at the interrupt controller; if it is the board's tick, count it and re-arm the timer; end it.
     */
    static void irqHandler()
    {
        int id = Irq.acknowledge();                        // which interrupt the controller is signalling
        if (id == Irq.timer)                               // this board's tick
        {
            ticks = ticks + 1L;
            Magic.writeCNTP_TVAL_EL0(timerReload);         // re-arm (deasserts the level line until it counts down)
        }
        else if (id == Uart.spi())                         // console UART: level-triggered, so it must be serviced
        {                                                  //   here too or it re-fires for ever
            Uart.onIrq();
        }
        Irq.end(id);                                       // EOI: drop priority so the next one can fire
    }

    /**
     * Route IRQs through a context-saving stub to {@link #irqHandler}, bring up the GIC, arm the EL1
     * physical timer for a ~1 ms periodic tick, and unmask IRQs. {@link #installFaultVectors} first.
     */
    static void startTimerTick()
    {
        if (irqHandlerAddr == 0L)                          // dead call: make irqHandler compiled + stashed
        {
            irqHandler();
        }
        // A stub: save x0..x30, BL the Java handler, restore, ERET back to the interrupted code.
        ObjectReference rawRef = Heap.alloc(0x400).toObjectReference();
        long raw = rawRef.toLong();                  // a raw copy; rawRef keeps the block alive
        // 16-byte-aligned code, but PAST the {TIB, status} header: aligning raw itself would land on
        // raw+8 (the size header) when raw is only 8-aligned, and the stub's first instruction would
        // clobber it -- leaving a heap block the GC sweep reads as a bogus size and walks off of.
        long stub = (raw + (long) ObjectModel.HEADER_SIZE + 0xFL) & ~0xFL;
        Address stubAt = Address.fromLong(stub);              // 32-bit instruction-word stores below
        int w = 0;
        long resumeBranch = 0L;
        stubAt.plus(w * 4L).store(A64Enc.subImm(31, 31, 256));
        w += 1;
        int r = 0;
        while (r <= 30)
        {
            stubAt.plus(w * 4L).store(A64Enc.strx(r, 31, r * 8));
            w += 1;
            r += 1;
        }
        long blAddr = stub + w * 4L;
        Address.fromLong(blAddr).store(A64Enc.bl((int) ((irqHandlerAddr - blAddr) / 4L)));
        w += 1;
        r = 0;
        while (r <= 30)
        {
            stubAt.plus(w * 4L).store(A64Enc.ldrx(r, 31, r * 8));
            w += 1;
            r += 1;
        }
        stubAt.plus(w * 4L).store(A64Enc.addImm(31, 31, 256));
        w += 1;
        stubAt.plus(w * 4L).store(A64Enc.eret());
        w += 1;
        Heap.publishCode(Address.fromLong(stub), Address.fromLong(stub + w * 4L));
        // Route both the IRQ (entry 5, +0x280) and FIQ (entry 6, +0x300) vectors of "Current EL with
        // SPx" to the stub -- QEMU's single-security-state GICv2 may signal group-0 as FIQ.
        long e5 = vbarBase + 5L * 0x80L;
        Address.fromLong(e5).store(A64Enc.b((int) ((stub - e5) / 4L)));
        long e6 = vbarBase + 6L * 0x80L;
        Address.fromLong(e6).store(A64Enc.b((int) ((stub - e6) / 4L)));
        Heap.publishCode(Address.fromLong(e5), Address.fromLong(e6 + 4L));
        Magic.isb();

        // Bring up the interrupt controller and the board's tick (the Pi: the GIC-400's non-secure physical-timer
        // PPI 30, which the armstub must have placed in group 1; virt: the virtual timer's PPI 27).
        Irq.initTimer();
        timerReload = Magic.readCNTFRQ_EL0() / 1000L;      // ~1 ms
        Magic.writeCNTP_TVAL_EL0(timerReload);
        Magic.writeCNTP_CTL_EL0(1);                        // enable the timer (imask=0)
        Magic.enableIrq();                                 // unmask IRQs at EL1
    }

    /** Stop the periodic tick: disable the timer and re-mask IRQs (leaves the GIC/vectors installed). */
    static void stopTimerTick()
    {
        Uart.flush();                                      // IRQs go off for a while: send what is queued now
        Magic.writeCNTP_CTL_EL0(0);                        // disable the timer
        Magic.disableIrq();                                // mask IRQ + FIQ at EL1
    }

    // ===== SMP: wake the secondary cores out of the armstub spin table ======================
    // The custom armstub leaves cores 1-3 in a WFE spin loop, each reading a per-core release slot in
    // its own spin table (spin_cpu1/2/3 at physical 0xE0/0xE8/0xF0). Writing a jump address there and
    // sending an event (SEV) releases that core: it branches to the address we wrote. We build a tiny
    // secondary boot stub, point all three slots at it, and each woken core records itself in a flag
    // word then parks -- proving all four cores run our code. (Per-core stacks + scheduling come next.)
    // SMP toggle. Back ON now that the heap is per-core-arena'd ({@link Heap}): each core bump-allocates from
    // its own region, so cores 1-3 allocate concurrently without racing core 0's bump pointer, and core 0's
    // between-batch demand-load heap reclaim only rewinds ITS arena. (It was briefly off during embed-all
    // bring-up, when a single shared bump heap made the reclaim unsafe under the secondaries.)
    static final boolean SMP_ENABLED = true;

    /** SMP is on (both boards: the Pi releases its secondaries from spin slots, QEMU virt with PSCI CPU_ON). */
    static boolean smpEnabled()
    {
        return SMP_ENABLED;
    }
    /**
     * Tag on a JIT handler's catch-type word meaning "the low bits are the catch class's Utf8 NAME, resolve at
     * match time" rather than a Type. A Type node is never this high (the address space is far below 2^62), and
     * 0 already means catch-all, so the three cases cannot be confused. See {@code VMUnwind.findHandlerIn}.
     */
    static final long CATCH_BY_NAME = 1L << 62;
    static final long CORE_FLAGS = 0x0304_0000L;          // coreUp[core] lives at CORE_FLAGS + core*8 (above the image)
    // Fixed runtime scratch, relocated to the 48-64 MiB band. The embedded image now carries ALL of
    // java.base (~29 MiB from 0x80000), so the old 7.4 MiB cluster fell INSIDE the image; these addresses
    // sit above it (below the 64 MiB heap). The MMU identity-maps the low 4 GiB, so all are valid RAM.
    public static final long SEC_STUB   = 0x0300_0000L;          // secondary boot stub (fixed scratch, not GC'd)
    public static final int  SEC_STACK_HI = 0x0380;              // per-core stack base 0x0380_0000 + core*1MiB
    public static final long PT_BASE = 0x0301_0000L;           // page tables: 1 L1 + 4 L2 tables (20 KiB, fixed)
    public static final long PT_BOOT = PT_BASE + 0x5000L;        // QEMU virt: a secondary's boot L1 + one L2 copy (8 KiB)
    public static final long PT_NULL_L3 = PT_BASE + 0x7000L;     // O5-1: the L3 table of VA [0, 2 MiB): page 0 is null's
    static final long LOCK_ADDR  = 0x0302_0000L;          // shared HW-spinlock word (cacheable RAM)
    static final long PC_VBAR    = 0x0303_0000L;          // secondaries' shared IRQ vector table (2 KiB aligned)

    static long[] pcTicks;                                // per-core timer-tick count (proof each core's timer fires)
    static long[] pcTaskSp;                               // saved SP of each core's two tasks: index = core*2 + slot
    static int[]  pcCur;                                  // which slot (0/1) each core is currently running
    static long   pcReload;                               // CNTP_TVAL reload (~10 ms)
    static long   pcScheduleAddr;                         // VM.pcSchedule(J)J -- the per-core switcher (writer-stashed)
    static long   pcTask1Addr;                            // VM.pcTask1(I)V -- each core's second task (writer-stashed)
    static int    pcGo2;                                  // release the secondaries into the per-core scheduling demo
    static int    pcStop;                                 // ... and stop it










    // ----- SMP mutual exclusion: a hardware spinlock -----------------------------------------------
    // Now that the MMU maps RAM as Normal Inner-Shareable cacheable, the exclusive monitor works, so a
    // real LDAXR/STLXR test-and-set spinlock (Magic.spinLock/spinUnlock over the word at LOCK_ADDR)
    // gives mutual exclusion across all four cores. That the demo below distributes 24 jobs with no
    // duplicates is the proof the atomics -- and therefore the cache-coherent MMU map -- are working.

    static int smpJob;                                     // shared job counter (the "run queue")
    static final int SMP_NJOBS = 24;



    // ===== M7: preemptive scheduling on the timer tick =====================================
    // A task table (parallel arrays) with per-task state. Task 0 is the boot flow; VMScheduler.spawn() adds more,
    // each on its own heap stack. The periodic timer IRQ vectors to a context-switch stub that saves
    // the full interrupted context (x0..x30, ELR_EL1, SPSR_EL1) onto the current task's stack, calls
    // VMScheduler.schedule() -- which wakes due sleepers and picks the next READY task round-robin -- then restores
    // THAT task's context and ERETs into it. A task's saved SP is its whole context, so a switch is a
    // stack swap. VMScheduler.sleep(ms) marks a task SLEEPING so the scheduler skips it until its deadline.

    /** The saved context a switch leaves on a task's stack: x0..x30 at 0..240, ELR at 248, SPSR at 256, then
     *  d0..d31 at {@link #SCHED_FP}.. -- the optimizing tier keeps doubles in v registers across instructions, and
     *  Baseline's v0/v1 sequences were never safe against a switch between their instructions. Only the low 64
     *  bits: nothing here uses a vector register wider. */
    static final long SCHED_FP = 272L;
    static final long SCHED_FRAME = 528L;   // 31 GP regs + ELR + SPSR (34 * 8) + 32 FP regs, 16-byte aligned
    static final int  MAX_TASKS = 40;       // boot + demo/philosopher tasks + nested-thread tests (slots aren't reused)
    static final int  NUM_SEM = 64;         // reserved 0..4 (M7/console/wifi) + dynamically-allocated forks and the
                                            //   network RX path's queue/lock semaphores (net.RxQueues)
    public static final int  WIFI_SEM = 4;  // posted by the SDIO RX ISR when a WiFi frame arrives
    static final int  SEM_RESERVED = 5;     // dynamic semaphores (forks) allocate at/after this index
    static int nextSem = SEM_RESERVED;      // next free semaphore index (newSem hands these out)
    static long runTrampAddr;               // Loader-built stub: invokeinterface Runnable.run() on x0, then taskExit
    static final int  TASK_EMPTY = 0;
    static final int  TASK_READY = 1;
    static final int  TASK_SLEEPING = 2;    // waiting on a CNTPCT deadline (sleep)
    static final int  TASK_BLOCKED = 3;     // waiting on a semaphore (an event another task/ISR posts)
    static final int  TASK_RUNNING = 4;     // picked by a core RIGHT NOW: no other core may pick it (SMP)

    // ----- priorities -------------------------------------------------------------------------------
    // 0..1024, HIGHER IS MORE URGENT (the java.lang.Thread convention, where MIN_PRIORITY < MAX_PRIORITY).
    // Scheduling is STRICT: pickNext always takes the highest-priority runnable task, and only rotates
    // round-robin among tasks of EQUAL priority. That is the defining property of a priority scheduler and
    // it also means a busy high-priority task STARVES every lower one -- by design, not by accident. There
    // is no ageing or decay; if a workload needs fairness across priorities it must yield or block.
    // Each task carries TWO priorities. taskBasePrio is what it asked for; taskPrio is what the scheduler
    // uses, which is the base RAISED to the priority of the most urgent task waiting on a monitor this task
    // holds (priority inheritance). Without that lending, a low-priority monitor holder can be preempted by
    // an unrelated middle-priority task and never release, so a high-priority waiter is blocked behind work
    // it outranks -- unbounded priority inversion, the Mars Pathfinder failure.
    static final int  PRIO_MIN  = 0;        // lowest: runs only when nothing else can
    static final int  PRIO_NORM = 512;      // the default every task starts at
    static final int  PRIO_MAX  = 1024;     // highest: preempts everything below it

    /** Clamp {@code p} into {@link #PRIO_MIN}..{@link #PRIO_MAX}. */
    static int clampPrio(int p)
    {
        if (p < PRIO_MIN)
        {
            return PRIO_MIN;
        }
        if (p > PRIO_MAX)
        {
            return PRIO_MAX;
        }
        return p;
    }

    // The task table (parallel arrays, index = task id). Task 0 is the boot flow; VMScheduler.spawn() adds more.
    static long[] taskSp;                   // saved context frame (SP) — the task's whole context
    static long[] taskStackBase;            // its heap stack's object base (a GC root keeps the stack alive)
    static long[] taskStackLimit;           // its TPIDR_EL1 while switched out: armed, floor, or 0 (StackGuard)
    // 1 = the task's saved context was taken at a safepoint (the svc in VMScheduler.taskYield), so a precise stack
    // walk can start from its saved x30; 0 = preempted by an interrupt mid-method (frames/GC arc S5, StackRoots).
    static int[]  taskSafe;
    static int[]  coreYielding;             // index = core: 1 while that core's switch came through the yield path
    static int[]  taskState;                // TASK_READY / TASK_SLEEPING / TASK_BLOCKED / TASK_EMPTY
    static long[] taskWake;                 // CNTPCT deadline at which a sleeping task becomes ready again
    static int[]  taskWaitOn;               // for a BLOCKED task: the semaphore index it is waiting on (-1 = an object monitor)
    static ObjectReferenceArray taskWaitObj;              // for a BLOCKED object-monitor waiter: the object it Object.wait()s on (0 = none)
    static int[]  taskDone;                 // 1 once a task ran VMScheduler.taskExit() (its run() returned) — Thread.join() polls this
    static ObjectReferenceArray taskThreadObj;            // M4: the guest java/lang/Thread of each task (0 until known/lazily wrapped)
    // The error a STOPPED task throws at its next stop poll (VMNatives.runStop), 0 for none. Held by the guest's
    // MetalRunExit.Run too, so the object stays reachable; the count of nonzero entries is Heap.STOP_CELL.
    static ObjectReferenceArray taskStopExc;
    // When this task's poll FIRST handed it its stop error (counter ticks), 0 before. A task still polling
    // STOP_KILL_MS later keeps catching the error, and the poll ends the task where it stands (stopPoll).
    static long[] taskStopFirst;
    static int[]  taskInterrupted;          // Thread.interrupt() flag per task (1 = interrupted; sleep/join observe it)
    static int[]  taskPermit;               // LockSupport permit per task (1 = a pending unpark; park consumes it)
    static ObjectReferenceArray taskMonWait;              // for a task BLOCKED on monitorenter: the object it is trying to lock (0 = none)
    static int[]  semCount;                 // counting-semaphore values
    static int    taskCount;                // number of live task slots

    // ----- SMP scheduling: one run queue, four cores ------------------------------------------------
    // The task table above is SHARED by every core, so "the task currently running" is per-CORE, not a
    // single global. A task is picked by exactly one core at a time (TASK_RUNNING marks it taken, under
    // SCHED_LOCK) and may run on a different core each time it is scheduled -- its whole context lives in
    // its own heap stack, and the MMU identity-maps all of RAM coherently, so migration is free.
    static int[]  coreTask;                 // index = core: the task that core is running (see curTask())
    static int[]  taskCore;                 // per-task affinity: -1 = any core, else the core it is pinned to
    static int[]  taskIdle;                 // 1 = this task is a core's idle loop (never picked as real work)
    static int[]  taskPrio;                 // EFFECTIVE priority the scheduler uses (base, or an inherited boost)
    static int[]  taskBasePrio;             // the priority the task actually asked for (what getPriority reports)
    static int[]  coreIdle;                 // index = core: that core's idle task id (-1 = none: not scheduling yet)
    static int    smpSched;                 // 1 once the secondaries have joined the shared run queue
    static int    schedGo;                  // released by startSmpScheduling(): secondaries enter the scheduler
    static int    smpStop;                  // 1 = drain: the secondaries take no more work and leave the queue
    static int    smpDemo;                  // 1 = the demo-suite boot: secondaries run the two SMP set pieces first
    static int[]  smpRan;                   // index = core: steps of the SMP threading demo that ran there
    static int[]  prioSteps;                // index = demo task: steps it completed (priority demo)
    static int[]  prioOrder;                // finish order of the priority demo's tasks
    static int    prioDone;                 // how many have finished so far (index into prioOrder)
    static int[]  coreSched;                // index = core: 1 once that core is scheduling from the run queue
    static long   smpTaskAddr;              // VMScheduler.smpTask()V -- the "which core ran me" demo task
    static long   idle0Addr;                // VMScheduler.idle0()V -- core 0's idle task
    static long   prioTaskAddr;             // VMScheduler.prioTask(I)V -- the priority demo's task
    static long   setPrioAddr;              // VMScheduler.setPriority(JI)V -- Thread.setPriority (guest-called)
    static long   getPrioAddr;              // VMScheduler.getPriority(J)I  -- Thread.getPriority (guest-called)
    // Stop-the-world. The collector runs on core 0 and moves nothing, but it sweeps -- so no other core may
    // MUTATE the heap while it marks. Core 0 raises gcStop; every other core parks in the scheduler (the one
    // place every core passes through, on its own timer tick or its idle yield) with its context already
    // saved to its task's stack, so the collector can trace it. gcParked[c] = 1 while core c is parked.
    static int    gcStop;                   // 1 = every core but the collector must park in pickNext
    static int    gcCore;                   // the core running the collection gcStop is for (any core, since S5a)
    static final long GC_LOCK = 0x0302_0140L;   // 64-bit word: 1 while a core is collecting (taken with cas64)
    // A GENERATION, not a flag. A parked core clears a flag only AFTER it leaves the park, so between two
    // collections the flags still read 1 -- and a stop-the-world that believed them would mark and sweep with
    // three cores still mutating. A core publishes the generation it parked FOR; nothing needs clearing,
    // because a value from an earlier collection simply is not this one.
    static long   gcGen;                    // bumped by stopTheWorld BEFORE it raises gcStop (ordered by dsb)
    static long[] gcParked;                 // index = core: the generation that core last parked for
    // Safepoints (frames/GC arc S3). With safepoints on, the timer and device interrupts only REQUEST a switch
    // (a byte in Heap.YIELD_CELL); the task takes it at its next yieldpoint, and a collection's other cores park
    // there. yieldReqAt[c] is when core c's pending request was raised (CNTPCT), for time-to-safepoint and for the
    // fallback that preempts a task that has not polled for a whole quantum.
    static int    noSafepoints;             // 1 = the timer preempts at any instruction, as before S3 (/etc/init)
    static long[] yieldReqAt;
    static long[] switchAt;                 // index = core: CNTPCT when that core last reached pickNext (SCHED GAP)
    static long   switchGapMs = 3000L;      // the SCHED GAP threshold (gaptest=1 in /etc/init: 5 ms)
    static long   switchGaps;               // times a core reached no switch point for more than three seconds
    static long[] irqAt;                    // index = core: CNTPCT when that core last took an interrupt (IRQ SILENT)
    static int[]  irqLastId;                // index = core: the interrupt number it took then
    static long   irqSilentMs = 3000L;      // the IRQ SILENT threshold (irqtest=1 in /etc/init: 5 ms)
    static int    irqSilentSaid;            // bit = core: already reported this boot
    static int[]  irqOpen;                  // index = core: interrupt number + 1 acknowledged there and not yet ended
    static int    irqOpenSaid;              // IRQ OPEN reports so far (at most three a boot)
    static long[] irqSpur;                  // per core: acknowledges that answered "none" (spurious interrupts)
    static int    irqOrphans;               // IRQ ORPHAN: times an interrupt was found active with none open
    static int    irqOrphanTest;            // irqtest=1 has left its one tick un-ended
    static int    irqEndRead;               // endread=1 in /etc/init: read the running priority after every end (an A/B)
    static int    watchdogSecs;             // watchdog=N in /etc/init: reset the board N s after a core stops ticking
    static int    flightPrevUnasked;        // 1 = the flight record shows the previous boot ended without asking
    static long   wdTestAt;                 // wdtest=1: the counter value at which core 1 stops in its tick (0 = off)
    static long   stwTimeouts;              // collections that started with a core still unparked (a bug signal)
    static long[] stwLate;                  // index = core: CNTPCT when a stop-the-world gave up on it, 0 = none --
                                            //   that core reports where it was when it next reaches pickNext
    static long[] faultRegs;                // index = core * 40 + r: x0..x30 at that core's latest fault, slot 31 =
                                            //   1 when the copy is real, 32 = task, 33 = loaderOwner, 34 = Loader's
                                            //   gView.base -- see stashFaultRegs
    /** The scheduler's cross-core lock (a {@link Magic#spinLock} word). Held only with IRQs masked, and only
     *  across task-table updates -- never across a UART write or an allocation. A different cache line from
     *  {@link #LOCK_ADDR} so the SMP job-queue demo and the scheduler don't false-share. */
    static final long SCHED_LOCK = 0x0302_0040L;

    /**
     * THE HANG DUMP -- what every task is doing once a launched program has run for {@code hangdump=<secs>}
     * (an {@code /etc/init} key; absent = off). Built for a hang that prints NOTHING: ChmRaceProbe goes silent
     * inside its first four-thread phase about one boot in five, and no watchdog fires, because neither the
     * loader lock nor a collection is involved. Past the deadline each core's next task switch (a timer tick, a
     * yield or a block -- VMScheduler.pickNext) reports the task leaving it (pc and frames), and the first core to
     * report also prints the whole task table with every non-running task's SAVED stack. Once per core. A core
     * that never reports never switched in the window: whatever it runs neither yields nor blocks, and on QEMU,
     * where the timer tick does not reach the scheduler, nothing preempts it -- itself an answer. {@link #HANG_LOCK} keeps one core's report contiguous.
     */
    static final long HANG_LOCK = 0x0302_0080L;
    static long hangDumpAt;                 // CNTPCT deadline after which the dump fires (0 = off)
    static int  hangDumpCores;              // bit c = core c has reported (written under HANG_LOCK)

    // The LOADER lock. The on-metal JIT keeps its whole compile context in statics (methods are capped at
    // ten register locals, so the loader threads its state through fields), and the code arena is one bump
    // pointer -- so two cores compiling at once would interleave into each other's context and hand out the
    // same buffer twice. It is a MUTEX, not a spinlock: the holder can be preempted, and a waiter that spun
    // would keep the core the holder needs. Ownership is by TASK, not by core, because a compiling task can
    // migrate mid-compile; it is recursive because a <clinit> run inside a compile re-enters the loader.
    static int    loaderOwner = -1;         // task id holding the loader lock (-1 = free)
    static int    loaderDepth;              // ... and how many nested acquisitions deep it is

    /** Take the loader lock (recursively, if this task already holds it), yielding while another task has it. */
    /**
     * WHAT THE LOCK OWNER IS DOING, for the stuck-lock watchdog below.
     *
     * <p>The watchdog used to print the owner's task id and state and NOTHING ELSE -- which answers "somebody
     * is busy" and not the question that decides what to do about it: whether a >10s hold is ONE demand-load
     * batch (expected to be slow; the fix is latency), a single pathological compile (the fix is that
     * method), or a path holding the lock that should not (the fix is the lock). That is the same shape as
     * the diagnostics this VM has been misled by four times in this arc: a report that names a symptom and
     * not the state it was in.
     *
     * <p>A SITE ID rather than a string, and set only on the OUTERMOST acquisition: the lock is recursive, so
     * an inner re-entry must not overwrite what the outer one is doing. An int is also the only thing a
     * WAITER can read without the lock and be sure it is not torn.
     *
     * <p>Site 0 is UNSPECIFIED and is what a caller that forgets gets -- fail-safe, like {@code rcReg}'s -1:
     * it reports "I do not know" instead of confidently naming the wrong phase.
     */
    static final int LOCK_UNSPECIFIED = 0;
    static final int LOCK_CLINIT      = 1;   // clinitEntryOf: compiling a <clinit> body
    static final int LOCK_ON_DEMAND   = 2;   // compileMethodOnDemand: a reflectively reached method
    static final int LOCK_DEFERRED_CT = 3;   // a deferred <init>
    static final int LOCK_DEMAND_LOAD = 4;   // loadClassIncremental: a whole demand-load BATCH
    static final int LOCK_SIG_DEMAND  = 5;   // compileSigOnDemand: a static interface method
    static final int LOCK_LAZY        = 6;   // lazyCompileLocked: an ordinary first-call body compile
    static final int LOCK_NEW_RESOLVE = 7;   // resolveUnresolvedNew: a deferred `new`
    static final int LOCK_ALLOC_CODE  = 8;   // Heap.allocCode: the code arena bump
    static final int LOCK_BAKE_RESOLVE = 9;  // VM.bakeResolve: linking a baked body, may demand-load
    static final int LOCK_VIRT_RESOLVE = 10; // Loader.virtualResolve: late virtual dispatch, parses + compiles
    static final int LOCK_REFLECT     = 11; // a VMNatives reflection entry: parses, so it re-points the context
    static final int LOCK_OPT_HOT     = 12; // OptJit.hot: a hot Baseline body recompiled by the optimizing tier

    static int loaderLockSite;                          // what the OUTERMOST holder is doing (a LOCK_* id)
    static long loaderLockAt;                           // CNTPCT when it took the lock, for the held-for time
    static int loaderReleases;                          // completed OUTERMOST releases, monotonic
    // CONTENTION, MEASURED. `rel` says releases happen; neither it nor `held` says whether any task ever had
    // to WAIT -- and that is the one number that tells a lock doing work from a lock nobody ever tests. It
    // matters here because the guard that would otherwise answer it cannot: checkCompileLockHeld only
    // reports entries where the lock is NOT ours, so once loadAll takes it, silence means "the lock worked"
    // OR "nothing ever raced" and the two are indistinguishable. A non-zero loaderWaits separates them.
    static int loaderWaits;                             // OUTERMOST acquisitions that found another task holding
    static int loaderWaitYields;                        // ... and how many yields those waits cost in total

    /** Name a LOCK_* site. Kept beside the constants so a new site cannot be added without a name. */
    private static void printLockSite(int site)
    {
        if (site == LOCK_CLINIT)      { Uart.write(Magic.bytes("clinit-compile")); return; }
        if (site == LOCK_ON_DEMAND)   { Uart.write(Magic.bytes("compileMethodOnDemand")); return; }
        if (site == LOCK_DEFERRED_CT) { Uart.write(Magic.bytes("deferred-<init>")); return; }
        if (site == LOCK_DEMAND_LOAD) { Uart.write(Magic.bytes("DEMAND-LOAD BATCH")); return; }
        if (site == LOCK_SIG_DEMAND)  { Uart.write(Magic.bytes("compileSigOnDemand")); return; }
        if (site == LOCK_LAZY)        { Uart.write(Magic.bytes("lazy first-call compile")); return; }
        if (site == LOCK_NEW_RESOLVE) { Uart.write(Magic.bytes("deferred-new resolve")); return; }
        if (site == LOCK_ALLOC_CODE)  { Uart.write(Magic.bytes("Heap.allocCode")); return; }
        if (site == LOCK_BAKE_RESOLVE) { Uart.write(Magic.bytes("bakeResolve")); return; }
        if (site == LOCK_VIRT_RESOLVE) { Uart.write(Magic.bytes("late-virtual resolve")); return; }
        if (site == LOCK_REFLECT)     { Uart.write(Magic.bytes("reflection native")); return; }
        if (site == LOCK_OPT_HOT)     { Uart.write(Magic.bytes("opt recompile")); return; }
        Uart.write(Magic.bytes("<unspecified: a caller did not say>"));
    }

    static void loaderLock()
    {
        loaderLock(LOCK_UNSPECIFIED);
    }

    /**
     * Whether the loader lock has anyone to exclude. The hazard is per TASK, not per core: with the secondaries
     * gone ({@code smpSched == 0}) core 0 still time-slices whenever its timer is armed, and a tick that lands
     * mid-parse hands the static parse context to the next task. MEASURED on the Pi (2026-10-30): the dining
     * philosophers run on core 0 alone with preemption on, and two philosophers faulted in turn inside
     * {@code Loader.isVirtual} reading a garbage name offset, both with {@code loaderOwner=-1}. The timer bit
     * is read from the register rather than mirrored in a flag, because the suite arms the tick inline at
     * several sites and a flag one of them forgot would reopen exactly this.
     *
     * <p>Still inert on a single core with the timer off. A task there switches only when it blocks, and the
     * lock is held across {@code <clinit>} bodies that may block (see the note above {@code Loader.loadAll}),
     * so closing the gate there too waits on making the initializer phase lock-free.
     */
    static boolean loaderLockLive()
    {
        if (smpSched != 0)
        {
            return true;
        }
        return (Magic.readCNTP_CTL_EL0() & 1L) != 0L;   // core 0's tick is armed: it preempts
    }

    static void loaderLock(int site)
    {
        int me = curTask();
        if (loaderOwner == me)
        {
            loaderDepth = loaderDepth + 1;              // re-entry: a <clinit> compiling inside a compile
            return;
        }
        // Checked AFTER the re-entry test: a hold taken while the lock was live must count its nested
        // acquisitions even if the tick has been stopped since, or the inner release would drop the outer hold.
        if (!loaderLockLive())
        {
            return;                                     // nothing can switch tasks under us: no one to race
        }
        long stuck = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * 10L;
        int said = 0;
        int waited = 0;                                 // this acquisition counts ONCE however long it waits
        while (true)
        {
            long daif = VMScheduler.schedLock();
            if (loaderOwner < 0)
            {
                loaderOwner = me;
                loaderDepth = 1;
                loaderLockSite = site;                  // OUTERMOST only: a re-entry must not overwrite it
                loaderLockAt = Magic.readCNTPCT_EL0();
                VMScheduler.schedUnlock(daif);
                return;
            }
            VMScheduler.schedUnlock(daif);
            // A holder that can never run again -- parked for a collection that never ends, or a task the
            // collector reaped while it still owned this lock -- turns every later demand-load into a silent
            // hang. Name the owner rather than spin mutely for ever.
            if (said == 0 && Magic.readCNTPCT_EL0() > stuck)
            {
                said = 1;
                Uart.write(Magic.bytes("\nLOADER LOCK stuck >10s: owner task "));
                printDec(loaderOwner);
                Uart.write(Magic.bytes(" state "));
                printDec(loaderOwner >= 0 && taskState != null ? taskState[loaderOwner] : -1);
                Uart.write(Magic.bytes(" waiter "));
                printDec(me);
                // WHAT the owner is doing, and FOR HOW LONG -- the two things that separate "a slow but
                // healthy demand-load batch" from "a hold that should not be happening". state 4 is
                // TASK_RUNNING, i.e. the owner is WORKING, not blocked: that has been misread as a deadlock
                // three times, so the distinction had better be printable.
                Uart.write(Magic.bytes(" doing "));
                printLockSite(loaderLockSite);
                Uart.write(Magic.bytes(" held "));
                long hz = Magic.readCNTFRQ_EL0();
                long heldMs = hz > 0L ? (Magic.readCNTPCT_EL0() - loaderLockAt) * 1000L / hz : -1L;
                printDec((int) heldMs);
                Uart.write(Magic.bytes("ms depth "));
                // DEPTH ALONE IS NOT THE DISCRIMINATOR, and that is why `rel` is here too. A legitimately
                // deep hold shows a depth above 1 and is fine; what separates a LEAK from a long hold is
                // whether releases are still happening at all. If `held` grows across successive reports
                // while `rel` does NOT advance, the lock was taken and never given back -- which is what a
                // non-local exit between loaderLock() and loaderUnlock() does, since neither is inside a
                // try/finally and VM.unwind never touches this lock.
                printDec(loaderDepth);
                Uart.write(Magic.bytes(" rel "));
                printDec(loaderReleases);
                // The owner's compile context, READ WITHOUT THE LOCK: the owner may be mid-update, so this
                // is a hint and not a measurement, and is labelled as one. gView.base is always a blob base or 0
                // and printCurrentClass guards both, so a torn read misnames a class rather than faulting.
                Uart.write(Magic.bytes(" ctx~"));
                Loader.printCurrentClass();
                Uart.putc(0x0A);
                reportStuckLockVerdict();
            }
            // COUNTED HERE, not at entry: reaching this line means the lock was genuinely held by ANOTHER
            // task, which is the definition of contention. An uncontended acquisition returns above and
            // never touches these. `waited` makes the acquisition count once while the yields count every
            // time round, so the pair separates "often contended briefly" from "rarely contended for ages".
            if (waited == 0)
            {
                waited = 1;
                loaderWaits = loaderWaits + 1;
            }
            loaderWaitYields = loaderWaitYields + 1;
            VMScheduler.taskYield();                    // let the holder run -- it may be on THIS core
        }
    }

    /**
     * SAY WHAT THE OWNER'S STATE MEANS, rather than leave a number the reader has to interpret.
     *
     * <p>The line above prints {@code state N} and this file records, three separate times, that {@code
     * state 4} has been misread as a deadlock when it means the owner is WORKING. The number is necessary
     * and it is not sufficient: the three outcomes it can carry want three different responses, and only one
     * of them is a bug in the lock.
     *
     * <p><b>RUNNABLE</b> ({@link #TASK_RUNNING}/{@link #TASK_READY}) is the case that has been misread. A
     * demand-load batch on a 166MHz core legitimately exceeds a ten-second WALL-CLOCK threshold, so this is
     * a latency observation, not a deadlock. The discriminator is on the line above and across reports:
     * {@code held} growing while {@code rel} does not advance is a leak; both advancing is a slow hold.
     *
     * <p><b>BLOCKED</b> ({@link #TASK_BLOCKED}/{@link #TASK_SLEEPING}) is the one worth shouting about, and
     * it is a statement about the lock rather than about the owner. Nothing INSIDE the compiler blocks --
     * the loader allocates, parses and emits, and none of that waits on another task. So an owner in this
     * state is running GUEST CODE with the lock held, which happens on exactly two paths: {@code loadAll}
     * spans {@code runClinits}, and {@code lazyCompile} spans its {@code drainPendingPulls}. Both run
     * {@code <clinit>} bodies through {@code Magic.call0}, and a {@code <clinit>} may enter a monitor, wait,
     * sleep or join. If whatever would wake the owner must itself compile first, it is behind this lock and
     * nothing ever wakes it. {@code clinitEntryOf} states the invariant that forbids this ("the lock covers
     * the COMPILE only, never the running of an initializer") and {@code lazyCompile} records that it is
     * already violated there; this is what the violation looks like from the outside when it finally bites.
     *
     * <p><b>EXITED</b> is checked BEFORE blocked and is the reason {@code taskDone} is consulted at all:
     * {@code taskExit} parks the task {@link #TASK_BLOCKED} on a never-posted semaphore, so a task that is
     * GONE and a task that is WAITING carry the SAME state word and want opposite repairs. Reading the state
     * alone would confidently name guest code for a stranded lock -- an unmeasured cause, which is the one
     * thing a report in this VM may not assert.
     *
     * <p><b>GONE</b> ({@link #TASK_EMPTY}) means the owner slot was recycled entirely, so no release is
     * coming from anywhere -- a stranded lock rather than a held one, and a different repair again.
     *
     * <p>It costs nothing on a healthy boot: the watchdog it hangs off only fires after ten seconds of
     * waiting, and prints once per waiter.
     */
    private static void reportStuckLockVerdict()
    {
        int st = loaderOwner >= 0 && taskState != null ? taskState[loaderOwner] : -1;
        if (st == TASK_RUNNING || st == TASK_READY)
        {
            Uart.write(Magic.bytes("  ... owner is RUNNABLE: a slow hold, not a deadlock. Compare held/rel on the next report.\n"));
            return;
        }
        // EXITED FIRST, because taskExit parks BLOCKED on a never-posted semaphore -- so a task that is GONE
        // and one that is WAITING carry the same state, and they want opposite repairs. taskDone is the
        // discriminator, and without it this verdict would confidently name guest code for a stranded lock.
        if (loaderOwner >= 0 && taskDone != null && taskDone[loaderOwner] != 0)
        {
            Uart.write(Magic.bytes("  *** THE OWNER HAS EXITED holding the loader lock: STRANDED, not held ***\n"));
            Uart.write(Magic.bytes("  ... taskExit parks BLOCKED on a never-posted semaphore and does not release\n"));
            Uart.write(Magic.bytes("  ... this lock, so no release is coming from anywhere. See loaderForceRelease.\n"));
            return;
        }
        if (st == TASK_BLOCKED || st == TASK_SLEEPING)
        {
            Uart.write(Magic.bytes("  *** THE OWNER IS BLOCKED WHILE HOLDING THE LOADER LOCK ***\n"));
            Uart.write(Magic.bytes("  ... nothing inside the compiler blocks, so the lock is held across GUEST CODE:\n"));
            Uart.write(Magic.bytes("  ... loadAll spans runClinits, lazyCompile spans drainPendingPulls, and a <clinit>\n"));
            Uart.write(Magic.bytes("  ... may enter a monitor, wait, sleep or join. If waking it needs a compile, it is\n"));
            Uart.write(Magic.bytes("  ... behind this lock and nothing ever will. See clinitEntryOf's invariant.\n"));
            return;
        }
        if (st == TASK_EMPTY)
        {
            Uart.write(Magic.bytes("  *** THE OWNER TASK IS GONE: the lock is STRANDED, not held ***\n"));
            return;
        }
        Uart.write(Magic.bytes("  ... owner state is not one this verdict knows; the number above is the measurement.\n"));
    }

    /**
     * Drop THIS task's ENTIRE hold on the loader lock, however deep, because it is about to stop for ever.
     *
     * <p>A halting trap does not throw, so neither {@code try/finally} nor {@link #unwind} can reach it: the
     * task spins in {@code Magic.wfe()} holding the lock, and every other task that needs to compile hangs
     * behind it. MEASURED: with the lock leak fixed, picocli's terminal-width thread got far enough to call
     * {@code ProcessBuilder.start} -> {@code ProcessImpl.<clinit>} -> the DENYLISTED {@code ProcessImpl.init},
     * halted inside the trap while holding the lock, and the whole launcher wedged -- the log stopped dead
     * with the VM otherwise alive.
     *
     * <p>Releasing is strictly better than holding, and the cost is understood rather than ignored: the
     * halted task leaves the STATIC COMPILE CONTEXT mid-update, but every compile entry point re-establishes
     * it ({@code restoreCtxForCompile} exists for exactly that), and the reloc sites it appended are never
     * patched -- which is harmless, because the buffer they belong to can never run: its task is stopped.
     * Against that, holding is a guaranteed VM-wide hang in which nothing can even report.
     *
     * <p>It counts as a release so the {@code rel} counter stays honest -- a reader comparing `held` against
     * `rel` must not see this as a hold that never ended.
     */
    static void loaderForceRelease()
    {
        if (loaderOwner != curTask())
        {
            return;                                     // not ours to drop
        }
        long daif = VMScheduler.schedLock();
        loaderDepth = 0;
        loaderOwner = -1;
        loaderReleases = loaderReleases + 1;
        VMScheduler.schedUnlock(daif);
    }

    /** Release one level of the loader lock. */
    static void loaderUnlock()
    {
        // NOT gated on loaderLockLive: a hold taken while the tick ran must be released after it stops, or the
        // owner id stays recorded and the next preemptive window waits on it for ever.
        if (loaderOwner != curTask())
        {
            return;
        }
        loaderDepth = loaderDepth - 1;
        if (loaderDepth <= 0)
        {
            long daif = VMScheduler.schedLock();
            loaderDepth = 0;
            loaderOwner = -1;
            loaderReleases = loaderReleases + 1;        // only here: a re-entry's decrement is not a release
            VMScheduler.schedUnlock(daif);
        }
    }

    /** The task this core is running. Per-core: the run queue is shared, the current task is not. */
    static int curTask()
    {
        if (coreTask == null)
        {
            return 0;                       // before the scheduler exists there is only the boot flow
        }
        return coreTask[(int) (Magic.readMPIDR() & 3L)];
    }

    /** The running task, read off the scheduler lock: {@code TPIDR_EL0} holds its id + 1 and is switched with it, so
     *  the answer cannot go stale between reading the core's number and indexing {@link #coreTask} by it. */
    static int selfTask()
    {
        return (int) Magic.readTPIDR_EL0() - 1;
    }

    /** Make {@code t} the task this core is running. */
    static void setCurTask(int t)
    {
        coreTask[(int) (Magic.readMPIDR() & 3L)] = t;
    }

    /**
     * Allocate the shared task/monitor/semaphore tables plus the per-core scheduler state, and install the
     * running boot flow as task 0. Task 0 is PINNED to core 0: it runs on the image stack and owns the
     * hardware bring-up, so it must not migrate. Every other task defaults to "any core" -- the run queue
     * is shared, and a task's whole context is its own heap stack, so which core resumes it is free.
     */
    static void allocTaskTables()
    {
        taskSp = new long[MAX_TASKS];
        taskStackBase = new long[MAX_TASKS];
        taskStackLimit = new long[MAX_TASKS];
        StackRoots.init();                                  // the precise root walk's tables, before any collection needs them
        VMGc.initCensus();                                  // S6 heap census counters (gcheap=1)
        taskSafe = new int[MAX_TASKS];
        coreYielding = new int[4];
        taskThreadObj = ObjectReferenceArray.create(MAX_TASKS);
        taskStopExc = ObjectReferenceArray.create(MAX_TASKS);
        taskStopFirst = new long[MAX_TASKS];
        taskState = new int[MAX_TASKS];
        taskWake = new long[MAX_TASKS];
        taskWaitOn = new int[MAX_TASKS];
        taskWaitObj = ObjectReferenceArray.create(MAX_TASKS);
        taskDone = new int[MAX_TASKS];
        taskMonWait = ObjectReferenceArray.create(MAX_TASKS);
        taskInterrupted = new int[MAX_TASKS];
        taskPermit = new int[MAX_TASKS];
        taskCore = new int[MAX_TASKS];
        taskIdle = new int[MAX_TASKS];
        taskPrio = new int[MAX_TASKS];
        taskBasePrio = new int[MAX_TASKS];
        syncObj = ObjectReferenceArray.create(MAX_TASKS * MAX_SYNC_DEPTH);
        syncSp = new long[MAX_TASKS * MAX_SYNC_DEPTH];
        syncDepth = new int[MAX_TASKS];
        monObj = ObjectReferenceArray.create(MAX_MON);
        monOwner = new int[MAX_MON];
        monCount = new int[MAX_MON];
        semCount = new int[NUM_SEM];
        coreTask = new int[4];
        coreIdle = new int[4];
        coreSched = new int[4];
        gcParked = new long[4];
        stwLate = new long[4];
        yieldReqAt = new long[4];
        long[] sw = new long[4];
        sw[0] = 0L;
        sw[1] = 0L;
        sw[2] = 0L;
        sw[3] = 0L;
        switchAt = sw;                                      // published only once every element is zero
        int[] il = new int[4];
        il[0] = 0;
        il[1] = 0;
        il[2] = 0;
        il[3] = 0;
        irqLastId = il;
        long[] ia = new long[4];
        ia[0] = 0L;
        ia[1] = 0L;
        ia[2] = 0L;
        ia[3] = 0L;
        irqAt = ia;                                         // published last: schedule() tests this one
        int[] io = new int[4];
        io[0] = 0;
        io[1] = 0;
        io[2] = 0;
        io[3] = 0;
        irqOpen = io;
        long[] sp = new long[4];
        int spi = 0;
        while (spi < 4)
        {
            sp[spi] = 0L;
            spi = spi + 1;
        }
        irqSpur = sp;
        faultRegs = new long[4 * 40];
        // Initialise every element explicitly. Heap.allocArray does NOT zero its elements (a block off the
        // free list carries whatever the dead object left), and on real hardware DRAM starts full of
        // firmware leftovers -- so "a fresh int[] reads as zeroes" is a QEMU accident, not a guarantee.
        int t = 0;
        while (t < MAX_TASKS)
        {
            syncDepth[t] = 0;                               // no synchronized method is on this task's stack yet
            taskSafe[t] = 0;                                // no context saved at a safepoint yet
            taskCore[t] = -1;                               // no affinity: any core may pick it up
            taskIdle[t] = 0;                                // ... and it is real work, not a core's idle loop
            taskPrio[t] = PRIO_NORM;                        // ... at the default priority,
            taskBasePrio[t] = PRIO_NORM;                    // ... with no inherited boost on top
            t += 1;
        }
        int c = 0;
        while (c < 4)
        {
            coreIdle[c] = -1;                               // no idle task until a core joins the run queue
            coreYielding[c] = 0;
            coreTask[c] = 0;
            coreSched[c] = 0;
            gcParked[c] = 0L;
            stwLate[c] = 0L;
            yieldReqAt[c] = 0L;
            faultRegs[c * 40 + 31] = 0L;
            c += 1;
        }
        // The scheduler's lock word is raw scratch RAM, not a Java field: nothing zeroed it, and spinLock
        // spins while it is non-zero. Leave it and the first schedLock() on hardware never returns.
        Address.fromLong(SCHED_LOCK).store(0);                       // 0 = free
        taskState[0] = TASK_READY;
        taskCore[0] = 0;                                    // the boot flow never leaves core 0
        taskCount = 1;
        coreSched[0] = 1;                                   // core 0 is always scheduling; 1-3 join later
    }


    /**
     * Priority demo, deliberately SINGLE-CORE -- the secondaries are not on the run queue yet, and with four
     * cores and three tasks everything runs at once and priority proves nothing. Three tasks are spawned LOW
     * first, then MED, then HIGH, so a FIFO or round-robin scheduler would finish them in SPAWN order; under
     * strict priority they must finish HIGH, MED, LOW. None of them yields voluntarily, so only the priority
     * rule decides who makes progress.
     *
     * <p>Task 0 drops itself to the floor for the duration, which is the starvation property on display
     * rather than a trick: it makes no progress at all until every higher-priority task has finished.
     */
    static void prioDemo()
    {
        installSchedVectors();                             // rebuild the switch stubs (the GC demo freed them)
        resetTaskTable();
        prioSteps = new int[3];
        prioOrder = new int[3];
        int z = 0;
        while (z < 3)
        {
            prioSteps[z] = 0;                              // allocArray does not zero: say so explicitly
            prioOrder[z] = -1;
            z += 1;
        }
        prioDone = 0;
        Uart.write(Magic.bytes("priority (0-1024, higher first; spawned LOW first): "));
        int lo = VMScheduler.spawnArg(prioTaskAddr, 0L);   // IRQs are still masked here, so no task can run
        VMScheduler.setTaskPriority(lo, 100);              //   before all three are set up
        int md = VMScheduler.spawnArg(prioTaskAddr, 1L);
        VMScheduler.setTaskPriority(md, 700);
        int hi = VMScheduler.spawnArg(prioTaskAddr, 2L);
        VMScheduler.setTaskPriority(hi, PRIO_MAX);
        Magic.writeCNTP_TVAL_EL0(timerReload);
        Magic.writeCNTP_CTL_EL0(1);
        Magic.enableIrq();                                 // preemption live: nobody has to cooperate
        setTaskPrioAndWait();
        stopTimerTick();
        Uart.write(Magic.bytes("finish "));
        int i = 0;
        while (i < 3)
        {
            int id = prioOrder[i];
            if (id == 2)      { Uart.putc((byte) 0x48); }  // 'H'
            else if (id == 1) { Uart.putc((byte) 0x4D); }  // 'M'
            else if (id == 0) { Uart.putc((byte) 0x4C); }  // 'L'
            else              { Uart.putc((byte) 0x3F); }  // '?' -- did not finish
            i += 1;
        }
        Uart.write(Magic.bytes(" (want HML)  steps L/M/H = "));
        printDec(prioSteps[0]);
        Uart.putc((byte) 0x2F);
        printDec(prioSteps[1]);
        Uart.putc((byte) 0x2F);
        printDec(prioSteps[2]);
        Uart.putc(0x0A);
        resetTaskTable();
    }

    /** Step aside to the priority floor and come back only once the three demo tasks are done (1 s cap). */
    static void setTaskPrioAndWait()
    {
        VMScheduler.setTaskPriority(0, PRIO_MIN);          // yields: we do not run again until they finish
        long d0 = Magic.readCNTPCT_EL0();
        while (prioDone < 3 && Magic.readCNTPCT_EL0() < d0 + Magic.readCNTFRQ_EL0())
        {
            VMScheduler.taskYield();                       // safety net if something never finishes
        }
        VMScheduler.setTaskPriority(0, PRIO_NORM);
    }

    /**
     * SMP threading demo: ONE run queue, four cores. Cores 1-3 join the queue (each as an idle task pinned
     * to itself), then six ordinary spawned tasks -- unpinned, so whichever core asks next claims one --
     * step and yield for ~0.5 s. Every step tallies the core it ran on, so the printed line is the evidence
     * that the tasks were spread across all four A72s and migrated between them. On QEMU the secondaries
     * get no timer IRQ, but their idle loop yields through the same {@code pickNext}, so work still
     * distributes there (with fewer steps, since only voluntary yields switch).
     */
    static void smpThreadsDemo()
    {
        if (!smpEnabled())
        {
            return;
        }
        installSchedVectors();                             // rebuild the switch stubs (the GC demo freed them)
        resetTaskTable();                                  // fresh table: task 0 (us), then the demo tasks
        smpRan = new int[4];
        int z = 0;
        while (z < 4)
        {
            smpRan[z] = 0;                                  // allocArray does not zero: say so explicitly
            z += 1;
        }
        Uart.write(Magic.bytes("smp threads (one run queue, four cores):\n"));
        VMScheduler.startSmpScheduling();
        int t = 0;
        while (t < 6)
        {
            VMScheduler.spawn(smpTaskAddr);                // unpinned: any core may run these
            t += 1;
        }
        Magic.writeCNTP_TVAL_EL0(timerReload);
        Magic.writeCNTP_CTL_EL0(1);
        Magic.enableIrq();                                 // core 0 preempts too -- here it is just another core
        long d0 = Magic.readCNTPCT_EL0();
        long gcAt = d0 + Magic.readCNTFRQ_EL0() / 4L;      // ~0.25 s in: by then the six tasks are spread
        int collected = 0;                                 //   over the cores and every secondary has joined
        while (Magic.readCNTPCT_EL0() < d0 + Magic.readCNTFRQ_EL0() / 2L)   // ~0.5 s
        {
            if (collected == 0 && Magic.readCNTPCT_EL0() >= gcAt)
            {
                // COLLECT WHILE THE OTHER THREE CORES ARE SCHEDULING -- the one window in this suite where
                // that is possible, and until this line nothing exercised it. Every other collection here
                // happens with the secondaries OUT of the run queue, so stopTheWorld takes its "no other
                // core is scheduling" fast path: the park handshake, the gcParked generation, and the
                // per-core idle stacks (which exist only inside this window) were covered by NOTHING.
                collected = 1;
                Magic.gc();
            }
            VMScheduler.taskYield();                       // task 0 keeps offering core 0 to the queue
        }
        stopTimerTick();
        VMScheduler.stopSmpScheduling();                   // the secondaries leave the table before we reset it
        // The counters are the assertion, not the absence of a crash: idleRoots must be NON-ZERO, or the
        // collection above found no idle task to root and this demo is testing nothing.
        //
        // It does NOT appear in `gc: collections=`, and that is deliberate rather than an oversight: that
        // figure is Heap.gcPressure, which counts ALLOCATION-pressure collections, and this one is an
        // explicit Magic.gc. Bumping it would move a number this file quotes as an identity gate a dozen
        // times, for a reason that has nothing to do with GC behaviour -- so the line below is what says a
        // collection happened here.
        Uart.write(Magic.bytes("smp gc: collected with the secondaries scheduling -- idleRoots="));
        printDec(VMGc.idleRoots);
        Uart.putc(0x2F);
        printDec(VMGc.idleSeen);
        Uart.write(Magic.bytes(" marked="));
        printDec(VMGc.idleMarked);
        Uart.write(Magic.bytes(" idleGc="));
        printDec(VMGc.idleGc);
        Uart.putc(0x0A);
        Uart.write(Magic.bytes("steps/core: "));
        int c = 0;
        while (c < 4)
        {
            Uart.putc((byte) 0x63);                        // 'c'
            Uart.putc((byte) (0x30 + c));
            Uart.putc((byte) 0x3D);                        // '='
            printDec(smpRan[c]);
            Uart.putc((byte) 0x20);
            c += 1;
        }
        Uart.putc(0x0A);
        resetTaskTable();
    }

    /**
     * Drop every task but the boot flow -- what the demo phases that rebuild the scheduler from scratch do
     * between runs. Only valid while the secondaries are OUT of the run queue: each holds an idle task slot
     * of its own, and renumbering the table under a running core would hand it another task's stack.
     */
    static void resetTaskTable()
    {
        // The secondaries must LEAVE the shared queue first. This points EVERY core's coreTask at task 0 and
        // drops taskCount to 1, so doing it while cores 1-3 are scheduling puts four cores on the boot flow's
        // single stack -- the "one task, two cores" hazard `claimable` exists to prevent, reintroduced
        // wholesale, plus their idle tasks vanish from under them.
        //
        // smpThreadsDemo always drained first; prioDemo did not, and it is called immediately before
        // demo/PipDemo in the suite -- which then hung for ever on a gate monitor nobody was left to notify.
        // Draining HERE makes every caller safe instead of relying on each to remember (two of them did not).
        // A no-op when smpSched is already 0, so the single-core path pays nothing.
        VMScheduler.stopSmpScheduling();
        // A task discarded here may still hold the loader lock: the lock is live while the tick preempts
        // (loaderLockLive), and a window can end with a philosopher stopped mid-compile. Its id is about to be
        // reused, so a stale owner would read as a RE-ENTRY to the new task with that id, or strand every
        // later acquisition. Drop it and say so; the compile it abandoned can never run (see loaderForceRelease).
        if (loaderOwner > 0)
        {
            Uart.write(Magic.bytes("\nLOADER LOCK released at task-table reset: owner task "));
            printDec(loaderOwner);
            Uart.write(Magic.bytes(" depth "));
            printDec(loaderDepth);
            Uart.putc(0x0A);
            loaderDepth = 0;
            loaderOwner = -1;
            loaderReleases = loaderReleases + 1;
        }
        taskCount = 1;
        taskState[0] = TASK_READY;
        int c = 0;
        while (c < 4)
        {
            coreTask[c] = 0;
            coreIdle[c] = -1;
            c += 1;
        }
    }

    // Object monitors (real, ownership-tracking + recursive). A side table indexed by locked object; a slot is
    // live while its object is held (monCount >= 1) and freed on the final monitorExit, so it holds only the
    // currently-held monitors. monitorenter/exit and Object.wait/notify + Thread.holdsLock all go through it.
    static final int MAX_MON = 64;
    static ObjectReferenceArray monObj;                   // the locked object (0 = free slot)
    static int[]  monOwner;                 // owning task id
    static int[]  monCount;                 // recursion depth


















    // ----- Object monitors: java.lang.Object.wait/notify/notifyAll. The monitor itself is a no-op lock on this
    // mostly-cooperative scheduler (monitorenter/exit are no-ops); wait/notify give the task hand-off. wait()
    // parks the caller on the object (TASK_BLOCKED, taskWaitOn=-1 so no semPost wakes it) until another task
    // notify()s the SAME object; masking IRQs across the test-and-block avoids a lost wakeup like semWait.













    static long threadStackTraceAddr;  // VM.threadStackTrace(JJJ)J — a StackTraceElement[] for a Thread's stack


    static long allThreadsAddr;        // VM.allThreads()J — a Thread[] of every live task's Thread object













    // ----- invokedynamic string-concat: a growable byte[] builder, driven by the JIT'd concat lowering.
    // A builder is a heap holder { value@16 = byte[] buf, count@24 = length so far }. The compiler emits
    // scStart, then scChar/scInt per recipe literal/arg, then scEnd -> a trimmed byte[] (wrapped in a
    // java/lang/String by the JIT). Kept image-side so the intrinsic bottoms out in one place.

    // The current batch's [B array TIB (Loader-set after each loadAll; 0 between batches). VMConcat.scEnd types
    // its result with it so a concat-built String's value is a REAL typed byte[] -- stock code checkcasts/clones
    // String.value (Arrays.copyOf -> "[B".clone -> checkcast "[B" inside getBytes), and VM.checkCast rejects raw
    // (elem-size-header) arrays, which used to halt the first System.out print of a concat string.
    static Address byteArrayTibCache;

    // The current batch's java/lang/String Type (Loader-set after each loadAll; 0 between batches).
    // isStringLike below compares against it; see Loader.stringTypeAddr for why once-per-batch and why exact.
    static DataReference stringTypeCache;

    /**
     * The byte[] behind a "string" ref: a raw byte[] (array TIB = 0) is itself; a mini java/lang/String
     * (TIB != 0) yields its {@code value} field (offset 16). Lets literals (interned byte[]) and concat
     * results (String objects) be used interchangeably wherever a string is expected.
     */
    static long strBytes(ObjectReference ref)
    {
        // A byte[] is itself; a java/lang/String yields its value field (@16). A byte[]'s header @0 is either a
        // small raw element size (VM-internal buffers) or a pointer to an array TIB whose Type is tagged; a
        // String's @0 is a class TIB (Type not tagged).
        long tib = ref.toAddress().loadLong();
        if (tib <= ObjectModel.MAX_RAW_ARRAY_TIB)
        {
            return ref.toLong();                        // raw byte[] (element size in @0)
        }
        if ((Address.fromLong(tib).loadAddress().loadLong() & ObjectModel.ARRAY_TYPE_TAG_MASK) == ObjectModel.ARRAY_TYPE_TAG)
        {
            return ref.toLong();                        // typed byte[] (TIB[0]=array Type, Type[0] tagged)
        }
        return ref.toAddress().plus(16L).loadLong();                 // a String object -> value field
    }

    /**
     * Is {@code ref} something {@link #strBytes} can read -- a byte[] carrier or a {@code java/lang/String}?
     *
     * <p>WHY THIS EXISTS. {@code strBytes}'s last arm is "not an array, therefore a String", and for any
     * OTHER object that reads its first FIELD as a byte[] pointer. For an {@code Integer} that field is the
     * int value, so {@code "x" + Integer.valueOf(5)} loaded address 21 and faulted -- JLS 15.18.1 wants
     * {@code String.valueOf(obj)} there. {@code strBytes} itself is NOT changed: it is shared with the
     * reflective and record paths, whose callers have already established what they hold.
     *
     * <p>ARRAYS STAY ON THE OLD PATH, and for this VM that is not a compromise: a writer-interned literal
     * IS a raw byte[], so a byte[] here means "a string", and javac cannot deliver any other array -- it
     * emits {@code String.valueOf(Object)} itself for every array argument (measured with {@code javap};
     * {@code VMConcat.scStr} records the same finding for the eight boxed wrappers). So the arm is
     * reachable only by non-javac bytecode, where a {@code char[]} would append its bytes rather than
     * render {@code [C@...}. Recorded as a separate and unmeasured gap rather than bundled -- what changes
     * here is the object case, which is the one that faults.
     *
     * <p>UNKNOWN ANSWERS TRUE. Between batches the Type cache is 0 and nothing can be told apart, so this
     * keeps today's behaviour rather than diverting on a guess. The window is the baked boot battery, whose
     * concat arguments are interned literals and so take the array arm regardless.
     */
    static boolean isStringLike(ObjectReference ref)
    {
        long tib = ref.toAddress().loadLong();
        if (tib <= ObjectModel.MAX_RAW_ARRAY_TIB)
        {
            return true;                                // raw byte[] (element size in @0)
        }
        DataReference type = Address.fromLong(tib).loadDataReference();            // TIB[0] = Type
        if ((type.loadLong() & ObjectModel.ARRAY_TYPE_TAG_MASK) == ObjectModel.ARRAY_TYPE_TAG)
        {
            return true;                                // a typed array
        }
        return stringTypeCache.isZero() || type.EQ(stringTypeCache);
    }

    // ----- provided java.base natives (called by loaded guest code via Loader.nativeBuf) -----


    /**
     * Busy-wait at least {@code us} microseconds on the generic timer (CNTPCT). Unlike {@link #sleep} this
     * does NOT yield, so it is valid before the scheduler exists — which is where device bring-up runs
     * (WiFi/SDIO settle delays). Unlike {@code Emmc}'s iteration-count spins it is wall-clock accurate
     * regardless of CPU/cache state.
     */
    public static void delayUs(long us)
    {
        long end = Magic.readCNTPCT_EL0() + (Magic.readCNTFRQ_EL0() * us) / 1000000L;
        while (Magic.readCNTPCT_EL0() < end)
        {
        }
    }

    /** Busy-wait at least {@code ms} milliseconds (see {@link #delayUs}). */
    public static void delayMs(long ms)
    {
        delayUs(ms * 1000L);
    }





    /**
     * Allocate a mini {@code java/lang/NullPointerException} — the JIT calls this on a null deref, then
     * routes the object through the normal athrow/unwind. The Loader supplies its TIB (its Type chain is
     * what {@code catch} dispatch walks); the object is otherwise field-free.
     */
    /**
     * DEBUG: print the value a watched call site returned.
     *
     * <p>Every cheaper instrument measures something ADJACENT to the failing call -- the constants, the
     * predicates called some other way, the slots, the cells. This one runs at the call site itself, so
     * "what did picocli's own invokevirtual actually get back" is answered by the program.
     */
    static void watchRet(long v, long site)
    {
        Uart.write(Magic.bytes("  WATCHRET site="));
        printDec((int) site);
        Uart.putc((byte) 0x20);
        printHex(v);
        // ... and its first instance field. For a GroupValidationResult slot 0 is `type`, which is the thing
        // that decides success()/blockingFailure() -- so this says WHICH result was stored, not just that
        // something was.
        if (Heap.isObject(v) && (v & 7L) == 0L)
        {
            Uart.write(Magic.bytes(" field0="));
            printHex(Address.fromLong(v).plus(16L).loadLong());
        }
        Uart.putc((byte) 0x0A);
    }

    /**
     * DEBUG twin of {@link #watchRet}: the value a watched call is about to PASS, not the one it returned.
     * Tagged differently so a log with both watches armed can be read at all.
     */
    static void watchArg(long v, long site)
    {
        Uart.write(Magic.bytes("  ARGWATCH site="));
        printDec((int) site);
        Uart.putc((byte) 0x20);
        printHex(v);
        if (Heap.isObject(v) && (v & 7L) == 0L)
        {
            Uart.write(Magic.bytes(" field0="));
            printHex(Address.fromLong(v).plus(16L).loadLong());
        }
        Uart.putc((byte) 0x0A);
    }

    /**
     * DEBUG: describe the RECEIVER a watched dispatch is about to use -- not its value, its IDENTITY.
     *
     * <p>{@link #watchArg} prints a number, which answers "is this null" and cannot answer "is this object
     * the class we think it is". A receiver carrying the WRONG TIB dispatches to a plausible method and
     * reads plausible fields; it prints as an ordinary address. So this follows the object to its TIB, its
     * Type and its class NAME, and shows the first two field slots beside the size -- enough to say whether
     * the thing being iterated is the object that was constructed.
     *
     * <p>Delegated to the loader because the NAME is only recoverable from the class registry, which is
     * loader state. Same shape as the receiver dump the DISPATCH ON UNREGISTERED TYPE report already does,
     * except that this one runs when the dispatch SUCCEEDS -- which is the case that has no report at all.
     */
    static void watchRecv(ObjectReference ref, long site)
    {
        Loader.describeRecv(ref, site);
    }

    /**
     * A method left a callee-saved register it does not own holding a different value than it found.
     *
     * <p>That is silent corruption of a CALLER'S local, and nothing else can see it: the damage surfaces
     * arbitrarily far away as a reference that was non-null two bytecodes ago reading as null.
     */
    static void watchX21(long bad, long site)
    {
        Uart.write(Magic.bytes("  X21 CLOBBERED id="));
        printDec((int) site);
        Uart.write(Magic.bytes(" now="));
        printHex(bad);
        Uart.putc((byte) 0x0A);
    }

    static long newNpe()
    {
        long lr = Magic.readLR();                      // first: the JIT's null-check site
        if (npeTrace != 0)
        {
            Uart.write(Magic.bytes("NPE TRACE (implicit check)"));
            npeWalk(lr - 4L, Magic.readSP() + frameSizeAt(Address.fromLong(newNpeAddr)));
        }
        return RuntimeEntrypoints.newNpe();
    }

    /** {@code npetrace=1}: print the call stack wherever an implicit NullPointerException is raised (a diagnostic). */
    static int npeTrace;

    /** Up to sixteen frames from pc {@code pc} whose frame starts at {@code sp} ([sp] = its caller's return). */
    static void npeWalk(long pc, long sp)
    {
        int depth = 0;
        while (depth < 16 && pc > 0x1000L)
        {
            Uart.write(Magic.bytes("\n      at "));
            StackTrace.printFrameAt(Address.fromLong(pc));
            long fs = frameSizeAt(Address.fromLong(pc));
            if (fs == 0L)
            {
                break;
            }
            pc = Address.fromLong(sp).loadLong() - 4L;
            sp = sp + fs;
            depth += 1;
        }
        Uart.putc((byte) 0x0A);
    }

    /** Allocate a mini {@code java/lang/ArrayIndexOutOfBoundsException} — the JIT calls this on a bad index. */
    static long newAioobe()
    {
        return RuntimeEntrypoints.newAioobe();
    }

    /** The JIT's bounds check: an AIOOBE carrying stock's {@code "Index i out of bounds for length n"}. */
    static long newAioobeIndex(long index, long length)
    {
        return RuntimeEntrypoints.newAioobeIndex(index, length);
    }

    /** Allocate a mini {@code java/lang/ArithmeticException} — the JIT calls this on an integer / or % by zero
     *  (AArch64 SDIV/UDIV don't trap, so the compiler emits an explicit divisor-zero check). */
    static long newArith()
    {
        return RuntimeEntrypoints.newArith();
    }

    /**
     * A JIT prologue found sp below this task's stack limit ({@link #stackOverflowEntry}): lower the limit to the
     * floor ({@link StackGuard#overflow}, which halts if it already was) and make the error the check throws.
     */
    static long newSoe()
    {
        StackGuard.overflow();
        return RuntimeEntrypoints.newExc(Magic.bytes("java/lang/StackOverflowError"));
    }

    /**
     * {@link compiler.Symbols#SOE_ENTRY}: where a Baseline method's stack-check tail BRANCHES after popping its own
     * frame -- so this runs as if its caller had called it, x30 the caller's return address and the stack the
     * caller's. Throws StackOverflowError from that call site. The method being entered never existed as a frame,
     * so its fast path needs no out-of-line call and no map (HotSpot also reports an entry overflow in the caller).
     */
    static void stackOverflowEntry()
    {
        Address lr = Address.fromLong(Magic.readLR());          // first: the caller's return address
        Address callerSp = Address.fromLong(Magic.readSP() + frameSizeAt(Address.fromLong(soeEntryAddr)));
        ObjectReference e = ObjectReference.fromLong(newSoe());
        VMUnwind.captureTrace(e, lr.minus(4L), callerSp);
        VMUnwind.unwind(e, lr.minus(4L), callerSp);
    }

    /**
     * {@link compiler.Symbols#THROW_NPE}: an opt body's failed null check calls this from its throw block, which is
     * then one {@code bl} instead of an allocation, a trace capture and an unwind (~14 words). Thrown from the call
     * site -- x30 - 4 in the caller's frame, as {@link #stackOverflowEntry} -- so the caller's maps at that call (GC,
     * bci, inline sites, handler ranges) are the throw's. HotSpot shares its implicit-exception stubs the same way.
     */
    static void throwNpe()
    {
        Address lr = Address.fromLong(Magic.readLR());          // first: the caller's return address
        Address callerSp = Address.fromLong(Magic.readSP() + frameSizeAt(Address.fromLong(throwNpeAddr)));
        if (npeTrace != 0)
        {
            Uart.write(Magic.bytes("NPE TRACE (shared throw)"));
            npeWalk(lr.toLong() - 4L, callerSp.toLong());
        }
        ObjectReference e = ObjectReference.fromLong(RuntimeEntrypoints.newNpe());
        VMUnwind.captureTrace(e, lr.minus(4L), callerSp);
        VMUnwind.unwind(e, lr.minus(4L), callerSp);
    }

    /** {@link compiler.Symbols#THROW_AIOOBE}: {@link #throwNpe} for a failed bounds check. */
    static void throwAioobe()
    {
        Address lr = Address.fromLong(Magic.readLR());
        Address callerSp = Address.fromLong(Magic.readSP() + frameSizeAt(Address.fromLong(throwAioobeAddr)));
        ObjectReference e = ObjectReference.fromLong(newAioobe());
        VMUnwind.captureTrace(e, lr.minus(4L), callerSp);
        VMUnwind.unwind(e, lr.minus(4L), callerSp);
    }

    /** {@link compiler.Symbols#THROW_AIOOBE_IDX}: {@link #throwAioobe} with "Index i out of bounds for length n". */
    static void throwAioobeIndex(long index, long length)
    {
        Address lr = Address.fromLong(Magic.readLR());
        Address callerSp = Address.fromLong(Magic.readSP() + frameSizeAt(Address.fromLong(throwAioobeIndexAddr)));
        ObjectReference e = ObjectReference.fromLong(newAioobeIndex(index, length));
        VMUnwind.captureTrace(e, lr.minus(4L), callerSp);
        VMUnwind.unwind(e, lr.minus(4L), callerSp);
    }

    /**
     * {@link compiler.Symbols#STOP_POLL}: a stoppable program's loop header asks this, only while
     * {@link Heap#STOP_CELL} says some task has a stop pending. The error this task is to throw, or 0.
     */
    static long stopPoll()
    {
        if (taskStopExc == null)
        {
            return 0L;
        }
        int t = curTask();
        ObjectReference exc = taskStopExc.get(t);
        if (exc.isNull())
        {
            return 0L;
        }
        long now = Magic.readCNTPCT_EL0();
        if (taskStopFirst[t] == 0L)
        {
            taskStopFirst[t] = now;
        }
        else if (now - taskStopFirst[t] > Magic.readCNTFRQ_EL0() * STOP_KILL_MS / 1000L)
        {
            // Handed its stop error STOP_KILL_MS ago and still polling: it catches the error and goes round
            // again. End the task here -- a poll is a bytecode boundary in the program's own code, holding no VM
            // lock -- as a returned thread ends. Monitors its frames hold stay held: the price of a program that
            // refuses a stop, and only such a program pays it.
            Uart.write(Magic.bytes("\nrun stop: task "));
            printDec(t);
            Uart.write(Magic.bytes(" kept catching its stop; ended at a poll\n"));
            VMScheduler.taskExit();
        }
        return exc.toLong();
    }

    /** How long a task may keep catching its stop error before its poll ends it ({@link #stopPoll}). */
    static final long STOP_KILL_MS = 2000L;

    /** Recount the tasks with a stop pending into {@link Heap#STOP_CELL}. Under the scheduler lock. */
    static void recountStops()
    {
        long n = 0L;
        int t = 0;
        while (t < MAX_TASKS)
        {
            if (!taskStopExc.get(t).isNull())
            {
                n += 1L;
            }
            t += 1;
        }
        Address.fromLong(Heap.STOP_CELL).store(n);
        Magic.dsb();
    }

    /** Allocate a {@code java/lang/ClassCastException} — the JIT calls this on a failed {@code checkcast},
     *  passing the object and the target Type so the message can name both. */
    static long newCce(ObjectReference ref, DataReference targetType)
    {
        return RuntimeEntrypoints.newCce(ref, targetType);
    }

    /**
     * {@code checkcast} predicate: 1 if the cast holds (the JIT falls through), 0 if it must throw a
     * {@link #newCce ClassCastException}. Exactly {@link #checkCast}'s logic with the halt replaced by a
     * return, because a VM helper cannot throw on the caller's behalf -- it has its own frame, so the
     * handler search would start in the wrong place. The JIT branches on this and throws INLINE instead,
     * which is what puts the caller's pc/sp in front of the unwinder.
     */
    static int castOk(ObjectReference ref, Address targetType)
    {
        if (targetType.isZero())
        {
            return 1;      // unresolved target (e.g. an array type "[B"): trust the class-file verifier
        }
        if (ref.isNull())
        {
            return 1;      // null casts to anything
        }
        if (instanceOf(ref, targetType) != 0)
        {
            return 1;
        }
        if (ref.toAddress().loadLong() <= ObjectModel.MAX_RAW_ARRAY_TIB && isArrayType(targetType))
        {
            return 1;      // a RAW array (no Type node) cast to an array class: trust the verifier, as checkCast does
        }
        return 0;          // the JIT passes ref and targetType to newCce, which names them
    }

    /** Allocate a {@code java/lang/ArrayStoreException} — the JIT calls this when an {@code aastore}
     *  stores a value not assignable to the array's element type, passing the value. */
    static long newAse(long value)
    {
        return RuntimeEntrypoints.newArrayStoreException(value);
    }

    /** Allocate a mini {@code java/lang/NegativeArraySizeException} — the JIT calls this when a
     *  {@code newarray}/{@code anewarray}/{@code multianewarray} length is negative (JVMS 6.5), passing it. */
    static long newNase(long length)
    {
        return RuntimeEntrypoints.newNase(length);
    }

    /** {@code multianewarray} (JVMS 6.5): the first {@code dims} levels of the array type named by the
     *  descriptor at {@code desc}. Counts are range-checked by the JIT before the call. */
    static long multiNewArray(long desc, int dims, int c0, int c1, int c2, int c3)
    {
        if (desc == 0L)
        {
            return 0L;                                   // the boot force-compile probe, not a real request
        }
        return RuntimeEntrypoints.multiNewArray(desc, dims, c0, c1, c2, c3);
    }

    /**
     * {@code frem}/{@code drem}: Java's {@code %} on floating point. JLS 15.17.3 defines it as the C
     * {@code fmod} -- the TRUNCATED remainder, and it is EXACT (no rounding error), which is what rules out
     * the obvious {@code a - trunc(a/b)*b}: that loses bits as soon as the quotient stops being exactly
     * representable. AArch64 has no remainder instruction, so the JIT calls this.
     *
     * <p>Shift and subtract, which is exact by construction. {@code t} runs over {@code |b| * 2^k}, so every
     * doubling and halving is a pure exponent change; and each subtraction happens only when
     * {@code t <= a < 2t}, where Sterbenz's lemma makes {@code a - t} exactly representable. The loop ends
     * when {@code t} is back at {@code |b|}, so it visits each power once -- linear in the exponent gap.
     *
     * <p>{@code t + t <= a} is the loop test rather than {@code t <= a * 0.5} deliberately: {@code t + t} is
     * always exact, while {@code a * 0.5} can round when {@code a} is subnormal and would then start the
     * descent one power too low, leaving a remainder larger than the divisor.
     */
    static double drem(double x, double y)
    {
        if (x != x || y != y)
        {
            return x + y;                          // either operand NaN -> NaN
        }
        if (x - x != 0.0)
        {
            return x - x;                          // x infinite -> NaN (inf - inf), per JLS
        }
        if (y == 0.0)
        {
            return y / y;                          // divisor zero -> NaN
        }
        if (y - y != 0.0)
        {
            return x;                              // y infinite, x finite -> x unchanged
        }
        if (x == 0.0)
        {
            return x;                              // +-0 keeps its sign
        }
        boolean neg = x < 0.0;
        double a = neg ? -x : x;
        double b = y < 0.0 ? -y : y;
        if (a < b)
        {
            return x;                              // already reduced (and keeps x's sign, incl. -0 cases)
        }
        double t = b;
        while (t + t <= a)
        {
            t = t + t;                             // exact: a pure exponent increment
        }
        while (true)
        {
            if (a >= t)
            {
                a = a - t;                         // exact: t <= a < 2t (Sterbenz)
            }
            if (t == b)
            {
                break;
            }
            t = t * 0.5;                           // exact: the doubling sequence, reversed
        }
        return neg ? -a : a;                       // the remainder takes the DIVIDEND's sign
    }
    // ----- ACC_SYNCHRONIZED: a synchronized METHOD's implicit monitor (JVMS 2.11.10) -----
    //
    // A synchronized method has NO monitorenter/monitorexit bytecode -- javac emits those only for a
    // synchronized BLOCK -- so the VM owes the lock itself. joe-ng did not, which meant `synchronized` on a
    // method provided NO mutual exclusion at all, on a VM that schedules four cores off one run queue.
    //
    // The record is keyed by the acquiring frame's SP rather than kept in the frame, which is what lets the
    // UNWINDER release it: an exception leaving a synchronized method must drop the monitor, or a missing
    // lock is traded for a permanent deadlock -- strictly worse than the bug being fixed. VMUnwind releases
    // every record whose frame it has popped, so the three exits (normal return, a handler in this method,
    // an exception passing through) are all covered without a synthetic handler or a new unwind table.
    //
    // Nesting is exact: entries and exits pair with frames, so at a return the top record IS this method's.
    // Nested synchronized methods on ONE task's stack. Sized so the two parallel arrays stay SMALL-region
    // allocations: Heap.LARGE_REQ is 16384, and MAX_TASKS * depth * 8 + 24 must stay under it, or two 20 KB
    // blocks divert into the large-object region during early boot. The first cut used 64 and did exactly
    // that -- the demo suite then died at the scheduler set-piece with a Thread whose Type read as garbage,
    // while the same binary with this codegen disabled failed identically. Overflow is reported, not dropped.
    static final int MAX_SYNC_DEPTH = 32;
    static ObjectReferenceArray syncObj;                  // [task * MAX_SYNC_DEPTH + depth] the monitor
    static long[] syncSp;                   // ... and the SP of the frame that took it
    static int[] syncDepth;                 // per-task depth
    private static boolean syncOverflowReported;

    /** A synchronized method's entry: take the monitor, then record it against {@code sp} for the unwinder. */
    static void monEnterSync(ObjectReference obj, long sp)
    {
        VMScheduler.monEnter(obj);
        if (syncDepth == null)
        {
            return;    // before allocTaskTables (the boot force-compile battery): nothing to record against
        }
        int t = selfTask();
        int d = syncDepth[t];
        if (d >= MAX_SYNC_DEPTH)
        {
            // A DROPPED RECORD IS A LEAKED MONITOR, not a slow path: the lock is held and nothing will ever
            // release it, so every later contender blocks for the rest of the boot. Say so by name rather
            // than letting it surface as an unexplained hang somewhere else.
            if (!syncOverflowReported)
            {
                syncOverflowReported = true;
                Uart.write(Magic.bytes("\n  SYNC DEPTH EXCEEDED at "));
                printDec(MAX_SYNC_DEPTH);
                Uart.write(Magic.bytes(" nested synchronized methods on task "));
                printDec(t);
                Uart.write(Magic.bytes(" -- this monitor can no longer be released on unwind.\n"));
            }
            return;
        }
        syncObj.set(t * MAX_SYNC_DEPTH + d, obj);
        syncSp[t * MAX_SYNC_DEPTH + d] = sp;
        syncDepth[t] = d + 1;
    }

    /** A synchronized method's normal return: drop the record this method pushed, and release it. */
    static void monExitSync()
    {
        if (syncDepth == null)
        {
            return;
        }
        int t = selfTask();
        int d = syncDepth[t] - 1;
        if (d < 0)
        {
            return;                                     // overflowed entry (reported above): nothing recorded
        }
        ObjectReference obj = syncObj.get(t * MAX_SYNC_DEPTH + d);
        syncDepth[t] = d;
        syncObj.set(t * MAX_SYNC_DEPTH + d, ObjectReference.nullReference());
        VMScheduler.monExit(obj);
    }

    /**
     * Release every synchronized-method monitor whose frame has been popped -- called by the unwinder as it
     * walks. STRICTLY below {@code newSp}: a record AT {@code newSp} belongs to the frame the walk is about
     * to resume into (a handler inside a synchronized method), which must keep its monitor.
     */
    static void monUnwindSync(Address newSp)
    {
        if (syncDepth == null)
        {
            return;
        }
        int t = selfTask();
        while (syncDepth[t] > 0)
        {
            int d = syncDepth[t] - 1;
            if (syncSp[t * MAX_SYNC_DEPTH + d] >= newSp.toLong())
            {
                return;                                 // this frame is still live
            }
            ObjectReference obj = syncObj.get(t * MAX_SYNC_DEPTH + d);
            syncDepth[t] = d;
            syncObj.set(t * MAX_SYNC_DEPTH + d, ObjectReference.nullReference());
            VMScheduler.monExit(obj);
        }
    }

    /**
     * {@code aastore} type check: may {@code value} be stored into reference {@code array}? 1 = yes (null, an
     * untyped/raw array, a primitive-element array, or {@code value} is an instance of the array's element
     * type), 0 = no (the JIT then throws {@link #newAse}). Mirrors the JVM's covariant array-store check.
     */
    /**
     * {@code NEW_UNRESOLVED}: a `new` whose class the loader could not resolve AT COMPILE TIME was executed.
     * Delegates to the loader, which holds the site table: it demand-loads the class and returns a correctly
     * typed object, or names the class and halts. Returns the new reference in x0, which the JIT pushes.
     */
    /**
     * JVMS 5.5 initialization trigger, called from an ACTIVE USE.
     *
     * <p>{@code clsU} is the ABSOLUTE address of the target class's name Utf8 ({@code {u2 len}{bytes}}) in
     * its blob, baked at compile time. Absolute rather than a registry index deliberately: a blob never
     * moves, so the operand is identical in the size pass and the emit pass, whereas a registry index is not
     * -- sizeMethod DRY-RUN COMPILES and can demand-load, registering a class between the passes, and two
     * passes emitting different word counts overruns the buffer the first one reserved.
     *
     * <p>A guard stays in the code for ever, so its repeat calls are what matter: once the class is initialized
     * they are answered from Loader's epoch-tagged memo by address. Without it each call hashed and
     * byte-compared the name (classRegAt) -- MEASURED as the largest cost of a warm TLS session.
     */
    static void ensureInitByName(Address clsU)
    {
        ClassInitializer.ensureInitFor(clsU);
    }

    static long newUnresolved(long site)
    {
        long lr = Magic.readLR();                      // FIRST op: x30 = the `new` site + 4 (denylistTrap's idiom)
        if (site < 0L)
        {
            return 0L;                                 // boot force-compile probe: make the helper reachable only
        }
        return Loader.resolveUnresolvedNew(site, lr - 4L);
    }

    /**
     * A CONSTRUCTOR REFERENCE is about to instantiate a class: run its {@code <clinit>} first (JVMS 5.5).
     *
     * <p>Called from the hand-emitted kind-8 lambda thunk, the one instantiation route that does not go
     * through {@link #newUnresolved} -- it allocates and calls {@code <init>} itself, so the rule that helper
     * already enforces had no effect here.
     */
    static void ctorRefInit(long reg)
    {
        if (reg < 0L)
        {
            return;                                    // boot force-compile probe: make the helper reachable only
        }
        LambdaFactory.ctorRefInit((int) reg);
    }

    static int arrayStoreOk(ObjectReference array, ObjectReference value)
    {
        if (value.isNull())
        {
            return 1;                                      // null stores are always allowed
        }
        long tib = array.toAddress().loadLong();
        if (tib <= ObjectModel.MAX_RAW_ARRAY_TIB)
        {
            return 1;                                      // untyped/raw array (no element Type to check against)
        }
        DataReference elemType = Address.fromLong(tib).loadAddress().plus(ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET).loadDataReference();
        if (elemType.isZero())
        {
            return 1;                                      // primitive-element array (shouldn't reach aastore) / unknown
        }
        return instanceOf(value, elemType.toAddress());                // 1 if value's Type <: element Type, else 0
    }

    /** {@code java/lang/InternalError} — the fault handler's catch-all for an unexpected hardware trap. */
    static long newInternalError()
    {
        return RuntimeEntrypoints.newInternalError();
    }

    /** {@code Object.getClass()} (intrinsified): the Class mirror for the object's Type (header→TIB→Type→Class). */
    /** A record's synthesised {@code hashCode} (the ObjectMethods indy lowers to a call here). */
    static long recordHash(ObjectReference obj)
    {
        return ObjectMethods.recordHash(obj);
    }

    /** A record's synthesised {@code equals}. */
    static long recordEquals(ObjectReference a, ObjectReference b)
    {
        return ObjectMethods.recordEquals(a, b);
    }

    /** A record's synthesised {@code toString}. */
    static long recordToString(ObjectReference obj)
    {
        return ObjectMethods.recordToString(obj);
    }

    static long getClassOf(ObjectReference obj)
    {
        return ClassMirrors.getClassOf(obj);
    }

    /** Print a "string" (a mini java/lang/String or a raw byte[]): write its bytes to the UART. */
    static void printStr(ObjectReference ref)
    {
        Address arr = Address.fromLong(strBytes(ref));
        long len = arr.plus(16L).loadLong();
        long i = 0L;
        while (i < len)
        {
            Uart.putc((byte) arr.plus(24L + i).loadUnsignedByte());
            i = i + 1L;
        }
    }

    /**
     * Build a runtime context-switch stub on the heap: save the interrupted context (x0..x30, ELR_EL1,
     * SPSR_EL1) to the current stack, {@code BL pickAddr} to choose the next task, then restore that
     * task's context and {@code ERET} into it. When {@code svcCheck}, it first reads ESR_EL1 and, unless
     * this is an SVC (EC=0x15), branches to {@link #reportFault} -- so the shared EL1 synchronous vector
     * still reports real faults. Returns the stub's entry address.
     */
    static Address buildSwitchStub(Address pickAddr, boolean svcCheck)
    {
        // The stub is referenced ONLY by the raw EL1 vector table (e4/e5/e6), which the conservative GC never
        // scans and the demand-load heap reclaim rewinds -- so a data-heap stub gets freed/zeroed out from under
        // the vectors, and the next svc/timer-IRQ branches into dead memory (the "reset" during the long regex
        // compile: a GC mid-compile freed it). Allocate in the never-reclaimed, never-GC'd JIT code arena so the
        // vectors stay valid for the whole run. (Core-0 only: both callers -- pcSetup, installSchedVectors -- are
        // primary-only, so the non-atomic allocCode bump is race-free.)
        if (coreLeavingAddr == 0L)
        {
            // Four words, one per core: task+1 that core is switching OFF, 0 when none (VMScheduler.pickNext /
            // claimable). In the code arena for the stub's reason: never GC'd, never rewound, fixed address.
            long lraw = Heap.allocCode(64).toLong();
            Heap.pinCodeAt(Address.fromLong(lraw));        // pinned: the switch stub's immediate names it (S6d)
            coreLeavingAddr = (lraw + (long) ObjectModel.HEADER_SIZE + 0xFL) & ~0xFL;
            int q = 0;
            while (q < 4)
            {
                Address.fromLong(coreLeavingAddr).plus(q * 8L).store(0L);
                q += 1;
            }
        }
        long raw = Heap.allocCode(0x400).toLong();
        long stub = (raw + (long) ObjectModel.HEADER_SIZE + 0xFL) & ~0xFL;   // 16-byte-aligned code start
        Address stubAt = Address.fromLong(stub);              // 32-bit instruction-word stores below
        int w = 0;
        long resumeBranch = 0L;
        stubAt.plus(w * 4L).store(A64Enc.subImm(31, 31, (int) SCHED_FRAME)); w += 1;   // sub sp, #SCHED_FRAME
        int r = 0;
        while (r <= 30)                                    // save x0..x30
        {
            stubAt.plus(w * 4L).store(A64Enc.strx(r, 31, r * 8)); w += 1;
            r += 1;
        }
        r = 0;
        while (r <= 31)                                    // save d0..d31
        {
            stubAt.plus(w * 4L).store(A64Enc.strd(r, 31, (int) SCHED_FP + r * 8));
            w += 1;
            r += 1;
        }
        stubAt.plus(w * 4L).store(A64Enc.mrs(9, A64Enc.ELR_EL1));   w += 1;
        stubAt.plus(w * 4L).store(A64Enc.strx(9, 31, 248));         w += 1;   // save ELR_EL1
        stubAt.plus(w * 4L).store(A64Enc.mrs(9, A64Enc.SPSR_EL1));  w += 1;
        stubAt.plus(w * 4L).store(A64Enc.strx(9, 31, 256));         w += 1;   // save SPSR_EL1
        if (svcCheck)
        {
            stubAt.plus(w * 4L).store(A64Enc.mrs(9, A64Enc.ESR_EL1)); w += 1;
            stubAt.plus(w * 4L).store(A64Enc.lsrImm(9, 9, 26));       w += 1; // x9 = ESR.EC
            stubAt.plus(w * 4L).store(A64Enc.cmpImm(9, 0x15));        w += 1; // SVC from AArch64?
            stubAt.plus(w * 4L).store(A64Enc.bcond(0, 4));           w += 1;  // b.eq +4: SVC -> skip the 3-insn fault path
            // else (a real fault): hand it to throwFromFault(faultingSp) -> a Java exception at the faulting PC.
            // The stub already did `sub sp, #SCHED_FRAME` + saved the regs, so undo that to recover the faulting SP.
            long faultAt = stub + w * 4L;
            Address.fromLong(faultAt).store(A64Enc.addImm(0, 31, (int) SCHED_FRAME));   w += 1;   // x0 = faulting SP
            long blFault = stub + w * 4L;
            Address.fromLong(blFault).store(A64Enc.bl((int) ((throwFromFaultAddr - blFault) / 4L))); w += 1;   // throwFromFault(sp)
            resumeBranch = stub + w * 4L;                 // O5-1: it returns only to resume (ELR rewritten): b restore
            w += 1;
        }
        stubAt.plus(w * 4L).store(A64Enc.movFromSp(0));            w += 1;    // mov x0, sp (curSp)
        long blAddr = stub + w * 4L;
        Address.fromLong(blAddr).store(A64Enc.bl((int) ((pickAddr.toLong() - blAddr) / 4L)));      // x0 = pick(x0)
        w += 1;
        stubAt.plus(w * 4L).store(A64Enc.movToSp(0));             w += 1;    // mov sp, x0 (next task)
        // OFF THE OLD STACK NOW -- only now may another core claim the task this core just left. pickNext
        // released SCHED_LOCK while this core was still ON that task's stack: schedUnlock's call pushed a frame
        // below its saved SP, and the pick/yield epilogues read their frames back from there. A second core
        // that resumed the task in that window grew the task's NEW frames over those same bytes: this core
        // then returned through a clobbered x30 (a wild branch to pc 0x1 with x30=0, "no registered method"),
        // or the resumed task reloaded a spilled local that this core's push had overwritten (a NULL local
        // in Baseline.compileBody). So pickNext marks the task LEAVING (coreLeaving[core] = task+1), claimable
        // refuses it, and the mark is cleared HERE -- after a barrier, so every load and store this core made
        // to the old stack is complete before another core can see the task free. x9/x10 are restored below.
        stubAt.plus(w * 4L).store(A64Enc.mrs(9, A64Enc.MPIDR_EL1)); w += 1;
        stubAt.plus(w * 4L).store(A64Enc.andLowBits(9, 9, 2));     w += 1;    // x9 = core id (Aff0, 0..3)
        stubAt.plus(w * 4L).store(A64Enc.movz(10, (int) (coreLeavingAddr & 0xFFFF), 0));         w += 1;
        stubAt.plus(w * 4L).store(A64Enc.movk(10, (int) ((coreLeavingAddr >> 16) & 0xFFFF), 1)); w += 1;
        stubAt.plus(w * 4L).store(A64Enc.movk(10, (int) ((coreLeavingAddr >> 32) & 0xFFFF), 2)); w += 1;
        stubAt.plus(w * 4L).store(A64Enc.addRegLsl(10, 10, 9, 3)); w += 1;    // x10 = &coreLeaving[core]
        stubAt.plus(w * 4L).store(A64Enc.dmbIsh());                w += 1;
        stubAt.plus(w * 4L).store(A64Enc.strx(31, 10, 0));         w += 1;    // coreLeaving[core] = 0 (xzr)
        if (resumeBranch != 0L)
        {
            Address.fromLong(resumeBranch).store(A64Enc.b((int) ((stub + w * 4L - resumeBranch) / 4L)));
        }
        stubAt.plus(w * 4L).store(A64Enc.ldrx(9, 31, 248));       w += 1;
        stubAt.plus(w * 4L).store(A64Enc.msr(A64Enc.ELR_EL1, 9)); w += 1;    // restore ELR_EL1
        stubAt.plus(w * 4L).store(A64Enc.ldrx(9, 31, 256));       w += 1;
        stubAt.plus(w * 4L).store(A64Enc.msr(A64Enc.SPSR_EL1, 9)); w += 1;   // restore SPSR_EL1
        r = 0;
        while (r <= 31)                                    // restore d0..d31
        {
            stubAt.plus(w * 4L).store(A64Enc.ldrd(r, 31, (int) SCHED_FP + r * 8));
            w += 1;
            r += 1;
        }
        r = 0;
        while (r <= 30)                                    // restore x0..x30 (x9 last)
        {
            stubAt.plus(w * 4L).store(A64Enc.ldrx(r, 31, r * 8)); w += 1;
            r += 1;
        }
        stubAt.plus(w * 4L).store(A64Enc.addImm(31, 31, (int) SCHED_FRAME)); w += 1;   // add sp, #SCHED_FRAME
        stubAt.plus(w * 4L).store(A64Enc.eret());                w += 1;
        Heap.publishCode(Address.fromLong(stub), Address.fromLong(stub + w * 4L));
        return Address.fromLong(stub);
    }

    /**
     * Install the timer context-switch stub at the IRQ/FIQ vectors and the SVC (yield) stub at the EL1
     * synchronous vector, create taskA/taskB with their own stacks, bring up the GIC + timer, and unmask
     * IRQs. On the first tick (or first yield) the running boot flow becomes task 0.
     */
    /**
     * (Re)build the timer + SVC context-switch stubs and install them at the EL1 IRQ/FIQ/synchronous
     * vectors. The stubs are heap buffers referenced only by the raw vector table, so a {@link Magic#gc}
     * frees them; call this again after any GC (before relying on the scheduler) to rebuild them.
     */
    static long irqSwitchStub;         // the IRQ/FIQ vectors' context-switch stub (installSchedVectors)
    static long svcSwitchStub;         // the synchronous vector's (SVC: a yield) context-switch stub

    static void installSchedVectors()
    {
        long irqStub = buildSwitchStub(Address.fromLong(scheduleAddr), false).toLong();
        long svcStub = buildSwitchStub(Address.fromLong(yieldPickAddr), true).toLong();
        irqSwitchStub = irqStub;                           // named by CodeMap (codemap=1)
        svcSwitchStub = svcStub;
        long e4 = vbarBase + 4L * 0x80L;                   // synchronous (Current EL, SPx) -> SVC/yield
        Address.fromLong(e4).store(A64Enc.b((int) ((svcStub - e4) / 4L)));
        long e5 = vbarBase + 5L * 0x80L;                   // IRQ (Current EL, SPx)
        Address.fromLong(e5).store(A64Enc.b((int) ((irqStub - e5) / 4L)));
        long e6 = vbarBase + 6L * 0x80L;                   // FIQ
        Address.fromLong(e6).store(A64Enc.b((int) ((irqStub - e6) / 4L)));
        Heap.publishCode(Address.fromLong(e4), Address.fromLong(e6 + 4L));
        Magic.isb();
    }

    static void startScheduler()
    {
        if (scheduleAddr == 0L) { scheduleAddr = VMScheduler.schedule(0L); }    // dead calls: make schedule/yieldPick/
        if (yieldPickAddr == 0L) { yieldPickAddr = VMScheduler.yieldPick(0L); } // taskA/taskB/taskC compiled + stashed
        if (taskAAddr == 0L) { VMScheduler.taskA(); }
        if (taskBAddr == 0L) { VMScheduler.taskB(); }
        if (taskCAddr == 0L) { VMScheduler.taskC(); }
        if (taskRAddr == 0L) { VMScheduler.taskR(); }
        if (smpTaskAddr == 0L) { VMScheduler.smpTask(); }                      // the SMP threading demo's task
        if (idle0Addr == 0L) { VMScheduler.idle0(); }                          // core 0's idle task
        if (prioTaskAddr == 0L) { VMScheduler.prioTask(0); }                   // the priority demo's task
        if (setPrioAddr == 0L) { VMScheduler.setPriority(0L, 0); }             // Thread.setPriority/getPriority
        if (getPrioAddr == 0L) { int u = VMScheduler.getPriority(0L); }        //   (JIT'd guest reaches these by addr)
        // Dead calls: the mini java.base runtime reaches these only via writer-stashed addresses (from
        // JIT'd guest code), so force the writer to compile them. Guarded on their stashed addr, so they
        // never actually run on metal (the addr is non-zero there).
        if (startThreadAddr == 0L) { VMScheduler.startThread(0L); }
        if (objWaitAddr == 0L)                                                   // Object.wait/notify/notifyAll + Thread.join
        {
            try
            {
                VMScheduler.objWait(ObjectReference.nullReference(), 0L);
            }
            catch (InterruptedException e)
            {
                // unreachable: the call only makes the writer compile objWait (it now declares the interrupt)
            }
        }
        if (objNotifyAddr == 0L) { VMScheduler.objNotify(ObjectReference.nullReference()); }                  // (JIT'd guest reaches these via stashed addrs)
        if (objNotifyAllAddr == 0L) { VMScheduler.objNotifyAll(ObjectReference.nullReference()); }
        if (monEnterAddr == 0L) { VMScheduler.monEnter(ObjectReference.nullReference()); }                    // monitorenter/exit + Thread.holdsLock
        if (monExitAddr == 0L) { VMScheduler.monExit(ObjectReference.nullReference()); }
        if (holdsLockAddr == 0L) { int u = VMScheduler.holdsLock(ObjectReference.nullReference()); }
        if (interruptAddr == 0L) { VMScheduler.interrupt(0L); }                  // Thread.interrupt/isInterrupted/isAlive
        if (isInterruptedAddr == 0L) { int u = VMScheduler.isInterrupted(0L); }
        if (checkIntrAddr == 0L) { int u = VMScheduler.checkClearInterrupt(); }
        if (isAliveAddr == 0L) { int u = VMScheduler.isAlive(0L); }
        if (joinTimedAddr == 0L) { int u = VMScheduler.joinTimed(0L, 0L); }      // Thread.join(Duration) + LockSupport
        if (parkAddr == 0L) { VMScheduler.park(); }
        if (unparkAddr == 0L) { VMScheduler.unpark(0L); }
        if (threadJoinAddr == 0L) { VMScheduler.threadJoin(0L); }
        if (threadStackTraceAddr == 0L) { long u = VMScheduler.threadStackTrace(0L, 0L, 0L); }   // Thread.getStackTrace()
        if (allThreadsAddr == 0L) { long u = VMScheduler.allThreads(); }                         // Thread.getAllStackTraces()
        if (newSemAddr == 0L) { int u = VMScheduler.newSem(0); }
        if (philReportAddr == 0L) { VMScheduler.philReport(0, 0); }
        if (taskExitAddr == 0L) { VMScheduler.taskExit(); }
        if (runResolveAddr == 0L) { long u = Loader.resolveRun(ObjectReference.nullReference()); }   // the run-trampoline's dispatch
        if (boxPrimAddr == 0L) { long u = VMBox.box(0L, 0); }          // boxes a method ref's primitive result
        if (unboxNullAddr == 0L) { long u = VMBox.unboxNull(0L); }     // a method ref's null primitive argument -> NPE
        if (scStartAddr == 0L) { Address u = VMConcat.scStart(); }        // string-concat helpers (JIT'd concat only)
        if (ensureInitAddr == 0L) { ensureInitByName(Address.zero()); }   // 0 is the no-op arg (Loader.ensureInitFor)
        if (scCharAddr == 0L) { VMConcat.scChar(Address.zero(), 0); }
        if (scIntAddr == 0L) { VMConcat.scInt(Address.zero(), 0); }
        if (scEndAddr == 0L) { ObjectReference u = VMConcat.scEnd(ObjectReference.nullReference()); }
        if (scStrAddr == 0L) { VMConcat.scStr(Address.zero(), ObjectReference.nullReference()); }
        if (scLongAddr == 0L) { VMConcat.scLong(Address.zero(), 0L); }
        if (scBoolAddr == 0L) { VMConcat.scBool(Address.zero(), 0); }
        if (scDoubleAddr == 0L) { VMConcat.scDouble(Address.zero(), 0L); }
        if (scFloatAddr == 0L) { VMConcat.scFloat(Address.zero(), 0); }
        if (printStrAddr == 0L) { printStr(ObjectReference.nullReference()); }
        if (nanoTimeAddr == 0L) { long u = VMNatives.nanoTime(); }              // provided java.base natives (guest-called)
        if (cdsSeedAddr == 0L) { long u = VMNatives.cdsRandomSeedForDumping(); }
        if (currentTimeMillisAddr == 0L) { long u = VMNatives.currentTimeMillis(); }
        if (identityAddr == 0L) { long u = VMNatives.identity(0L); }
        if (identityHashAddr == 0L) { long u = VMNatives.identityHash(0L); }
        if (testMoveAddr == 0L) { long u = VMNatives.testMove(0L); }                  // MetalGcTest.move0
        if (allocOldBytesAddr == 0L) { long u = VMNatives.allocOldBytes(-1); }        // MetalOffHeap.allocOld0
        if (availProcsAddr == 0L) { int u = VMNatives.availableProcessors(); }
        if (runtimeGcAddr == 0L) { VMNatives.runtimeGc(); }
        if (runtimeFreeAddr == 0L) { long u = VMNatives.runtimeFreeMemory(); }
        if (runtimeTotalAddr == 0L) { long u = VMNatives.runtimeTotalMemory(); }
        if (runtimeMaxAddr == 0L) { long u = VMNatives.runtimeMaxMemory(); }
        if (finalizationEnabledAddr == 0L) { boolean u = VMNatives.finalizationEnabled(); }
        if (fieldAnnoAllAddr == 0L) { long u = VMNatives.fieldAnnoAll(ObjectReference.nullReference(), ObjectReference.nullReference()); }
        if (unsafeStaticAddrAddr == 0L) { long u = VMNatives.unsafeStaticFieldAddr(ObjectReference.nullReference(), ObjectReference.nullReference()); }
        if (unsafeFieldOffsetAddr == 0L) { long u = VMNatives.unsafeFieldOffset(ObjectReference.nullReference(), ObjectReference.nullReference()); }
        if (noopNativeAddr == 0L) { VMNatives.noopNative(0L); }
        if (unsafeFenceAddr == 0L) { VMNatives.unsafeFence(0L); }
        if (refGet0Addr == 0L) { long u = VMNatives.refGet0(ObjectReference.nullReference()); }
        if (parkNanosAddr == 0L) { VMNatives.parkNanos(0L); }
        if (threadYieldAddr == 0L) { VMNatives.threadYield(0L); }
        if (stringInternAddr == 0L) { long u = VMNatives.stringIntern(ObjectReference.nullReference()); }
        if (refRefersTo0Addr == 0L) { long u = VMNatives.refRefersTo0(ObjectReference.nullReference(), ObjectReference.nullReference()); }
        if (refClear0Addr == 0L) { VMNatives.refClear0(ObjectReference.nullReference()); }
        if (arrayKindAddr == 0L) { long u = VMNatives.arrayKindOf(ObjectReference.nullReference()); }
        if (setOut0Addr == 0L) { VMNatives.setOut0(0L); }                       // System.setOut0
        if (setErr0Addr == 0L) { VMNatives.setErr0(0L); }                       // System.setErr0
        if (setIn0Addr == 0L) { VMNatives.setIn0(0L); }                         // System.setIn0
        if (arraycopyAddr == 0L) { VMNatives.arraycopy(0L, 0, 0L, 0, 0); }
        if (newNpeAddr == 0L) { long u = newNpe(); }                  // implicit-exception ctors (JIT'd checks)
        if (watchRetAddr == 0L) { watchRet(0L, 0L); }                     // force-compile the debug watch helper
        if (watchArgAddr == 0L) { watchArg(0L, 0L); }
        if (watchRecvAddr == 0L) { watchRecv(ObjectReference.nullReference(), 0L); }
        if (watchX21Addr == 0L) { watchX21(0L, 0L); }                     // ... and its argument-side twin
        if (newAioobeAddr == 0L) { long u = newAioobe(); }
        if (newAioobeIndexAddr == 0L) { long u = newAioobeIndex(0L, 0L); }
        if (newAseAddr == 0L) { long u = newAse(0L); }                // ArrayStoreException (aastore mismatch)
        if (arrayStoreOkAddr == 0L) { int u = arrayStoreOk(ObjectReference.nullReference(), ObjectReference.nullReference()); } // aastore covariant check
        if (newCceAddr == 0L) { long u = newCce(ObjectReference.nullReference(), DataReference.zero()); }            // ClassCastException (failed checkcast)
        if (castOkAddr == 0L) { int u = castOk(ObjectReference.nullReference(), Address.zero()); }             // checkcast predicate
        if (newUnresolvedAddr == 0L) { long u = newUnresolved(-1L); } // `new` the loader cannot resolve early
        if (ctorRefInit0 == 0L) { ctorRefInit(-1L); }                 // a constructor reference's <clinit> (JVMS 5.5)
        if (newArithAddr == 0L) { long u = newArith(); }
        if (soeEntryAddr == 0L) { stackOverflowEntry(); }               // never reached: keeps the tail target
        if (throwNpeAddr == 0L) { throwNpe(); }                         // never reached: keeps the shared throw paths
        if (throwAioobeAddr == 0L) { throwAioobe(); }
        if (throwAioobeIndexAddr == 0L) { throwAioobeIndex(0L, 0L); }
        if (allocOldAddr == 0L)
        {
            Address u = Heap.allocTenured(16);                  // keeps the pretenured new's target
        }
        if (stopPollAddr == 0L) { long u = stopPoll(); }
        if (yieldpointAddr == 0L) { VMScheduler.yieldpoint(); }      // every yieldpoint's slow path (S3)
        if (optHotAddr == 0L) { OptJit.hot(0L); }                      // a hotness counter at zero (O4-2)
        if (deoptValueAddr == 0L) { long u = Deopt.value(-1); }         // a deopt prologue's value (O5-2)
        if (osrBackEdgeAddr == 0L) { long u = Osr.backEdge(0L, 0L, -1); }  // a loop header's count at zero (O5-2 D3)
        if (deoptTrapJavaAddr == 0L) { long u = Deopt.trap(0L); }       // never reached: keeps the trap's Java side
        if (runStopAddr == 0L) { long u = VMNatives.runStop(ObjectReference.nullReference(), ObjectReference.nullReference()); }                // MetalRunExit.stop0
        if (runDefiningAddr == 0L) { long u = VMNatives.runDefining(0L); }            // MetalRunExit.defining0
        if (newNaseAddr == 0L) { long u = newNase(0L); }                // NegativeArraySizeException (newarray < 0)
        if (dremAddr == 0L) { double u = drem(1.0, 1.0); }            // frem/drem
        if (multiNewArrayAddr == 0L) { long u = multiNewArray(0L, 0, 0, 0, 0, 0); }   // multianewarray
        if (monEnterSyncAddr == 0L) { monEnterSync(ObjectReference.nullReference(), 0L); }         // a synchronized METHOD's implicit monitor
        if (monExitSyncAddr == 0L) { monExitSync(); }
        if (getClassAddr == 0L) { long u = getClassOf(ObjectReference.nullReference()); }          // Object.getClass() intrinsic
        if (arrayCloneAddr == 0L) { long u = VMNatives.arrayClone(ObjectReference.nullReference()); }        // [T.clone() intrinsic
        if (newReflectArrayAddr == 0L) { long u = VMNatives.newReflectArray(ObjectReference.nullReference(), 0L); } // reflect/Array.newInstance0
        if (componentTypeAddr == 0L) { long u = VMNatives.componentTypeOf(ObjectReference.nullReference()); }       // Class.getComponentType0
        if (isArrayClassAddr == 0L) { long u = VMNatives.isArrayClass(ObjectReference.nullReference()); }          // Class.isArray0
        if (isPrimClassAddr == 0L) { long u = VMNatives.isPrimClass(ObjectReference.nullReference()); }            // Class.isPrimitive0
        if (primClassAddr == 0L) { long u = VMNatives.primClassOf(0L); }              // Class.primitiveClass0
        if (annoPresentAddr == 0L) { long u = VMNatives.annoPresent(0L, ObjectReference.nullReference()); }        // Executable.annoPresent0
        if (annoGetAddr == 0L) { long u = VMNatives.annoGet(0L, ObjectReference.nullReference()); }              // Executable.annoGet0
        if (classAnnoGetAddr == 0L) { long u = VMNatives.classAnnoGet(ObjectReference.nullReference(), ObjectReference.nullReference()); }     // Class.annoGet0
        if (fieldAnnoGetAddr == 0L) { long u = VMNatives.fieldAnnoGet(ObjectReference.nullReference(), ObjectReference.nullReference(), ObjectReference.nullReference()); } // Field.annoGet0
        if (fieldTypeAddr == 0L) { long u = VMNatives.fieldType(ObjectReference.nullReference(), ObjectReference.nullReference()); }          // Field.type0
        if (paramTypesAddr == 0L) { long u = VMNatives.methodParamTypes(-1L); }     // Method.paramTypes0
        if (returnTypeAddr == 0L) { long u = VMNatives.methodReturnType(-1L); }     // Method.returnType0
        if (declMethodAddr == 0L) { long u = VMNatives.declaredMethodAt(ObjectReference.nullReference(), -1L); }   // Class.declaredMethodAt0
        if (declMethodDescAddr == 0L) { long u = VMNatives.declaredMethodDescAt(ObjectReference.nullReference(), -1L); } // Class.declaredMethodDescAt0
        if (declCtorCountAddr == 0L) { long u = VMNatives.declaredCtorCount(ObjectReference.nullReference()); }
        if (declCtorDescAddr == 0L) { long u = VMNatives.declaredCtorDescAt(ObjectReference.nullReference(), 0L); }
        if (declMethodCountAddr == 0L) { long u = VMNatives.declaredMethodCount(ObjectReference.nullReference()); } // Class.declaredMethodCount0
        if (declFieldAddr == 0L) { long u = VMNatives.declaredFieldAt(ObjectReference.nullReference(), -1L); }    // Class.declaredFieldAt0
        if (declFieldDescAddr == 0L) { long u = VMNatives.declaredFieldDescAt(ObjectReference.nullReference(), -1L); }
        if (declFieldCountAddr == 0L) { long u = VMNatives.declaredFieldCount(ObjectReference.nullReference()); }
        if (stackTraceAddr == 0L) { long u = VMNatives.throwableTrace(0L); }          // Throwable.stackTrace0
        if (fillTraceAddr == 0L) { VMUnwind.fillInTrace(ObjectReference.nullReference()); }                       // Throwable.fillInStackTrace0
        if (virtualResolveAddr == 0L) { long u = VMNatives.virtualResolve(ObjectReference.nullReference(), 0L); }  // late virtual dispatch
        if (mhResolveAddr == 0L) { long u = VMNatives.mhResolve(0L, 0L); }            // MethodHandle sig-poly calls
        if (indyResolveAddr == 0L) { long u = VMNatives.indyResolve(0L, 0L); }        // invokedynamic (generic)
        if (ldcConstAddr == 0L) { long u = VMNatives.ldcConst(-1L); }                 // ldc of a dynamic constant
        if (classBytesAddr == 0L) { long u = VMNatives.classBytes(ObjectReference.nullReference()); }              // MethodHandleNatives.classBytes0
        if (printStackTraceAddr == 0L) { VMNatives.printStackTrace(ObjectReference.nullReference()); }       // Throwable.printStackTrace0() native
        if (ramfsTableAddr == 0L) { long u = VMNatives.ramfsTable(0L); }        // MetalRamfs.table0
        if (dnsResolveAddr == 0L) { int u = VMNatives.dnsResolve(ObjectReference.nullReference()); }         // java.net.InetAddress.resolve0() native (M3)
        if (netifStateAddr == 0L) { long u = VMNatives.netifState(-1L); }       // java.net.NetworkInterface.wifi0
        if (vhFieldOffsetAddr == 0L) { long u = VMNatives.vhFieldOffset(ObjectReference.nullReference(), ObjectReference.nullReference()); }      // VarHandle.fieldOffset0 native (M3)
        if (fieldModsAddr == 0L) { int u = VMNatives.fieldMods(ObjectReference.nullReference(), ObjectReference.nullReference()); }               // Class.fieldMods0 native (reflection)
        if (staticCellAddr == 0L) { long u = VMNatives.staticCell(ObjectReference.nullReference(), ObjectReference.nullReference()); }   // Field.staticCell0
        if (fieldTypeCharAddr == 0L) { int u = VMNatives.fieldTypeChar(ObjectReference.nullReference(), ObjectReference.nullReference()); }       // Class.fieldTypeChar0 native
        if (classAtPcAddr == 0L) { long u = VMNatives.classAtPc(0L); }                  // getCallerClass native
        if (sockSocket0Addr == 0L) { int u = VMNatives.sockSocket0(0L, 0L, 0L, 0L); }   // M3 socket natives (dead calls,
        if (sockConnect0Addr == 0L) { int u = VMNatives.sockConnect0(0L, ObjectReference.nullReference(), ObjectReference.nullReference(), 0L); } // never run: the writer pre-stashes
        if (sockRead0Addr == 0L) { int u = VMNatives.sockRead0(ObjectReference.nullReference(), Address.zero(), 0L); }           // each address, so these only force
        if (sockWrite0Addr == 0L) { int u = VMNatives.sockWrite0(ObjectReference.nullReference(), Address.zero(), 0L); }         // compilation of the helper)
        if (sockClose0Addr == 0L) { VMNatives.sockClose0(ObjectReference.nullReference()); }
        if (sockAvailableAddr == 0L) { int u = VMNatives.sockAvailable(ObjectReference.nullReference()); }
        if (sockShutdown0Addr == 0L) { int u = VMNatives.sockShutdown0(ObjectReference.nullReference(), 0L); }
        if (sockPollAddr == 0L) { int u = VMNatives.sockPoll(ObjectReference.nullReference(), 0L, 0L); }             // Net.poll
        if (sockBindAddr == 0L) { int u = VMNatives.sockBind(ObjectReference.nullReference(), 0L); }                  // Net.bindPort0 (server)
        if (sockListenAddr == 0L) { int u = VMNatives.sockListen(ObjectReference.nullReference(), 0L); }              // Net.listen0
        if (sockAcceptAddr == 0L) { int u = VMNatives.sockAccept(ObjectReference.nullReference()); }                  // Net.accept0
        if (sockRemoteIpAddr == 0L) { int u = VMNatives.sockRemoteIp(-1L); }             // Net.remoteIp0
        if (sockRemotePortAddr == 0L) { int u = VMNatives.sockRemotePort(-1L); }         // Net.remotePort0
        if (sockLocalPortAddr == 0L) { int u = VMNatives.sockLocalPort(ObjectReference.nullReference()); }            // Net.localPort
        if (sockConfigureBlockingAddr == 0L) { VMNatives.sockConfigureBlocking(ObjectReference.nullReference(), 0L); } // IOUtil.configureBlocking
        if (fdValAddr == 0L) { int u = VMNatives.fdVal(ObjectReference.nullReference()); }
        if (setFdValAddr == 0L) { VMNatives.setFdVal(ObjectReference.nullReference(), 0L); }
        if (sockNoopAddr == 0L) { VMNatives.sockNoop(); }
        if (shutdownBeforeHaltAddr == 0L) { VMNatives.shutdownBeforeHalt(); }   // Shutdown.beforeHalt (System.exit)
        if (shutdownHalt0Addr == 0L) { VMNatives.shutdownHalt0(-1L); }          // Shutdown.halt0
        if (sockZeroAddr == 0L) { long u = VMNatives.sockZero(); }
        if (nativeTrueAddr == 0L) { long u = VMNatives.nativeTrue(); }
        if (iovMaxAddr == 0L) { long u = VMNatives.iovMax(); }                  // IOUtil.iovMax
        if (writevMaxAddr == 0L) { long u = VMNatives.writevMax(); }            // IOUtil.writevMax
        if (pollInAddr == 0L) { long u = VMNatives.pollIn(); }                  // Net.pollinValue
        if (nanoTimeAdjAddr == 0L) { long u = VMNatives.nanoTimeAdjustment(0L); }  // VM.getNanoTimeAdjustment
        if (pollOutAddr == 0L) { long u = VMNatives.pollOut(); }                // Net.polloutValue/pollconnValue
        if (pollErrAddr == 0L) { long u = VMNatives.pollErr(); }                // Net.pollerrValue
        if (pollHupAddr == 0L) { long u = VMNatives.pollHup(); }                // Net.pollhupValue
        if (pollNvalAddr == 0L) { long u = VMNatives.pollNval(); }              // Net.pollnvalValue
        if (exclusiveBindNoneAddr == 0L) { long u = VMNatives.exclusiveBindNone(); } // Net.isExclusiveBindAvailable
        if (classNameAddr == 0L) { long u = VMNatives.classNameOf(ObjectReference.nullReference()); }        // Class.getName0() native (M4)
        if (forNameAddr == 0L) { long u = VMNatives.forName(ObjectReference.nullReference()); }              // Class.forName0() native (reflection M1)
        if (assignableAddr == 0L) { long u = VMNatives.assignable(Address.zero(), Address.zero()); }    // Class.assignable0 (interfaces too)
        if (consoleReadAddr == 0L) { long u = VMNatives.consoleRead(ObjectReference.nullReference(), 0L, 0L); } // MetalConsoleIn.read0
        if (boardBuildIdAddr == 0L) { long u = VMNatives.boardBuildId(); }              // MetalBoard.buildId0
        if (consoleAvailAddr == 0L) { long u = VMNatives.consoleAvailable(); }     // MetalConsoleIn.available0
        if (forNameNoInitAddr == 0L) { long u = VMNatives.forNameNoInit(ObjectReference.nullReference()); }  // MetalLoaders.lookup0 (no <clinit>)
        if (methodAnnoAllAddr == 0L) { long u = VMNatives.methodAnnoAll(-1L); } // Executable.annoAll0
        if (recordHashAddr == 0L) { long u = recordHash(ObjectReference.nullReference()); }                   // record hashCode
        if (recordEqualsAddr == 0L) { long u = recordEquals(ObjectReference.nullReference(), ObjectReference.nullReference()); }           // record equals
        if (recordToStringAddr == 0L) { long u = recordToString(ObjectReference.nullReference()); }           // record toString
        if (classDeclClassesAddr == 0L) { long u = VMNatives.classDeclClasses(ObjectReference.nullReference()); } // Class.declaredClasses0
        if (classAnnoAllAddr == 0L) { long u = VMNatives.classAnnoAll(ObjectReference.nullReference()); }    // Class.annoAll0
        if (classIfacesAddr == 0L) { long u = VMNatives.classIfaces(ObjectReference.nullReference()); }      // Class.interfaces0
        if (classSignatureAddr == 0L) { long u = VMNatives.classSignature(ObjectReference.nullReference()); }    // Class.genericSignature0
        if (classEnclosingPartAddr == 0L) { long u = VMNatives.classEnclosingPart(ObjectReference.nullReference(), 0L); } // Class.enclosingPart0
        if (classNestPartAddr == 0L) { long u = VMNatives.classNestPart(ObjectReference.nullReference(), 0L); } // Class.nestPart0
        if (classFileWordAddr == 0L) { long u = VMNatives.classFileWord(ObjectReference.nullReference(), 0L); } // Class.classFileWord0
        if (classInnerPartAddr == 0L) { long u = VMNatives.classInnerPart(ObjectReference.nullReference(), 0L); }   // Class.innerPart0
        if (classSealedAddr == 0L) { long u = VMNatives.classSealed(ObjectReference.nullReference()); }          // Class.sealed0
        if (proxyTypeAddr == 0L) { long u = VMNatives.proxyType(0L, 0L, 0L, 0L, 0L); } // Proxy.proxyType0
        if (proxyAllocAddr == 0L) { long u = VMNatives.proxyAlloc(ObjectReference.nullReference()); }            // Proxy.proxyAlloc0
        if (classRecordInfoAddr == 0L) { long u = VMNatives.classRecordInfo(ObjectReference.nullReference(), 0L); } // RecordComponent.recordInfo0
        if (classRecordPartAddr == 0L) { long u = VMNatives.classRecordPart(ObjectReference.nullReference(), 0L); } // RecordComponent.recordPart0
        if (classRecordAnnosAddr == 0L) { long u = VMNatives.classRecordAnnos(ObjectReference.nullReference(), 0L); } // RecordComponent.recordAnnos0
        if (classPermittedAddr == 0L) { long u = VMNatives.classPermitted(ObjectReference.nullReference(), 0L); } // Class.permitted0
        if (methodSignatureAddr == 0L) { long u = VMNatives.methodSignature(-1L); } // Executable.signature0
        if (methodExceptionNameAddr == 0L) { long u = VMNatives.methodExceptionName(-1L, 0L); } // Executable.exceptionName0
        if (methodParamMetaAddr == 0L) { long u = VMNatives.methodParamMeta(-1L, 0L); } // Executable.paramMeta0
        if (methodParamNameAddr == 0L) { long u = VMNatives.methodParamName(-1L, 0L); } // Executable.paramName0
        if (statsFillAddr == 0L) { long u = VMStats.fill(-1L, 0L); }                  // MetalStats.fill0
        if (statsTaskThreadAddr == 0L) { long u = VMStats.taskThread(-1L); }          // MetalStats.taskThread0
        if (methodParamAnnoRowAddr == 0L) { long u = VMNatives.methodParamAnnoRow(-1L, 0L); } // Executable.paramAnnoRow0
        if (annoDefaultInstanceAddr == 0L) { long u = VMNatives.annoDefaultInstance(ObjectReference.nullReference()); } // Method.annoDefaults0
        if (fieldSignatureAddr == 0L) { long u = VMNatives.fieldSignature(ObjectReference.nullReference(), ObjectReference.nullReference()); } // Field.signature0
        if (defineClassAddr == 0L) { long u = VMNatives.defineClass(ObjectReference.nullReference(), ObjectReference.nullReference(), 0L, 0L); } // ClassLoader.defineClass0 (M3)
        if (classModifiersAddr == 0L) { long u = VMNatives.classModifiers(ObjectReference.nullReference()); } // Class.getModifiers() native (reflection M1)
        if (methodResolveAddr == 0L) { int u = VMNatives.methodResolve(ObjectReference.nullReference(), ObjectReference.nullReference()); } // Method.methodResolve0 native (reflection M2)
        if (methodResolveDescAddr == 0L) { int u = VMNatives.methodResolveDesc(ObjectReference.nullReference(), ObjectReference.nullReference(), ObjectReference.nullReference()); } // Method.methodResolveDesc0
        if (methodResolveExactAddr == 0L) { int u = VMNatives.methodResolveExact(ObjectReference.nullReference(), ObjectReference.nullReference(), ObjectReference.nullReference()); } // Method.exact0
        if (mhDeclaredAddr == 0L) { int u = VMNatives.mhDeclared(ObjectReference.nullReference(), ObjectReference.nullReference(), ObjectReference.nullReference()); }   // MethodHandleNatives.declared0
        if (methodItableTargetAddr == 0L) { long u = VMNatives.methodItableTarget(ObjectReference.nullReference(), 0L); } // Method.itableTarget0
        if (methodInfoAddr == 0L) { int u = VMNatives.methodInfo(0L, ObjectReference.nullReference(), ObjectReference.nullReference()); }   // Method.methodInfo0 native (reflection M2)
        if (constructorResolveAddr == 0L) { int u = VMNatives.constructorResolve(ObjectReference.nullReference(), 0L); } // Constructor.ctorResolve0 (M2)
        if (ctorResolveDescAddr == 0L) { int u = VMNatives.ctorResolveDesc(ObjectReference.nullReference(), ObjectReference.nullReference()); } // Constructor.ctorResolveDesc0
        if (allocInstanceAddr == 0L) { long u = VMNatives.allocInstance(ObjectReference.nullReference()); }    // Constructor.allocInstance0 native (M2)
        if (ensureMirrorInitAddr == 0L) { long u = VMNatives.ensureMirrorInit(ObjectReference.nullReference()); } // Unsafe.ensureClassInitialized0
        if (shouldBeInitAddr == 0L) { long u = VMNatives.shouldBeInit(ObjectReference.nullReference()); }          // Unsafe.shouldBeInitialized0
        if (superclassAddr == 0L) { long u = VMNatives.superclassOf(ObjectReference.nullReference()); }      // Class.superclass0() native (M4)
        if (currentThreadAddr == 0L) { long u = VMNatives.currentThreadObj(); } // Thread.currentThread0() native (M4)

        installSchedVectors();

        allocTaskTables();                                  // task 0 = the boot flow (SP saved on tick 1)
        VMScheduler.spawn(taskAAddr);                                  // task 1 (yield)
        VMScheduler.spawn(taskBAddr);                                  // task 2 (producer: posts sem 0)
        VMScheduler.spawn(taskCAddr);                                  // task 3 (consumer: blocks on sem 0)
        VMScheduler.spawn(taskRAddr);                                  // task 4 (UART reader: blocks on UART_SEM)

        Irq.initTimer();
        Uart.enableInterrupts();                           // the console goes interrupt-driven (SPI 125)
        timerReload = Magic.readCNTFRQ_EL0() / 100L;       // ~10 ms scheduling quantum
        Magic.writeCNTP_TVAL_EL0(timerReload);
        Magic.writeCNTP_CTL_EL0(1);
        Magic.enableIrq();                                 // preemption starts here
    }

    /**
     * Minimal scheduler for the {@code WIFI_ONLY} fast-cycle path: allocate the task table, install the
     * context-switch vectors, and arm the GIC timer + IRQs with ONLY task 0 (no demo tasks). IRQ-driven WiFi
     * RX needs the switch machinery (`semWaitTimeout` → `taskYield`) and a live timer/IRQ, which the old
     * wifi-only path (a bare `bringUp`) never set up. This is the {@link #startScheduler} essentials minus the
     * demo-task spawns and the loader/JIT dead-call stashing (those features are dead-code-eliminated here).
     */
    static void startWifiScheduler()
    {
        if (scheduleAddr == 0L) { scheduleAddr = VMScheduler.schedule(0L); }   // dead calls: force schedule/yieldPick
        if (yieldPickAddr == 0L) { yieldPickAddr = VMScheduler.yieldPick(0L); } // compiled + stashed for the vector stubs
        installSchedVectors();
        allocTaskTables();                                  // task 0 = the WiFi boot flow
        Irq.initTimer();
        Uart.enableInterrupts();                            // the console goes interrupt-driven (SPI 125)
        timerReload = Magic.readCNTFRQ_EL0() / 100L;        // ~10 ms tick (deadline wakes for semWaitTimeout)
        Magic.writeCNTP_TVAL_EL0(timerReload);
        Magic.writeCNTP_CTL_EL0(1);
        Magic.enableIrq();                                  // IRQs on: SDIO SPI 158 + timer
    }














    /** Find a RAMFS file by a raw path {@code byte[]} (for VM/driver code with no guest String); returns the
     *  directory entry addr {nameAddr, nameLen@8, bytesAddr@16, bytesLen@24}, or 0. */
    public static Address fileFind(byte[] path)
    {
        if (fileDir == 0L)
        {
            return Address.zero();
        }
        int len = path.length;
        int i = 0;
        while (i < (int) fileCount)
        {
            Address e = Address.fromLong(fileDir + i * 32L);
            if (e.plus(8L).loadLong() == (long) len)
            {
                Address na = e.loadAddress();
                int k = 0;
                while (k < len && (na.plus(k).loadUnsignedByte() & 0xFF) == (path[k] & 0xFF))
                {
                    k += 1;
                }
                if (k == len)
                {
                    return e;
                }
            }
            i += 1;
        }
        return Address.zero();
    }

    /** Manifest parser (like Cyw43's wifi.conf reader): find a {@code key=value} line in {@code conf} (length
     *  {@code flen}) and copy the value (to CR/LF/NUL/end) into {@code dst}; returns its length (0 if absent). */
    static int manifestValue(Address conf, int flen, byte[] key, Address dst, int max)
    {
        int i = 0;
        while (i < flen)
        {
            int k = 0;
            int j = i;
            while (k < key.length && j < flen && (conf.plus(j).loadUnsignedByte() & 0xFF) == (key[k] & 0xFF))
            {
                k += 1;
                j += 1;
            }
            if (k == key.length && j < flen && (conf.plus(j).loadUnsignedByte() & 0xFF) == 0x3D)   // "key="
            {
                j += 1;
                int n = 0;
                while (j < flen && n < max)
                {
                    int c = conf.plus(j).loadUnsignedByte() & 0xFF;
                    if (c == 0x0A || c == 0x0D || c == 0)
                    {
                        break;
                    }
                    dst.plus(n).store((byte) c);
                    n += 1;
                    j += 1;
                }
                return n;
            }
            while (i < flen && (conf.plus(i).loadUnsignedByte() & 0xFF) != 0x0A)   // skip to the next line
            {
                i += 1;
            }
            i += 1;
        }
        return 0;
    }

    /** Copy {@code len} bytes from a raw heap address into a fresh {@code byte[]}. */
    static byte[] heapBytes(Address addr, int len)
    {
        byte[] b = new byte[len];
        int i = 0;
        while (i < len)
        {
            b[i] = (byte) addr.plus(i).loadUnsignedByte();
            i += 1;
        }
        return b;
    }

    /**
     * OS-like program launch. If {@code /etc/init} (RAMFS) names a program — {@code main=<class>}, optional
     * {@code args=<space-separated>} — run its {@code main(String[])} and return true; the image then behaves
     * like a JVM running one application rather than a demo script. Returns false when no manifest is present
     * (the boot falls through to the demo suite, transitional).
     */
    static boolean launchInit()
    {
        Address e = fileFind(Magic.bytes("/etc/init"));
        if (e.toLong() == 0L)
        {
            armNursery(Address.zero(), 0);                   // S7-4e: the nursery is on without a manifest too
            return false;
        }
        Address conf = e.plus(16L).loadAddress();
        int flen = (int) e.plus(24L).loadLong();
        // Every value buffer is sized by the FILE, which bounds any line in it. They were fixed at 120 / 250
        // bytes and manifestValue stops at its max without a word, so a long line was cut SILENTLY: a
        // 279-byte `args=` of JUnit classes arrived as "... CloseWrappedSt" (CANNOT LOAD), and the class after
        // it never ran.
        armGcMaps(conf, flen);                              // gcmaps=1/2: the reference-map shadow check -- before the
        armSafepoints(conf, flen);                          //   main= test, so the no-program demo suite can use it too
        armGcVolume(conf, flen);
        armGcRoots(conf, flen);
        armGcHeap(conf, flen);
        armGcPrecise(conf, flen);
        armGcVerify(conf, flen);
        armGcGen(conf, flen);
        armGcBarrier(conf, flen);
        armNursery(conf, flen);
        armNpeTrace(conf, flen);
        armLazyLog(conf, flen);
        DataReference nm = Heap.allocData(flen + 8);
        int nl = manifestValue(conf, flen, Magic.bytes("main"), nm.toAddress(), flen);
        if (nl == 0)
        {
            return false;
        }
        byte[] mainClass = heapBytes(nm.toAddress(), nl);
        DataReference al = Heap.allocData(flen + 8);
        int alen = manifestValue(conf, flen, Magic.bytes("args"), al.toAddress(), flen);
        byte[] argsLine = heapBytes(al.toAddress(), alen);              // raw space-separated args; argv built after loadAll
        openClasspath(conf, flen);                          // classpath=<jar>: classes the image lacks come from it
        armHangDump(conf, flen);                            // hangdump=<secs>: report every task after that long
        armStdin(conf, flen);                               // stdin=uart: System.in reads the serial console
        Uart.write(Magic.bytes("launch "));
        Uart.write(mainClass);
        Uart.putc(0x0A);
        // launchMain, not launch: the manifest names ONE program, and running it is exactly "invoke main()".
        // launch begins by resetting the loader, which re-derives the whole base closure -- parse, layout,
        // compile and <clinit> for every class -- and there is nothing here for a reset to be undoing. The
        // one-time bring-up inside launchMain loads and initializes that closure once, and main runs against
        // it.
        Loader.launchMain(mainClass, argsLine);
        return true;
    }

    /**
     * Open the {@code classpath=<path>} jar named by the init manifest, if any. From here on any class the
     * writer-baked directory lacks is looked for in the jar ({@link VM#dirBytes}), so a program can ship as an
     * ordinary jar on the RAMFS instead of being embedded in the image.
     */
    private static void openClasspath(Address conf, int flen)
    {
        DataReference cp = Heap.allocData(flen + 8);
        int n = manifestValue(conf, flen, Magic.bytes("classpath"), cp.toAddress(), flen);
        if (n == 0)
        {
            return;
        }
        byte[] path = heapBytes(cp.toAddress(), n);
        boolean ok = JarFs.open(path);
        Uart.write(Magic.bytes("classpath "));
        Uart.write(path);
        if (ok)
        {
            Uart.write(Magic.bytes(" entries="));
            printDec(JarFs.count());
        }
        else
        {
            Uart.write(Magic.bytes(" UNREADABLE"));
        }
        Uart.putc(0x0A);
    }

    /** {@code hangdump=<secs>} (decimal) arms {@link #hangDumpAt}; absent or 0 leaves it off. */
    /**
     * {@code stdin=uart} in {@code /etc/init}: {@code System.in} (and fd 0) read the serial console through
     * {@link Console}'s line discipline. Off by default, because a program that reads System.in to the end
     * would then wait for a person at the console instead of seeing end-of-file -- the regression probes and
     * JUnit runs boot with no one typing.
     */
    private static void armStdin(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("stdin"), v.toAddress(), 8);
        if (n == 4 && v.loadUnsignedByte() == 0x75 && v.plus(1L).loadUnsignedByte() == 0x61 && v.plus(2L).loadUnsignedByte() == 0x72
                && v.plus(3L).loadUnsignedByte() == 0x74)            // "uart"
        {
            Console.stdinOn = 1;
            Uart.write(Magic.bytes("stdin: uart\n"));
        }
    }

    /** {@code gcmaps=1} turns on {@link GcMapShadow}: every collection compares the reference maps with the
     *  conservative stack scan and reports what only the conservative scan saw. {@code gcmaps=2} also collects
     *  every 1 MB allocated, so the check sees many more stacks. */
    private static void armGcMaps(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("gcmaps"), v.toAddress(), 8);
        if (n == 1 && (v.loadUnsignedByte() == 0x31 || v.loadUnsignedByte() == 0x32))
        {
            GcMapShadow.arm();
        }
        if (n == 1 && v.loadUnsignedByte() == 0x32)
        {
            Heap.gcStressBytes = 1024L * 1024L;              // gcmaps=2: collect every 1 MB as well
            Uart.write(Magic.bytes("gcmaps: stress, a collection every 1 MB\n"));
        }
    }

    /** {@code gcvolume=0}: collect only when an arena is full ({@link Heap#noVolumeTrigger}), a test switch. */
    private static void armGcVolume(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("gcvolume"), v.toAddress(), 8);
        if (n == 1 && v.loadUnsignedByte() == 0x30)
        {
            Heap.noVolumeTrigger = 1;
            Uart.write(Magic.bytes("gcvolume: off, collections only when an arena is full\n"));
        }
        else if (n > 0)
        {
            long mb = 0L;                                  // gcvolume=<MB>: the volume trigger's threshold
            int k = 0;
            while (k < n)
            {
                int c = v.toAddress().plus(k).loadUnsignedByte();
                if (c >= 0x30 && c <= 0x39)
                {
                    mb = mb * 10L + (long) (c - 0x30);
                }
                k += 1;
            }
            Heap.gcTriggerBytes = mb << 20;
            Uart.write(Magic.bytes("gcvolume: collect after this many MB "));
            VM.printDec((int) mb);
            Uart.putc(0x0A);
        }
    }

    /** {@code gcroots=0}: the conservative stack-root scan instead of the precise walk ({@link StackRoots}), an A/B
     *  switch for frames/GC arc S5. */
    private static void armGcRoots(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("gcroots"), v.toAddress(), 8);
        if (n == 1 && v.loadUnsignedByte() == 0x30)
        {
            StackRoots.on = 0;
            Uart.write(Magic.bytes("gcroots: conservative stack scan\n"));
        }
    }

    /** {@code gcprecise=0}: the conservative heap trace instead of the precise one ({@link PreciseTrace}), an A/B
     *  switch for frames/GC arc S6c. */
    private static void armGcPrecise(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("gcprecise"), v.toAddress(), 8);
        if (n == 1 && v.loadUnsignedByte() == 0x30)
        {
            PreciseTrace.on = 0;
            Uart.write(Magic.bytes("gcprecise: conservative heap trace\n"));
        }
    }

    /** {@code gcverify=1}: {@link VMGc#verifyExact} -- the block-start bitmap every collection, every exact mark checked;
     *  {@code gcverify=2} also checks every window the crossing map fills against it. */
    private static void armGcVerify(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("gcverify"), v.toAddress(), 8);
        if (n == 1 && v.loadUnsignedByte() == 0x31)
        {
            VMGc.verifyExact = 1;
            Uart.write(Magic.bytes("gcverify: every exact mark checked against the block-start bitmap\n"));
        }
        if (n == 1 && v.loadUnsignedByte() == 0x32)
        {
            VMGc.verifyExact = 2;
            Uart.write(Magic.bytes("gcverify: exact marks and every crossing-map window checked against the whole-heap bitmap\n"));
        }
        n = manifestValue(conf, flen, Magic.bytes("gcpmu"), v.toAddress(), 8);
        if (n == 1 && v.loadUnsignedByte() == 0x31)
        {
            Pmu.armGc();                               // the Pi's performance monitors (QEMU virt has none)
            Uart.write(Magic.bytes("gcpmu: the full trace's drain counted by the performance monitors\n"));
        }
    }

    /** {@code gcgen=1}: the generational census ({@link GenCensus}, frames/GC arc S7-0). */
    private static void armGcGen(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("gcgen"), v.toAddress(), 8);
        if (n == 1 && v.loadUnsignedByte() == 0x31)
        {
            GenCensus.arm(new long[GenCensus.words()]);
            Uart.write(Magic.bytes("gcgen: generational census on\n"));
        }
    }

    /** {@code gcbarrier=1}: clear and count the write barrier's log bitmap every collection (frames/GC arc S7-2). */
    private static void armGcBarrier(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("gcbarrier"), v.toAddress(), 8);
        if (n == 1 && v.loadUnsignedByte() == 0x31)
        {
            WriteBarrier.on = 1;
            Uart.write(Magic.bytes("gcbarrier: log bitmap cleared and counted every collection\n"));
        }
    }

    /**
     * Young objects in per-core nurseries and minor collections (frames/GC arc S7-4a), ON BY DEFAULT since S7-4e --
     * with no {@code gcnursery=} line, and with no {@code /etc/init} at all ({@code flen} 0). {@code gcnursery=0}
     * turns it off; {@code gcnursery=2} verifies -- every collection full, evacuated space poisoned, stale references
     * reported. {@code nursery=<KB>} sizes each core's nursery (default and most 8192, least 64). The generational
     * census ({@code gcgen=1}) and the barrier's shadow check ({@code gcbarrier=1}) measure a heap with no nursery, so
     * they are switched off unless {@code gcnursery=0} is given too. The parked cores help a minor phase copy
     * ({@code Nursery.par}) unless {@code gcpar=0}.
     */
    private static void armNursery(Address conf, int flen)
    {
        int mode = 1;
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("gcnursery"), v.toAddress(), 8);
        if (n == 1)
        {
            mode = v.loadUnsignedByte() - 0x30;
        }
        if (mode != 1 && mode != 2)
        {
            Uart.write(Magic.bytes("gcnursery: nursery off\n"));
            return;
        }
        long kb = 0L;
        DataReference k = Heap.allocData(16);
        int kn = manifestValue(conf, flen, Magic.bytes("nursery"), k.toAddress(), 8);
        int i = 0;
        while (i < kn)
        {
            int d = k.toAddress().plus((long) i).loadUnsignedByte() - 0x30;
            if (d < 0 || d > 9)
            {
                break;
            }
            kb = kb * 10L + (long) d;
            i += 1;
        }
        // A value Nursery.arm will not take (not all digits, below 64 KB, above the reserved slot) used to be
        // dropped SILENTLY for the default; say so, with what was given.
        boolean badSize = kn > 0 && (i != kn || kb < 64L || kb * 1024L > Nursery.SLOT_MAX);
        DataReference pf = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("gcpromote"), pf.toAddress(), 8) == 1 && pf.loadUnsignedByte() == 0x31)
        {
            Heap.promoteFast = 1;                      // gcpromote=1: copies skip the general free list (S7-4c A/B)
        }
        DataReference fa = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("fastalloc"), fa.toAddress(), 8) == 1 && fa.loadUnsignedByte() == 0x30)
        {
            AllocStub.off = 1;                         // fastalloc=0: compiled new calls Heap.alloc only (A/B)
            Uart.write(Magic.bytes("fastalloc: off\n"));
        }
        DataReference gcc = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("gccensus"), gcc.toAddress(), 8) == 1 && gcc.loadUnsignedByte() == 0x31)
        {
            Nursery.census = 1;                        // gccensus=1: print the pretenuring census
            Uart.write(Magic.bytes("gccensus: on\n"));
        }
        DataReference gpt = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("gcpretenure"), gpt.toAddress(), 8) == 1 && gpt.loadUnsignedByte() == 0x31)
        {
            Nursery.pretenureOff = 0;                  // gcpretenure=1: the census, and pretenuring by Type (opt-in)
            Uart.write(Magic.bytes("gcpretenure: on\n"));
        }
        DataReference gpr = Heap.allocData(16);
        Nursery.par = 4;                               // the parked cores join a minor phase's drain: the default
        if (manifestValue(conf, flen, Magic.bytes("gcpar"), gpr.toAddress(), 8) == 1)
        {
            int pv = gpr.loadUnsignedByte() - 0x30;
            if (pv >= 0 && pv <= 3)
            {
                Nursery.par = pv;                      // gcpar=0: the serial collector; 1..3: that many workers
                Uart.write(Magic.bytes(pv == 0 ? "gcpar: off\n" : "gcpar: workers capped\n"));
            }
        }
        if (manifestValue(conf, flen, Magic.bytes("maptest"), gpr.toAddress(), 8) == 1)
        {
            Loader.mapTest = gpr.loadUnsignedByte() - 0x30;
            Uart.write(Magic.bytes("maptest: a collection at every 16th reference-map allocation\n"));
        }
        if (manifestValue(conf, flen, Magic.bytes("roomtest"), gpr.toAddress(), 8) == 1)
        {
            Nursery.roomTest = 1;                      // proves the promotion guarantee fires: no heap has that room
            Uart.write(Magic.bytes("roomtest: the promotion guarantee asks for more than any heap has\n"));
        }
        int wdLen = manifestValue(conf, flen, Magic.bytes("watchdog"), gpr.toAddress(), 8);
        int wd = 0;
        int wdI = 0;
        while (wdI < wdLen)
        {
            int ch = gpr.plus(wdI).loadUnsignedByte() & 0xFF;
            if (ch < 0x30 || ch > 0x39)
            {
                break;
            }
            wd = wd * 10 + (ch - 0x30);
            wdI = wdI + 1;
        }
        if (manifestValue(conf, flen, Magic.bytes("wdtest"), gpr.toAddress(), 8) == 1)
        {
            // Proves the watchdog bites and the record survives: core 1 stops in its tick 120 s from now -- but only
            // when the previous boot did not end that way, so the board does not reset for ever.
            if (flightPrevUnasked == 0)
            {
                wdTestAt = Magic.readCNTPCT_EL0() + 120L * Magic.readCNTFRQ_EL0();
                Uart.write(Magic.bytes("wdtest: core 1 stops taking interrupts in 120 s\n"));
            }
            else
            {
                Uart.write(Magic.bytes("wdtest: not armed (the previous boot ended without asking for its reset)\n"));
            }
        }
        if (wd > 0)
        {
            watchdogSecs = wd > 15 ? 15 : wd;          // the BCM2711 counter holds 15 s at most
            Uart.write(Magic.bytes("watchdog: the board resets "));
            printDec(watchdogSecs);
            Uart.write(Magic.bytes(" s after any core stops taking interrupts\n"));
        }
        if (manifestValue(conf, flen, Magic.bytes("endread"), gpr.toAddress(), 8) == 1)
        {
            irqEndRead = 1;                            // the A/B arm: IRQ ORPHAN also looks right after every end
            Uart.write(Magic.bytes("endread: the running priority is read after every interrupt end\n"));
        }
        if (manifestValue(conf, flen, Magic.bytes("irqtest"), gpr.toAddress(), 8) == 1)
        {
            irqSilentMs = 5L;                          // proves IRQ SILENT prints: a core 5 ms without an interrupt reports
            Uart.write(Magic.bytes("irqtest: IRQ SILENT reports at 5 ms\n"));
            VMScheduler.irqStateReport();              // ... and that IRQ STATE prints (the STW TIMEOUT report's)
        }
        if (manifestValue(conf, flen, Magic.bytes("gaptest"), gpr.toAddress(), 8) == 1)
        {
            switchGapMs = 5L;                          // proves SCHED GAP prints: any switch-free 5 ms reports
            Uart.write(Magic.bytes("gaptest: SCHED GAP reports at 5 ms\n"));
        }
        GenCensus.on = 0;
        WriteBarrier.on = 0;
        Nursery.arm(mode, kb);
        Uart.write(Magic.bytes(mode == 2 ? "gcnursery: nursery on, VERIFY (every collection full, poisoned) KB="
                                         : "gcnursery: nursery on KB="));
        printDec((int) (Nursery.slot >> 10));
        Uart.putc(0x0A);
        if (badSize)
        {
            Uart.write(Magic.bytes("nursery: IGNORED nursery="));
            Uart.write(heapBytes(k.toAddress(), kn));
            Uart.write(Magic.bytes(" -- want KB from 64 to "));
            printDec((int) (Nursery.SLOT_MAX >> 10));
            Uart.write(Magic.bytes("; the size in use is KB="));
            printDec((int) (Nursery.slot >> 10));
            Uart.putc(0x0A);
        }
    }

    /** {@code npetrace=1}: {@link #npeTrace}. */
    private static void armNpeTrace(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("npetrace"), v.toAddress(), 8);
        if (n == 1 && v.loadUnsignedByte() == 0x31)
        {
            npeTrace = 1;
        }
    }

    /** {@code gcheap=1}: print the S6 heap census line at every collection ({@link VMGc#censusPrint}); {@code gcheap=2}
     *  also runs the precise-heap shadow check ({@link HeapShadow}). */
    private static void armGcHeap(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("gcheap"), v.toAddress(), 8);
        int c = v.loadUnsignedByte();
        if (n == 1 && (c == 0x31 || c == 0x32))
        {
            VMGc.heapCensus = 1;
            PreciseTrace.armReport();
            Uart.write(Magic.bytes("gcheap: census on\n"));
        }
        if (n == 1 && c == 0x32)
        {
            HeapShadow.arm();                               // gcheap=2: and the precise-heap shadow check
            Uart.write(Magic.bytes("gcheap: shadow check on\n"));
        }
    }

    private static void armSafepoints(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("safepoints"), v.toAddress(), 8);
        if (n == 1 && v.loadUnsignedByte() == 0x30)
        {
            noSafepoints = 1;
            Uart.write(Magic.bytes("safepoints off: the timer preempts at any instruction\n"));
        }
    }

    /** {@code lazylog=1}: LazyCompiler prints every lazy compile and its time. {@code jit1=0}: the JIT sizes and
     *  emits (two passes) instead of compiling once. */
    private static void armLazyLog(Address conf, int flen)
    {
        DataReference vf = Heap.allocData(16);
        int vfn = manifestValue(conf, flen, Magic.bytes("verify"), vf.toAddress(), 8);
        if (vfn == 1 && vf.loadUnsignedByte() == 0x30)
        {
            ClassVerify.mode = ClassVerify.MODE_OFF;       // verify=0: no bytecode verification
            Uart.write(Magic.bytes("verify: off\n"));
        }
        else if (vfn == 3 && vf.loadUnsignedByte() == 0x61)
        {
            ClassVerify.mode = ClassVerify.MODE_ALL;       // verify=all: the image's own class directory too
            Uart.write(Magic.bytes("verify: all classes\n"));
        }
        if (manifestValue(conf, flen, Magic.bytes("verifylog"), vf.toAddress(), 8) == 1 && vf.loadUnsignedByte() == 0x31)
        {
            ClassVerify.log = true;                        // verifylog=1: one line per class verified
        }
        int pccLen = manifestValue(conf, flen, Magic.bytes("parsecache"), vf.toAddress(), 8);
        int pcc = 0;
        int pccI = 0;
        while (pccI < pccLen)
        {
            int pch = vf.plus(pccI).loadUnsignedByte() & 0xFF;
            if (pch < 0x30 || pch > 0x39)
            {
                pcc = 0;
                break;
            }
            pcc = pcc * 10 + (pch - 0x30);
            pccI += 1;
        }
        if (pcc > 0 && pcc < Loader.parseCacheCap)
        {
            Loader.parseCacheCap = pcc;                    // parsecache=N: the constant-pool parse cache holds N blobs
            Uart.write(Magic.bytes("parsecache: the parse cache holds "));
            printDec(pcc);
            Uart.write(Magic.bytes(" blobs\n"));
        }
        if (manifestValue(conf, flen, Magic.bytes("largelog"), vf.toAddress(), 8) == 1)
        {
            Heap.largeLog = vf.loadUnsignedByte() - 0x30;  // largelog=1: the large region's state when a request
        }                                                  //   overflows it; 2: every block of it too
        int bdn = manifestValue(conf, flen, Magic.bytes("bootdev"), vf.toAddress(), 8);
        if (bdn == 3 && vf.loadUnsignedByte() == 0x75)     // bootdev=usb: /boot is the USB memory stick
        {
            board.Block.bootDev = board.Block.DEV_USB;
        }
        else if (bdn == 2 && vf.loadUnsignedByte() == 0x73)    // bootdev=sd: /boot is the SD card, even with no card
        {
            board.Block.bootDev = board.Block.DEV_SD;
        }
        DataReference w = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("jit1"), w.toAddress(), 8) > 0 && w.loadUnsignedByte() == 0x30)
        {
            Loader.singleCompile = false;
            Uart.write(Magic.bytes("jit1 off: two-pass compiles\n"));
        }
        DataReference lm = Heap.allocData(16);
        int lmn = manifestValue(conf, flen, Magic.bytes("lazymaps"), lm.toAddress(), 8);
        if (lmn > 0 && lm.loadUnsignedByte() == 0x30)
        {
            LazyMaps.on = false;
            Uart.write(Magic.bytes("lazymaps off: every JIT compile builds its map\n"));
        }
        if (lmn > 0 && lm.loadUnsignedByte() == 0x32)
        {
            LazyMaps.forced = true;
            Uart.write(Magic.bytes("lazymaps forced: deferred under the shadow check too\n"));
        }
        DataReference oj = Heap.allocData(64);
        int ojn = manifestValue(conf, flen, Magic.bytes("optjit"), oj.toAddress(), 63);
        if (ojn == 1 && oj.loadUnsignedByte() == 0x31)
        {
            OptJit.on = 1;                                  // O4-1b: every board compile tries the opt tier first
            Uart.write(Magic.bytes("optjit on: board compiles try the optimizing tier first\n"));
        }
        else if (ojn > 0 && oj.loadUnsignedByte() != 0x30)
        {
            OptJit.on = 1;                                  // optjit=<class-name prefix>: those classes only
            OptJit.prefix = new byte[ojn];
            int k = 0;
            while (k < ojn)
            {
                OptJit.prefix[k] = (byte) oj.toAddress().plus(k).loadUnsignedByte();
                k += 1;
            }
            Uart.write(Magic.bytes("optjit on for classes starting "));
            Uart.write(OptJit.prefix);
            Uart.putc(0x0A);
        }
        DataReference cm = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("codemap"), cm.toAddress(), 8) == 1 && cm.loadUnsignedByte() == 0x31)
        {
            CodeMap.on = 1;                               // codemap=1: print the JIT code map when main returns
        }
        DataReference oh = Heap.allocData(16);
        int ohn = manifestValue(conf, flen, Magic.bytes("opthot"), oh.toAddress(), 10);
        if (ohn > 0)
        {
            long t = 0L;                                  // O4-2: opthot=<n>, the hotness threshold
            int k = 0;
            while (k < ohn)
            {
                int c = oh.toAddress().plus(k).loadUnsignedByte();
                if (c >= 0x30 && c <= 0x39)
                {
                    t = t * 10L + (long) (c - 0x30);
                }
                k += 1;
            }
            OptJit.hotThreshold = t;
            OptJit.hotReport = true;
            Uart.write(Magic.bytes("opthot: Baseline bodies count to "));
            VM.printDec((int) t);
            Uart.putc(0x0A);
        }
        DataReference oi = Heap.allocData(16);
        int oin = manifestValue(conf, flen, Magic.bytes("optinline"), oi.toAddress(), 8);
        if (oin > 0 && oi.loadUnsignedByte() == 0x30)
        {
            OptJit.inline = false;                        // O4-3a: optinline=0, the board's opt tier inlines nothing
            Uart.write(Magic.bytes("optinline off\n"));
        }
        else if (oin > 0 && oi.loadUnsignedByte() == 0x31)
        {
            BoardCallees.foreign = false;                 // O4-3b: optinline=1, same-class callees only
            Uart.write(Magic.bytes("optinline same-class only\n"));
        }
        else if (oin > 0 && oi.loadUnsignedByte() == 0x32)
        {
            BoardCallees.foreignPool = false;             // O4-3c: optinline=2, other-class callees only when poolless
            Uart.write(Magic.bytes("optinline no foreign pools\n"));
        }
        DataReference om = Heap.allocData(16);
        int omn = manifestValue(conf, flen, Magic.bytes("optinlinemax"), om.toAddress(), 8);
        if (omn > 0)
        {
            int t = 0;                                    // optinlinemax=<bytes>: the inliner's callee cap
            int k = 0;
            while (k < omn)
            {
                int c = om.toAddress().plus(k).loadUnsignedByte();
                if (c >= 0x30 && c <= 0x39)
                {
                    t = t * 10 + (c - 0x30);
                }
                k += 1;
            }
            BoardCallees.inlineMax = t;
            Uart.write(Magic.bytes("optinlinemax "));
            VM.printDec(t);
            Uart.putc(0x0A);
        }
        DataReference oitp = Heap.allocData(16);
        int oitn = manifestValue(conf, flen, Magic.bytes("optinlinetop"), oitp.toAddress(), 8);
        if (oitn > 0)
        {
            int t = 0;                                    // optinlinetop=<bytes>: the cap at the method's own sites
            int k = 0;
            while (k < oitn)
            {
                int c = oitp.toAddress().plus(k).loadUnsignedByte();
                if (c >= 0x30 && c <= 0x39)
                {
                    t = t * 10 + (c - 0x30);
                }
                k += 1;
            }
            BoardCallees.inlineTop = t;
            Uart.write(Magic.bytes("optinlinetop "));
            VM.printDec(t);
            Uart.putc(0x0A);
        }
        DataReference ochn = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("optchanest"), ochn.toAddress(), 8) > 0 && ochn.loadUnsignedByte() == 0x30)
        {
            BoardCallees.chaNested = false;               // optchanest=0: no hierarchy analysis inside inlined callees
            Uart.write(Magic.bytes("optchanest off\n"));
        }
        DataReference oil = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("optinlinelog"), oil.toAddress(), 8) > 0 && oil.loadUnsignedByte() == 0x31)
        {
            BoardCallees.log = true;                      // optinlinelog=1: name each inlined callee over 35 bytes (debug)
            Uart.write(Magic.bytes("optinlinelog on\n"));
        }
        DataReference ocl = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("optcold"), ocl.toAddress(), 8) > 0 && ocl.loadUnsignedByte() == 0x31)
        {
            compiler.opt.OptCompiler.coldLayout = true;   // optcold=1: throw blocks out of the hot path (ColdLayout)
            Uart.write(Magic.bytes("optcold on\n"));
        }
        DataReference odp = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("optdump"), odp.toAddress(), 8) > 0 && odp.loadUnsignedByte() == 0x31)
        {
            OptJit.dump = 1;                              // optdump=1: print each recompiled body's words (debug)
        }
        DataReference oid = Heap.allocData(16);
        int oidn = manifestValue(conf, flen, Magic.bytes("optinlinedepth"), oid.toAddress(), 8);
        if (oidn > 0)
        {
            int c = oid.toAddress().loadUnsignedByte();
            if (c >= 0x31 && c <= 0x39)
            {
                BoardCallees.maxDepth = c - 0x30;         // optinlinedepth=<1..9>: inlining levels (1: callees only)
                Uart.write(Magic.bytes("optinlinedepth "));
                VM.printDec(BoardCallees.maxDepth);
                Uart.putc(0x0A);
            }
        }
        DataReference op = Heap.allocData(16);
        int opn = manifestValue(conf, flen, Magic.bytes("optprof"), op.toAddress(), 8);
        if (opn > 0 && op.loadUnsignedByte() == 0x30)
        {
            ReceiverProfile.on = false;                   // O4-4a: optprof=0, Baseline records no receiver types
            Uart.write(Magic.bytes("optprof off\n"));
        }
        DataReference og = Heap.allocData(16);
        int ogn = manifestValue(conf, flen, Magic.bytes("optguard"), og.toAddress(), 8);
        if (ogn > 0 && og.loadUnsignedByte() == 0x30)
        {
            BoardCallees.guarded = false;                 // O4-4b: optguard=0, no guarded inlining from profiles
            Uart.write(Magic.bytes("optguard off\n"));
        }
        DataReference oc = Heap.allocData(16);
        int ocn = manifestValue(conf, flen, Magic.bytes("optcha"), oc.toAddress(), 8);
        if (ocn > 0 && oc.loadUnsignedByte() == 0x30)
        {
            BoardCallees.cha = false;                     // O4-5: optcha=0, no inlining from class hierarchy analysis
            Uart.write(Magic.bytes("optcha off\n"));
        }
        DataReference oel = Heap.allocData(16);
        int oeln = manifestValue(conf, flen, Magic.bytes("optelide"), oel.toAddress(), 8);
        if (oeln > 0 && oel.loadUnsignedByte() == 0x30)
        {
            BoardCallees.elide = false;                   // optelide=0: every synchronized callee takes its monitor
            compiler.opt.OptCompiler.elideLocks = false;
            Uart.write(Magic.bytes("optelide off\n"));
        }
        DataReference oic = Heap.allocData(16);
        int oicn = manifestValue(conf, flen, Magic.bytes("optifconv"), oic.toAddress(), 8);
        if (oicn > 0 && oic.loadUnsignedByte() == 0x30)
        {
            compiler.opt.OptCompiler.ifConvert = false;   // optifconv=0: branches stay branches (the A/B control)
            Uart.write(Magic.bytes("optifconv off\n"));
        }
        DataReference ob = Heap.allocData(16);
        int obn = manifestValue(conf, flen, Magic.bytes("optbg"), ob.toAddress(), 8);
        if (obn > 0 && ob.loadUnsignedByte() == 0x30)
        {
            OptJit.background = false;                    // O4-6: optbg=0, recompile on the caller's thread
            Uart.write(Magic.bytes("optbg off\n"));
        }
        DataReference on = Heap.allocData(16);
        int onn = manifestValue(conf, flen, Magic.bytes("optnull"), on.toAddress(), 8);
        if (onn > 0 && on.loadUnsignedByte() == 0x30)
        {
            Uart.write(Magic.bytes("optnull off\n"));      // O5-1: optnull=0, page 0 stays mapped, checks explicit
        }
        else if (VMScheduler.unmapNullPage())
        {
            compiler.opt.A64Select.nullPage = true;       // O5-1: past the secondaries' release, so page 0 can go
        }
        DataReference od = Heap.allocData(16);
        int odn = manifestValue(conf, flen, Magic.bytes("optdeopt"), od.toAddress(), 10);
        int deoptN = 0;
        int dk = 0;
        while (dk < odn)
        {
            int c = od.toAddress().plus(dk).loadUnsignedByte();
            if (c >= 0x30 && c <= 0x39)
            {
                deoptN = deoptN * 10 + (c - 0x30);
            }
            dk += 1;
        }
        DataReference dl = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("deoptlog"), dl.toAddress(), 8) > 0 && dl.loadUnsignedByte() == 0x31)
        {
            Deopt.log = true;
        }
        DataReference ot = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("opttrap"), ot.toAddress(), 8) > 0 && ot.loadUnsignedByte() == 0x30)
        {
            Deopt.guards = false;                         // O5-2 D2: opttrap=0, speculation keeps its dispatch arm
            Uart.write(Magic.bytes("opttrap off\n"));
        }
        DataReference oo = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("optosr"), oo.toAddress(), 8) > 0 && oo.loadUnsignedByte() == 0x30)
        {
            Osr.on = false;                               // O5-2 D3: optosr=0, loop headers only count
            Uart.write(Magic.bytes("optosr off\n"));
        }
        DataReference onop = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("optnop"), onop.toAddress(), 8) > 0)
        {
            Deopt.entryNop = onop.loadUnsignedByte() == 0x31 ? 1 : 0;   // O5-2 D2: the entry NOP alone, to measure it
            Uart.write(Magic.bytes("optnop "));
            printDec(Deopt.entryNop);
            Uart.putc(0x0A);
        }
        Deopt.init(deoptN);                               // O5-2: the trap stub; optdeopt=N traps every Nth call
        if (deoptN > 0)
        {
            Uart.write(Magic.bytes("optdeopt "));
            printDec(deoptN);
            Uart.putc(0x0A);
        }
        DataReference v = Heap.allocData(16);
        if (manifestValue(conf, flen, Magic.bytes("lazylog"), v.toAddress(), 8) > 0 && v.loadUnsignedByte() == 0x31)
        {
            LazyCompiler.lazyLog = true;
            Uart.write(Magic.bytes("lazylog on\n"));
        }
    }

    private static void armHangDump(Address conf, int flen)
    {
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("hangdump"), v.toAddress(), 8);
        long secs = 0L;
        int i = 0;
        while (i < n)
        {
            int c = v.plus(i).loadUnsignedByte() & 0xFF;
            if (c < 0x30 || c > 0x39)
            {
                break;
            }
            secs = secs * 10L + (c - 0x30);
            i += 1;
        }
        if (secs == 0L)
        {
            return;
        }
        Address.fromLong(HANG_LOCK).store(0);                       // raw scratch RAM: free before any core can take it
        hangDumpCores = 0;
        Magic.dsb();
        hangDumpAt = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * secs;
        Uart.write(Magic.bytes("hangdump armed: "));
        printDec((int) secs);
        Uart.write(Magic.bytes("s\n"));
    }

    /** True if the /etc/init manifest requests networking ({@code net=1}) -- the OS then brings the WiFi
     *  interface up (join + DHCP) before launching, so the program's java.net finds an established link. */
    static boolean manifestNet()
    {
        Address e = fileFind(Magic.bytes("/etc/init"));
        if (e.toLong() == 0L)
        {
            return false;
        }
        Address conf = e.plus(16L).loadAddress();
        int flen = (int) e.plus(24L).loadLong();
        DataReference v = Heap.allocData(16);
        int n = manifestValue(conf, flen, Magic.bytes("net"), v.toAddress(), 8);
        return n >= 1 && (v.loadUnsignedByte() & 0xFF) == 0x31;   // "1"
    }

    /**
     * Whether a launched program gets the other three cores: {@code /etc/init}'s {@code smp=} line, default
     * ON. A program's threads then run on all four A72s instead of time-slicing core 0. {@code smp=0} is the
     * escape hatch for a program that wants the single-core scheduler back (and there must BE a manifest --
     * with none, the demo suite below drives SMP itself).
     */
    static boolean launchSmp()
    {
        if (!smpEnabled())
        {
            return false;
        }
        Address e = fileFind(Magic.bytes("/etc/init"));
        if (e.toLong() == 0L)
        {
            return false;                                  // no manifest: the demo suite runs its own SMP phases
        }
        Address conf = e.plus(16L).loadAddress();
        int flen = (int) e.plus(24L).loadLong();
        DataReference v = Heap.allocData(256);
        // ... and neither does an EMPTY manifest, which is exactly how the no-manifest suite image is built:
        // the file exists, so fileFind succeeds, and only `smp=` was ever consulted. That handed cores 1-3 to
        // the LAUNCH path before `smpDemo` was set, so they skipped smpWork/pcCoreMain entirely (jobs/core
        // c1-c3 = 0, ticks/core = 0) and the suite's own bringUpSecondaries then found only core 0. This
        // block exists for a launched PROGRAM; with no main= there is no program to give the cores to.
        if (manifestValue(conf, flen, Magic.bytes("main"), v.toAddress(), 250) == 0)
        {
            return false;
        }
        int n = manifestValue(conf, flen, Magic.bytes("smp"), v.toAddress(), 8);
        return n < 1 || (v.loadUnsignedByte() & 0xFF) != 0x30;    // absent = on; "0" = off
    }



    // ----- M3 socket natives: stock java.net / sun.nio.ch over net.Tcp. A FileDescriptor's fd int (first
    //       field, offset 16) holds the net.Tcp connection handle. Every helper is STATIC (matching the JDK
    //       26 natives) and reached via Loader.nativeBuf with the loader arg convention (slot k = x(1+k));
    //       args come in as raw longs (refs/ints). -----

















    static void reportFault()
    {
        long rcv = Magic.readX0();                         // FIRST ops: capture the faulting blr's receiver (x0) and
        Address lr = Address.fromLong(Magic.readLR());                         // return addr (x30) before anything clobbers them
        Uart.lock();                                       // and never release: this core halts at the end of the
                                                           //   report, so its trace prints whole, not interleaved
        long esr = Magic.readESR_EL1();
        long elr = Magic.readELR_EL1();
        long far = Magic.readFAR_EL1();
        long el = Magic.readCurrentEL();
        Uart.write(Magic.bytes("\nFAULT el="));
        printHex(el);
        Uart.write(Magic.bytes(" esr="));
        printHex(esr);
        Uart.write(Magic.bytes(" elr="));
        printHex(elr);
        Uart.write(Magic.bytes(" far="));
        printHex(far);
        Uart.write(Magic.bytes(" lr="));
        printHex(lr);
        Uart.putc(0x0A);
        Uart.write(Magic.bytes("  at elr: "));                 // the faulting instruction's own method: the
        StackTrace.printFrameAt(Address.fromLong(elr));            //   image symbol table names writer-compiled
        Uart.putc(0x0A);                                       //   code, which reportMethodAt (JIT-only) cannot
        Uart.write(Magic.bytes("  at lr:  "));                 //   -- without this a fault inside the loader
        StackTrace.printFrameAt(lr);                               //   reads as "(no registered method)" and the
        Uart.putc(0x0A);                                       //   only clue is a raw address
        Uart.write(Magic.bytes("  faulting method (lr): "));   // #43: name the demand-compiled method at lr
        Loader.reportMethodAt(lr);
        Uart.putc(0x0A);
        Uart.write(Magic.bytes("  receiver x0="));             // #43: the wild-branch receiver + its TIB/Type
        printHex(rcv);
        if (rcv > 0x1000L && rcv < 0x40000000L)                // plausible heap object: dump TIB and Type
        {
            long tib = Address.fromLong(rcv).loadLong();
            Uart.write(Magic.bytes(" tib="));
            printHex(tib);
            if (tib > 0x1000L && tib < 0x40000000L)
            {
                DataReference type = Address.fromLong(tib).loadDataReference();                 // TIB[0] = Type
                Uart.write(Magic.bytes(" type="));
                printHex(type.toAddress());
                Loader.reportClassOfType(type.toAddress());
            }
        }
        Uart.putc(0x0A);
        while (true)
        {
            Magic.wfe();
        }
    }

    /**
     * Turn a hardware fault into a Java exception thrown at the faulting instruction. Reached from the EL1
     * synchronous vector's non-SVC path with {@code sp} = the FAULTING stack pointer (the vector stub undoes
     * its own frame). Reads ESR/ELR (still holding the fault); an address trap (data/instruction abort)
     * becomes a {@link RuntimeEntrypoints#newNpe NullPointerException}; any other unexpected trap (alignment, undefined
     * instruction, MSR trap, ...) becomes a {@link RuntimeEntrypoints#newInternalError InternalError} after logging the raw
     * EC/ELR/FAR. {@link #unwind} then throws it at ELR -- so a catch (or an uncaught stack trace) sees it like
     * any thrown exception. The one fault we can't convert is an unloaded exception class (a TIB of 0 would just
     * re-fault inside unwind); that falls back to the raw {@link #reportFault} print + halt. A taken exception
     * masks IRQs; since we resume by branch (not ERET), unmask them first so the scheduler/WiFi keep ticking if
     * the exception is caught.
     */
    static void throwFromFault(long sp)
    {
        long esr = Magic.readESR_EL1();
        Address elr = Address.fromLong(Magic.readELR_EL1());
        if (((esr >> 26) & 0x3FL) == 0x25L && Magic.readFAR_EL1() < (long) compiler.opt.A64Select.NULL_PAGE)
        {
            long cont = implicitNullAt(elr.toLong());
            if (cont != 0L)
            {
                // O5-1: an optimizing body's access through null, its check left to the fault. Resume in the check's
                // throw block with every register as the fault left it (the vector stub restores them, ELR now the
                // block), which allocates and throws the NullPointerException at a call site with a map and bci --
                // HotSpot's implicit exception table. Nothing here allocates or takes a lock.
                Address.fromLong(sp - SCHED_FRAME + 248L).store(cont);
                implicitNullTraps += 1;
                return;
            }
        }
        stashFaultRegs(Address.fromLong(sp), elr);
        if (faultDepth != 0)                                            // a fault DURING the unwind of a prior fault:
        {                                                              // turning THIS one into an exception + unwinding
            reportNestedFault(esr, elr, Address.fromLong(Magic.readFAR_EL1()));          // would re-fault forever (the silent reboot loop
        }                                                              // seen on QEMU) -- report both faults + halt.
        faultDepth = 1;                                                // cleared in unwind once a handler is resumed
        fault0Core = (int) (Magic.readMPIDR() & 3L);
        fault0Esr = esr;
        fault0Elr = elr.toLong();
        fault0Far = Magic.readFAR_EL1();
        long ec = (esr >> 26) & 0x3FL;
        long exc = 0L;
        if (ec == 0x24L || ec == 0x25L || ec == 0x20L || ec == 0x21L)   // data / instruction abort = address trap
        {
            if ((ec == 0x20L || ec == 0x21L) && !DynamicLinker.plausibleCode(elr))
            {
                reportWildBranch(Address.fromLong(sp));        // executing at a non-code address: say who branched there
            }
            if (npeTrace != 0)
            {
                Uart.write(Magic.bytes("NPE TRACE (fault far="));
                printHex(fault0Far);
                Uart.putc((byte) 0x29);
                int rr = 0;
                while (rr < 6)
                {
                    Uart.write(Magic.bytes(" x"));
                    printDec(rr);
                    Uart.putc((byte) 0x3D);
                    printHex(Address.fromLong(sp).plus(rr * 8L).loadLong());
                    rr += 1;
                }
                Uart.write(Magic.bytes("\n  frame:"));
                rr = 0;
                while (rr < 14)
                {
                    Uart.putc((byte) 0x20);
                    printHex(Address.fromLong(sp + SCHED_FRAME).plus(rr * 8L).loadLong());
                    rr += 1;
                }
                npeWalk(elr.toLong(), sp + SCHED_FRAME);
            }
            exc = newNpe();
        }
        else                                                           // any other unexpected trap (alignment,
        {                                                              // undefined instruction, MSR trap, ...):
            Uart.write(Magic.bytes("TRAP ec="));                       // an InternalError (a VirtualMachineError).
            printHex(ec);                                              // print the raw fault first so the EC/FAR
            Uart.write(Magic.bytes(" elr="));                          // aren't lost even though we now throw.
            printHex(elr);
            Uart.write(Magic.bytes(" far="));
            printHex(Magic.readFAR_EL1());
            Uart.putc(0x0A);
            if (elr.toLong() >= Heap.CODE_BASE && elr.toLong() < Heap.CODE_LIMIT)
            {
                // An undefined instruction inside the code arena is almost always "we are executing a buffer
                // the sweep zeroed". Report it HERE: once this becomes a Java exception and unwinds, the
                // block state and swept-log history are no longer meaningful.
                VMGc.reportSweptPc(elr.toLong());
                StackTrace.printFrameAt(elr);
                Uart.putc(0x0A);
            }
            exc = newInternalError();
        }
        if (exc <= 0x1000L || Address.fromLong(exc).loadLong() == 0L)                  // exception class not loaded (TIB 0): can't
        {                                                              // throw without re-faulting inside unwind ->
            reportFaultStack(elr, Address.fromLong(sp));                                 // ... but say WHERE first: the leaf alone
            reportFault();                                             // print the raw fault + halt (never returns)
        }
        Magic.enableIrq();                                             // resumed via branch, not ERET: re-unmask IRQs
        VMUnwind.unwind(ObjectReference.fromLong(exc), elr, Address.fromLong(sp));   // throw at the faulting instruction (never returns)
    }

    /** O5-1: the last element of a JIT map array that carries an implicit null-check table ({@code Loader.gcMapOf}). */
    static final int IMPLICIT_MARK = 0x4E554C4C;
    /** O5-2: ends a body's trap records in its map array, ahead of the implicit table (Loader.gcMapOf). */
    static final int DEOPT_MARK = 0x44454F50;
    /** O5-2: the code start of the body {@link #deoptRecordAt}'s last answer is in. */
    static long deoptRecordStart;

    /** O5-2: the address of the trap record whose BL is at {@code pc}, or 0. */
    static long deoptRecordAt(long pc)
    {
        long i = jitIndex(pc);
        if (i < 0L)
        {
            return 0L;
        }
        long start = jitLocalTable.plus(i * 24L).loadLong();
        long m = jitLocalTable.plus(i * 24L + 16L).loadLong();
        if (m <= 0L)
        {
            return 0L;
        }
        Address map = Address.fromLong(m);
        long len = Address.fromLong(m - (long) ObjectModel.ARRAY_BASE_OFFSET + (long) ObjectModel.ARRAY_LENGTH_OFFSET)
                       .loadLong() & 0xFFFF_FFFFL;
        if (len < 4L || map.plus((len - 1L) * 4L).loadInt() != IMPLICIT_MARK)
        {
            return 0L;
        }
        long ni = map.plus((len - 2L) * 4L).loadInt();
        long tail = len - 2L - 2L * ni;
        if (tail < 2L || map.plus((tail - 1L) * 4L).loadInt() != DEOPT_MARK)
        {
            return 0L;
        }
        long nd = map.plus((tail - 2L) * 4L).loadInt();
        long k = tail - 2L - nd;
        long end = tail - 2L;
        long w = (pc - start) >> 2;
        while (k + 7L <= end)
        {
            Address r = map.plus(k * 4L);
            if (r.loadInt() == w)
            {
                deoptRecordStart = start;
                return r.toLong();
            }
            k += 7L + r.plus(8L).loadInt() + r.plus(12L).loadInt();
        }
        return 0L;
    }

    /** O5-1: faults resumed in an optimizing body's throw block (each a NullPointerException thrown there). */
    static long implicitNullTraps;

    /**
     * O5-1: the throw block a fault at {@code pc} resumes in, when {@code pc} is an access an optimizing body left a
     * null check to; else 0. The body is the JIT frame-table entry covering {@code pc}, and its table rides after
     * its reference map. A Baseline body, an image body, and a body with no such access answer 0, and the fault
     * goes on as before.
     */
    static long implicitNullAt(long pc)
    {
        long i = jitIndex(pc);
        if (i < 0L)
        {
            return 0L;
        }
        long start = jitLocalTable.plus(i * 24L).loadLong();
        long m = jitLocalTable.plus(i * 24L + 16L).loadLong();
        if (m <= 0L)
        {
            return 0L;
        }
        Address map = Address.fromLong(m);
        long len = Address.fromLong(m - (long) ObjectModel.ARRAY_BASE_OFFSET + (long) ObjectModel.ARRAY_LENGTH_OFFSET)
                       .loadLong() & 0xFFFF_FFFFL;
        if (len < 4L || map.plus((len - 1L) * 4L).loadInt() != IMPLICIT_MARK)
        {
            return 0L;
        }
        long n = map.plus((len - 2L) * 4L).loadInt();
        if (n <= 0L || 2L * n + 2L > len)
        {
            return 0L;
        }
        long w = (pc - start) >> 2;
        Address t = map.plus((len - 2L - 2L * n) * 4L);
        long k = 0L;
        while (k < n)
        {
            if (t.plus(k * 8L).loadInt() == w)
            {
                return start + 4L * (long) t.plus(k * 8L + 4L).loadInt();
            }
            k += 1L;
        }
        return 0L;
    }

    static long throwFromFaultAddr;    // VM.throwFromFault(J)V — hardware fault -> Java exception (address trap -> NPE)
    static long lazyCompileAddr;       // Loader.lazyCompile(I)J — M8 1b compile-on-first-call trampoline target
    static long resolveLinkStubAddr;   // Loader.resolveLinkStub(I)J — late link resolution for RTA-invisible sites
    static long utf16GetBytesAddr;     // baked stock java/lang/StringUTF16.getBytes([BII[BI)V — M8 static-state probe target
    static long formatUnsignedIntAddr; // baked stock java/lang/Integer.formatUnsignedInt(II[BI)V — M8 object-statics probe target
    static long integerIntValueAddr;   // baked stock java/lang/Integer.intValue()I — reads a baked object's field directly
    static long integerCacheSlotAddr;  // address OF the java/lang/Integer$IntegerCache.cache static slot (M8 scalar-objects probe)
    static long integerValueOfAddr;    // baked stock java/lang/Integer.valueOf(I)Ljava/lang/Integer; — M8 bake-stubs probe target
    static long integerEqualsAddr;     // baked stock Integer.equals(Object) — invokevirtual intValue() through the arg's TIB
    static long longEqualsAddr;        // baked stock Long.equals(Object) — ditto via longValue() on a baked-only-class TIB
    static long longLongValueAddr;     // baked stock Long.longValue()J — the rooted virtual-dispatch target
    static long longCacheSlotAddr;     // address OF the java/lang/Long$LongCache.cache static slot
    static long stringValueOfBoolAddr; // baked stock String.valueOf(Z) — returns an interned baked String object
    static long stringLengthAddr;      // baked stock String.length()I
    static long stringCharAtAddr;      // baked stock String.charAt(I)C
    static long stringCoderAddr;       // baked stock String.coder()B — length()'s invokevirtual target
    static long stringIsLatin1Addr;    // baked stock String.isLatin1()Z — charAt()'s invokevirtual target
    static long integerToStringAddr;   // baked stock Integer.toString(I) — builds a real String on the metal heap
    static long longToStringAddr;      // baked stock Long.toString(J)
    static long integerToHexStringAddr;// baked stock Integer.toHexString(I)
    static long stringEqualsAddr;      // baked stock String.equals(Object) — content compare
    static Address bakedTypeBase;      // first baked class Type; they are contiguous, ObjectModel.TYPE_SIZE apart
    static long bakedTypeCount;        // ... how many
    static Address bakedTypeNames;     // ... and word i is the name Utf8 ({u2 len}{bytes}) of Type i
    static long bakedTable;            // M8 endgame: baked-method LINK table {classUtf8, nameUtf8, descUtf8, code}*
    static long bakedCount;            // ... its entry count (Loader.bakedBuf scans it at lazy-compile time)
    static long vtSigTable;            // M8 unification: per-baked-class writer vtable signatures {classUtf8, slots, count, 0}*
    static long vtSigCount;            // ... its entry count (Loader.checkVtParity verifies slot parity at load)

    /** Print a java/lang/String (baked or metal-heap) via the baked stock length()/charAt(). */
    private static void printJavaString(ObjectReference str)
    {
        long[] s = new long[8];
        Address b = ObjectReference.fromObject(s).toAddress().plus(24L);              // array elements (header 16 + length 8)
        b.store(str);
        long n = Magic.callN(stringLengthAddr, b.toLong());
        for (int i = 0; i < (int) n; i++)
        {
            b.store(str);
            b.plus(8L).store((long) i);
            Uart.putc((int) Magic.callN(stringCharAtAddr, b.toLong()));
        }
    }

    static long bakeStubTable;         // M8 object links: {classUtf8, nameUtf8, descUtf8, memo}* per bake stub
    static long bakeStubCount;
    static Address primArrayTibs;      // M8 array unification: 8-long table, baked prim-array TIB per atype (4..11)
    static Address refArrayTibs;       // M8 ref arrays: {elementType, tib} pair table (baked single-dim ref arrays)
    static long refArrayTibCount;
    static long ifaceIdNext;           // O(1) interface checks: next unassigned interface ID (writer used 1..N)

    /** M8 object links: a writer-baked RESOLVE stub was called — the method the host writer could
     *  not compile is genuinely needed now. Resolve it through the on-metal loader (demand-load the
     *  class against the SHARED statics/Types/vtables/itables, find its callable buffer), memoize
     *  in the stub table, and return it for the stub's tail-branch. The lazy fringe of the baked
     *  world, closed by the unification arc. */
    static long bakeResolve(int idx)
    {
        // BOUNDS-CHECK THE INDEX. Without this an out-of-range idx reads past the table, and the three
        // garbage pointers it returns are then handed to resolveBakeStub, which dutifully reports that some
        // class "cannot load" -- naming a class it invented from whatever followed the table. The count is
        // already tracked; not consulting it turned a table overrun into a diagnosis about the wrong thing.
        if (idx < 0 || (long) idx >= bakeStubCount)
        {
            Uart.write(Magic.bytes("\nBAKE STUB INDEX OUT OF RANGE: idx="));
            printHex((long) idx);
            Uart.write(Magic.bytes(" count="));
            printHex(bakeStubCount);
            Uart.putc(0x0A);
            while (true)
            {
                Magic.wfe();                            // halt loudly rather than read past the table
            }
        }
        Address e = Address.fromLong(bakeStubTable + (long) idx * 32L);
        long memo = e.plus(24L).loadLong();
        if (memo != 0L)
        {
            return memo;
        }
        loaderLock(LOCK_BAKE_RESOLVE);                  // demand-loads a class: one compiler at a time
        long buf;
        try
        {
            buf = DynamicLinker.resolveBakeStub(e.loadAddress(), e.plus(8L).loadAddress(), e.plus(16L).loadAddress());
            e.plus(24L).store(buf);
        }
        finally
        {
            loaderUnlock();          // see the note in Loader.lazyCompile: a throw here used to strand the lock
        }
        return buf;
    }
    static int  faultDepth;            // 1 while a hardware fault is being turned into a Java exception + unwound
    static long fault0Esr, fault0Elr, fault0Far;   // the FIRST fault's syndrome, kept for the nested-fault report
    static int  fault0Core;                        // ... and the core it was taken on

    /**
     * Copy this core's x0..x30 at the fault into {@link #faultRegs}. Only the scheduler's switch stub saves them
     * (at {@code sp - SCHED_FRAME}, ELR at +248) before calling {@link #throwFromFault}; the boot-time vector
     * saves nothing. So the copy is marked real only when the saved ELR EQUALS the live one -- otherwise those
     * words are whatever was below the stack, and printing them as registers would report a state never
     * measured. Off-cost: 31 loads per fault, printed only by {@link #reportNestedFault}.
     */
    static void stashFaultRegs(Address sp, Address elr)
    {
        if (faultRegs == null || sp.toLong() == 0L)
        {
            return;
        }
        int core = (int) (Magic.readMPIDR() & 3L);
        if (faultDepth != 0 && fault0Core == core)
        {
            return;                                    // a nested fault on the SAME core keeps the original's copy
        }
        int base = core * 40;
        faultRegs[base + 32] = curTask();               // WHICH task, and whether it held the loader lock: a fault
        faultRegs[base + 33] = loaderOwner;             //   in the parser while another task owns it is a lock bug
        faultRegs[base + 34] = Loader.gbaseForReport();
        Address save = sp.minus(SCHED_FRAME);
        if (save.plus(248L).loadLong() != elr.toLong())
        {
            faultRegs[base + 31] = 0L;
            return;
        }
        int r = 0;
        while (r <= 30)
        {
            faultRegs[base + r] = save.plus(r * 8L).loadLong();
            r += 1;
        }
        faultRegs[base + 31] = 1L;
    }

    /** Print core {@code c}'s stashed fault registers, x30 named, or say there is no real copy. */
    static void printFaultRegs(int c)
    {
        Uart.write(Magic.bytes("\n  core "));
        printDec(c);
        Uart.write(Magic.bytes(" regs at its last fault:"));
        if (faultRegs == null)
        {
            Uart.write(Magic.bytes(" NOT SAVED (no table yet)"));
            return;
        }
        Uart.write(Magic.bytes("\n    task="));
        printDec((int) faultRegs[c * 40 + 32]);
        Uart.write(Magic.bytes(" loaderOwner="));
        printDec((int) faultRegs[c * 40 + 33]);
        Uart.write(Magic.bytes(" Loader.gView.base="));
        printHex(faultRegs[c * 40 + 34]);
        if (faultRegs[c * 40 + 31] == 0L)
        {
            Uart.write(Magic.bytes("\n    registers NOT SAVED (no switch-stub frame)"));
            return;
        }
        int r = 0;
        while (r <= 30)
        {
            if (r % 4 == 0)
            {
                Uart.write(Magic.bytes("\n   "));
            }
            Uart.write(Magic.bytes(" x"));
            printDec(r);
            Uart.putc(0x3D);
            printHex(faultRegs[c * 40 + r]);
            r += 1;
        }
        Uart.write(Magic.bytes("\n    x30 in: "));
        StackTrace.printFrameAt(Address.fromLong(faultRegs[c * 40 + 30] - 4L));
    }

    /** A second CPU fault fired while {@link #throwFromFault} was still turning the FIRST one into a Java
     *  exception (the unwind itself re-faulted -- a bad frame-table entry, a wild handler PC, an unmapped
     *  address). Continuing would loop the fault vector forever and the board silently resets. Report BOTH
     *  faults (the original is the real bug; the nested one shows where the unwind broke) and halt. */
    static void reportNestedFault(long esr, Address elr, Address far)
    {
        Uart.lock();                                       // halts at the end: hold the console for the whole report
        Uart.write(Magic.bytes("\nNESTED FAULT (unwind re-faulted; halting to avoid a reboot loop)\n  original: core="));
        printDec(fault0Core);
        Uart.write(Magic.bytes(" esr="));
        printHex(fault0Esr);
        Uart.write(Magic.bytes(" elr="));
        printHex(fault0Elr);
        Uart.write(Magic.bytes(" far="));
        printHex(fault0Far);
        Uart.write(Magic.bytes("\n    at "));
        Loader.reportMethodAt(Address.fromLong(fault0Elr));
        Uart.write(Magic.bytes("\n    elr in: "));                // names IMAGE code, which reportMethodAt cannot
        StackTrace.printFrameAt(Address.fromLong(fault0Elr));
        printFaultRegs(fault0Core);
        Uart.write(Magic.bytes("\n  nested:   core="));
        int me = (int) (Magic.readMPIDR() & 3L);
        printDec(me);
        Uart.write(Magic.bytes(" esr="));
        printHex(esr);
        Uart.write(Magic.bytes(" elr="));
        printHex(elr.toLong());
        Uart.write(Magic.bytes(" far="));
        printHex(far.toLong());
        Uart.write(Magic.bytes("\n    at "));
        Loader.reportMethodAt(elr);
        Uart.write(Magic.bytes("\n    elr in: "));
        StackTrace.printFrameAt(elr);
        Uart.write(Magic.bytes("\n    task="));                // the NESTED fault's own task: a different task
        printDec(curTask());                                   //   on the same core means the first was preempted
        Uart.write(Magic.bytes(" loaderOwner="));
        printDec(loaderOwner);
        Uart.write(Magic.bytes(" Loader.gView.base="));
        printHex(Loader.gbaseForReport());
        if (me != fault0Core)
        {
            printFaultRegs(me);                            // a DIFFERENT core faulted: faultDepth is global
        }
        Uart.putc(0x0A);
        while (true)
        {
            Magic.wfe();
        }
    }

    /**
     * Trap for a call into a DENYLISTED (pruned, never-loaded) class — see {@code Loader.isDenylisted}.
     * patchRelocs points every unresolved cross-class call here instead of leaving a {@code bl 0} wild branch.
     * A well-formed metal program never reaches it (denylisted subtrees are cold); if it fires, the halt +
     * message is a deterministic signal that a denylist prefix was too broad (un-denylist that subtree).
     */
    /**
     * A resolve trampoline produced a tail-branch target of ZERO -- reported here instead of branched to.
     *
     * <p>The three resolve trampolines end in {@code br x16}, and <b>{@code br} does not write x30</b>. A zero
     * target therefore branches to address 0, the firmware low-memory shim turns that into a re-entry of the
     * image entry, and the resulting {@code BOOT RE-ENTERED} report carries a STALE x30 from whatever healthy
     * call ran last -- so every frame derived from it is an artifact. That has now cost this project two
     * separate arcs. Checking BEFORE branching is what makes the failure nameable, and it is nameable
     * precisely here: the trampoline's frame is still up, so the caller's return address is on it and the
     * call SITE is known exactly rather than guessed from a stale register.
     *
     * <p>Never returns.
     */
    static void badTailTarget(long kind, long lr)
    {
        Uart.write(Magic.bytes("\n*** TAIL TARGET IS 0: a resolve trampoline would have branched to address 0 ***"));
        Uart.write(Magic.bytes("\n    trampoline: "));
        if (kind == 1L)
        {
            Uart.write(Magic.bytes("lazy-compile (first call of a deferred method)"));
        }
        else if (kind == 2L)
        {
            Uart.write(Magic.bytes("link-stub (a call site left unresolved at patch time)"));
        }
        else if (kind == 4L)
        {
            Uart.write(Magic.bytes("method-handle (a MethodHandle signature-polymorphic call)"));
        }
        else if (kind == 5L)
        {
            Uart.write(Magic.bytes("invokedynamic (a call site linked at run time)"));
        }
        else
        {
            Uart.write(Magic.bytes("late-virtual (dispatch resolved against the receiver)"));
        }
        Uart.write(Magic.bytes("\n    call site (where the branch would have returned): 0x"));
        printHex(lr);
        Uart.write(Magic.bytes("\n    at "));
        StackTrace.printFrameAt(Address.fromLong(lr));
        Uart.write(Magic.bytes("\n    Halting. Without this check the branch erases its own provenance. ***\n"));
        while (true)
        {
            Magic.wfe();
        }
    }

    /**
     * A call to native method {@code k} of {@link NativeMethods#missingNativeThunk}'s table, which this VM does not
     * implement: throw {@code UnsatisfiedLinkError} naming it (CLAUDE.md rule 3 -- a stub THROWS). Entered by
     * {@code br} from the thunk, so x30 is still the caller's return address and the error unwinds as if the
     * native itself had thrown. {@code k < 0} is the force-compile call in {@link #installFaultVectors}.
     */
    static void nativeMissing(int k)
    {
        if (k < 0)
        {
            return;
        }
        if (NativeMethods.missingNativeUnsupported(k))
        {
            throw (UnsupportedOperationException) Magic.fromAddr(NativeMethods.missingNativeError(k));   // a VarHandle mode
        }
        throw (UnsatisfiedLinkError) Magic.fromAddr(NativeMethods.missingNativeError(k));
    }

    static void denylistTrap()
    {
        long lr = Magic.readLR();                              // FIRST op: x30 = caller's return addr (the bl site + 4)
        long mysp = Magic.readSP();                            // denylistTrap's own frame base (SP is stable post-prologue)
        int k = Relocator.trapIndexFor(lr);                       // #43: match against the TRAPWIRE table printed at patch time
        // SAY WHICH TRAP THIS IS. Every unresolvable call lands here, and a callee whose class is NOT denied --
        // a method with no body, a missing native the thunk table could not serve -- was reported as a denylist
        // trap, sending the reader to a list that had nothing to do with it. Only a known, non-denied callee
        // changes the wording; an unknown site (k < 0) keeps it, because that is not measured.
        if (k >= 0 && !Relocator.trapCalleeDenied(k))
        {
            Uart.write(Magic.bytes("\nLINK TRAP: call to a method this VM could not link -- its class is NOT denied"
                    + " (the LINK FAILED line above says why)\n"));
        }
        else
        {
            Uart.write(Magic.bytes("\nDENYLIST TRAP: call into a pruned (metal-absent) class -- see Loader.isDenylisted\n"));
        }
        Uart.write(Magic.bytes("  callee:"));
        Relocator.printTrapCallee(k);                             // WHAT was denied, not just which slot said so
        Uart.write(Magic.bytes("\n  fired TRAPWIRE index="));
        printDec(k);
        Uart.write(Magic.bytes(" (lr="));
        printHex(lr);
        Uart.write(Magic.bytes(")"));
        // Real call-stack backtrace (was: reportMethodAt's 5 nearest-in-memory methods, which only line 1 -- the
        // caller -- was right; the rest were unrelated methods laid out nearby). Recover the caller's SP as
        // denylistTrap's SP + its own frame size, then walk saved LRs like captureTrace/VM.unwind.
        long cpc = lr - 4L;                                    // the denied bl site in the caller
        long csp = mysp + frameSizeAt(Address.fromLong(denylistTrapAddr));       // caller's SP (denylistTrap's SP + its frame)
        int depth = 0;
        while (depth < 12 && cpc > 0x1000L)
        {
            Uart.write(Magic.bytes("\n    at "));
            StackTrace.printFrameAt(Address.fromLong(cpc));
            long fs = frameSizeAt(Address.fromLong(cpc));
            if (fs == 0L)
            {
                break;                                         // top of the JIT/image stack
            }
            cpc = Address.fromLong(csp).loadLong() - 4L;                      // caller's return address (the call site)
            csp += fs;
            depth += 1;
        }
        Uart.putc(0x0A);
        // THE TASK STOPS HERE FOR EVER, so it must not stop holding the loader lock: a halt does not throw,
        // so the try/finally that makes every ordinary path exception-safe cannot reach this one, and every
        // other task that needs to compile would hang behind a spinner. That is not hypothetical -- it is
        // what wedged the launcher the moment the lock leak was fixed and picocli's width thread got far
        // enough to reach a denied class.
        loaderForceRelease();
        // AND A SPINNER OBSTRUCTS MORE THAN THE LOCK. `Magic.wfe()` never reaches a yield point, so the task
        // can never park for stop-the-world: the collector waits ~1s, counts a timeout, SKIPS the collection
        // and the allocator eventually halts with `heap OOM`. Measured on QEMU the moment the lock stopped
        // being the obstruction -- `GC: STW TIMEOUT -- unparked core 1 (collection SKIPPED)` then `heap OOM`.
        //
        // SO IT YIELDS RATHER THAN SPINNING, and deliberately does NOT call taskExit. taskExit would also
        // clear the obstruction -- it parks BLOCKED and yields -- but it sets taskDone, so a Thread.join()
        // waiter would observe this thread as FINISHED and carry on with whatever half-built state it left.
        // That converts a loud hang into a silent wrong answer, which is the one trade this VM refuses. A
        // yield loop keeps the thread visibly stuck -- a joiner still hangs, as it should, because the thread
        // really did not finish -- while letting the collector stop the world around it.
        //
        // STATED PLAINLY: THIS FIXES NO FAILURE YET OBSERVED. The QEMU launcher's `STW TIMEOUT` count is
        // SEVEN both before and after, so the halted task was never what caused it; that looks instead like
        // the ~1s stop-the-world wait being exceeded by legitimate work under QEMU's ~100x slowdown (the demo
        // suite shows 0, a 166MHz Pi shows 0, only the QEMU launcher shows any). What it removes is a real
        // obstruction CLASS -- a task that never reaches a yield point can never park -- which is the same
        // root cause as the lock this trap was made to stop holding one commit earlier.
        while (true)
        {
            VMScheduler.taskYield();                    // a yield point, so stop-the-world can park this task
        }
    }

    /**
     * Name every frame on the faulting stack, the same walk {@link #denylistTrap} uses (recover the caller's
     * return address from the frame's saved LR, step by the writer-recorded frame size). A fault whose
     * exception cannot be constructed -- the batch never loaded {@code NullPointerException}, so there is
     * nothing to throw -- would otherwise report only the leaf method and a raw address, which is how a wild
     * pointer inside a two-line helper like {@code Loader.u1} stays unexplained.
     */
    /**
     * An INSTRUCTION abort at an address that is not code: we branched somewhere impossible, and the ordinary
     * report can name nothing -- the pc belongs to no method, so the frame walk cannot even start and the
     * backtrace comes out empty. The caller is still on the stack though, so scan it conservatively (the same
     * premise the collector's root scan already runs on) and name every word that lands inside a registered
     * body. The `blr` that did this is one of them, and its method is the place to look.
     */
    static void reportWildBranch(Address sp)
    {
        Uart.write(Magic.bytes("\nWILD BRANCH: pc is not code. Conservative scan of the faulting stack:\n"));
        Address p = sp;
        int shown = 0;
        int i = 0;
        while (i < 128 && shown < 12)
        {
            long w = p.loadLong();
            if (DynamicLinker.plausibleCode(Address.fromLong(w)) || (w >= 0x80000L && w < Heap.IMAGE_CEILING))
            {
                Uart.write(Magic.bytes("  [sp+"));
                printDec(i * 8);
                Uart.write(Magic.bytes("] "));
                StackTrace.printFrameAt(Address.fromLong(w - 4L)); // a saved LR points PAST the call: name the call site
                Uart.putc(0x0A);
                shown += 1;
            }
            p = p.plus(8L);
            i += 1;
        }
        if (shown == 0)
        {
            Uart.write(Magic.bytes("  (no code-looking words on the stack)\n"));
        }
    }

    static void reportFaultStack(Address pc, Address sp)
    {
        if (pc.toLong() >= Heap.CODE_BASE && pc.toLong() < Heap.CODE_LIMIT)
        {
            VMGc.reportSweptPc(pc.toLong());                        // did the collector free the buffer we are in?
        }
        Uart.write(Magic.bytes("\n  loader was compiling: "));
        Loader.printCurrentClass();
        Address cpc = pc;
        Address csp = sp;
        int depth = 0;
        while (depth < 12 && cpc.toLong() > 0x1000L)
        {
            Uart.write(Magic.bytes("\n    at "));
            StackTrace.printFrameAt(cpc);
            long fs = frameSizeAt(cpc);
            if (fs == 0L)
            {
                Uart.write(Magic.bytes("  <frameless: caller unknown>"));
                break;                                     // a leaf keeps its return address in x30, which the
            }                                              //   sync vector's own bl has already overwritten
            cpc = csp.loadAddress().minus(4L);                  // caller's return address = the call site
            csp = csp.plus(fs);
            depth += 1;
        }
        Uart.putc(0x0A);
    }

    /** Print {@code v} as {@code 0x} + 16 hex digits over the UART. */
    /**
     * {@code build <16 hex>}: the image's build id, the same digits as the trailer {@code BuildRuntimeImage}
     * appends to {@code kernel8.img} and {@code /version} answers. Zero means the writer found no reader of
     * {@link #buildId} and left the cell unstamped.
     */
    static void printBuildId()
    {
        Uart.write(Magic.bytes("build "));
        int shift = 60;
        while (shift >= 0)
        {
            int nib = (int) ((buildId >> shift) & 0xFL);
            Uart.putc(nib < 10 ? 0x30 + nib : 0x61 + nib - 10);   // 0-9, a-f
            shift -= 4;
        }
        Uart.putc(0x0A);
    }

    public static void printHex(long v)
    {
        Uart.putc(0x30);                                   // '0'
        Uart.putc(0x78);                                   // 'x'
        int shift = 60;
        while (shift >= 0)
        {
            int nib = (int) ((v >> shift) & 0xFL);
            Uart.putc(nib < 10 ? 0x30 + nib : 0x41 + nib - 10);   // 0-9, A-F
            shift -= 4;
        }
    }

    /** {@link #printHex(long)} of an address's 64-bit word. */
    public static void printHex(Address v)
    {
        printHex(v.toLong());
    }

    /**
     * Report an on-metal JIT compile failure (the {@link compiler.Symbols} fail() seam, metal side) over
     * the UART so an unsupported bytecode/intrinsic in a loaded class is NAMED rather than a silent hang.
     * reason = the Symbols.FAIL_* code; for FAIL_OPCODE a = the opcode, b = the bytecode position. Answers the
     * {@code InternalError} for the caller to throw.
     */
    static InternalError jitFail(int reason, int a, int b)
    {
        Uart.write(Magic.bytes("\nJIT unsupported: reason="));
        printDec(reason);
        Uart.write(Magic.bytes(" a="));
        printHex(a & 0xFFFFFFFFL);
        Uart.write(Magic.bytes(" b="));
        printDec(b);
        Uart.write(Magic.bytes(" in "));
        Loader.printCompiling();
        Uart.putc(0x0A);
        byte[] head = Magic.bytes("JIT unsupported: reason ");
        byte[] msg = new byte[head.length + 40];
        int p = RuntimeEntrypoints.putAsciiAt(msg, 0, head);
        p = putDecAt(msg, p, reason);
        p = RuntimeEntrypoints.putAsciiAt(msg, p, Magic.bytes(" a "));
        p = putDecAt(msg, p, a);
        p = RuntimeEntrypoints.putAsciiAt(msg, p, Magic.bytes(" b "));
        p = putDecAt(msg, p, b);
        byte[] cut = new byte[p];
        int i = 0;
        while (i < p)
        {
            cut[i] = msg[i];
            i += 1;
        }
        return (InternalError) Magic.fromAddr(RuntimeEntrypoints.newExcWithMessage(
                Magic.bytes("java/lang/InternalError"), cut));
    }

    private static int putDecAt(byte[] out, int p, int v)
    {
        if (v < 0)
        {
            out[p] = (byte) '-';
            p += 1;
            v = -v;
        }
        int digits = 1;
        int t = v;
        while (t >= 10)
        {
            t /= 10;
            digits += 1;
        }
        int q = p + digits;
        while (q > p)
        {
            q -= 1;
            out[q] = (byte) ('0' + v % 10);
            v /= 10;
        }
        return p + digits;
    }

    /**
     * Runs every used class's {@code <clinit>} once, eagerly, before the program.
     * The body is empty here — the boot-image writer replaces it with a sequence
     * of calls to the discovered static initializers (closed-world eager init).
     */
    static void initClasses()
    {
    }

    /**
     * {@code instanceof} support: is {@code ref}'s class {@code targetType} or a
     * subclass? Walks the object's Type up its superclass chain (TIB→Type→super).
     * {@code ref}/{@code targetType} are raw addresses (references are direct
     * pointers, Types are laid out by the writer). The compiler synthesizes calls
     * to this for the {@code instanceof} bytecode.
     */
    // Walks the superclass chain; at each class, a match on the class's own Type or on
    // any interface in its itable directory (terminated by a 0 interfaceType) counts. So
    // this answers class instanceof and interface instanceof — including interfaces
    // inherited from a superclass, since each class's directory is checked on the way
    // up. Not yet: super-interfaces (a directory lists directly-declared interfaces, so
    // `x instanceof Base` where x implements `Greeter extends Base` is missed).
    static int instanceOf(ObjectReference ref, Address targetType)
    {
        if (ref.isNull())
        {
            return 0;    // null is never an instance
        }
        long tib = ref.toAddress().loadLong();                        // header→TIB (@0)
        if (tib <= ObjectModel.MAX_RAW_ARRAY_TIB)
        {
            return 0;    // a raw array (element size in @0, no Type): not an instance of any class/interface type
        }
        DataReference type = Address.fromLong(tib).loadDataReference();           // TIB→Type (@0); for a typed array, the array Type
        return typeAssignable(type.toAddress(), targetType) ? 1 : 0;
    }

    /** True if an array Type (its instanceSize slot carries the tag). */
    private static boolean isArrayType(Address type)
    {
        return (type.loadLong() & ObjectModel.ARRAY_TYPE_TAG_MASK) == ObjectModel.ARRAY_TYPE_TAG;
    }

    /**
     * Is a value of Type {@code type} assignable to {@code targetType}? Walks {@code type}'s superclass chain
     * (matching the class Type or any interface in each level's itable directory), with a reference-array
     * covariance prefix: {@code String[]} is an {@code Object[]} iff {@code String} is an {@code Object}. Both
     * primitive-element arrays are invariant (only the exact-match in the walk succeeds). {@code arr instanceof
     * Object} works through the array Type's super = Object.
     */
    /**
     * Type-to-type assignability for {@code Class.isAssignableFrom}: is a value of {@code fromType}
     * assignable to {@code targetType}?
     *
     * <p>The mirror used to answer this itself by walking {@code Type.superType}, which is the SUPERCLASS
     * chain and nothing else -- so every INTERFACE answer was false. {@code Collection.isAssignableFrom(
     * List.class)} said no, and picocli's {@code isMultiValue()} is exactly that call: a
     * {@code List<ClassSelector>} option was treated as single-valued, so a bare ClassSelector was set into
     * the List field and {@code getExplicitSelectors}' addAll called toArray() on it.
     *
     * <p>{@link #typeAssignable} has always been correct -- it walks itable directories, handles array
     * covariance, and takes the O(1) display fast path for class targets. This just makes the mirror ask it
     * instead of keeping a second, weaker copy of the rule.
     */
    static int typesAssignable(Address fromType, Address targetType)
    {
        if (fromType.isZero() || targetType.isZero())
        {
            return fromType.EQ(targetType) ? 1 : 0;     // a mirror with no Type answers only about itself
        }
        if (typeAssignable(fromType, targetType))
        {
            return 1;
        }
        // ...and the one relation a Type node cannot express: interface EXTENDS interface. An interface Type
        // is a chain dead end, so typeAssignable answers class-implements-interface and stops there.
        return InterfaceInvocation.ifaceExtends(fromType, targetType);
    }

    private static boolean typeAssignable(Address type, Address targetType)
    {
        if (type.NE(targetType) && !targetType.isZero() && isArrayType(type) && isArrayType(targetType))
        {
            DataReference elemType = type.plus(ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET).loadDataReference();
            Address elemTarget = targetType.plus(ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET).loadAddress();
            if (!elemType.isZero() && !elemTarget.isZero())   // both reference-element arrays: covariant on the element
            {
                if (typeAssignable(elemType.toAddress(), elemTarget))
                {
                    return true;
                }
                // ...or the element is an INTERFACE extending the target's element: Tag[] is an Annotation[]
                // when @interface Tag extends Annotation. The walk above cannot see interface-extends-interface
                // (an interface Type is a chain dead end), so Sub[] -> Base[] failed checkcast -- MEASURED:
                // AnnotationSupport's cast of a repeated annotation's Tag[] to Annotation[] threw
                // ClassCastException, and getAnnotationsByType with it (RepeatableProbe, ArrayCovarianceProbe).
                if (InterfaceInvocation.ifaceExtends(elemType.toAddress(), elemTarget) != 0)
                {
                    return true;
                }
                // Every reference element widens to Object, so S[] is always an Object[]. The walk above
                // cannot show that when S is an INTERFACE: an interface Type is a chain dead end (depth -1,
                // no display, no superclass link), so it never reaches Object. Map.Entry[] -> Object[] is
                // the live case -- AbstractCollection.toArray(T[]) casts exactly that, which is how
                // Map.copyOf(...) (java.util.jar.Attributes$Name's initializer) reached a checkCast spin.
                return elemTarget.EQ(TibBuilder.objectTypeAddr().toAddress());
            }
            // a primitive element on either side is invariant: only the exact-match below can succeed
        }
        // EVERY ARRAY IS A Cloneable AND A Serializable (JLS 4.10.3). An array Type's chain is Object and its
        // itable directory is empty, so neither the fast paths nor the walk below reached either: String[]
        // instanceof Cloneable answered false, and through the element recursion int[][] was no Cloneable[]
        // (ArrayCovarianceProbe). Ahead of the fast paths, because an array Type's implements-bitmap answers
        // the interface-ID test without either bit.
        if (isArrayType(type) && ArrayTypes.isArrayInterface(targetType))
        {
            return true;
        }
        // O(1) display fast path: class/array targets carry a depth + display, so the whole chain
        // question is one bounds check + one compare (S is a T iff S.display[T.depth] == T).
        // Interface targets carry depth -1 and NO display -- their answers live in itable dirs,
        // handled by the walk below; a Type without a display (lambda, self-build) also falls back.
        if (!targetType.isZero())
        {
            long tDisp = targetType.plus(ObjectModel.TYPE_DISPLAY_OFFSET).loadLong();
            Address disp = type.plus(ObjectModel.TYPE_DISPLAY_OFFSET).loadAddress();
            if (tDisp != 0L && !disp.isZero())
            {
                long tDepth = targetType.plus(ObjectModel.TYPE_DEPTH_OFFSET).loadLong();
                if (type.plus(ObjectModel.TYPE_DEPTH_OFFSET).loadLong() < tDepth)
                {
                    return false;
                }
                return disp.plus(tDepth * 8L).loadAddress().EQ(targetType);
            }
            // O(1) interface fast path: a NUMBERED interface target (depth -1, ID 1..127) against a
            // receiver with a COMPUTED doesImplement bitmap is one bit test. Unnumbered interfaces
            // and marker-less receivers fall through to the itable-dir walk below.
            //
            // THE RECEIVER MUST NOT ITSELF BE AN INTERFACE. The word read as its bitmap is dual-purpose
            // (ObjectModel.TYPE_IMPLEMENTS_OFFSET): on an interface Type it holds that interface's own ID,
            // and an ODD ID passes the bit-0 "computed" test and is then read as a bitmap. ObjectModel says
            // "a receiver's Type is never an interface" -- true of instanceof and checkcast, false here:
            // Class.isAssignableFrom and the array-element recursion above both pass interface Types. MEASURED:
            // System.Logger.class.isAssignableFrom(System.Logger.class) answered FALSE, so SimpleConsoleLogger
            // named the System$Logger.log default method as its caller (DefaultFrameProbe).
            if (type.EQ(targetType))
            {
                return true;
            }
            if (tDisp == 0L && targetType.plus(ObjectModel.TYPE_DEPTH_OFFSET).loadLong() == -1L
                    && type.plus(ObjectModel.TYPE_DEPTH_OFFSET).loadLong() != -1L)
            {
                long id = targetType.plus(ObjectModel.TYPE_IMPLEMENTS_OFFSET).loadLong();
                long b0 = type.plus(ObjectModel.TYPE_IMPLEMENTS_OFFSET).loadLong();
                if (id > 0L && id < 128L && (b0 & 1L) != 0L)
                {
                    if (id < 64L)
                    {
                        return ((b0 >>> (int) id) & 1L) != 0L;
                    }
                    long b1 = type.plus(ObjectModel.TYPE_IMPLEMENTS_OFFSET + 8L).loadLong();
                    return ((b1 >>> (int) (id - 64L)) & 1L) != 0L;
                }
            }
        }
        while (!type.isZero())
        {
            if (type.EQ(targetType))
            {
                return true;
            }
            Address dir = type.plus(ObjectModel.TYPE_ITABLE_DIR_OFFSET).loadAddress();
            if (!dir.isZero())
            {
                Address entry = dir;
                Address iface = entry.plus(ObjectModel.ITABLE_ENTRY_IFACE_OFFSET).loadAddress();
                while (!iface.isZero())                // 0 interfaceType terminates the directory
                {
                    if (iface.EQ(targetType))
                    {
                        return true;
                    }
                    entry = entry.plus(ObjectModel.ITABLE_ENTRY_SIZE);
                    iface = entry.plus(ObjectModel.ITABLE_ENTRY_IFACE_OFFSET).loadAddress();
                }
            }
            type = type.plus(ObjectModel.TYPE_SUPER_OFFSET).loadAddress();
        }
        return false;
    }

    /** {@code checkcast} support: return {@code ref} if the cast holds, else halt
     *  (no exceptions yet). Null always passes. */
    static long checkCast(ObjectReference ref, Address targetType)
    {
        if (targetType.isZero())
        {
            return ref.toLong();    // unresolved target (e.g. an array type "[B" — arrays carry no Type): the class-file
                                    // verifier already proved this cast holds, so trust it rather than walk a raw array
        }
        if (!ref.isNull() && instanceOf(ref, targetType) == 0)
        {
            if (ref.toAddress().loadLong() <= ObjectModel.MAX_RAW_ARRAY_TIB && isArrayType(targetType))
            {
                // A RAW array (writer/boot alloc: element size in @0, no Type node) cast to an array class:
                // there is no Type to walk, so trust the verifier-proved cast — the mirror of instanceOf's
                // conservative 0 for raw arrays. Reached when a baked method's array result (e.g. the value
                // of Integer.toString's String) flows into loader-compiled code that casts it.
                return ref.toLong();
            }
            while (true)
            {
                Magic.wfe();
            }
        }
        return ref.toLong();
    }

    // ----- exception unwinding --------------------------------------------
    // Addresses/counts of the handler and frame tables, filled by the writer.
    static Address handlerTable;              // entries: {machineStart, machineEnd, handler, catchType}
    static long handlerCount;
    static Address frameTable;                // entries: {codeStart, codeEnd, frameSize}
    static long frameCount;
    static Address localTable;                // parallel {codeStart, codeEnd, gcMapWord} for IMAGE methods
    static long localCount;
    static long imageSymTable, imageSymCount; // stack-trace symbols: {codeStart, codeEnd, nameAddr, srcAddr, lineAddr, inlineAddr}

    // [start, end) of Loader.launchMain's image code, filled by the writer. A launched program's bottom frame
    // is main(), and its return address lands in here: a stack trace stops at that frame, as on a JVM, instead
    // of continuing into launchMain / launchInit / run, which no stock trace has.
    static long launchMainStart;
    static long launchMainEnd;

    /** Whether {@code pc} is a return address into {@code Loader.launchMain}, i.e. the frame below main(). */
    static boolean isLaunchFrame(Address pc)
    {
        return pc.toLong() >= launchMainStart && pc.toLong() < launchMainEnd;
    }

    // A second frame table for methods JIT-compiled at runtime: their code isn't in
    // the image, so the writer can't describe them. The loader appends one entry per
    // compiled method (codeStart, codeEnd, frameSize) as it emits. Same triple
    // layout as frameTable; frameSizeAt consults both, so unwinding can pop a JIT'd
    // frame just like a compiled one.
    static Address jitFrameTable;
    static long jitFrameCount;
    static Address jitLocalTable;               // parallel {codeStart, codeEnd, map address}: the reference map (S2)
    static long jitLocalCount;
    /** Point the JIT unwind tables (frame/local/handler) at their fixed scratch region if not yet set. These
     *  tables persist for the whole run behind these static pointers, but every JIT frame keeps writing to them,
     *  so they must NOT live in the managed heap: the mark-sweep GC reclaims dead blocks onto the free list and
     *  the demand-loader rewinds the bump pointer per batch, either of which lets a later large allocation (e.g.
     *  a loaded classfile's byte[] copy) reuse the memory while addJitFrame scribbles it through the stale
     *  pointer -- which corrupted loaded classfiles (a big class's cp bytes) mid-compile. See Heap.JIT_TABLES. */
    static void ensureJitTables()
    {
        if (jitFrameTable.isZero())
        {
            // Fixed scratch addresses OUTSIDE the managed heap -- see Heap.JIT_TABLES for why these can't be
            // Heap.allocData'd (GC free-list / per-batch rewind would reuse the memory under the live pointer).
            // Offsets are DERIVED from the caps; the sizes in the old comments here (0x18000/0x30000/0x20000)
            // were the 4096-cap figures and stayed after the caps were raised, which is half the reason the
            // overrun into the mark stack went unnoticed. See VM.JIT_TABLES_BYTES and ScratchMap.
            Address t = Address.fromLong(Heap.JIT_TABLES);
            jitFrameTable = t;                                       // frame:   JIT_FRAME_MAX * 24
            jitLocalTable = t.plus(JIT_FRAME_MAX * 24L);             // local:   JIT_FRAME_MAX * 24
            jitHandlerTable = t.plus(JIT_FRAME_MAX * 48L);           // handler: JIT_HANDLER_MAX * 32
        }
    }

    /** One report per boot per table: the first overflow is the informative one, the rest are its wreckage. */
    private static boolean jitFrameFullReported;
    private static boolean jitHandlerFullReported;

    /**
     * A FULL unwind table used to be a SILENT `if (count < MAX)` that simply dropped the entry, and both
     * consequences are severe and look like something else entirely:
     *
     *   - a dropped FRAME entry cannot be popped, so every stack trace STOPS there -- indistinguishable from
     *     reaching the top of the stack, which is how a launcher failure came to be reported as three frames
     *     with no caller;
     *   - a dropped HANDLER entry means the catch block DOES NOT EXIST as far as the unwinder is concerned,
     *     so an exception the program handles correctly escapes and is reported UNCAUGHT.
     *
     * Neither is survivable-but-slow; both are wrong answers. Reported by name so a boot that outgrows the
     * table says so instead of misbehaving somewhere else.
     */
    static void reportJitTableFull(byte[] which, long count)
    {
        if (which[0] == 'f' ? jitFrameFullReported : jitHandlerFullReported)
        {
            return;
        }
        if (which[0] == 'f')
        {
            jitFrameFullReported = true;
        }
        else
        {
            jitHandlerFullReported = true;
        }
        Uart.write(Magic.bytes("\n  JIT UNWIND TABLE FULL: "));
        Uart.write(which);
        Uart.write(Magic.bytes(" table at "));
        printDec((int) count);
        Uart.write(Magic.bytes(" entries -- further methods have NO unwind record, so traces truncate and a\n"));
        Uart.write(Magic.bytes("  catch above such a frame is MISSED (the exception reports as uncaught).\n"));
    }

    /** Record a JIT'd method's machine-PC range, frame size, and the address of its reference map ({@code
     *  compiler.RefMaps}, a heap int[]; 0 = none), so unwind can pop it and the collector can read its slots. */
    static void addJitFrame(Address codeStart, Address codeEnd, long frameSize, long gcMap)
    {
        ensureJitTables();
        if (jitFrameCount >= JIT_FRAME_MAX)
        {
            reportJitTableFull(Magic.bytes("frame"), jitFrameCount);
            return;
        }
        // SORTED BY CODE START, both tables at the same index, so a lookup binary-searches (jitIndex). The arena
        // reuses freed code, so compile order is not address order: the entries above this one shift up first.
        // The compactions keep relative order, and swept code drops its entries, so ranges never overlap.
        // ORDER MATTERS for a reader on another core (an exception unwind runs while a compile inserts): the
        // last entry is duplicated into the new slot BEFORE the count grows, so every visible entry is always a
        // real one or a duplicate of its neighbour, and no live method's range is ever missing.
        long n = jitFrameCount;
        long pos = jitInsertIndex(codeStart.toLong());
        if (pos > 0L && jitFrameTable.plus((pos - 1L) * 24L).loadLong() == codeStart.toLong())
        {
            // The SAME start again: a trampoline re-published by registerTrampFrames without a reset between, or
            // code at an address whose old entry is gone. Replace it in place -- the newest describes the code
            // there now -- rather than keep two entries a search could pick between.
            Address re = jitFrameTable.plus((pos - 1L) * 24L);
            Address rl = jitLocalTable.plus((pos - 1L) * 24L);
            re.plus(8L).store(codeEnd);
            re.plus(16L).store(frameSize);
            rl.plus(8L).store(codeEnd);
            rl.plus(16L).store(gcMap);
            return;
        }
        if (pos < n)
        {
            copyEntry(jitFrameTable, n - 1L, n);
            copyEntry(jitLocalTable, n - 1L, n);
            jitFrameCount = n + 1L;
            jitLocalCount = n + 1L;
            long j = n - 1L;
            while (j > pos)
            {
                copyEntry(jitFrameTable, j - 1L, j);
                copyEntry(jitLocalTable, j - 1L, j);
                j -= 1L;
            }
        }
        Address e = jitFrameTable.plus(pos * 24L);
        e.store(codeStart);
        e.plus(8L).store(codeEnd);
        e.plus(16L).store(frameSize);
        Address le = jitLocalTable.plus(pos * 24L);                         // same pc-range, parallel table
        le.store(codeStart);
        le.plus(8L).store(codeEnd);
        le.plus(16L).store(gcMap);
        if (pos == n)
        {
            jitFrameCount = n + 1L;                                         // appended: visible once written
            jitLocalCount = n + 1L;
        }
    }

    /** Copy the 24-byte entry {@code from} of {@code table} over entry {@code to}. */
    private static void copyEntry(Address table, long from, long to)
    {
        Address src = table.plus(from * 24L);
        Address dst = table.plus(to * 24L);
        dst.store(src.loadLong());
        dst.plus(8L).store(src.plus(8L).loadLong());
        dst.plus(16L).store(src.plus(16L).loadLong());
    }

    /** The first index of the (sorted) JIT frame table whose code starts above {@code start}. */
    private static long jitInsertIndex(long start)
    {
        long lo = 0L;
        long hi = jitFrameCount;
        while (lo < hi)
        {
            long mid = (lo + hi) >>> 1;
            if (jitFrameTable.plus(mid * 24L).loadLong() <= start)
            {
                lo = mid + 1L;
            }
            else
            {
                hi = mid;
            }
        }
        return lo;
    }

    /**
     * The index of the JIT method covering {@code pc} in the parallel JIT frame and local tables, or -1. They are
     * kept sorted by code start ({@link #addJitFrame}); a linear search of them was each frame-lookup cache miss,
     * ~9 us on virt -- most of a minor collection's pin pass outside its bitmap builds (frames/GC arc S7-4d).
     */
    static long jitIndex(long pc)
    {
        if (jitFrameTable.isZero())
        {
            return -1L;
        }
        long i = jitInsertIndex(pc) - 1L;              // the last entry starting at or below pc
        if (i < 0L || pc >= jitFrameTable.plus(i * 24L).plus(8L).loadLong())
        {
            i = -1L;
        }
        if (Nursery.on == 2)
        {
            checkJitIndex(pc, i);                      // VERIFY: the linear search must agree
        }
        return i;
    }

    /** Whether JIT table entries {@code a} and {@code b} say the same thing (range, frame size and map). */
    private static boolean sameEntry(long a, long b)
    {
        Address ea = jitFrameTable.plus(a * 24L);
        Address eb = jitFrameTable.plus(b * 24L);
        return ea.loadLong() == eb.loadLong() && ea.plus(8L).loadLong() == eb.plus(8L).loadLong()
               && ea.plus(16L).loadLong() == eb.plus(16L).loadLong()
               && jitLocalTable.plus(a * 24L + 16L).loadLong() == jitLocalTable.plus(b * 24L + 16L).loadLong();
    }

    /** VERIFY ({@code gcnursery=2}): halt when the binary search disagrees with a linear one over the JIT tables. */
    private static void checkJitIndex(long pc, long got)
    {
        long want = -1L;
        long k = 0L;
        while (k < jitFrameCount)
        {
            Address e = jitFrameTable.plus(k * 24L);
            if (pc >= e.loadLong() && pc < e.plus(8L).loadLong())
            {
                want = k;
                break;
            }
            k += 1L;
        }
        if (want != got && (want < 0L || got < 0L || !sameEntry(want, got)))
        {
            Uart.write(Magic.bytes("\nJIT TABLE ORDER: pc="));
            printHex(pc);
            Uart.write(Magic.bytes(" binary="));
            printHex(got);
            Uart.write(Magic.bytes(" linear="));
            printHex(want);
            Uart.write(Magic.bytes("\n"));
            long q = 0L;
            while (q < jitFrameCount && q < 6L)
            {
                Address e = jitFrameTable.plus(q * 24L);
                Address le = jitLocalTable.plus(q * 24L);
                Uart.write(Magic.bytes("  ["));
                printHex(e.loadLong());
                Uart.write(Magic.bytes(", "));
                printHex(e.plus(8L).loadLong());
                Uart.write(Magic.bytes(") frame="));
                printHex(e.plus(16L).loadLong());
                Uart.write(Magic.bytes(" map="));
                printHex(le.plus(16L).loadLong());
                Uart.write(Magic.bytes("\n"));
                q += 1L;
            }
            while (true)
            {
                Magic.wfe();
            }
        }
    }

    /** The third word of the JIT local table's entry covering {@code pc}, or -1 when none does. */
    /** LazyMaps: give the JIT method starting at {@code start} its (late) reference map. */
    static void setJitMap(long start, long map)
    {
        long i = jitIndex(start);
        if (i >= 0L && jitLocalTable.plus(i * 24L).loadLong() == start)
        {
            jitLocalTable.plus(i * 24L).plus(16L).store(map);
        }
    }

    private static long jitLocalValue(Address pc)
    {
        long i = jitIndex(pc.toLong());
        return i >= 0L ? jitLocalTable.plus(i * 24L).plus(16L).loadLong() : -1L;
    }

    /**
     * The reference map ({@code compiler.RefMaps}) of the method covering {@code pc}: its address, 0 when the
     * method has none, <b>-1 when no entry covers the pc</b>. An image method's map follows its code, and the
     * image local table holds its word offset from the code start; a JIT method's map is a heap {@code int[]}
     * and the JIT local table holds its address. Until S1 these tables held the callee-saved local count, and the
     * image-first order and the -1 are kept from then: a miss has to be distinguishable from an entry of 0.
     */
    static long gcMapAt(Address pc)
    {
        long i = imageIndex(pc.toLong());
        if (i >= 0L)
        {
            Address e = localTable.plus(i * 24L);
            long w = e.plus(16L).loadLong();
            return w > 0L ? e.loadLong() + w * 4L : 0L;
        }
        if (i == -1L)
        {
            return jitLocalValue(pc);                                // not an image method: runtime JIT'd ones
        }
        long w = tableValueIn(localTable, localCount, pc);           // unsorted image table: the linear search
        if (w > 0L)
        {
            return tableStartIn(localTable, localCount, pc) + w * 4L;
        }
        if (w == 0L)
        {
            return 0L;
        }
        return jitLocalValue(pc);                                    // runtime JIT'd methods; -1 = UNKNOWN
    }

    /** Start of the code range covering {@code pc} in the image or JIT local table, or 0 when none does. */
    static long codeStartAt(Address pc)
    {
        long i = imageIndex(pc.toLong());
        if (i >= 0L)
        {
            return localTable.plus(i * 24L).loadLong();
        }
        long s = i == -1L ? 0L : tableStartIn(localTable, localCount, pc);
        if (s != 0L)
        {
            return s;
        }
        long j = jitIndex(pc.toLong());
        return j >= 0L ? jitLocalTable.plus(j * 24L).loadLong() : 0L;
    }

    /** 1 = the image's frame/local tables are sorted by code start (binary search), 2 = not, 0 = not checked. */
    private static int imageSorted;

    /**
     * The index of the image method covering {@code pc} in the PARALLEL image frame and local tables, -1 when none
     * does, or -2 when the tables are not in address order (the caller falls back to the linear search). The
     * writer lays methods out in order, so they are; checked once. A lookup per frame of a stack walk was three
     * linear scans of these tables (frames/GC arc S7-4b: most of a minor collection's pin pass).
     */
    static long imageIndex(long pc)
    {
        if (imageSorted == 0)
        {
            imageSorted = 1;
            long k = 1L;
            while (k < localCount)
            {
                Address prev = localTable.plus((k - 1L) * 24L);
                Address cur = localTable.plus(k * 24L);
                Address f = frameTable.plus(k * 24L);
                if (cur.loadLong() < prev.plus(8L).loadLong() || f.loadLong() != cur.loadLong())
                {
                    imageSorted = 2;
                }
                k = k + 1L;
            }
            if (frameCount != localCount)
            {
                imageSorted = 2;
            }
        }
        if (imageSorted != 1)
        {
            return -2L;
        }
        long lo = 0L;
        long hi = localCount - 1L;
        while (lo <= hi)
        {
            long mid = (lo + hi) >>> 1;
            Address e = localTable.plus(mid * 24L);
            if (pc < e.loadLong())
            {
                hi = mid - 1L;
            }
            else if (pc >= e.plus(8L).loadLong())
            {
                lo = mid + 1L;
            }
            else
            {
                return mid;
            }
        }
        return -1L;
    }

    private static long tableStartIn(Address table, long count, Address pc)
    {
        long i = 0L;
        while (i < count)
        {
            Address e = table.plus(i * 24L);
            if (pc.toLong() >= e.loadLong() && pc.toLong() < e.plus(8L).loadLong())
            {
                return e.loadLong();
            }
            i = i + 1L;
        }
        return 0L;
    }
    static final int JIT_FRAME_MAX = 16384;    // one BATCH's framed methods must fit (compacted at each
                                               //   rewind); 512 overflowed on the ~170-class Lisp closure and
                                               //   the unwinder could not size the dropped frames

    /**
     * Drop JIT frame/handler entries for code at/above {@code codeMark} — called by the Loader's batch
     * rewind, which just reclaimed that code. Stale entries would ALIAS the next batch's code (the arena
     * reuses the same addresses), so an unwind could match a dead batch's frame size/handler for a live
     * PC; they also filled the fixed tables across batches (the jitUnwindReady probe regressed to 'n').
     * Entries below the mark (pre-reclaim permanent code) are kept.
     */
    static void dropJitTablesAbove(Address codeMark)
    {
        jitFrameCount = compactTable(jitFrameTable, jitFrameCount, 24L, codeMark);
        jitLocalCount = compactTable(jitLocalTable, jitLocalCount, 24L, codeMark);
        jitHandlerCount = compactTable(jitHandlerTable, jitHandlerCount, 32L, codeMark);
    }

    /**
     * Drop the JIT unwind entries whose code lies in {@code [lo,hi)} — a method the collector just swept.
     * Their entries are keyed by machine-address range, so leaving them would make them answer for whatever
     * is compiled at that address next: a stack walk would find a frame size or a catch handler belonging to
     * a method that no longer exists. The batch rewind avoided this by dropping everything above the code
     * mark at once; reclaiming individual methods needs the same hygiene per range.
     */
    static void dropJitTablesIn(Address lo, Address hi)
    {
        jitFrameCount = compactTableOutside(jitFrameTable, jitFrameCount, 24L, lo, hi);
        jitLocalCount = compactTableOutside(jitLocalTable, jitLocalCount, 24L, lo, hi);
        jitHandlerCount = compactTableOutside(jitHandlerTable, jitHandlerCount, 32L, lo, hi);
    }

    /** Keep only entries whose code RANGE falls outside {@code [lo,hi)}; the kept count. */
    private static long compactTableOutside(Address table, long count, long entryBytes, Address lo, Address hi)
    {
        if (table.toLong() == 0L)
        {
            return 0L;
        }
        long kept = 0L;
        long i = 0L;
        while (i < count)
        {
            Address src = table.plus(i * entryBytes);
            long start = src.loadLong();
            long end = src.plus(8L).loadLong();         // every one of these tables is {codeStart, codeEnd, ...}
            // Drop an entry whose RANGE OVERLAPS the swept block, not merely one that STARTS inside it. Filtering
            // on start alone let an entry whose end reached into freed code survive; it then answered for pcs
            // belonging to whatever was compiled there next, handing the unwinder a wrong frame size. The bound
            // is exclusive at both ends, so an entry that merely ABUTS the freed block (end == lo) is kept.
            if (end <= lo.toLong() || start >= hi.toLong())
            {
                Address dst = table.plus(kept * entryBytes);
                long b = 0L;
                while (b < entryBytes)
                {
                    dst.plus(b).store(src.plus(b).loadLong());
                    b += 8L;
                }
                kept += 1L;
            }
            i += 1L;
        }
        return kept;
    }

    /** Keep only entries whose first word (code start) is below {@code codeMark}; the kept count. */
    private static long compactTable(Address table, long count, long entryBytes, Address codeMark)
    {
        if (table.toLong() == 0L)
        {
            return 0L;
        }
        long kept = 0L;
        long i = 0L;
        while (i < count)
        {
            Address src = table.plus(i * entryBytes);
            if (src.loadLong() < codeMark.toLong())
            {
                Address dst = table.plus(kept * entryBytes);
                long b = 0L;
                while (b < entryBytes)
                {
                    dst.plus(b).store(src.plus(b).loadLong());
                    b += 8L;
                }
                kept += 1L;
            }
            i += 1L;
        }
        return kept;
    }

    // A jit handler table paralleling the image handlerTable, so a metal-built/JIT'd method's
    // try/catch is findable during a cross-method unwind. Entries {machStart, machEnd, handler,
    // catchType} (32 bytes), same layout as handlerTable; findHandler consults both.
    static Address jitHandlerTable;
    static long jitHandlerCount;
    static final int JIT_HANDLER_MAX = 16384;  // same sizing rule as JIT_FRAME_MAX

    /** Total bytes the three JIT unwind tables occupy: frame + local (24 each) + handler (32).
     *  DERIVED, not hand-written, and registered with ScratchMap -- the previous reservation was written as
     *  "up to wherever the mark stack starts", so raising the caps 4096 -> 16384 grew the tables 0x50000 ->
     *  0x140000 and ran 0xF0000 into VMGc.MARK_STACK without the overlap check ever noticing. */
    static final long JIT_TABLES_BYTES = JIT_FRAME_MAX * 48L + JIT_HANDLER_MAX * 32L;

    /** Record a JIT'd method's try/catch range so a cross-method unwind can resume into it. */
    static void addJitHandler(Address machStart, Address machEnd, Address handler, long catchType)
    {
        ensureJitTables();
        if (jitHandlerCount >= JIT_HANDLER_MAX)
        {
            reportJitTableFull(Magic.bytes("handler"), jitHandlerCount);
            return;
        }
        Address e = jitHandlerTable.plus(jitHandlerCount * 32L);
        e.store(machStart);
        e.plus(8L).store(machEnd);
        e.plus(16L).store(handler);
        e.plus(24L).store(catchType);
        jitHandlerCount = jitHandlerCount + 1L;
    }

    /**
     * Unwind the stack looking for a handler for {@code exc}, starting at machine
     * PC {@code pc} with stack pointer {@code sp}. At each frame: if a try/catch
     * covers the PC and the type matches, resume there; otherwise pop the frame
     * (via its frame-table size, reading the saved LR at [sp]) and continue in the
     * caller. Halts if the exception reaches the top uncaught. (Callee-saved locals
     * are not restored during the walk — a handler must not read pre-try locals.)
     */
    static int unwindLog;                                  // #43: when != 0, log the first few exception throws
    static int unwindLogged;


    /** A JIT frame entry's third word is the frame size in its low 32 bits; above them, for a synchronized method
     *  compiled with an inline thin lock (compiler.ThinLock), the frame offset of the slot holding its monitor, + 1. */
    static final int SYNC_SLOT_SHIFT = 32;
    static final long FRAME_SIZE_MASK = 0xFFFF_FFFFL;

    /**
     * The monitor a synchronized method's frame holds, for the unwinder about to pop it: {@code pc} is in the method
     * and {@code sp} is its frame. Null when the method keeps no monitor in its frame (not synchronized, or one that
     * records its monitor per call -- VM.monUnwindSync releases those), or has not taken it yet (the slot is still
     * null: the optimizing tier stores it once the monitor is held).
     */
    static ObjectReference syncMonitorAt(Address pc, Address sp)
    {
        long j = jitIndex(pc.toLong());
        if (j < 0L)
        {
            return ObjectReference.nullReference();
        }
        long slot = (jitFrameTable.plus(j * 24L).plus(16L).loadLong() >>> SYNC_SLOT_SHIFT) - 1L;
        if (slot < 0L)
        {
            return ObjectReference.nullReference();
        }
        return ObjectReference.fromLong(sp.plus(slot).loadLong());
    }

    /** Frame size covering machine PC {@code pc}, from either table (0 = none). Package-visible for the self-check. */
    static long frameSizeAt(Address pc)
    {
        long i = imageIndex(pc.toLong());
        if (i >= 0L)
        {
            return frameTable.plus(i * 24L).plus(16L).loadLong();
        }
        long fs = i == -1L ? -1L : tableValueIn(frameTable, frameCount, pc);       // image methods
        if (fs >= 0L)
        {
            return fs;
        }
        long j = jitIndex(pc.toLong());                           // runtime JIT'd methods
        fs = j >= 0L ? jitFrameTable.plus(j * 24L).plus(16L).loadLong() & FRAME_SIZE_MASK : -1L;
        // 0 = NO FRAME is this method's long-standing contract -- VMUnwind reads it as "the exception reached
        // the top uncaught". Preserved deliberately: a frame entry is only ever added with frameSize > 0, so
        // for THIS table absent and zero cannot be confused anyway.
        return fs >= 0L ? fs : 0L;
    }

    /**
     * Third word of the {codeStart, codeEnd, value} entry covering {@code pc}, or **-1 when no entry covers
     * it**. Both unwind tables share this shape: for the frame tables the value is a frame size, for the
     * local tables a callee-saved count.
     *
     * <p>IT RETURNED 0 FOR BOTH "no entry" AND "the entry says 0", and those mean opposite things. A frame
     * size of 0 cannot occur (an entry is only added above zero), so the frame tables never noticed -- but a
     * regLocals of 0 is ORDINARY (a static with no locals, and every hand-emitted stub, which saves x0..x15
     * and no callee-saved registers at all). So a MISSING local entry was indistinguishable from a frame
     * that genuinely saved nothing, and the unwinder's reconstruction silently skipped that frame either
     * way -- letting a DEEPER frame's saved register win for the handler. A caller that cannot tell those
     * apart cannot report the gap, which is how it stayed invisible.
     */
    private static long tableValueIn(Address table, long count, Address pc)
    {
        long i = 0L;
        while (i < count)
        {
            Address e = table.plus(i * 24L);
            if (pc.toLong() >= e.loadLong() && pc.toLong() < e.plus(8L).loadLong())
            {
                return e.plus(16L).loadLong();
            }
            i = i + 1L;
        }
        return -1L;                                               // no entry -- NOT "the value is zero"
    }

    // ----- garbage collection (conservative mark-sweep) --------------------
    public static final long STACK_TOP = 0x80000L;   // SP init; the stack grows down from here
    static long staticsStart, staticsEnd;     // image statics region, filled by the writer
    static long staticsMap;   // its kind maps (frames/GC arc S6d): object-reference bits, then data-reference bits, one
                              //   bit per 8-byte slot, each map ((slots + 63) >> 6) words; both bits = a code address

    static int gcLog;        // print per-collection stats (diagnostic)

    static long reclaimed;   // bytes freed by the last collection

    // ----- runtime class loading (M4) --------------------------------------
    static long guestBytes, guestLen;   // raw Guest.class blob, filled by the writer
    static long greeterBytes, greeterLen; // raw Greeter.class blob (an interface Guest loads)
    static long alphaBytes, alphaLen;   // raw Alpha.class blob (implements Greeter at vtable slot 0)
    static long betaBytes, betaLen;     // raw Beta.class blob (implements Greeter at vtable slot 1)
    static long myExcBytes, myExcLen;   // raw MyExc.class blob (a throwable Guest catches)
    static long mathBytes, mathLen;     // raw java.base java/lang/Math.class blob
    // The mini java.base + the demand-loaded program (pulled from classDir on the metal by the Loader).
    static long runnableBytes, runnableLen;         // java/lang/Runnable
    static long threadBytes, threadLen;             // java/lang/Thread
    static long semBytes, semLen;                   // java/util/concurrent/Semaphore
    static long philosopherBytes, philosopherLen;   // demo/Philosopher (a Runnable)
    static long stringBytes, stringLen;             // java/lang/String (result of string concat, M-B slice 1)
    static long intOpBytes, intOpLen;               // demo/IntOp (a SAM-with-arg functional interface, 1d)
    static long integerBytes, integerLen;           // java/lang/Integer — a real, unmodified java.base class
    static long stringBuilderBytes, stringBuilderLen; // java/lang/StringBuilder (real-shaped)
    // Mini exception hierarchy + the implicit-exception demo (null-deref NPE / array-bounds AIOOBE).
    static long throwableBytes, throwableLen;       // java/lang/Throwable
    static long exceptionBytes, exceptionLen;       // java/lang/Exception
    static long runtimeExcBytes, runtimeExcLen;     // java/lang/RuntimeException
    static long npeBytes, npeLen;                   // java/lang/NullPointerException
    static long ioobeBytes, ioobeLen;               // java/lang/IndexOutOfBoundsException
    static long aioobeBytes, aioobeLen;             // java/lang/ArrayIndexOutOfBoundsException
    // Mini collections.
    static long arrayListBytes, arrayListLen;       // java/util/ArrayList
    static long listBytes, listLen;                 // java/util/List (interface ArrayList implements)
    static long iterableBytes, iterableLen;         // java/lang/Iterable (List extends it)
    static long iteratorBytes, iteratorLen;         // java/util/Iterator
    static long arrayListIteratorBytes, arrayListIteratorLen;   // java/util/ArrayListIterator
    static long linkedListBytes, linkedListLen;     // java/util/LinkedList (second List impl)
    static long linkedListNodeBytes, linkedListNodeLen;         // java/util/LinkedListNode
    static long linkedListIteratorBytes, linkedListIteratorLen; // java/util/LinkedListIterator
    static long mapBytes, mapLen;                    // java/util/Map (interface HashMap implements)
    static long collectionBytes, collectionLen;      // java/util/Collection (List extends it)
    static long collectionsBytes, collectionsLen;    // java/util/Collections (static sort)
    static long comparableBytes, comparableLen;      // java/lang/Comparable (String implements it)
    static long numBytes, numLen;                    // demo/Num (a second Comparable type for the generic sort)
    static long comparatorBytes, comparatorLen;      // java/util/Comparator (functional iface; lambda target)
    static long orderBytes, orderLen;                // demo/Order (bound-instance-method-ref receiver)
    static long factoryBytes, factoryLen;            // demo/Factory (constructor-ref functional iface)
    static long predicateBytes, predicateLen;        // java/util/function/Predicate (filter)
    static long functionBytes, functionLen;          // java/util/function/Function (map)
    static long consumerBytes, consumerLen;          // java/util/function/Consumer (forEach)
    static long streamBytes, streamLen;              // demo/Stream (mini pipeline)
    static long binaryOpBytes, binaryOpLen;          // java/util/function/BinaryOperator (reduce accumulator)
    static long biConsumerBytes, biConsumerLen;      // java/util/function/BiConsumer (Map.forEach action)
    static long objectBytes, objectLen;             // java/lang/Object (root: hashCode/equals slots for HashMap)
    static long hashMapBytes, hashMapLen;           // java/util/HashMap
    static long longBytes, longLen;                 // java/lang/Long — a real, unmodified java.base class (probe)
    // Dep/native surface for real Integer.parseInt: mini Character.digit + the NumberFormatException hierarchy.
    static long characterBytes, characterLen;       // java/lang/Character (digit)
    static long illegalArgBytes, illegalArgLen;     // java/lang/IllegalArgumentException
    static long numberFmtBytes, numberFmtLen;       // java/lang/NumberFormatException
    // Real Integer.toString surface: mini StringLatin1 + DecimalDigits + the demo (String gained byte[]+coder).
    static long stringLatin1Bytes, stringLatin1Len; // java/lang/StringLatin1
    static long decimalDigitsBytes, decimalDigitsLen; // jdk/internal/util/DecimalDigits
    static long arithExcBytes, arithExcLen;         // java/lang/ArithmeticException (Math.addExact overflow)
    static long objectsBytes, objectsLen;           // java/util/Objects — a real, unmodified java.base class
    static long arraysBytes, arraysLen;             // java/util/Arrays — a real, unmodified java.base class
    static long arraysSupportBytes, arraysSupportLen; // jdk/internal/util/ArraysSupport (mini mismatch)
    static long numberBytes, numberLen;             // java/lang/Number (Integer's super, for the vtable chain)
    static long integerCacheBytes, integerCacheLen; // java/lang/Integer$IntegerCache (statics read 0, clinit skipped)
    // ----- self-build input: the compile-reachable class set, name-indexed (M5.5c step 2) -----
    static long classDir;               // directory of {nameAddr, nameLen, bytesAddr, bytesLen} entries
    static long classCount;             // number of directory entries
    // ----- M3: embedded read-only RAMFS -- file table, same directory shape as the class table -----
    static long fileDir;                // directory of {nameAddr, nameLen, bytesAddr, bytesLen} entries
    static long fileCount;              // number of files
    // Addresses of the runtime helpers the shared baseline compiler calls, stashed by
    // the writer so the on-metal JIT (via MetalSymbols) can BL them. Indexed to match
    // the ids in compiler/Symbols: heapAlloc=0, allocArray=1, gcCollect=2, instanceOf=3,
    // checkCast=4, unwind=5.
    static long heapAlloc;              // Heap.alloc(I)Lmagic/Address;, so on-metal `new` can BL it
    static long allocArray;            // Heap.allocArray(II)Lmagic/Address;
    static long gcCollect;             // VM.gcCollect(J)V
    static long instanceOfAddr;        // VM.instanceOf(Lmagic/ObjectReference;Lmagic/Address;)I
    static long checkCastAddr;         // VM.checkCast(Lmagic/ObjectReference;Lmagic/Address;)J
    static long unwindAddr;            // VMUnwind.unwind(Lmagic/ObjectReference;Lmagic/Address;Lmagic/Address;)V
    static long captureTraceAddr;      // VMUnwind.captureTrace(Lmagic/ObjectReference;Lmagic/Address;Lmagic/Address;)V — throw-site backtrace for printStackTrace()
    // Scheduler helpers the JIT-loaded mini java.base runtime BLs (Symbols ids 6..11).
    static long startThreadAddr;       // VM.startThread(J)V
    static long objWaitAddr;           // VM.objWait(Lmagic/ObjectReference;J)V — Object.wait
    static long objNotifyAddr;         // VM.objNotify(Lmagic/ObjectReference;)V — Object.notify
    static long objNotifyAllAddr;      // VM.objNotifyAll(Lmagic/ObjectReference;)V — Object.notifyAll
    static long monEnterAddr;          // VMScheduler.monEnter(Lmagic/ObjectReference;)V — monitorenter
    static long monExitAddr;           // VMScheduler.monExit(Lmagic/ObjectReference;)V  — monitorexit
    static long holdsLockAddr;         // VM.holdsLock(Lmagic/ObjectReference;)I — Thread.holdsLock
    static long interruptAddr;         // VM.interrupt(J)V    — Thread.interrupt
    static long isInterruptedAddr;     // VM.isInterrupted(J)I— Thread.isInterrupted
    static long checkIntrAddr;         // VM.checkClearInterrupt()I — Thread.sleep interruption check
    static long isAliveAddr;           // VM.isAlive(J)I      — Thread.isAlive
    static long joinTimedAddr;         // VM.joinTimed(JJ)I   — Thread.join(Duration)
    static long parkAddr;              // VM.park()V          — LockSupport.park
    static long unparkAddr;            // VM.unpark(J)V       — LockSupport.unpark
    static long threadJoinAddr;        // VM.threadJoin(J)V   — Thread.join
    static long semWaitAddr;           // VM.semWait(I)V
    static long semPostAddr;           // VM.semPost(I)V
    static long sleepAddr;             // VM.sleep(J)V
    static long newSemAddr;            // VM.newSem(I)I
    static long philReportAddr;        // VM.philReport(II)V
    static long taskExitAddr;          // VM.taskExit()V — the run-trampoline's tail (loader-emitted BL)
    static long runResolveAddr;        // Loader.resolveRun(Lmagic/ObjectReference;)J — the run-trampoline's Runnable.run() lookup
    // invokedynamic string-concat helpers (JIT'd concat lowering BLs these).
    static long scStartAddr;           // VM.scStart()Lmagic/Address;
    static long boxPrimAddr;           // VMBox.box(JI)J — a method ref's primitive result, boxed for a generic SAM
    static long unboxNullAddr;         // VMBox.unboxNull(J)J — throws the NPE for a null argument a thunk must unbox
    static long scCharAddr;            // VM.scChar(Lmagic/Address;I)V
    static long scIntAddr;             // VM.scInt(Lmagic/Address;I)V
    static long scEndAddr;             // VMConcat.scEnd(Lmagic/ObjectReference;)Lmagic/ObjectReference;
    static long scStrAddr;             // VM.scStr(Lmagic/Address;Lmagic/ObjectReference;)V — append a String/byte[] (slice 1b)
    static long scLongAddr;            // VM.scLong(Lmagic/Address;J)V — append a long in decimal (slice 1b)
    static long ensureInitAddr;        // VM.ensureInitByName(Lmagic/Address;)V — JVMS 5.5 trigger at an active use
    static long scBoolAddr;            // VMConcat.scBool(Lmagic/Address;I)V — append "true"/"false" (JLS 15.18.1)
    static long scDoubleAddr;          // VMConcat.scDouble(Lmagic/Address;J)V — append a double (raw bits in)
    static long scFloatAddr;           // VMConcat.scFloat(Lmagic/Address;I)V  — ... and a float (its OWN shortest string)
    static long printStrAddr;          // VM.printStr(Lmagic/ObjectReference;)V
    static long denylistTrapAddr;      // VM.denylistTrap()V — patchRelocs points calls into pruned classes here (#43)
    static long nativeMissingAddr;     // VM.nativeMissing(I)V — a call to a native this VM does not implement throws here
    /**
     * The seed {@code jdk.internal.misc.CDS.getRandomSeedForDumping()} answers on metal -- WRITER-FILLED,
     * so it is a property of the BUILD and not of the clock. It is the same value the writer used when it
     * baked {@code ImmutableCollections.SALT32L}, which is what makes the baked cell and the value the
     * metal {@code <clinit>} independently computes AGREE rather than merely both being valid.
     */
    static long cdsDumpSeed;

    /**
     * The wall clock's starting point, in milliseconds since the epoch -- WRITER-FILLED with the commit time of
     * the tree the image was built from (the {@code SOURCE_DATE_EPOCH} convention, so a rebuild of one commit is
     * the same image). There is no real-time clock on the board, so this is not the time: it is a LOWER BOUND on
     * it, since no image runs before its source was committed. {@code System.currentTimeMillis} and
     * {@code Instant.now} answer it plus the time since boot. Before this they answered the time since boot
     * alone, which dated every file 1970 -- a year a zip entry cannot record (DOS dates begin in 1980).
     */
    static long wallEpochMs;

    /**
     * Set the wall clock from a real time source (SNTP over the WiFi stack): {@code nowMs} is the time now, in
     * milliseconds since the epoch, and {@link #wallEpochMs} becomes it minus the time since boot, so
     * {@code currentTimeMillis} answers {@code nowMs} at this instant and runs on from it. A single 64-bit store,
     * so a reader on another core sees the old base or the new one, never half of each.
     */
    public static void setWallClock(long nowMs)
    {
        wallEpochMs = nowMs - Magic.readCNTPCT_EL0() / (Magic.readCNTFRQ_EL0() / 1000L);
    }

    /**
     * The wall clock as it reads now ({@code System.currentTimeMillis}). Before {@link #setWallClock} that is the
     * commit-time floor plus uptime, which the SNTP client uses to refuse an answer earlier than the image's source.
     */
    public static long wallClockNowMs()
    {
        return wallEpochMs + Magic.readCNTPCT_EL0() / (Magic.readCNTFRQ_EL0() / 1000L);
    }

    // Provided java.base natives the on-metal Loader wires guest calls to (Loader.nativeBuf).
    static long nanoTimeAddr;          // VM.nanoTime()J
    static long cdsSeedAddr;           // VMNatives.cdsRandomSeedForDumping()J
    static long currentTimeMillisAddr; // VM.currentTimeMillis()J
    static long identityAddr;          // VM.identity(J)J — the *Bits* pass-throughs
    static long identityHashAddr;      // VMNatives.identityHash(J)J — identityHashCode / Object.hashCode (S7-0)
    static long testMoveAddr;          // VMNatives.testMove(J)J — MetalGcTest.move0(Object) (S7-1)
    static long allocOldBytesAddr;     // VMNatives.allocOldBytes(I)J — MetalOffHeap.allocOld0(int) (S7-4a)
    static long availProcsAddr;        // VMNatives.availableProcessors()I — Runtime.availableProcessors()
    static long runtimeGcAddr;         // VMNatives.runtimeGc()V — Runtime.gc()
    static long runtimeFreeAddr;       // VMNatives.runtimeFreeMemory()J — Runtime.freeMemory()
    static long runtimeTotalAddr;      // VMNatives.runtimeTotalMemory()J — Runtime.totalMemory()
    static long runtimeMaxAddr;        // VMNatives.runtimeMaxMemory()J — Runtime.maxMemory()
    static long finalizationEnabledAddr; // VMNatives.finalizationEnabled()Z — Finalizer.isFinalizationEnabled()
    static long fieldAnnoAllAddr;      // VMNatives.fieldAnnoAll(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — Field.getDeclaredAnnotations()
    static long unsafeStaticAddrAddr;  // VMNatives.unsafeStaticFieldAddr(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — Unsafe.staticFieldOffset(Field)
    static long unsafeFieldOffsetAddr; // VMNatives.unsafeFieldOffset(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — Unsafe.objectFieldOffset(Class,String)
    static long noopNativeAddr;        // VMNatives.noopNative(J)V — a native whose C body does nothing observable here
    static long unsafeFenceAddr;       // VMNatives.unsafeFence(J)V — Unsafe store/load/fullFence
    static long stringInternAddr;      // VMNatives.stringIntern(Lmagic/ObjectReference;)J — String.intern (the VM-wide pool)
    static long threadYieldAddr;       // VMNatives.threadYield(J)V — Thread.yield0
    static long parkNanosAddr;         // VMNatives.parkNanos(J)V — Unsafe.parkNanos0 (timed LockSupport park)
    static long refGet0Addr;           // VMNatives.refGet0(Lmagic/ObjectReference;)J — Reference.get0
    static long refRefersTo0Addr;      // VMNatives.refRefersTo0(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — Reference/PhantomReference.refersTo0
    static long refClear0Addr;         // VMNatives.refClear0(Lmagic/ObjectReference;)V — Reference/PhantomReference.clear0
    static long arrayKindAddr;          // VMNatives.arrayKindOf(Lmagic/ObjectReference;)J — Unsafe: FIELD slot vs ARRAY element, and primitive vs reference
    static long setOut0Addr;           // VMNatives.setOut0(J)V — System.setOut0(PrintStream)
    static long setErr0Addr;           // VMNatives.setErr0(J)V — System.setErr0(PrintStream)
    static long setIn0Addr;            // VMNatives.setIn0(J)V  — System.setIn0(InputStream)
    static long arraycopyAddr;         // VM.arraycopy(JIJII)V — System.arraycopy
    // Implicit-exception constructors the JIT calls on a failed null/bounds check (writer-stashed).
    static long newNpeAddr;            // VM.newNpe()J    — a java/lang/NullPointerException
    static long newAioobeAddr;         // VM.newAioobe()J — a java/lang/ArrayIndexOutOfBoundsException
    static long newAioobeIndexAddr;    // VM.newAioobeIndex(JJ)J — ... with stock's index/length message
    static long soeEntryAddr;          // VM.stackOverflowEntry()V — a Baseline stack-check tail's target
    static long throwNpeAddr;          // VM.throwNpe()V — an opt throw block's shared NullPointerException path
    static long throwAioobeAddr;       // VM.throwAioobe()V — ... and ArrayIndexOutOfBoundsException path
    static long throwAioobeIndexAddr;  // VM.throwAioobeIndex(JJ)V — ... with the index and the length in the message
    static long allocOldAddr;          // Heap.allocTenured(I) — a pretenured class's new (Nursery census)
    static long newArithAddr;          // VM.newArith()J  — a java/lang/ArithmeticException (divide by zero)
    static long stopPollAddr;          // VM.stopPoll()J  — a stoppable program's loop-header poll (Symbols.STOP_POLL)
    static long yieldpointAddr;        // VMScheduler.yieldpoint()V — a yieldpoint's slow path (Symbols.YIELDPOINT)
    static long optHotAddr;            // OptJit.hot(J)V — a Baseline body's hotness counter reached zero (O4-2)
    static long deoptValueAddr;        // Deopt.value(I)J — a deopt resume body's captured value (O5-2)
    static long osrBackEdgeAddr;       // Osr.backEdge(JJI)J — a loop header's hotness count at zero (O5-2 D3)
    static long deoptTrapJavaAddr;     // Deopt.trap(J)J — the trap stub's call (O5-2)
    static long runStopAddr;           // VMNatives.runStop(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — MetalRunExit.stop0(Thread, Throwable)
    static long runDefiningAddr;       // VMNatives.runDefining(J)J — MetalRunExit.defining0(boolean)
    static long newAseAddr;            // VM.newAse(J)J   — a java/lang/ArrayStoreException (aastore mismatch)
    static long newNaseAddr;           // VM.newNase(J)J   — a java/lang/NegativeArraySizeException (newarray < 0)
    static long dremAddr;              // VM.drem(DD)D    — frem/drem (AArch64 has no remainder instruction)
    static long multiNewArrayAddr;     // VM.multiNewArray(JIIIII)J — multianewarray (JVMS 6.5)
    static long monEnterSyncAddr;      // VM.monEnterSync(Lmagic/ObjectReference;J)V — a synchronized METHOD's implicit monitorenter
    static long monExitSyncAddr;       // VM.monExitSync()V    — ... and its release on normal return
    static long arrayStoreOkAddr;      // VM.arrayStoreOk(Lmagic/ObjectReference;Lmagic/ObjectReference;)I — aastore covariant type check
    static long newCceAddr;            // VM.newCce(Lmagic/ObjectReference;Lmagic/DataReference;)J  — a java/lang/ClassCastException (failed checkcast)
    static long castOkAddr;            // VM.castOk(Lmagic/ObjectReference;Lmagic/Address;)I  — checkcast predicate (1 = holds, 0 = throw)
    static long newUnresolvedAddr;     // VM.newUnresolved(J)J — an executed `new` the loader resolves late
    static long ctorRefInit0;          // VM.ctorRefInit(J)V — a constructor reference initializes its target (JVMS 5.5)
    static long printStackTraceAddr;   // VM.printStackTrace(Lmagic/ObjectReference;)V — Throwable.printStackTrace0() native (self in x0)
    static long ramfsTableAddr;        // VMNatives.ramfsTable(J)J — MetalRamfs.table0(long)
    static long dnsResolveAddr;        // VM.dnsResolve(Lmagic/ObjectReference;)I — java.net.InetAddress.resolve0(byte[]) native (M3)
    static long netifStateAddr;        // VMNatives.netifState(J)J — java.net.NetworkInterface.wifi0(long)
    static long vhFieldOffsetAddr;     // VM.vhFieldOffset(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — java.lang.invoke.VarHandle.fieldOffset0 (M3)
    static long fieldModsAddr;         // VM.fieldMods(Lmagic/ObjectReference;Lmagic/ObjectReference;)I — Class.fieldMods0 (reflection)
    static long staticCellAddr;        // VMNatives.staticCell(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — Field.staticCell0 (reflective statics)
    static long fieldTypeCharAddr;     // VM.fieldTypeChar(Lmagic/ObjectReference;Lmagic/ObjectReference;)I — Class.fieldTypeChar0 (reflection)
    static long classAtPcAddr;         // VM.classAtPc(J)J — getCallerClass for the field-updater access check
    static long sockSocket0Addr;       // M3 socket natives (stock sun.nio.ch over net.Tcp)
    static long sockConnect0Addr;
    static long sockRead0Addr;
    static long sockWrite0Addr;
    static long sockClose0Addr;
    static long sockAvailableAddr;
    static long sockShutdown0Addr;
    static long sockPollAddr;              // VMNatives.sockPoll(Lmagic/ObjectReference;JJ)I -- Net.poll
    static long sockBindAddr;              // VMNatives.sockBind(Lmagic/ObjectReference;J)I -- Net.bindPort0 (server sockets)
    static long sockListenAddr;            // VMNatives.sockListen(Lmagic/ObjectReference;J)I -- Net.listen0
    static long sockAcceptAddr;            // VMNatives.sockAccept(Lmagic/ObjectReference;)I -- Net.accept0
    static long sockRemoteIpAddr;          // VMNatives.sockRemoteIp(J)I -- Net.remoteIp0
    static long sockRemotePortAddr;        // VMNatives.sockRemotePort(J)I -- Net.remotePort0
    static long sockLocalPortAddr;         // VMNatives.sockLocalPort(Lmagic/ObjectReference;)I -- Net.localPort
    static long sockConfigureBlockingAddr; // VMNatives.sockConfigureBlocking(Lmagic/ObjectReference;J)V -- IOUtil.configureBlocking
    static long fdValAddr;
    static long setFdValAddr;
    static long sockNoopAddr;
    static long shutdownBeforeHaltAddr;// VMNatives.shutdownBeforeHalt()V — java.lang.Shutdown.beforeHalt (no-op)
    static long shutdownHalt0Addr;     // VMNatives.shutdownHalt0(J)V — java.lang.Shutdown.halt0 (System.exit)
    static long sockZeroAddr;
    static long nativeTrueAddr;        // VMNatives.nativeTrue()J -- InetAddress.isIPv4Available
    static long iovMaxAddr;            // VMNatives.iovMax()J -- IOUtil.iovMax
    static long writevMaxAddr;         // VMNatives.writevMax()J -- IOUtil.writevMax
    static long pollInAddr;            // VMNatives.pollIn()J -- Net.pollinValue
    static long nanoTimeAdjAddr;       // VMNatives.nanoTimeAdjustment(J)J -- jdk.internal.misc.VM.getNanoTimeAdjustment
    static long pollOutAddr;           // VMNatives.pollOut()J -- Net.polloutValue / pollconnValue
    static long pollErrAddr;           // VMNatives.pollErr()J -- Net.pollerrValue
    static long pollHupAddr;           // VMNatives.pollHup()J -- Net.pollhupValue
    static long pollNvalAddr;          // VMNatives.pollNval()J -- Net.pollnvalValue
    static long exclusiveBindNoneAddr; // VMNatives.exclusiveBindNone()J -- Net.isExclusiveBindAvailable
    static long classNameAddr;         // VM.classNameOf(Lmagic/ObjectReference;)J — Class.getName0(Class) native (M4)
    static long forNameAddr;           // VM.forName(Lmagic/ObjectReference;)J — Class.forName0(byte[]) native (reflection arc M1)
    static long assignableAddr;        // VMNatives.assignable(Lmagic/Address;Lmagic/Address;)J — Class.assignable0(J,J)
    // The board platform's operations (board.Platform.OPS), bound by the writer to the --board platform class.
    static long hwEntropyAddr;         // <Platform>.entropy(Lmagic/ObjectReference;J)J — MetalRamfs.hwEntropy0(byte[],int)
    static long entropyReportAddr;     // <Platform>.entropyReport()V — the boot "hw rng:" line
    static long boardHealthAddr;       // <Platform>.boardHealth()J — measured CPU clock, temperature, throttle flags
    static long consoleReadAddr;       // VMNatives.consoleRead(Lmagic/ObjectReference;JJ)J — MetalConsoleIn.read0(byte[],int,int)
    /**
     * The image's build id: the first 8 bytes of the SHA-256 of {@code kernel8.img} with this cell zero and no
     * trailer, stamped in by {@code BuildRuntimeImage} after the hash. Read by {@code MetalBoard.buildId0}.
     */
    static long buildId;
    static long boardBuildIdAddr;      // VMNatives.boardBuildId()J — MetalBoard.buildId0()
    static long boardIdAddr;           // <Platform>.boardId()J — MetalBoard.boardId0()
    static long boardRebootFlagsAddr;  // <Platform>.setRebootFlags(J)J — MetalBoard.setRebootFlags0(int)
    static long boardRebootAddr;       // <Platform>.reboot()V — MetalBoard.reboot0()

    /** Reset the board through its platform class; never returns. For a driver that cannot bring its device up. */
    public static void boardReboot()
    {
        Magic.call0(boardRebootAddr);
    }
    static long blockReadAddr;         // <Platform>.blockRead(JLmagic/ObjectReference;JJ)J — MetalBlock.read0(long,byte[],int,int)
    static long blockWriteAddr;        // <Platform>.blockWrite(JLmagic/ObjectReference;JJ)J — MetalBlock.write0(long,byte[],int,int)
    static long consoleAvailAddr;      // VMNatives.consoleAvailable()J — MetalConsoleIn.available0()
    static long forNameNoInitAddr;     // VMNatives.forNameNoInit(Lmagic/ObjectReference;)J — MetalLoaders.lookup0(byte[]), no <clinit>
    static long methodAnnoAllAddr;     // VMNatives.methodAnnoAll(J)J — Executable.annoAll0(int)
    static long recordHashAddr;        // VM.recordHash(Lmagic/ObjectReference;)J — a record's synthesised hashCode
    static long recordEqualsAddr;      // VM.recordEquals(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — a record's synthesised equals
    static long recordToStringAddr;    // VM.recordToString(Lmagic/ObjectReference;)J — a record's synthesised toString
    static long classDeclClassesAddr;  // VMNatives.classDeclClasses(Lmagic/ObjectReference;)J — Class.declaredClasses0(Class)
    static long classAnnoAllAddr;      // VMNatives.classAnnoAll(Lmagic/ObjectReference;)J — Class.annoAll0(Class)
    static long classIfacesAddr;       // VMNatives.classIfaces(Lmagic/ObjectReference;)J — Class.interfaces0(Class)
    static long classSignatureAddr;    // VMNatives.classSignature(Lmagic/ObjectReference;)J — Class.genericSignature0(Class)
    static long classEnclosingPartAddr; // VMNatives.classEnclosingPart(Lmagic/ObjectReference;J)J — Class.enclosingPart0(Class, long)
    static long classNestPartAddr;     // VMNatives.classNestPart(Lmagic/ObjectReference;J)J — Class.nestPart0(Class, long)
    static long classFileWordAddr;     // VMNatives.classFileWord(Lmagic/ObjectReference;J)J — Class/MetalJavaLangAccess.classFileWord0
    static long classInnerPartAddr;    // VMNatives.classInnerPart(Lmagic/ObjectReference;J)J — Class.innerPart0(Class, long)
    static long classSealedAddr;       // VMNatives.classSealed(Lmagic/ObjectReference;)J — Class.sealed0(Class)
    static long proxyTypeAddr;         // VMNatives.proxyType(JJJJJ)J — Proxy.proxyType0
    static long proxyAllocAddr;        // VMNatives.proxyAlloc(Lmagic/ObjectReference;)J — Proxy.proxyAlloc0(Class)
    static long classRecordInfoAddr;   // VMNatives.classRecordInfo(Lmagic/ObjectReference;J)J — RecordComponent.recordInfo0(Class, long)
    static long classRecordPartAddr;   // VMNatives.classRecordPart(Lmagic/ObjectReference;J)J — RecordComponent.recordPart0(Class, long)
    static long classRecordAnnosAddr;  // VMNatives.classRecordAnnos(Lmagic/ObjectReference;J)J — RecordComponent.recordAnnos0(Class, long)
    static long classPermittedAddr;    // VMNatives.classPermitted(Lmagic/ObjectReference;J)J — Class.permitted0(Class, long)
    static long methodSignatureAddr;   // VMNatives.methodSignature(J)J — Executable.signature0(int)
    static long methodExceptionNameAddr; // VMNatives.methodExceptionName(JJ)J — Executable.exceptionName0(int, long)
    static long methodParamMetaAddr;   // VMNatives.methodParamMeta(JJ)J — Executable.paramMeta0(int, long)
    static long methodParamNameAddr;   // VMNatives.methodParamName(JJ)J — Executable.paramName0(int, long)
    static long statsFillAddr;         // VMStats.fill(JJ)J — MetalStats.fill0(int, long[])
    static long statsTaskThreadAddr;   // VMStats.taskThread(J)J — MetalStats.taskThread0(int)
    static long methodParamAnnoRowAddr; // VMNatives.methodParamAnnoRow(JJ)J — Executable.paramAnnoRow0(int, long)
    static long annoDefaultInstanceAddr; // VMNatives.annoDefaultInstance(Lmagic/ObjectReference;)J — Method.annoDefaults0(Class)
    static long fieldSignatureAddr;    // VMNatives.fieldSignature(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — Field.signature0(Class,byte[])
    static long defineClassAddr;       // VM.defineClass(Lmagic/ObjectReference;Lmagic/ObjectReference;JJ)J — ClassLoader.defineClass0 native (reflection M3)
    static long classModifiersAddr;    // VM.classModifiers(Lmagic/ObjectReference;)I — Class.getModifiers() native (reflection M1)
    static long methodResolveAddr;     // VM.methodResolve(Lmagic/ObjectReference;Lmagic/ObjectReference;)I — Method.methodResolve0 (reflection M2)
    static long methodResolveDescAddr; // VM.methodResolveDesc(Lmagic/ObjectReference;Lmagic/ObjectReference;Lmagic/ObjectReference;)I — Method.methodResolveDesc0 (overload-exact)
    static long methodResolveExactAddr; // VMNatives.methodResolveExact(Lmagic/ObjectReference;Lmagic/ObjectReference;Lmagic/ObjectReference;)I — Method.exact0 (virtual dispatch step)
    static long mhDeclaredAddr;        // VMNatives.mhDeclared(Lmagic/ObjectReference;Lmagic/ObjectReference;Lmagic/ObjectReference;)I — MethodHandleNatives.declared0 (MemberName resolve)
    static long methodItableTargetAddr; // VMNatives.methodItableTarget(Lmagic/ObjectReference;J)J — Method.itableTarget0 (synthesised receivers)
    static long methodInfoAddr;        // VM.methodInfo(JLmagic/ObjectReference;Lmagic/ObjectReference;)I — Method.methodInfo0 (reflection M2)
    static long constructorResolveAddr;// VM.constructorResolve(Lmagic/ObjectReference;J)I — Constructor.ctorResolve0 (reflection M2)
    static long ctorResolveDescAddr;   // VMNatives.ctorResolveDesc(Lmagic/ObjectReference;Lmagic/ObjectReference;)I — Constructor.ctorResolveDesc0
    static long allocInstanceAddr;     // VM.allocInstance(Lmagic/ObjectReference;)J — Constructor.allocInstance0 (reflection M2)
    static long ensureMirrorInitAddr;  // VMNatives.ensureMirrorInit(Lmagic/ObjectReference;)J — Unsafe.ensureClassInitialized0
    static long shouldBeInitAddr;      // VMNatives.shouldBeInit(Lmagic/ObjectReference;)J — Unsafe.shouldBeInitialized0
    static long superclassAddr;        // VM.superclassOf(Lmagic/ObjectReference;)J — Class.superclass0(Class) native (M4)
    static long currentThreadAddr;     // VM.currentThreadObj()J — Thread.currentThread0() native (M4)
    static long watchRetAddr;          // VM.watchRet(J)V — DEBUG: value returned by a watched call site
    static long watchX21Addr;          // VM.watchX21(JJ)V — DEBUG: callee-saved discipline check
    static long watchArgAddr;          // VM.watchArg(J)V — DEBUG: value an argument-watched call site passes
    static long watchRecvAddr;         // VM.watchRecv(Lmagic/ObjectReference;J)V — DEBUG: the RECEIVER a watched dispatch is about to use
    static long getClassAddr;          // VM.getClassOf(Lmagic/ObjectReference;)J — Object.getClass() intrinsic
    static long arrayCloneAddr;        // VM.arrayClone(Lmagic/ObjectReference;)J — [T.clone() intrinsic (no vtable on array TIBs)
    static long newReflectArrayAddr;   // VM.newReflectArray(Lmagic/ObjectReference;J)J — reflect/Array.newInstance0 (typed ref array)
    static long componentTypeAddr;     // VM.componentTypeOf(Lmagic/ObjectReference;)J — Class.getComponentType0 (array element mirror)
    static long isArrayClassAddr;      // VM.isArrayClass(Lmagic/ObjectReference;)J — Class.isArray0 (array Type tag test)
    static long isPrimClassAddr;       // VM.isPrimClass(Lmagic/ObjectReference;)J — Class.isPrimitive0 (primitive Type tag test)
    static long primClassAddr;         // VM.primClassOf(J)J — Class.primitiveClass0 (desc char -> mirror)
    static long annoPresentAddr;       // VM.annoPresent(JLmagic/ObjectReference;)J — Executable.annoPresent0 (RuntimeVisibleAnnotations)
    static long annoGetAddr;           // VMNatives.annoGet(JLmagic/ObjectReference;)J — Executable.annoGet0 (annotation INSTANCE)
    static long classAnnoGetAddr;      // VMNatives.classAnnoGet(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — Class.annoGet0
    static long fieldAnnoGetAddr;      // VMNatives.fieldAnnoGet(Lmagic/ObjectReference;Lmagic/ObjectReference;Lmagic/ObjectReference;)J — Field.annoGet0
    static long fieldTypeAddr;         // VMNatives.fieldType(Lmagic/ObjectReference;Lmagic/ObjectReference;)J — Field.type0
    static long paramTypesAddr;        // VMNatives.methodParamTypes(J)J — Method.paramTypes0
    static long returnTypeAddr;        // VMNatives.methodReturnType(J)J — Method.returnType0
    static long declMethodAddr;        // VM.declaredMethodAt(Lmagic/ObjectReference;J)J — Class.declaredMethodAt0 (enumeration)
    static long declMethodDescAddr;    // VM.declaredMethodDescAt(Lmagic/ObjectReference;J)J — Class.declaredMethodDescAt0
    static long declCtorCountAddr;     // VMNatives.declaredCtorCount(Lmagic/ObjectReference;)J — Class.declaredCtorCount0
    static long declCtorDescAddr;      // VMNatives.declaredCtorDescAt(Lmagic/ObjectReference;J)J — Class.declaredCtorDescAt0
    static long declMethodCountAddr;   // VM.declaredMethodCount(Lmagic/ObjectReference;)J — Class.declaredMethodCount0
    static long declFieldAddr;         // VMNatives.declaredFieldAt(Lmagic/ObjectReference;J)J — Class.declaredFieldAt0
    static long declFieldDescAddr;     // VMNatives.declaredFieldDescAt(Lmagic/ObjectReference;J)J — Class.declaredFieldDescAt0
    static long declFieldCountAddr;    // VMNatives.declaredFieldCount(Lmagic/ObjectReference;)J — Class.declaredFieldCount0
    static long stackTraceAddr;        // VM.throwableTrace(J)J — Throwable.stackTrace0 (inline bt -> STE[])
    static long fillTraceAddr;         // VMUnwind.fillInTrace(Lmagic/ObjectReference;)V — Throwable.fillInStackTrace0 (trace at construction)
    static long virtualResolveAddr;    // VMNatives.virtualResolve(Lmagic/ObjectReference;J)J — late virtual dispatch (receiver + site idx)
    static long mhResolveAddr;         // VMNatives.mhResolve(JJ)J — the MH trampoline's resolver (save area + site)
    static long indyResolveAddr;       // VMNatives.indyResolve(JJ)J — the indy trampoline's resolver (save area + site)
    static long ldcConstAddr;          // VMNatives.ldcConst(J)J — a loadable dynamic constant's value
    static long classBytesAddr;        // VMNatives.classBytes(Lmagic/ObjectReference;)J — MethodHandleNatives.classBytes0
    static long badTailTargetAddr;     // VM.badTailTarget(JJ)V -- a trampoline whose resolved target came back 0
    static long reportFaultAddr;       // VM.reportFault()V — the exception-vector handler's address
    static long irqHandlerAddr;        // VM.irqHandler()V — the IRQ-vector handler's address (writer-stashed)
    static long scheduleAddr;          // VM.schedule(J)J — the timer-path switcher (writer-stashed)
    static long yieldPickAddr;         // VM.yieldPick(J)J — the SVC/yield-path switcher (writer-stashed)
    static long coreLeavingAddr;       // 4 words: task+1 each core is switching OFF (pickNext sets, the stub clears)
    static long taskAAddr;             // VM.taskA()V — demo task entry (writer-stashed)
    static long taskBAddr;             // VM.taskB()V — demo task entry (writer-stashed)
    static long taskCAddr;             // VM.taskC()V — demo task entry (writer-stashed)
    static long taskRAddr;             // VM.taskR()V — UART reader task entry (writer-stashed)
    public static long netRxTaskAddr;  // board.cyw43.WlanPoll.rxTask()V -- the WiFi RX poller task (writer-stashed)
    public static long virtNetRxTaskAddr;  // board.virt.VirtioNet.rxTask()V -- the virtio-net RX task (writer-stashed)
    static long optCompilerTaskAddr;   // OptJit.compilerTask()V -- the background compiler task (writer-stashed)
    static long secondaryMainAddr;     // VM.secondaryMain(I)V — secondary-core entry (writer-stashed)
    public static long pageBlockAddr;         // <Platform>.pageBlock(J)J -- the board's descriptor for a 2 MiB block
    public static long startSecondariesAddr;  // <Platform>.startSecondaries(J)V -- release cores 1-3 at an entry
    static long ticks;                 // periodic timer interrupts serviced so far


    /**
     * The program proper — a framed method (so operand values can spill across
     * calls). Prints the banner, then exercises the object model: allocate a
     * heap object, mutate its field, and print the result.
     */
    /** Print {@code v} (0..9999) in decimal, no leading zeros. Uses only / and * (no irem). */
    public static void printDec(int v)
    {
        // Any number of digits. The previous version hardcoded thousands/hundreds/tens/ones, so a value of
        // 10000 or more printed its leading part as ONE character, since the leading "digit" was the whole
        // thousands count: 16384 came out as "@384" ('@' is '0'+16), 10150 as ":150", 11115 as ";115".
        // Every counter that outgrew four digits misreported silently. Two Pi runs showed exactly that in
        // the large-region reuse counter and were dismissed as UART corruption -- on the strength of this
        // same fix, which had been made on one branch and not merged into the other.
        // WIDENED TO LONG for the same reason scInt was: -Integer.MIN_VALUE is still Integer.MIN_VALUE, so
        // negating in int left v negative, `v / div >= 10` was false at div = 1, and the single digit printed
        // was `0x30 + (v % 10)` with a NEGATIVE remainder -- Integer.MIN_VALUE came out as "-(".
        long m = v;
        if (m < 0L)
        {
            Uart.putc(0x2D);
            m = -m;
        }
        long div = 1L;
        while (m / div >= 10L)
        {
            div = div * 10L;
        }
        while (div > 0L)
        {
            Uart.putc(0x30 + (int) ((m / div) % 10L));
            div = div / 10L;
        }
    }

    /** Print an unsigned decimal (full range), most-significant digit first. */
    private static void printUnsigned(long v)
    {
        if (v >= 10L)
        {
            printUnsigned(v / 10L);
        }
        Uart.putc((int) (0x30L + v % 10L));
    }

    /** Print a signed 32-bit decimal (full range; -v as long avoids MIN_VALUE overflow). */
    private static void printSigned(int v)
    {
        if (v < 0)
        {
            Uart.putc(0x2D);                            // '-'
            printUnsigned(-((long) v));
        }
        else
        {
            printUnsigned(v);
        }
    }

    /** Print one real Integer.parseInt result: the input string, the parsed int, PASS/FAIL vs {@code expect}. */
    private static void parseShow(byte[] ascii, int expect)
    {
        int r = Loader.runParseInt(ascii);
        Uart.write(Magic.bytes("  parseInt(\""));
        Uart.write(ascii);
        Uart.write(Magic.bytes("\") = "));
        printSigned(r);
        Uart.write(r == expect ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL\n"));
    }

    /** Print one real-java.base probe line: label = 0x<low32> PASS/FAIL vs the JDK-known {@code expect}. */
    private static void probeShow(byte[] label, long result, int expect)
    {
        Uart.write(Magic.bytes("  "));
        Uart.write(label);
        Uart.write(Magic.bytes(" = "));
        printHex(result & 0xFFFFFFFFL);
        Uart.write(Loader.probeFound == 0 ? Magic.bytes("  MISSING\n")
                 : ((int) result) == expect ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL\n"));
    }

    // M5 (metal self-build / byte-for-byte fixpoint) is DEPRECATED: the host BuildRuntimeImage writer is the
    // only image producer now (stock-java.base pivot). The self-build + fixpoint + SD-persist tail of run() is
    // retired -- gated off here rather than deleted, pending the embedding rework. See the plan file.
    private static final boolean SELF_BUILD = false;
    // NON-final on purpose: the writer's BFS compiles the WiFi subsystem (guarded call in run()) into the
    // image regardless. The RUN is additionally gated in run() on net.Link.present(), the board's answer to
    // "is the link there" (the Pi's: real silicon, by the measured core clock; virt's: a virtio-net card).
    static boolean WIFI_ENABLED = true;
    // true = boot straight to WiFi, skipping SMP/scheduler/all demos (fast flash cycles). false = the full
    // boot (demos + scheduler + SMP), with WiFi run at the end on real hardware (WIFI_ENABLED gate).
    static final boolean WIFI_ONLY = false;

    // M8 full bootstrap (first probe): does the writer bake a STOCK java.base class INTO the boot image
    // (compiled, callable directly) rather than only demand-loading it as a raw blob? When on, VM.run reaches
    // bootstrapProbe -> java/lang/Math.max, so ImageBuilder's reachable-closure BFS should compile Math.max
    // into the image (resolved via the ClassRegistry, which already holds Math). Default OFF -> the call is a
    // compile-time dead branch, bootstrapProbe is unreachable, Math is not compile-reached, image unchanged.
    static final boolean BOOTSTRAP_PROBE = true;

    /** First step toward the full bootstrap (loader-uses-java.base): call a pure stock java.base method
     *  (java/lang/Math.max) that the WRITER compiled into the image, and print the result -- proving stock
     *  java.base can be baked into the boot image and called directly (not demand-loaded). */
    static void bootstrapProbe()
    {
        Uart.write(Magic.bytes("bootstrap (stock java.base baked into the image, called directly):\n"));
        Uart.write(Magic.bytes("  Math.max(0x4D,0x21)="));
        Uart.putc(Math.max(0x4D, 0x21));                  // 'M'
        Uart.write(Magic.bytes("  Math.min(0x5A,0x42)="));
        Uart.putc(Math.min(0x5A, 0x42));                  // 'B'
        Uart.write(Magic.bytes("  Math.abs(-0x21)="));
        Uart.putc(Math.abs(-0x21));                       // '!'
        Uart.putc(0x0A);
        Uart.write(Magic.bytes("  Integer.bitCount(0xFF)="));
        printDec(Integer.bitCount(0xFF));                 // 8
        Uart.write(Magic.bytes(" numberOfLeadingZeros(1)="));
        printDec(Integer.numberOfLeadingZeros(1));        // 31
        Uart.write(Magic.bytes(" reverse(1)>>>24="));
        printDec(Integer.reverse(1) >>> 24);              // 0x80 = 128
        Uart.putc(0x0A);

        // Static state (seed-JVM <clinit> snapshot): stock StringUTF16.getBytes starts its copy loop at
        // srcBegin + (1 >> LO_BYTE_SHIFT) -- and LO_BYTE_SHIFT is set only by StringUTF16.<clinit>, which
        // the writer can't run (it calls the native isBigEndian()). The writer instead snapshots the seed
        // JVM's value (8, little-endian) into the image statics. Un-snapshotted the slot reads 0, the loop
        // starts one byte high, and it copies the (zero) high bytes -- so four correct characters here
        // prove the baked method read the snapshotted static. Called via the writer-stashed address
        // (Magic.callN) because javac can't name the package-private java/lang/StringUTF16.
        Uart.write(Magic.bytes("  StringUTF16.getBytes(\"JOE!\" as UTF-16)="));
        byte[] u16 = new byte[8];                         // "JOE!", UTF-16LE, written by hand
        u16[0] = (byte) 'J';
        u16[2] = (byte) 'O';
        u16[4] = (byte) 'E';
        u16[6] = (byte) '!';
        byte[] ch = new byte[4];
        long[] slots = new long[8];
        Address argBase = ObjectReference.fromObject(slots).toAddress().plus(24L);  // array elements (header 16 + length 8)
        argBase.store(Magic.addrOf(u16));  // value
        argBase.plus(8L).store(0L);                 // srcBegin
        argBase.plus(16L).store(4L);                 // srcEnd
        argBase.plus(24L).store(Magic.addrOf(ch));   // dst
        argBase.plus(32L).store(0L);                 // dstBegin
        Magic.callN(utf16GetBytesAddr, argBase.toLong());
        Uart.write(ch);
        boolean snapOk = ch[0] == 'J' && ch[1] == 'O' && ch[2] == 'E' && ch[3] == '!';
        Uart.write(snapOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (static not snapshotted?)\n"));

        // OBJECT statics (deep snapshot): stock Integer.formatUnsignedInt indexes Integer.digits --
        // a byte[] static that exists only after <clinit> builds it. The writer bakes the seed JVM's
        // array into the image as an array object and points the slot at it. Un-baked the slot is 0
        // (null), and since this VM emits no null checks the baload reads low RAM instead of the
        // digit table -- so four correct hex digits (with letters, i.e. entries past '9') prove the
        // baked ARRAY was read, not just a primitive slot.
        Uart.write(Magic.bytes("  Integer.formatUnsignedInt(0xCAFE)="));
        byte[] hex = new byte[4];
        argBase.store(0xCAFEL);            // val
        argBase.plus(8L).store(4L);                 // shift (hex)
        argBase.plus(16L).store(Magic.addrOf(hex));  // buf
        argBase.plus(24L).store(4L);                 // len
        Magic.callN(formatUnsignedIntAddr, argBase.toLong());
        Uart.write(hex);
        boolean objOk = hex[0] == 'c' && hex[1] == 'a' && hex[2] == 'f' && hex[3] == 'e';
        Uart.write(objOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (object static not baked?)\n"));

        // SCALAR objects (deep object graph): Integer$IntegerCache.cache is a 256-entry Integer[]
        // built only by <clinit> (which reads system properties -- hopeless at build time). The
        // writer force-bakes it (BAKE_STATICS): the reference ARRAY plus 256 Integer OBJECTS, each
        // with its value field at the model's slot, all pointer-linked in the image. The probe
        // walks it raw -- slot -> array -> element 170 (the Integer for 170-128 = 42) -- and hands
        // the object to stock Integer.intValue(), a baked getfield accessor called directly. '*'
        // proves array elements point at real baked objects whose fields hold the seed's values.
        Uart.write(Magic.bytes("  IntegerCache.cache[170].intValue()="));
        Address cacheArr = Address.fromLong(integerCacheSlotAddr).loadAddress();   // the static slot -> baked Integer[]
        long obj170 = cacheArr.isZero() ? 0 : cacheArr.plus(24L + 170L * 8L).loadLong();  // elements at +24
        argBase.store(obj170);                   // receiver
        long iv = obj170 == 0 ? 0 : Magic.callN(integerIntValueAddr, argBase.toLong());
        Uart.putc((int) iv);                              // '*'
        boolean scalarOk = !cacheArr.isZero() && obj170 != 0 && iv == 42;
        Uart.write(scalarOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (scalar objects not baked?)\n"));

        // valueOf itself (bake stubs): baking stock Integer.valueOf drags in `new Integer`, and with
        // it every Integer virtual -- whose closures hit natives and opcodes the host writer can't
        // compile. Those bake as trap stubs now (never called on this path). valueOf(42) must return
        // the SAME baked object probe 3 indexed out of the cache; valueOf(200) takes the new-path and
        // allocates a fresh Integer on the METAL heap -- whose TIB must equal the baked object's TIB,
        // i.e. image-baked and runtime-allocated objects share one real class.
        Uart.write(Magic.bytes("  Integer.valueOf(42)==cache[170], valueOf(200).intValue()="));
        argBase.store(42L);
        long va = Magic.callN(integerValueOfAddr, argBase.toLong());
        argBase.store(200L);
        long vc = Magic.callN(integerValueOfAddr, argBase.toLong());
        argBase.store(vc);
        long vv = Magic.callN(integerIntValueAddr, argBase.toLong());
        printDec((int) vv);                               // 200
        boolean vOk = va != 0 && va == obj170 && vv == 200
                   && Address.fromLong(va).loadLong() != 0 && Address.fromLong(va).loadLong() == Address.fromLong(vc).loadLong();
        Uart.write(vOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (valueOf not baked?)\n"));

        // REAL VTABLES: stock Integer.equals runs `instanceof Integer` (a Type walk over the baked
        // object's TIB[0] chain), checkcast, and a genuine invokevirtual intValue() THROUGH the
        // argument's TIB -- virtual dispatch on an image-baked object. And the Long half: nothing
        // in the compiled closure ever `new`s a Long, so the baked LongCache Longs carry a TIB only
        // because every baked scalar's class now joins the TIB layout (stub-safe vtable pull);
        // Long.equals dispatches longValue() through it.
        Uart.write(Magic.bytes("  Integer.equals(42,42|43)="));
        argBase.store(obj170);                   // receiver: baked Integer 42
        argBase.plus(8L).store(va);                  // arg: valueOf(42) -> the same baked object
        long eqSame = Magic.callN(integerEqualsAddr, argBase.toLong());
        long obj171 = cacheArr.isZero() ? 0 : cacheArr.plus(24L + 171L * 8L).loadLong();
        argBase.plus(8L).store(obj171);              // arg: baked Integer 43
        long eqDiff = Magic.callN(integerEqualsAddr, argBase.toLong());
        printDec((int) eqSame);
        Uart.putc(',');
        printDec((int) eqDiff);
        Uart.write(Magic.bytes("  Long.equals(42L,42L)="));
        Address lCacheArr = Address.fromLong(longCacheSlotAddr).loadAddress(); // the static slot -> baked Long[]
        long lobj170 = lCacheArr.isZero() ? 0 : lCacheArr.plus(24L + 170L * 8L).loadLong();
        argBase.store(lobj170);                  // receiver: baked Long 42
        argBase.plus(8L).store(lobj170);             // arg: the same baked Long
        long leq = lobj170 == 0 ? 0 : Magic.callN(longEqualsAddr, argBase.toLong());
        printDec((int) leq);
        boolean vtOk = eqSame == 1 && eqDiff == 0 && lobj170 != 0 && leq == 1;
        Uart.write(vtOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (baked vtables?)\n"));

        // STRINGS: stock String.valueOf(boolean) returns the interned "true"/"false" literal. An
        // `ldc` String in a bake-domain method now lowers to a real baked java/lang/String OBJECT
        // (stock layout -- value byte[] + coder, itself a baked graph), not the vm-side raw byte[].
        // length() and charAt() (virtual targets coder()/isLatin1() rooted; COMPACT_STRINGS
        // snapshotted from the auto-deferred String.<clinit>) read the chars back on the metal.
        Uart.write(Magic.bytes("  String.valueOf(true)="));
        argBase.store(1L);
        long strTrue = Magic.callN(stringValueOfBoolAddr, argBase.toLong());
        argBase.store(strTrue);
        long strLen = Magic.callN(stringLengthAddr, argBase.toLong());
        for (int sp = 0; sp < (int) strLen; sp++)
        {
            argBase.store(strTrue);
            argBase.plus(8L).store((long) sp);
            Uart.putc((int) Magic.callN(stringCharAtAddr, argBase.toLong()));
        }
        argBase.store(0L);
        long strFalse = Magic.callN(stringValueOfBoolAddr, argBase.toLong());
        boolean strOk = strTrue != 0 && strLen == 4 && strFalse != 0 && strFalse != strTrue;
        Uart.write(strOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (baked strings?)\n"));

        // WIDENED bake: Integer/Long.toString build REAL Strings on the metal heap -- the guest
        // DecimalDigits overlay computes the digits (the registry resolves the metal-friendly
        // overlay, not the Unsafe-table stock), stock newStringWithLatin1Bytes wraps them through
        // the private String(byte[],byte) constructor -- and String.equals compares content: two
        // DISTINCT heap Strings from the same value are equal, different values are not.
        Uart.write(Magic.bytes("  Integer.toString(-2026)="));
        argBase.store(-2026L);
        long tsNeg = Magic.callN(integerToStringAddr, argBase.toLong());
        printJavaString(ObjectReference.fromLong(tsNeg));
        Uart.write(Magic.bytes(" Long.toString(1<<40)="));
        argBase.store(1L << 40);
        long tsLong = Magic.callN(longToStringAddr, argBase.toLong());
        printJavaString(ObjectReference.fromLong(tsLong));
        Uart.write(Magic.bytes(" toHex(0xBEEF)="));
        argBase.store(0xBEEFL);
        long tsHex = Magic.callN(integerToHexStringAddr, argBase.toLong());
        printJavaString(ObjectReference.fromLong(tsHex));
        argBase.store(42L);
        long s42a = Magic.callN(integerToStringAddr, argBase.toLong());
        argBase.store(42L);
        long s42b = Magic.callN(integerToStringAddr, argBase.toLong());
        argBase.store(s42a);
        argBase.plus(8L).store(s42b);
        long seq = Magic.callN(stringEqualsAddr, argBase.toLong());
        argBase.store(s42a);
        argBase.plus(8L).store(tsHex);
        long sne = Magic.callN(stringEqualsAddr, argBase.toLong());
        Uart.write(Magic.bytes(" equals="));
        printDec((int) seq);
        Uart.putc(',');
        printDec((int) sne);
        boolean widenOk = s42a != s42b && seq == 1 && sne == 0;
        Uart.write(widenOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (widened bake?)\n"));

        // ITABLES: interface instanceof. A boxed Integer held as Object must satisfy `instanceof
        // Comparable` -- answered from Integer's itable DIRECTORY (interface targets match dir
        // keys, not the super chain), which now includes instanceof-only interfaces. A plain
        // Object must not. Cross-world: java/lang/Comparable joins the adoption table, so the
        // loader's Comparable adopts the writer's Type node at boot (the typeadopt line) and the
        // same discrimination holds for linked code on loader receivers.
        Uart.write(Magic.bytes("  Integer instanceof Comparable, Object="));
        Object cmpProbe = Integer.valueOf(7);
        boolean isCmp = cmpProbe instanceof Comparable;
        Object plain = new Object();
        boolean notCmp = plain instanceof Comparable;
        printDec(isCmp ? 1 : 0);
        Uart.putc(0x2C);
        printDec(notCmp ? 1 : 0);
        boolean ifOk = isCmp && !notCmp;
        Uart.write(ifOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (interface itables?)\n"));

        // INVOKEINTERFACE (writer world): dispatch compareTo on the boxed 7 through Integer's
        // itable -- the inline directory search keys on the (shared) Comparable Type and indexes
        // the per-interface slot, landing in the rooted compareTo bridge (checkcast + invokevirtual
        // to the typed compareTo). This exercises the itable CONTENT that the findImpl chain fix
        // made buildable. Cross-world linking of invokeinterface methods stays excluded until the
        // loader adopts per-interface itable slots (it currently indexes by a global method index).
        Uart.write(Magic.bytes("  Comparable.compareTo(7:9,7:7)="));
        Comparable cmpI = (Comparable) cmpProbe;
        int c79 = (int) cmpI.compareTo(Integer.valueOf(9));
        int c77 = (int) cmpI.compareTo(Integer.valueOf(7));
        Uart.putc(c79 < 0 ? 0x3C : c79 > 0 ? 0x3E : 0x3D);   // '<' / '>' / '=' (printDec is unsigned)
        Uart.putc(0x2C);
        printDec(c77);
        boolean iiOk = c79 < 0 && c77 == 0;
        Uart.write(iiOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (writer itable dispatch?)\n"));

        // 12) M8 array-Type unification: writer-compiled newarray now TAGS the allocation with the
        // baked canonical primitive-array TIB, and instanceof against an array class resolves the
        // baked array Type -- so array type-checks discriminate in the writer world (raw arrays used
        // to answer false for everything). The same baked nodes are ADOPTED by the loader
        // (VM.primArrayTibs), making byte[] ONE class across both worlds.
        Uart.write(Magic.bytes("  new byte[2] instanceof byte[],int[],Object="));
        Object ba = new byte[2];
        Object ia = new int[2];
        boolean abOk = ba instanceof byte[];
        boolean aiNo = ba instanceof int[];
        boolean aoOk = ba instanceof Object;
        boolean aiOk = ia instanceof int[];
        printDec(abOk ? 1 : 0);
        Uart.putc(0x2C);
        printDec(aiNo ? 1 : 0);
        Uart.putc(0x2C);
        printDec(aoOk ? 1 : 0);
        boolean arrOk = abOk && !aiNo && aoOk && aiOk;
        Uart.write(arrOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (array Types not baked/tagged?)\n"));

        // 13) M8 ref-array unification: anewarray tags with the baked ref-array TIB for the element
        // class, and "[L<cls>;" type-check targets resolve baked ref-array Types. The covariance
        // walk runs on the element Types (Integer[] IS a Number[], is NOT a Long[]). The same
        // {elementType, tib} table is ADOPTED by the loader -- Integer[] is ONE class both worlds.
        Uart.write(Magic.bytes("  new Integer[2] instanceof Integer[],Number[],Long[]="));
        Object ra = new Integer[2];
        boolean r1 = ra instanceof Integer[];
        boolean r2 = ra instanceof Number[];             // covariant up
        boolean r3 = ra instanceof Long[];               // sibling: false
        boolean r4 = ra instanceof Object;
        printDec(r1 ? 1 : 0);
        Uart.putc(0x2C);
        printDec(r2 ? 1 : 0);
        Uart.putc(0x2C);
        printDec(r3 ? 1 : 0);
        boolean refArrOk = r1 && r2 && !r3 && r4;
        Uart.write(refArrOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (ref-array Types not baked/tagged?)\n"));

        // 14) Nested arrays: "[[..." descs chain-collect down to their base element, so int[][]'s
        // Type carries the canonical "[I" element node and Integer[][]'s carries "[LInteger;" --
        // the covariance walk then discriminates nested arrays and covaries on the element arrays
        // (Integer[][] IS a Number[][] because Integer[] IS a Number[]). new int[2][] lowers to
        // anewarray "[I" (single-dim create of the outer array; multianewarray stays unsupported).
        Uart.write(Magic.bytes("  new int[2][] instanceof int[][],long[][]; Integer[][] as Number[][]="));
        Object na = new int[2][];
        Object nb = new Integer[2][];
        boolean m1 = na instanceof int[][];
        boolean m2 = na instanceof long[][];             // sibling: false
        boolean m3 = nb instanceof Number[][];           // nested covariance
        boolean m4 = na instanceof Object;
        printDec(m1 ? 1 : 0);
        Uart.putc(0x2C);
        printDec(m2 ? 1 : 0);
        Uart.putc(0x2C);
        printDec(m3 ? 1 : 0);
        boolean nestOk = m1 && !m2 && m3 && m4;
        Uart.write(nestOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (nested array Types not baked/tagged?)\n"));

        // 15) O(1) type checks: Types now carry {depth, display}; instanceof a CLASS target is one
        // bounds check + one compare (S.display[T.depth] == T) instead of the linear super walk.
        // Integer sits at depth 2 (Object -> Number -> Integer), so these hits read display[1] and
        // display[2]; the Long-as-Integer miss is the same-depth sibling compare. Interfaces keep
        // the itable-dir walk (probe 11 covers that path).
        Uart.write(Magic.bytes("  Integer(5) instanceof Number,Integer; Long(7) as Integer="));
        Object dp = Integer.valueOf(5);
        Object dq = Long.valueOf(7);
        boolean d1 = dp instanceof Number;
        boolean d2 = dp instanceof Integer;
        boolean d3 = dq instanceof Integer;              // sibling at the same depth: false
        printDec(d1 ? 1 : 0);
        Uart.putc(0x2C);
        printDec(d2 ? 1 : 0);
        Uart.putc(0x2C);
        printDec(d3 ? 1 : 0);
        boolean dispOk = d1 && d2 && !d3;
        Uart.write(dispOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (display broken?)\n"));

        // 16) O(1) interface checks: interface Types carry a global ID and class/array Types a
        // doesImplement bitmap -- instanceof a numbered interface is one bit test (the itable-dir
        // walk remains only for unnumbered targets). Runnable gets a Type+ID by being named here;
        // Integer does not implement it (bit clear), and an int[]'s bitmap is empty-but-computed.
        Uart.write(Magic.bytes("  Integer instanceof Comparable,Runnable; int[] as Comparable="));
        Object ep = Integer.valueOf(6);
        Object ea = new int[1];
        boolean e1 = ep instanceof Comparable;
        boolean e2 = ep instanceof Runnable;
        boolean e3 = ea instanceof Comparable;
        printDec(e1 ? 1 : 0);
        Uart.putc(0x2C);
        printDec(e2 ? 1 : 0);
        Uart.putc(0x2C);
        printDec(e3 ? 1 : 0);
        boolean bmOk = e1 && !e2 && !e3;
        Uart.write(bmOk ? Magic.bytes("  PASS\n") : Magic.bytes("  FAIL (doesImplement bitmap broken?)\n"));
    }

    static void run()
    {
        Uart.write(Magic.bytes("hello from joe-ng\n"));     // putc turns \n into \r\n
        Uart.write(Magic.bytes("core "));                 // the clock we calibrated the baud to
        printDec(Uart.coreHz / 1000000);                  // MHz (0 = mailbox gave no answer)
        Uart.write(Magic.bytes("MHz  arm "));             // the ARM clock after asking for its maximum
        printDec(Uart.armHz / 1000000);
        Uart.write(Magic.bytes("MHz\n"));
        printBuildId();
        VMScheduler.flightBoot();                         // what the previous boot was doing, if RAM kept it

        // The identity-mapped MMU went on in boot(), before anything ran (see there): RAM Normal cacheable, MMIO
        // Device; every secondary core enables it too (see secondaryMain).
        Uart.write(Magic.bytes("mmu on\n"));
        WriteBarrier.init();                              // S7-2: the log bitmap is raw RAM; start it empty

        if (BOOTSTRAP_PROBE)                              // M8 full-bootstrap probe (off by default)
        {
            bootstrapProbe();
        }

        // TEMP (WiFi iteration): skip SMP + the whole demo suite and go straight to WiFi, for fast flash
        // cycles. static-final so the demos are dead-code-eliminated (smaller/faster image). Unlike the old
        // wifi-only path, IRQ-driven RX needs a scheduler, so stand up a MINIMAL one (task 0 only, no demo
        // tasks) before bringUp. Set WIFI_ONLY false to restore the full boot before merging to main.
        if (WIFI_ONLY)
        {
            if (WIFI_ENABLED && net.Link.present())
            {
                startWifiScheduler();                      // task table + switch vectors + timer + IRQs
                net.Link.up(true);
            }
            else
            {
                Uart.write(Magic.bytes("(wifi-only: no network link -> skipped)\n"));
            }
            return;
        }

        // OS networking service: if the manifest program needs the network (net=1) and the board has its link,
        // bring it UP (the board's join, then DHCP + ARP, publishing net.Ip) as an OS service BEFORE the
        // launch -- so a program's java.net.Socket finds an established link. Connectivity only, no demo.
        if (manifestNet() && net.Link.present())          // the board's link (Pi WiFi; virt virtio-net)
        {
            startWifiScheduler();                          // scheduler + IRQs (IRQ-driven RX + blocking sockets)
            net.Link.up(false);
        }

        // A launched program may spawn threads (Thread.start / Object.wait / Thread.join), which need the
        // switch machinery + timer. The WiFi path already started it; otherwise stand up the minimal
        // scheduler (task 0 + vectors + timer, no demo tasks) before the launch so threaded mains work.
        if (taskSp == null)
        {
            startWifiScheduler();
        }

        // SMP: release cores 1-3 and put them on the SHARED run queue before the program starts, so a
        // launched main()'s threads are scheduled across all four A72s rather than time-slicing core 0.
        // (Ahead of launchInit, unlike the demo suite's own SMP phases below, which the launch never reaches.)
        VMScheduler.startIdle0();                          // core 0 idles like the others when nothing is ready
        if (launchSmp())
        {
            VMScheduler.bringUpSecondaries();
            VMScheduler.startSmpScheduling();
        }

        // OS-like program launch: /etc/init (RAMFS) names the main() program this image runs. If present,
        // run it and stop -- the image behaves like a JVM running one application, not a demo script. Falls
        // through to the demo suite when no manifest is present (transitional).
        if (launchInit())
        {
            return;
        }

        // Self-hosting generation counter (M5.5d demo): a scratch SD sector survives across reboots,
        // so each time joe-ng reproduces + persists itself and reboots into the image it wrote, this
        // climbs -- visible proof the metal-written image is what booted, not the seed's.
        int gen = -1;
        if (board.Block.init() == 0)
        {
            gen = SelfBuild.readGeneration();
            Uart.write(Magic.bytes("generation "));
            printDec(gen);
            Uart.putc(0x0A);
        }

        // SMP: release cores 1-3 from the armstub spin table; each reports in and then waits for GO.
        smpDemo = 1;                                       // ... and runs the two set pieces below before scheduling
        VMScheduler.bringUpSecondaries();
        // Per-core scheduling: all four cores pull jobs from a shared run queue, coordinated by a real
        // hardware spinlock (LDAXR/STLXR, working now that the MMU maps RAM cacheable/coherent). Each
        // each digit is one core taking one job under the hardware spinlock (LDAXR/STLXR, working now
        // that RAM is cacheable/coherent). The lock guarantees no job is taken twice; the per-core tally
        // printed after shows the 24 jobs were shared across the four A72s.
        Uart.write(Magic.bytes("smp jobs (digit = core that ran it): "));
        Address.fromLong(CORE_FLAGS).store(1L);                        // GO
        Magic.dsb();
        VMScheduler.smpWork(0);                                        // the primary is core 0
        // let stragglers on the other cores finish the last few jobs before we move on
        long q = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() / 20L;
        while (Magic.readCNTPCT_EL0() < q)
        {
        }
        Uart.write(Magic.bytes("\njobs/core: "));
        int jc = 0;
        while (jc < 4)
        {
            Uart.putc((byte) 0x63);                        // 'c'
            Uart.putc((byte) (0x30 + jc));
            Uart.putc((byte) 0x3D);                        // '='
            printDec((int) Address.fromLong(CORE_FLAGS).plus(0x40L + jc * 8L).loadLong());
            Uart.putc((byte) 0x20);
            jc = jc + 1;
        }
        Uart.putc(0x0A);

        // Per-core preemptive scheduling: each secondary brings up its OWN (banked) GIC PPI 30 + CNTP timer,
        // then round-robins TWO tasks under its own timer -- core c alternates task 0 (char 'A'+2c) and task 1
        // ('A'+2c+1) in pcSchedule (a real context switch, reusing the M7 switch stub). So cores 1-3 print
        // C/D, E/F, G/H interleaved -- every char appearing proves each core preempts between its own tasks.
        // Runs ~0.5 s; ticks/core then confirms each core's timer fired. Needs armstub8-joe.bin (group-1
        // PPIs); QEMU won't deliver to secondaries, so each core runs only task 0 (C/E/G) and ticks stay 0.
        VMScheduler.pcSetup();
        Uart.write(Magic.bytes("per-core tasks (cores 1-3, 2 tasks each, ~0.5s): "));
        pcGo2 = 1;                                          // release the secondaries into pcCoreMain
        Magic.dsb();
        long pw = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() / 2L;
        while (Magic.readCNTPCT_EL0() < pw)
        {
        }
        pcStop = 1;                                         // stop them
        Magic.dsb();
        long pw2 = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() / 20L;
        while (Magic.readCNTPCT_EL0() < pw2)
        {
        }
        Uart.putc(0x0A);
        Uart.write(Magic.bytes("ticks/core: "));
        int pi = 1;
        while (pi < 4)
        {
            Uart.putc((byte) 0x63);
            Uart.putc((byte) (0x30 + pi));
            Uart.putc((byte) 0x3D);
            printDec((int) pcTicks[pi]);
            Uart.putc((byte) 0x20);
            pi = pi + 1;
        }
        Uart.putc(0x0A);

        // M7: scheduling on the GIC-400 tick, exercising every task state. taskA prints 'A' then
        // yield()s (cooperative SVC switch -- shows in QEMU too); taskB (producer) prints 'B', posts
        // semaphore 0, then VMScheduler.sleep(40ms) (SLEEPING); taskC (consumer) blocks on semaphore 0 (BLOCKED)
        // and prints 'C' only when B posts it -- so every 'B' is followed by a 'C'. The boot flow is
        // task 0, printing '.' and yield()ing. The ~10 ms timer also preempts on real HW. Bounded,
        // then re-mask so the self-build fixpoint below runs undisturbed.
        Uart.write(Magic.bytes("sched (.=main A=yield B=post->C blocked): "));
        startScheduler();

        long t0 = Magic.readCNTPCT_EL0();
        while (Magic.readCNTPCT_EL0() < t0 + Magic.readCNTFRQ_EL0() / 4L)   // ~250 ms
        {
            Uart.putc(0x2E);                   // '.' from the boot flow (task 0)
            VMScheduler.schedPause();
            VMScheduler.taskYield();                           // cooperatively hand the CPU to the next ready task
        }
        stopTimerTick();                       // disable timer + mask IRQs (freezes the other tasks)
        Uart.write(Magic.bytes("\nsched: "));
        printDec((int) ticks);
        Uart.write(Magic.bytes(" preemptions\n"));

        // (The interactive Console-device shell phase was removed — it needed keyboard input over the
        // UART and just idled the boot for 4 s in non-interactive runs. The scheduler/Console code stays;
        // the philosophers phase below re-arms the timer and resets the task table for its own run.)

        Cell c = new Cell(0x6A);           // 'j', set by the constructor (putfield)
        c.inc();                           // virtual dispatch through the TIB vtable -> 'k'
        Uart.putc(c.get());                // virtual dispatch: read the field back
        Uart.putc(0x0A);                   // newline

        byte[] a = new byte[3];            // runtime heap array (newarray/bastore)
        a[0] = 0x41;
        a[1] = 0x42;
        a[2] = 0x0A;   // "AB\n"
        Uart.write(a);

        Counter.bump();                    // static field in the image statics area
        Counter.bump();
        Counter.bump();
        Uart.putc(0x30 + Counter.get());   // '3'  (getstatic/putstatic)
        Uart.putc(0x0A);

        Uart.putc(Config.mark);            // '7' — set by Config's <clinit> at boot
        Uart.putc(0x0A);

        // class hierarchy: virtual dispatch on the static supertype hits the override
        Animal dog = new Dog();
        Uart.putc(dog.sound());            // 'W' — Dog overrides Animal.sound (same vtable slot)
        Animal animal = new Animal();
        Uart.putc(animal.sound());         // '?' — base implementation
        Uart.putc(0x0A);

        // instanceof / checkcast (subclass walk over the Type chain)
        Uart.putc(dog instanceof Dog ? 0x59 : 0x4E);       // 'Y' — a Dog is a Dog
        Uart.putc(animal instanceof Dog ? 0x59 : 0x4E);    // 'N' — an Animal is not a Dog
        Dog cast = (Dog) dog;                              // checkcast succeeds
        Uart.putc(cast.sound());                           // 'W'
        Uart.putc(0x0A);

        // interface dispatch via itables (invokeinterface)
        Speaker s1 = new Robot();
        Speaker s2 = new Phone();
        Uart.putc(s1.speak());                             // 'R'
        Uart.putc(s2.speak());                             // 'P'
        Uart.putc(0x0A);

        // exceptions: throw and catch by type in the same method
        try
        {
            throw new MyExc();
        }
        catch (MyExc e)
        {
            Uart.putc(0x45);                               // 'E' — caught
        }
        Uart.putc(0x0A);

        // cross-method: thrower() throws, catcher() (its caller) catches
        catcher();                                         // -> 'U'
        Uart.putc(0x0A);

        // GC: allocate garbage, collect, then show a freed block is reused
        gcGarbage();
        Magic.gc();
        Cell fresh = new Cell(0x2A);                       // should come from the free list
        Uart.putc(Heap.lastFromFreeList != 0 ? 0x52 : 0x4E); // 'R' reused / 'N' fresh bump
        Uart.putc(0x0A);

        // M4: parse+compile+run a class embedded only as raw bytes, on the metal
        Uart.putc(Loader.loadGuest());                     // '*' from Guest.answer(), JIT'd at runtime
        Uart.putc(Loader.loadMath());                      // 'M' from java.base java.lang.Math.max(0x4D,0x21)
        Uart.putc(0x0A);

        // The HAND-BUILT loader worlds (each of these resets the loader to a few raw blobs) all run here, BEFORE
        // the first launchMain brings the runtime world up. A reset after that would leave image-adopted statics
        // holding objects whose code the reset discarded, and re-run their <clinit> in the new world -- OpenJDK
        // never resets the boot loader, and a baked-Locale init guard made the suite crash at exactly that.

        // Experiment: compile + run methods from a REAL, unmodified java.base class (java/lang/Integer).
        // First two pure methods (should just work), then a full-class load to see where the reach ends.
        Uart.write(Magic.bytes("real java.base (unmodified java/lang/Integer):\n"));
        Uart.write(Magic.bytes("  bitCount(0x0F0F0F0F)="));
        printDec(Loader.intBitCount(0x0F0F0F0F));                 // expect 16
        Uart.write(Magic.bytes("  reverse(0x00000001)="));
        printHex(Loader.intReverse(1) & 0xFFFFFFFFL);            // expect 0x80000000
        Uart.putc(0x0A);
        Uart.write(Magic.bytes("  dependency+native surface of java/lang/Integer:\n"));
        Loader.loadIntegerFull();                                // static scan: classes Integer calls into

        // Real-java.base probe: compile + run a battery of UNMODIFIED OpenJDK numeric methods (Integer/Long/
        // Math), each in isolation (transitively pulling same-class callees), checked against JDK-known
        // results. Pure/leaf methods that touch no static state -- the frontier of "real java.base on metal".
        Uart.write(Magic.bytes("real java.base numeric probe (unmodified Integer/Long/Math):\n"));
        long ib = integerBytes;
        int il = (int) integerLen;
        probeShow(Magic.bytes("Integer.bitCount(0xF0F0F0F0)"),        Loader.probeStatic(ib, il, Magic.bytes("bitCount"),              Magic.bytes("(I)I"),  0xF0F0F0F0L, 0L), 16);
        probeShow(Magic.bytes("Integer.numberOfLeadingZeros(1)"),     Loader.probeStatic(ib, il, Magic.bytes("numberOfLeadingZeros"),  Magic.bytes("(I)I"),  1L, 0L), 31);
        probeShow(Magic.bytes("Integer.numberOfTrailingZeros(0x10000)"), Loader.probeStatic(ib, il, Magic.bytes("numberOfTrailingZeros"), Magic.bytes("(I)I"), 0x10000L, 0L), 16);
        probeShow(Magic.bytes("Integer.reverseBytes(0x12345678)"),    Loader.probeStatic(ib, il, Magic.bytes("reverseBytes"),          Magic.bytes("(I)I"),  0x12345678L, 0L), 0x78563412);
        probeShow(Magic.bytes("Integer.reverse(1)"),                  Loader.probeStatic(ib, il, Magic.bytes("reverse"),               Magic.bytes("(I)I"),  1L, 0L), 0x80000000);
        probeShow(Magic.bytes("Integer.highestOneBit(100)"),          Loader.probeStatic(ib, il, Magic.bytes("highestOneBit"),         Magic.bytes("(I)I"),  100L, 0L), 64);
        probeShow(Magic.bytes("Integer.signum(-5)"),                  Loader.probeStatic(ib, il, Magic.bytes("signum"),                Magic.bytes("(I)I"),  -5L, 0L), -1);
        probeShow(Magic.bytes("Integer.rotateLeft(1,4)"),             Loader.probeStatic(ib, il, Magic.bytes("rotateLeft"),            Magic.bytes("(II)I"), 1L, 4L), 16);
        probeShow(Magic.bytes("Integer.compare(3,7)"),                Loader.probeStatic(ib, il, Magic.bytes("compare"),               Magic.bytes("(II)I"), 3L, 7L), -1);
        probeShow(Magic.bytes("Long.bitCount(0xFF)"),                 Loader.probeStatic(longBytes, (int) longLen, Magic.bytes("bitCount"), Magic.bytes("(J)I"), 0xFFL, 0L), 8);
        probeShow(Magic.bytes("Math.abs(-42)"),                       Loader.probeStatic(mathBytes, (int) mathLen, Magic.bytes("abs"),      Magic.bytes("(I)I"), -42L, 0L), 42);

        // Close the dep/native wall: run the UNMODIFIED JDK Integer.parseInt(String,int) end-to-end, against
        // a mini dep surface (Character.digit + NumberFormatException hierarchy) -- real String parsing on metal.
        Uart.write(Magic.bytes("real Integer.parseInt (unmodified JDK + mini deps):\n"));
        Loader.loadParseInt();
        parseShow(Magic.bytes("0"), 0);
        parseShow(Magic.bytes("42"), 42);
        parseShow(Magic.bytes("-7"), -7);
        parseShow(Magic.bytes("12345"), 12345);
        parseShow(Magic.bytes("1000000"), 1000000);
        parseShow(Magic.bytes("2147483647"), 2147483647);
        parseShow(Magic.bytes("-2147483648"), -2147483648);

        // M4 capstone: demand-load and RUN a whole program. demo/DiningPhilosophers is embedded only as
        // raw bytes; loadAndRun parses it, pulls java/lang/Thread, java/lang/Runnable,
        // java/util/concurrent/Semaphore and demo/Philosopher from the embedded mini java.base (classDir)
        // as it references them (logged "  load <class>"), JITs them, and runs main -- which spawns five
        // philosopher tasks. We JIT + spawn with IRQs still masked, then re-arm the scheduler so its own
        // timer preempts them: they think/eat/contend for fork semaphores for ~2 s. Deadlock is avoided by
        // fork ordering. Then stop the tick so the self-build fixpoint below runs undisturbed.
        Uart.write(Magic.bytes("dining philosophers (demand-loaded from embedded java.base):\n"));
        installSchedVectors();                             // rebuild the switch stubs (the GC demo freed them)
        resetTaskTable();                                  // fresh scheduler table: just task 0 (the boot flow)
        Loader.launchMain(Magic.bytes("demo/DiningPhilosophers"), Magic.bytes(""));                               // JIT + spawn the philosopher tasks (IRQs masked)
        Magic.writeCNTP_TVAL_EL0(timerReload);
        Magic.writeCNTP_CTL_EL0(1);
        Magic.enableIrq();                                 // preemption starts; the philosopher tasks run now
        long d0 = Magic.readCNTPCT_EL0();
        while (Magic.readCNTPCT_EL0() < d0 + Magic.readCNTFRQ_EL0() * 2L)   // ~2 s window
        {
            VMScheduler.schedPause();
            VMScheduler.taskYield();                                   // let the philosophers run; we're task 0
        }
        stopTimerTick();
        Uart.putc(0x0A);

        prioDemo();
        Loader.launchMain(Magic.bytes("demo/PipDemo"), Magic.bytes(""));
        smpThreadsDemo();

        // Philosophers (the one demo with persistent scheduler tasks on the heap) is done; from here on it is
        // safe to reclaim the demand-load heap between batches so it stays within the A64 bl reach.
        Loader.armHeapReclaim();

        // M-B slice 1: invokedynamic string concat. demo/ConcatDemo uses "a"+b, which javac lowers to
        // invokedynamic StringConcatFactory.makeConcatWithConstants. The metal JIT intrinsifies it into a
        // byte[] build wrapped in a mini java/lang/String (demand-loaded from classDir), then prints it.
        Uart.write(Magic.bytes("invokedynamic string concat (demand-loaded):\n"));
        Loader.launchMain(Magic.bytes("demo/ConcatDemo"), Magic.bytes(""));

        // M-B slice 1c: invokedynamic lambdas. demo/LambdaDemo's () -> ... sites lower to
        // invokedynamic LambdaMetafactory.metafactory; the metal JIT synthesises a lambda class per site
        // (captured fields + an itable thunk into the lambda body), so r.run() dispatches into the body.
        Uart.write(Magic.bytes("invokedynamic lambdas (demand-loaded):\n"));
        Loader.launchMain(Magic.bytes("demo/LambdaDemo"), Magic.bytes(""));

        // Float/double support: a demand-loaded class doing float+double arithmetic, conversions, compare.
        Uart.write(Magic.bytes("float/double (demand-loaded):\n"));
        Loader.launchMain(Magic.bytes("demo/FloatDemo"), Magic.bytes(""));

        // Provided java.base natives: a demand-loaded class calls real java.lang native methods (no
        // bytecode) that the loader wires to VM helpers.
        Uart.write(Magic.bytes("java.base natives (demand-loaded):\n"));
        Loader.launchMain(Magic.bytes("demo/NativeDemo"), Magic.bytes(""));

        // Real-shaped String + StringBuilder: build a string with an append-chain, then call String
        // methods on it (length/charAt/equals/hashCode). String literals are now real String objects.
        Uart.write(Magic.bytes("String + StringBuilder (demand-loaded):\n"));
        Loader.launchMain(Magic.bytes("demo/StrDemo"), Magic.bytes(""));

        // Implicit (JVM-synthesised) exceptions: the JIT emits null/bounds checks that throw a real mini
        // exception object; catch clauses catch it (main-local and via cross-method unwind).
        Uart.write(Magic.bytes("implicit exceptions (demand-loaded):\n"));
        Loader.launchMain(Magic.bytes("demo/ExcDemo"), Magic.bytes(""));

        // Mini collections: a real-shaped java/util/ArrayList (Object[] + grow via arraycopy).
        Uart.write(Magic.bytes("java/util/ArrayList (demand-loaded):\n"));
        Loader.launchMain(Magic.bytes("demo/ListDemo"), Magic.bytes(""));

        // java/util/HashMap: String keys hashed/compared via their real hashCode/equals, dispatched
        // through the mini java/lang/Object root's vtable slots.
        Uart.write(Magic.bytes("java/util/HashMap (demand-loaded):\n"));
        Loader.launchMain(Magic.bytes("demo/MapDemo"), Magic.bytes(""));

        // Interface DISPATCH, including java/lang/Object's public methods called through an INTERFACE-typed
        // receiver. javac emits those as an invokeinterface owned by the INTERFACE (JVMS 5.4.3.4), and no
        // Object method has an itable slot -- so the directory walk used to call a REAL interface method and
        // return a plausible, stable, wrong value. Each arm is compared against the Object-typed path.
        Uart.write(Magic.bytes("interface defaults + Object methods through an interface:\n"));
        Loader.launchMain(Magic.bytes("demo/DefaultIfaceDemo"), Magic.bytes(""));

        // A lambda built while the operand stack is DEEP (past OP_MAX), so its captures come from frame
        // memory rather than registers. lowerLambda refused that mode outright until now, which is what
        // stopped the console launcher inside ClasspathScannerLoader.
        Uart.write(Magic.bytes("lambda in a deep-stack method:\n"));
        Loader.launchMain(Magic.bytes("demo/DeepLambdaDemo"), Magic.bytes(""));

        // java.util.logging: NOT java.base -- it lives in the java.logging module, so these classes were
        // absent from the image entirely until joe-ng provided them. Libraries report real trouble through
        // this and then carry on, so WARNING and above are written rather than dropped.
        Uart.write(Magic.bytes("java.util.logging (provided; java.logging is not in the image):\n"));
        Loader.launchMain(Magic.bytes("demo/LoggingDemo"), Magic.bytes(""));

        // Reachable loadAll: load the real Integer through the NORMAL closure path (not isolated compile) and
        // run parseInt -- loadAll now compiles only the methods the entry reaches, so real Integer's
        // unreachable methods (toString/format) don't drag in unbuilt deps.
        Uart.write(Magic.bytes("real Integer via reachable loadAll:\n"));
        Loader.launchMain(Magic.bytes("demo/ParseAllDemo"), Magic.bytes(""));

        // Real Integer.toString: the produce-a-String direction -- real toString builds its result via
        // DecimalDigits + the real byte[]+coder String constructor.
        Uart.write(Magic.bytes("real Integer.toString (unmodified JDK + mini deps):\n"));
        Loader.launchMain(Magic.bytes("demo/ToStringDemo"), Magic.bytes(""));

        // Real Integer.toHexString (formatUnsignedInt + the loader-seeded Integer.digits) and Long.toString
        // (the DecimalDigits long overloads).
        Uart.write(Magic.bytes("real Integer.toHexString + Long.toString (unmodified JDK):\n"));
        Loader.launchMain(Magic.bytes("demo/HexLongDemo"), Magic.bytes(""));

        // Real Long.parseLong + Long.toHexString.
        Uart.write(Magic.bytes("real Long.parseLong + Long.toHexString (unmodified JDK):\n"));
        Loader.launchMain(Magic.bytes("demo/LongMoreDemo"), Magic.bytes(""));

        // Real integer Math: floorDiv/floorMod (pure) + addExact (real ArithmeticException on overflow).
        Uart.write(Magic.bytes("real Math floorDiv/floorMod/addExact (unmodified JDK):\n"));
        Loader.launchMain(Magic.bytes("demo/MathIntDemo"), Magic.bytes(""));

        // More arguments than there are argument registers: x0..x14 by value, x15 a pointer to the rest.
        Uart.write(Magic.bytes("more args than argument registers (static, instance, and a wide one):\n"));
        Loader.launchMain(Magic.bytes("demo/ManyArgsDemo"), Magic.bytes(""));

        // Real java.util.Objects: equals/hashCode via the Object root's vtable, requireNonNull's NPE.
        Uart.write(Magic.bytes("real java.util.Objects (unmodified JDK):\n"));
        Loader.launchMain(Magic.bytes("demo/ObjectsDemo"), Magic.bytes(""));

        // Real java.util.Arrays: fill/equals/binarySearch on int[].
        Uart.write(Magic.bytes("real java.util.Arrays (unmodified JDK):\n"));
        Loader.launchMain(Magic.bytes("demo/ArraysDemo"), Magic.bytes(""));

        // Magic.load32 returns a CANONICAL int. The first three arms change with the lowering; the rest
        // could not, which is what made the fix safe across 79 board-facing call sites.
        Uart.write(Magic.bytes("raw 32-bit loads are signed (Magic.load32):\n"));
        Loader.launchMain(Magic.bytes("demo/RawLoadDemo"), Magic.bytes(""));

        // multianewarray (JVMS 6.5) -- the last opcode a class file may legally contain that would not
        // compile. The short[a][b][] arm is the one with teeth: dimensions FEWER than the type's rank.
        Uart.write(Magic.bytes("multianewarray (JVMS 6.5):\n"));
        Loader.launchMain(Magic.bytes("demo/MultiArrayDemo"), Magic.bytes(""));

        // The opcodes the JIT could not compile: wide, dup2_x2, frem/drem. Each arm is ordinary Java that
        // javac emits; the 1e18-over-3.0 arm is the one that fails a cheap-but-inexact remainder.
        Uart.write(Magic.bytes("previously-unsupported opcodes (wide / dup2_x2 / frem / drem):\n"));
        Loader.launchMain(Magic.bytes("demo/OpcodeDemo"), Magic.bytes(""));
        // ACC_SYNCHRONIZED on a METHOD (JVMS 2.11.10). The race arms are the ones with teeth: with the
        // monitor disabled the instance race loses 15 of 20 updates and the MIXED race (a static
        // synchronized method against a synchronized(Foo.class) block on one counter) loses 9 of 20.
        //
        // WIRED IN DELIBERATELY, THOUGH THE SUITE DOES NOT PASS ON QEMU -- and what that costs is measured
        // rather than guessed. The suite dies at demo/PipDemo's `high.join()` with a Thread whose Type reads
        // as garbage; a control from this SAME tree with the monitor codegen ENTIRELY DISABLED fails
        // identically, and so does one with this launch removed, while HEAD passes. So it is neither the
        // codegen nor this demo: it is the layout/closure shift of the change's mere presence, the
        // sensitivity this file records as having cost boots twice. Hiding the demo would buy nothing
        // (measured) and would cost the Pi gate, so it stays and the Pi decides.
        Uart.write(Magic.bytes("synchronized methods (JVMS 2.11.10):\n"));
        Loader.launchMain(Magic.bytes("demo/SyncMethodDemo"), Magic.bytes(""));

        // newarray/anewarray with a negative length: NegativeArraySizeException (JVMS 6.5). The last arm is
        // the one with teeth -- an unchecked negative length is a BOUNDS-CHECK BYPASS, not a missing throw,
        // because the length is stored sign-extended and compared UNSIGNED.
        Uart.write(Magic.bytes("negative array length (JVMS 6.5):\n"));
        Loader.launchMain(Magic.bytes("demo/NegArrayDemo"), Magic.bytes(""));

        // Real Integer.valueOf autoboxing: boxed Integer keys in a HashMap (real hashCode/equals dispatch).
        Uart.write(Magic.bytes("real Integer.valueOf boxing via HashMap (unmodified JDK):\n"));
        Loader.launchMain(Magic.bytes("demo/BoxingDemo"), Magic.bytes(""));

        // String indexOf/substring on the real-shaped mini String.
        Uart.write(Magic.bytes("String indexOf/substring (demand-loaded):\n"));
        Loader.launchMain(Magic.bytes("demo/StrOpsDemo"), Magic.bytes(""));

        // M3: java.io -- the stock FileInputStream, its natives Java over the VM's tree (MetalRamfs).
        Uart.write(Magic.bytes("java.io FileInputStream (the VM's tree):\n"));
        Loader.launchMain(Magic.bytes("demo/FileDemo"), Magic.bytes(""));

        // M4: Thread identity (currentThread/getName) + Class reflection (getName/isInstance/...).
        Uart.write(Magic.bytes("Thread + Class reflection (M4):\n"));
        Loader.launchMain(Magic.bytes("demo/ReflectDemo"), Magic.bytes(""));

        // Thread whose Runnable is a LAMBDA (plain, capturing, and created in a reflectively-reached body) --
        // every other thread demo passes a named class, so the synthesised-itable shape was never exercised.
        Uart.write(Magic.bytes("Thread on a lambda Runnable:\n"));
        Loader.launchMain(Magic.bytes("demo/LambdaThreadDemo"), Magic.bytes(""));

        // Overloads under getDeclaredMethods: same name, different descriptors -- name alone identifies neither.
        Uart.write(Magic.bytes("overloaded methods under getDeclaredMethods:\n"));
        Loader.launchMain(Magic.bytes("demo/OverloadReflectDemo"), Magic.bytes(""));

        // Late link resolution: a method reached only through Method.invoke calls a class RTA never pulled.
        Uart.write(Magic.bytes("reflective call into an unpulled class (late link resolution):\n"));
        Loader.launchMain(Magic.bytes("demo/ReflectRtaDemo"), Magic.bytes(""));

        // Class literals for arrays and primitives: `String[].class` and `int.class` produce real mirrors.
        Uart.write(Magic.bytes("array + primitive class literals:\n"));
        Loader.launchMain(Magic.bytes("demo/ClassLitDemo"), Magic.bytes(""));

        // The real-program milestone: ordinary stock-Java WordCount from main(String[]) -- must match
        // the host JDK's output byte-for-byte on the same input file.
        Uart.write(Magic.bytes("WordCount (a real Java program, main(String[])):\n"));
        Loader.launchMain(Magic.bytes("demo/WordCount"), Magic.bytes("/data/sample.txt 3"));

        // The charset closure: stock new String(byte[]) + getBytes() via the UTF-8 fast path.
        Uart.write(Magic.bytes("charset: new String(byte[]) / getBytes() (stock, UTF-8 fast path):\n"));
        Loader.launchMain(Magic.bytes("demo/CharsetDemo"), Magic.bytes(""));

        // java.security.MessageDigest, the stock JCA and SUN provider: known-answer vectors plus the two
        // arms that DISCRIMINATE (byte-at-a-time streaming across the block and length-field boundaries,
        // and a clone that must DEEP-copy its engine). PI-GATED here because a wrong digest is a stable,
        // right-length, silent wrong answer.
        Uart.write(Magic.bytes("MessageDigest (stock JCA, SUN provider):\n"));
        Loader.launchMain(Magic.bytes("demo/DigestDemo"), Magic.bytes(""));

        // What the BOARD has, before any demo asks for it -- one line, so a log says whether this machine
        // can seed a SecureRandom at all. The probe is read-only and degrades to "absent" under QEMU.
        Magic.call0(entropyReportAddr);                   // the board platform's entropyReport()

        // java.security.SecureRandom, the stock JCA and SUN provider: a KNOWN-ANSWER SHA1PRNG stream (a DRBG's
        // output always looks correct, so nothing weaker is a test), two self-seeded instances that must
        // differ, and a read-only probe of the BCM2711 hardware RNG -- which is measurably absent under QEMU,
        // so what a real Pi answers is the thing this line exists to report.
        Uart.write(Magic.bytes("SecureRandom (stock JCA, SUN provider):\n"));
        Loader.launchMain(Magic.bytes("demo/SecureRandomDemo"), Magic.bytes(""));

        // The GC milestone: churn far beyond the arena size -- completes only if allocation pressure
        // triggers collections (Heap.alloc -> Magic.gc) and the freed blocks are reused.
        Uart.write(Magic.bytes("GC under allocation pressure (churn >> heap):\n"));
        Loader.launchMain(Magic.bytes("demo/GcDemo"), Magic.bytes(""));
        Loader.printCodeArena();                           // code-arena rewind evidence: cur far below high

        // The long-running-program milestone: a Lisp interpreter whose churn forces collections
        // mid-computation -- every evaluation afterwards must still be correct.
        Uart.write(Magic.bytes("Lisp interpreter (long-running, stock java.base):\n"));
        Loader.launchMain(Magic.bytes("demo/LispDemo"), Magic.bytes("/data/prog.lisp 600"));

        // The runs above JIT-compiled framed methods and registered their frames.
        // Prove VM.unwind can now size a JIT'd frame: pick a real registered entry
        // and check frameSizeAt finds it in range and rejects a PC just past it.
        Uart.putc(jitUnwindReady() ? 0x46 : 0x6E);         // 'F' frame found / 'n' not
        Uart.putc(0x0A);

        // WiFi (CYW43455) bring-up -- the real-hardware finale, after the full feature showcase above.
        // IRQ-driven RX needs the context-switch machinery + a live timer + IRQs, all of which the demo tail
        // tore down (stopTimerTick after the philosophers; the GC/JIT churn also freed the switch stubs). So
        // re-arm a MINIMAL scheduler -- just task 0 (this boot flow), no A/B/C demo tasks -- and turn IRQs
        // back on, so the WiFi task can block in semWaitTimeout and be woken by the SDIO card interrupt (SPI
        // 158) instead of busy-polling. Guarded by the non-final WIFI_ENABLED flag (so the writer still
        // compiles the subsystem in) and by whether the board has its link (net.Link.present: the Pi's answer
        // is real silicon -- QEMU raspi4b has no CYW43, its 0xFE300000 is the SD card; virt's is a virtio-net card).
        if (WIFI_ENABLED && net.Link.present())
        {
            installSchedVectors();                         // rebuild the switch stubs the GC/JIT demos freed
            resetTaskTable();                              // fresh table: only task 0 -- no demo tasks to spew
            Magic.writeCNTP_TVAL_EL0(timerReload);
            Magic.writeCNTP_CTL_EL0(1);                    // re-arm the periodic timer tick
            Magic.enableIrq();                             // IRQs on: SDIO SPI 158 + timer deadline wakes
            net.Link.up(true);                             // the Pi's link: join, DHCP, then its HTTP demo
            stopTimerTick();                               // WiFi done: disable the timer + mask IRQs before parking
        }

        // --- M5 self-build / fixpoint / SD-persist RETIRED. The deprecated metal-writer verification +
        //     image-reproduction engine moved verbatim to vm/SelfBuild.java (kept as reference, like EmitBoot);
        //     the host writer.BuildRuntimeImage is the source of truth. SELF_BUILD is permanently false, so
        //     SelfBuild.demo never runs -- flip it only to exercise the retired self-hosting path by hand. ---
        if (SELF_BUILD)
        {
            SelfBuild.demo(gen);
        }
        else
        {
            Uart.write(Magic.bytes("(self-build retired; host writer only)\n"));
        }
    }

    /** Scan the class table for the name at [nameAddr,nameLen); return its class bytes address, or 0. */
    /** Locate a class's raw bytes by name via BINARY SEARCH over the name-sorted directory (entries are 32B
     *  {nameAddr, nameLen, bytesAddr, bytesLen}). The whole stock java.base is embedded, so this must scale. */
    static Address findClass(Address nameAddr, long nameLen)   // package-private: also used by SelfBuild.classTableReady
    {
        long lo = 0L;
        long hi = classCount - 1L;
        while (lo <= hi)
        {
            long mid = (lo + hi) >> 1;
            Address e = Address.fromLong(classDir + mid * 32L);
            int cmp = nameCompare(e.loadAddress(), e.plus(8L).loadLong(), nameAddr, nameLen);
            if (cmp == 0)
            {
                return e.plus(16L).loadAddress();          // bytesAddr
            }
            if (cmp < 0)
            {
                lo = mid + 1L;                         // entry name < target -> search right
            }
            else
            {
                hi = mid - 1L;
            }
        }
        return Address.zero();
    }

    /** Byte-lexicographic compare of class name {@code a} vs {@code b} (ASCII; matches the host String sort). */
    private static int nameCompare(Address aAddr, long aLen, Address bAddr, long bLen)
    {
        long n = aLen < bLen ? aLen : bLen;
        long i = 0L;
        while (i < n)
        {
            int d = (aAddr.plus(i).loadUnsignedByte() & 0xFF) - (bAddr.plus(i).loadUnsignedByte() & 0xFF);
            if (d != 0)
            {
                return d;
            }
            i = i + 1L;
        }
        return (int) (aLen - bLen);
    }

    /** Class-directory lookup for the on-metal {@link Loader}: bytes address for [namePtr,len), or 0. The
     *  writer-baked directory answers first; a class it doesn't hold falls through to the classpath jar
     *  ({@code /etc/init}'s {@code classpath=}), so jar classes resolve everywhere embedded ones do. */
    static Address dirBytes(Address namePtr, long len)
    {
        Address b = findClass(namePtr, len);
        if (b.isZero())
        {
            b = Address.fromLong(JarFs.classBytes(namePtr.toLong(), len));
        }
        return b;
    }

    /** Companion to {@link #dirBytes}: the embedded class's byte length for [namePtr,len), or 0. */
    static long dirLen(Address namePtr, long len)
    {
        long i = 0L;
        while (i < classCount)
        {
            Address e = Address.fromLong(classDir + i * 32L);
            if (e.plus(8L).loadLong() == len && bytesEqual(e.loadAddress(), namePtr, len))
            {
                return e.plus(24L).loadLong();
            }
            i = i + 1L;
        }
        return JarFs.classLen(namePtr.toLong(), len);           // not embedded: the classpath jar may still hold it
    }

    /** Whether {@code len} bytes at {@code a} equal those at {@code b}. */
    private static boolean bytesEqual(Address a, Address b, long len)
    {
        long i = 0L;
        while (i < len)
        {
            if (a.plus(i).loadUnsignedByte() != b.plus(i).loadUnsignedByte())
            {
                return false;
            }
            i = i + 1L;
        }
        return true;
    }

    /** True if frameSizeAt resolves a real JIT'd frame but not a PC outside it. */
    private static boolean jitUnwindReady()
    {
        if (jitFrameCount == 0L)
        {
            return false;                                  // no framed JIT'd method ran
        }
        // The LAST entry: code buffers allocate in ascending order, so no frame is ever registered past
        // its end — the "just past" negative check can't collide with a NEIGHBORING method that happens
        // to share the same frame size (probing the FIRST entry did, and the answer flipped with layout).
        Address e = jitFrameTable.plus((jitFrameCount - 1L) * 24L);
        Address start = e.loadAddress();
        Address end = e.plus(8L).loadAddress();
        long size = e.plus(16L).loadLong();
        return frameSizeAt(start) == size                                     // inside -> its frame size
               && frameSizeAt(end) != size;                                  // just past the end -> not this frame
    }

    /** Allocate objects that become unreachable, giving the collector something to reclaim. */
    private static void gcGarbage()
    {
        int i = 0;
        while (i < 8)
        {
            Cell junk = new Cell(i);                       // dead as soon as the next iteration overwrites it
            i = i + 1;
        }
    }

    private static void thrower()
    {
        throw new MyExc();
    }

    private static void catcher()
    {
        try
        {
            thrower();                                     // throws; unwinds into this frame
        }
        catch (MyExc e)
        {
            Uart.putc(0x55);                               // 'U' — caught after unwinding
        }
    }
}
