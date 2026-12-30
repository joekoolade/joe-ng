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
package magic;

/**
 * VM magic: the privileged-op and raw-memory intrinsics that let boot code stay
 * Java (PLAN.md §2, §5.1). Each method here is a <em>marker</em> — the baseline
 * compiler recognizes calls to it and lowers them to specific A64 instructions
 * instead of emitting a real method call. They are never executed on the seed
 * JVM (the bodies throw), and they never exist as callable methods on the metal;
 * they are compile-time lowering hooks.
 *
 * This is what keeps "everything is Java" literally true for the boot path: the
 * control flow and structure come from ordinary Java bytecode, and each of these
 * calls becomes one (or a few) privileged instructions.
 */
public final class Magic
{
    private Magic() {}

    private static RuntimeException intrinsic()
    {
        return new UnsupportedOperationException("magic intrinsic — lowered by the compiler, not executed");
    }

    // ----- hints / parking -------------------------------------------------
    public static void wfe()
    {
        throw intrinsic();
    }
    public static void isb()
    {
        throw intrinsic();
    }
    /** {@code SVC #0} — supervisor call; traps to the EL1 sync vector (used to yield the CPU). */
    public static void svc()
    {
        throw intrinsic();
    }
    /** {@code SEV} — send event; wakes other cores parked in WFE (used to release secondaries). */
    public static void sev()
    {
        throw intrinsic();
    }
    /** {@code MSR MAIR_EL1} — set the memory-attribute indirection register. */
    public static void writeMAIR_EL1(long v)
    {
        throw intrinsic();
    }
    /** {@code MSR TCR_EL1} — set the translation-control register. */
    public static void writeTCR_EL1(long v)
    {
        throw intrinsic();
    }
    /** {@code MSR TTBR0_EL1} — set the translation-table base register. */
    public static void writeTTBR0_EL1(long v)
    {
        throw intrinsic();
    }
    /** {@code TLBI VMALLE1} — invalidate all EL1 stage-1 TLB entries. */
    public static void tlbiAll()
    {
        throw intrinsic();
    }
    /**
     * 64-bit compare-and-swap: if {@code *addr == expect}, store {@code update} and answer true; otherwise
     * leave memory alone and answer false. Lowered to an {@code LDAXR}/{@code STLXR} retry loop, with a
     * {@code CLREX} on the comparison-failure path.
     *
     * <p>This is the primitive every {@code jdk.internal.misc.Unsafe} atomic rests on, and through it
     * ForkJoinPool and CompletableFuture, which drive their whole structure through Unsafe rather than
     * VarHandles. 64-bit because a joe-ng reference IS an 8-byte pointer: the 32-bit pair that serves
     * {@link #spinLock} cannot carry one.
     *
     * <p>SPURIOUS FAILURE IS PERMITTED, as on any LL/SC machine -- an interrupt or a competing store can clear
     * the monitor between the load and the store. Callers must loop, which is what {@code Unsafe}'s own
     * {@code getAndAdd}/{@code getAndSet} do; a caller treating one false as "the value differs" would be
     * wrong on hardware in a way it never is under emulation.
     */
    public static boolean cas64(long addr, long expect, long update)
    {
        throw intrinsic();
    }
    /** Acquire the spinlock at {@code addr} (a shared 32-bit word); spins until held. */
    public static void spinLock(long addr)
    {
        throw intrinsic();
    }
    /** Release the spinlock at {@code addr}. */
    public static void spinUnlock(long addr)
    {
        throw intrinsic();
    }
    /** Data synchronization barrier (full system) — publish stores before a fetch. */
    public static void dsb()
    {
        throw intrinsic();
    }

    /**
     * The WRITE BARRIER after a raw reference store of {@code value} into the object {@code holder} -- what a compiled
     * {@code putfield} emits after its store: log {@code holder} for the next minor collection, unless {@code value}
     * cannot need it (null, or an image object). Instructions, not a call: a barrier that is a call can reach a
     * collection between the store and the log -- a lazily compiled one did (the 256 KB nursery corruption,
     * 2026-11-30): the young value moved and the slot kept its old address.
     */
    public static void logRef(Object holder, Object value)
    {
        throw intrinsic();
    }

    /** {@link #logRef} into the SLOT log, for a raw store of {@code value} into the reference slot at address
     *  {@code slot} -- a static's cell, or an array element -- as {@code putstatic} and {@code aastore} log. */
    public static void logSlot(long slot, Object value)
    {
        throw intrinsic();
    }

    /**
     * Copy {@code bytes} (a multiple of 8, at least 0) from {@code src} to {@code dst}, 16 bytes per {@code ldp}/{@code
     * stp} pair and one 8-byte tail. Forward only: the ranges must not overlap with {@code dst} above {@code src}.
     * Instructions, not a call. The minor collection's copy loop (frames/GC arc S7-4d''''), where a word at a time
     * through baseline code was the largest part of a promotion.
     */
    public static void copyWords(long dst, long src, long bytes)
    {
        throw intrinsic();
    }

    /** {@code PRFM PLDL1KEEP, [addr]} — hint that the line at {@code addr} will be loaded soon. Never faults. */
    public static void prefetch(long addr)
    {
        throw intrinsic();
    }

    /** {@code DC CVAU, addr} — clean the data-cache line at {@code addr} to the point of unification. */
    public static void dcCVAU(long addr)
    {
        throw intrinsic();
    }

    /** {@code DC CVAC, addr} — clean the data-cache line at {@code addr} to the point of coherence
     *  (so an uncached agent -- another core with its MMU still off, or DMA -- sees the write). */
    public static void dcCVAC(long addr)
    {
        throw intrinsic();
    }

    /** {@code DC CIVAC, addr} — clean AND invalidate the data-cache line at {@code addr} to the point of
     *  coherence: pushes any dirty write out, then drops the stale cached copy so a subsequent read sees what
     *  an uncached agent (DMA, or the mailbox firmware via the bus alias) wrote. Use before reading a reply. */
    public static void dcCIVAC(long addr)
    {
        throw intrinsic();
    }

    /** {@code IC IALLU} — invalidate the whole instruction cache to the point of unification. */
    /**
     * {@code IC IVAU} — invalidate the instruction-cache line covering {@code addr}, to the point of
     * unification, ACROSS EVERY CORE. Cache maintenance by virtual address is broadcast to the Inner
     * Shareable domain; {@link #icIALLU()} is local to the calling core and so cannot publish code that
     * another core will execute.
     */
    public static void icIVAU(long addr)
    {
        throw intrinsic();
    }

    public static void icIALLU()
    {
        throw intrinsic();
    }

    /** Call freshly-written machine code at {@code addr} (no args); return x0.
     *  Used by the runtime class loader to run a method it just JIT-compiled. */
    public static long call0(long addr)
    {
        throw intrinsic();
    }

    /** Call JIT'd code at {@code addr} with two int args in the standard argument
     *  registers (x0, x1) — JIT'd methods follow the same convention as compiled
     *  ones (PLAN.md §M5.2); return x0. */
    public static long call2(long addr, long a, long b)
    {
        throw intrinsic();
    }

    /** {@link #call2} with a third argument, in x2. */
    public static long call3(long addr, long a, long b, long c)
    {
        throw intrinsic();
    }

    /**
     * Call JIT'd code at {@code addr} with the 16 argument registers loaded from {@code argsPtr}: x0 &lt;-
     * [argsPtr+0], x1 &lt;- [argsPtr+8], ... x15 &lt;- [argsPtr+120]; return x0. The callee reads only the args
     * its arity uses (extra loaded registers are ignored). The general N-arg call behind reflective
     * {@code Method.invoke}/{@code Constructor.newInstance}; the caller lays out the buffer per the target's
     * descriptor (receiver + marshalled args, zero-padded), and past 16 arguments puts the POINTER to the rest
     * in slot 15, the compiler's convention for a long argument list.
     */
    public static long callN(long addr, long argsPtr)
    {
        throw intrinsic();
    }

    /**
     * Run a garbage collection. Lowered to a sequence that spills the callee-saved
     * registers (so live references held there become scannable on the stack) and
     * calls the conservative collector, then restores them.
     */
    public static void gc()
    {
        throw intrinsic();
    }

    // ----- exception-level control (EL2 -> EL1 drop) -----------------------
    /**
     * Drop from EL2 to EL1 in one privileged step (skipped if already at EL1).
     * A single intrinsic because the EL2→EL1 drop is self-referential — it must
     * set {@code ELR_EL2} to the address of the instruction right after itself,
     * which ordinary Java bytecode cannot name. The compiler owns that address.
     */
    public static void dropToEL1()
    {
        throw intrinsic();
    }

    public static long readCurrentEL()
    {
        throw intrinsic();
    }

    /** {@code MRS MPIDR_EL1} — this core's affinity; low 2 bits are the core id on BCM2711. */
    public static long readMPIDR()
    {
        throw intrinsic();
    }

    /**
     * The same {@code MRS MPIDR_EL1} as {@link #readMPIDR()}, under a name short enough for the on-metal
     * JIT's magic table (it packs a name into a long, so eight characters is the ceiling). This is the one
     * a demand-loaded guest class can call to ask which core it is running on.
     */
    public static long mpidr()
    {
        throw intrinsic();
    }

    // ----- scheduler ops for JIT-loaded guest code (the mini java.base runtime) -----
    /** Start a task running {@code r}'s {@code run()} (java/lang/Runnable) on its own stack. */
    public static void spawn(Object r)
    {
        throw intrinsic();
    }

    /** Blocking down/acquire on counting semaphore {@code s}. */
    public static void semWait(int s)
    {
        throw intrinsic();
    }

    /** up/release on counting semaphore {@code s}, waking one waiter. */
    public static void semPost(int s)
    {
        throw intrinsic();
    }

    /** Sleep this task at least {@code ms} milliseconds (yields; does not busy-wait). */
    public static void sleepMs(long ms)
    {
        throw intrinsic();
    }
    /** {@code o.wait(ms)} (ms<=0 = forever) -> VM.objWait: park the current task on {@code o} until notified. */
    public static void mwait(Object o, long ms)
    {
        throw intrinsic();
    }
    /** {@code o.notify()} -> VM.objNotify: wake one task waiting on {@code o}. */
    public static void mnotify(Object o)
    {
        throw intrinsic();
    }
    /** {@code o.notifyAll()} -> VM.objNotifyAll: wake every task waiting on {@code o}. */
    public static void mnotall(Object o)
    {
        throw intrinsic();
    }
    /** {@code t.join()} -> VM.threadJoin: block until the task running Thread {@code t} has exited. */
    public static void tjoin(Object t)
    {
        throw intrinsic();
    }
    /** {@code t.getStackTrace()} -> VM.threadStackTrace: a StackTraceElement[] for Thread {@code t}'s stack.
     *  Lowered with the caller's PC+SP appended so a self-trace can walk from the call site. */
    public static StackTraceElement[] stacktr(Object t)
    {
        throw intrinsic();
    }
    /** {@code Thread.getAllStackTraces()} helper -> VM.allThreads: every live task's java/lang/Thread object. */
    public static Thread[] allthr()
    {
        throw intrinsic();
    }
    /** {@code Thread.holdsLock(o)} -> VM.holdsLock: true if the current task owns {@code o}'s monitor. */
    public static boolean hldlock(Object o)
    {
        throw intrinsic();
    }
    /** {@code Thread.interrupt()} -> VM.interrupt: set {@code t}'s interrupt flag + wake it if sleeping/blocked. */
    public static void intr(Object t)
    {
        throw intrinsic();
    }
    /** {@code Thread.isInterrupted()} -> VM.isInterrupted: {@code t}'s interrupt flag (does not clear it). */
    public static boolean isintr(Object t)
    {
        throw intrinsic();
    }
    /** Read + clear the current task's interrupt flag (Thread.sleep uses this to throw InterruptedException once). */
    public static boolean wasintr()
    {
        throw intrinsic();
    }
    /** {@code Thread.isAlive()} -> VM.isAlive: true if {@code t} has started and not yet terminated. */
    public static boolean isalive(Object t)
    {
        throw intrinsic();
    }
    /** {@code Thread.join(Duration)} -> VM.joinTimed: wait up to {@code millis}; 3=not started 1=done 2=intr 0=timeout. */
    public static int joinms(Object t, long millis)
    {
        throw intrinsic();
    }
    /** {@code LockSupport.park()} -> VM.park: block the current task until a permit (unpark) is available. */
    public static void park()
    {
        throw intrinsic();
    }
    /** {@code LockSupport.unpark(t)} -> VM.unpark: make a permit available for {@code t} and wake it if parked. */
    public static void unpark(Object t)
    {
        throw intrinsic();
    }

    /**
     * Set the scheduling priority of the task behind thread {@code t}, on the VM's 0..1024 scale where
     * HIGHER IS MORE URGENT. Scheduling is strict: a runnable task at a higher priority always wins, so a
     * busy high-priority thread starves everything below it. Values are clamped; an unstarted thread is a
     * no-op (the guest {@code Thread} holds the value until {@code start()}).
     */
    public static void setprio(Object t, int prio)
    {
        throw intrinsic();
    }

    /** The 0..1024 scheduling priority of the task behind thread {@code t} (the default if not started). */
    public static int getprio(Object t)
    {
        throw intrinsic();
    }

    /** Allocate a fresh counting semaphore initialised to {@code initial}; returns its index. */
    public static int newSem(int initial)
    {
        throw intrinsic();
    }

    /** Emit a formatted philosopher status line (formatting stays image-side; no String concat on metal). */
    public static void report(int who, int state)
    {
        throw intrinsic();
    }

    /** Print a mini {@code java/lang/String}'s bytes to the UART (its {@code value} byte[] at offset 16). */
    public static void printStr(Object s)
    {
        throw intrinsic();
    }

    /** {@code MSR VBAR_EL1, v} — install the EL1 exception vector table base (2 KiB-aligned). */
    public static void writeVBAR_EL1(long v)
    {
        throw intrinsic();
    }
    /** {@code MRS TPIDR_EL1} — this core's software thread register: the running task's stack limit (vm.StackGuard). */
    public static long readTPIDR_EL1()
    {
        throw intrinsic();
    }
    /** {@code MSR TPIDR_EL1, v} — set the running task's stack limit; a JIT prologue below it throws StackOverflowError. */
    public static void writeTPIDR_EL1(long v)
    {
        throw intrinsic();
    }
    /** {@code MRS TPIDR_EL0} — the running task's id + 1, switched with the task: a thin lock's owner field
     *  (vm.VMScheduler). Unlike {@code coreTask[MPIDR]} it is one instruction, so a preemption cannot split it. */
    public static long readTPIDR_EL0()
    {
        throw intrinsic();
    }
    /** {@code MSR TPIDR_EL0, v} — name the task this core runs from here on. */
    public static void writeTPIDR_EL0(long v)
    {
        throw intrinsic();
    }
    /** {@code MRS ESR_EL1} — the syndrome of the current exception (EC in bits 31:26). */
    public static long readESR_EL1()
    {
        throw intrinsic();
    }
    /** {@code MRS ELR_EL1} — the PC the exception was taken from. */
    public static long readELR_EL1()
    {
        throw intrinsic();
    }
    /** {@code MRS FAR_EL1} — the faulting virtual address (for aborts). */
    public static long readFAR_EL1()
    {
        throw intrinsic();
    }
    /** {@code MRS CNTFRQ_EL0} — the generic-timer tick frequency in Hz. */
    public static long readCNTFRQ_EL0()
    {
        throw intrinsic();
    }
    /** {@code MRS CNTPCT_EL0} — the free-running physical counter. */
    public static long readCNTPCT_EL0()
    {
        throw intrinsic();
    }
    /** {@code MSR CNTP_TVAL_EL0, v} — arm the EL1 physical timer to fire in {@code v} ticks. */
    public static void writeCNTP_TVAL_EL0(long v)
    {
        throw intrinsic();
    }
    /** {@code MSR CNTP_CTL_EL0, v} — control the EL1 physical timer (bit0 enable, bit1 imask). */
    public static void writeCNTP_CTL_EL0(long v)
    {
        throw intrinsic();
    }
    /** {@code MSR DAIFClr, #2} — unmask IRQs at the current EL. */
    public static void enableIrq()
    {
        throw intrinsic();
    }
    /** {@code MRS DAIF} -- the current interrupt-mask state (bit7 = I). */
    public static long readDaif()
    {
        throw intrinsic();
    }
    /** {@code MSR DAIFSet, #3} -- mask IRQ and FIQ. */
    public static void disableIrq()
    {
        throw intrinsic();
    }
    /** {@code MRS CNTP_CTL_EL0} -- physical-timer control (bit0 enable, bit1 imask, bit2 istatus). */
    public static long readCNTP_CTL_EL0()
    {
        throw intrinsic();
    }
    public static void writeHCR_EL2(long v)
    {
        throw intrinsic();
    }
    public static void writeCPTR_EL2(long v)
    {
        throw intrinsic();
    }
    public static void writeCNTHCTL_EL2(long v)
    {
        throw intrinsic();
    }
    public static void writeCNTVOFF_EL2(long v)
    {
        throw intrinsic();
    }
    public static void writeSCTLR_EL1(long v)
    {
        throw intrinsic();
    }
    public static void writeSPSR_EL2(long v)
    {
        throw intrinsic();
    }
    public static void writeELR_EL2(long v)
    {
        throw intrinsic();
    }
    public static void writeCPACR_EL1(long v)
    {
        throw intrinsic();
    }
    public static void eret()
    {
        throw intrinsic();
    }

    // ----- stack -----------------------------------------------------------
    public static void writeSP(long v)
    {
        throw intrinsic();
    }
    /** Read the current stack pointer (for the exception unwinder). */
    public static long readSP()
    {
        throw intrinsic();
    }
    /** Read x30 (link register) = the caller's return address. Must be the FIRST body op of the callee (before
     *  any nested call clobbers x30) to be meaningful. Used by the denylist trap to identify its call site. */
    public static long readLR()
    {
        throw intrinsic();
    }
    /**
     * Read x16 = the TARGET of a dispatch, which is the one fact a wild branch destroys.
     *
     * <p>Every compiled dispatch loads its target into x16 and does {@code blr x16}, so after a branch to a
     * bad target x16 still holds the value that was branched to -- but only until something clobbers it, and
     * x16 is the assembler's scratch register. Read it as the FIRST op of the handler, before anything else.
     *
     * <p>The wild-branch report can already say WHERE the branch came from (x30) and WHAT instruction made it
     * (the word at x30-4). This is the missing third fact: what it branched TO. Without it a `blr x16` whose
     * target passed the inline guard -- non-zero, 4-aligned, below the code ceiling -- is unattributable.
     */
    public static long readX16()
    {
        throw intrinsic();
    }
    /** Read x0 = the faulting call's receiver (for a wild-branch via blr). Must be the FIRST body op of a fault
     *  handler entered via B (not BL), before x0 is clobbered. */
    public static long readX0()
    {
        throw intrinsic();
    }

    /**
     * Read x19 -- a CALLEE-SAVED register, and the point of it.
     *
     * <p>x0 is the receiver of the dispatch that wild-branched, but between the branch and the image entry
     * the firmware low-memory shim runs, and nothing has ever established that it leaves x0 alone. A baked
     * callee that opens `mov x19, x0` (String.valueOf(Object) does) leaves a second copy in a register the
     * AAPCS says a callee must preserve, so the two together say whether x0 is trustworthy: agree and the
     * receiver is real, differ and x0 was clobbered on the way in.
     *
     * <p>Must be the FIRST body op of the handler, ahead of any local assignment -- this VM keeps locals in
     * x19..x28, so the handler overwrites it the moment it stores one.
     */
    public static long readX19()
    {
        throw intrinsic();
    }

    /**
     * Store x19..x28 to the ten words at {@code buf}: the exception unwinder's starting point for the callee-saved
     * registers it hands {@link #resume} (O2-3). Only Baseline code may call it -- Baseline never touches x19..x28,
     * so what it reads is the thrower's.
     */
    public static void saveCalleeSaved(long buf)
    {
        throw intrinsic();
    }

    /**
     * Resume execution at a handler: set SP, place {@code exc} in the handler's
     * operand-stack slot (x9), and branch to {@code pc}. Never returns — used by
     * the exception unwinder to transfer control to a catch block in a caller.
     * When {@code regLocals} is non-zero, x19..x28 are first reloaded from the ten words at {@code locBuf}: what the
     * frames the unwind popped had saved of them (O2-3: opt code keeps values in callee-saved registers). Each of
     * those words is zeroed as it is loaded, so the buffer names nothing once the handler runs.
     */
    public static void resume(long pc, long sp, long exc, long regLocals, long locBuf)
    {
        throw intrinsic();
    }

    // ----- raw memory (MMIO) ----------------------------------------------
    public static void store32(long addr, int value)
    {
        throw intrinsic();
    }
    public static int  load32(long addr)
    {
        throw intrinsic();
    }
    public static void store8(long addr, int value)
    {
        throw intrinsic();
    }
    public static int  load8(long addr)
    {
        throw intrinsic();
    }
    public static void store64(long addr, long value)
    {
        throw intrinsic();
    }
    public static long load64(long addr)
    {
        throw intrinsic();
    }

    /**
     * Reinterpret an object reference as its raw heap address. In joe-ng a reference IS the
     * object's address (no handles, no compressed oops), so this lowers to nothing — it only
     * lets Java source (e.g. the {@code jdk.internal.misc.Unsafe} substitute) name the pointer
     * as a {@code long} for {@code load*}/{@code store*} at a field/element offset.
     */
    public static long addrOf(Object o)
    {
        throw intrinsic();
    }

    /**
     * Reinterpret a raw heap address as an object reference — the inverse of {@link #addrOf}. Since a reference
     * IS the object's address in joe-ng, this lowers to nothing; it lets Java source (e.g. reflective
     * {@code Field.get} of a reference field) turn a {@code load64}'d field slot back into an {@code Object}.
     */
    public static Object fromAddr(long a)
    {
        throw intrinsic();
    }

    /**
     * Type adapter for string literals: a {@code String} constant is interned by
     * the compiler as a real heap-layout {@code byte[]} object in the image (ASCII
     * bytes), so {@code ldc "..."} already yields a {@code byte[]} reference. This
     * call is lowered to nothing — it only lets Java source name the bytes without
     * a {@code java.lang.String} class (which joe-ng does not yet have).
     */
    public static byte[] bytes(String literal)
    {
        throw intrinsic();
    }
}
