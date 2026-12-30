/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-08-17
 */
package vm;

import magic.Address;
import magic.DataReference;
import magic.Magic;
import magic.ObjectReference;
import board.Uart;
import static vm.VM.*;   // exception-table state + shared helpers stay in VM: handlerTable/Count, jitHandler*,
                         // unwindLog/Logged, faultDepth, and printHex/printStr/frameSizeAt/
                         // gcMapAt/instanceOf — all reached here by simple name.

/**
 * Stack unwinding + backtrace capture, extracted verbatim from VM.java. {@link #unwind} is the throw engine:
 * it fills the exception's inline backtrace ({@link #captureTrace}), then walks frames via {@code VM.frameSizeAt}, resuming into the first
 * covering handler ({@link #findHandler}, matching catch types with {@code VM.instanceOf}) or reporting an
 * uncaught exception at the top. It is reached only by address: image {@code athrow} lowers to the UNWIND
 * helper (WriterSymbols), the metal JIT and the fault path ({@code VM.throwFromFault}) call the writer-stashed
 * {@code VM.unwindAddr}/{@code VM.captureTraceAddr}. All mutable state (the handler/frame tables, the unwind
 * scratch buffers, the fault-depth flag) stays in {@link VM}; only the walk logic lives here.
 */
final class VMUnwind
{
    /**
     * Record the throw-site frame chain into {@code exc}'s inline backtrace (Throwable.bt0..bt7 @ exc+16..+72),
     * for an exception the VM allocated without a constructor ({@code Loader.awaitsThrowTrace}), first throw
     * only (a re-throw / cross-method unwind won't overwrite). {@code pc} is a code address in the
     * throwing method, {@code sp} its stack pointer. The metal JIT calls this at every {@code athrow} (via the
     * CAPTURE_TRACE helper) so {@code printStackTrace()} has frames even for a same-method inline catch;
     * {@link #unwind} also calls it (idempotent) for the uncaught path. Walks saved LRs with {@link #frameSizeAt}.
     */
    /** Print the throw site of every implicit NullPointerException (debug; off by default). */
    static final boolean NPE_TRACE = false;

    /**
     * Where {@link #captureTrace}'s walk STOPPED, and the word the stopped frame's SP pointed at.
     *
     * The walk ends when {@code frameSizeAt} answers 0, and that has TWO meanings which produce an identical
     * looking trace: the genuine top of the stack, or a pc no frame table claims -- in which case the trace
     * is INCOMPLETE and the frames that would name the real caller are simply missing. A launcher failure
     * was reported here as three frames with no caller for exactly that reason, and the silence is what made
     * it undiagnosable.
     *
     * These record the MEASURED state rather than a guess: if the stopped frame's saved word looks like a
     * return address into code, there WAS more stack and the trace was truncated.
     */
    static Address traceStopPc;
    static Address traceStopWord;

    /** Entered by descriptor {@code (JJJ)V} (the CAPTURE_TRACE helper), so its parameters stay raw words. */
    static void captureTrace(ObjectReference exc, Address pc, Address sp)
    {
        if (exc.toLong() <= 0x1000L || !StackTrace.awaitsThrowTrace(exc))   // boot force-compile passes 0; only a VM-made exception
        {
            return;                                          //   is filled here (a constructed one has its trace or none)
        }
        Address e = exc.toAddress();
        if (NPE_TRACE && RuntimeEntrypoints.isNpe(exc))
        {
            // A MESSAGELESS NPE is the JIT's own null check, so it names no cause and picocli can only report
            // that one happened. Its throw SITE is the missing fact, and it is already in hand here: this is
            // the moment the backtrace is captured. Filtered to NPEs because the launcher throws typed
            // exceptions as ordinary control flow by the dozen.
            Uart.write(Magic.bytes("  NPE at "));
            StackTrace.printFrameAt(pc);
            long fs = frameSizeAt(pc);
            if (fs != 0L)
            {
                Uart.write(Magic.bytes("      <- "));
                StackTrace.printFrameAt(sp.loadAddress().minus(4L));
            }
        }
        traceStopPc = Address.zero();
        traceStopWord = Address.zero();
        int n = throwFrames(e, pc, sp, Address.zero());        // pass 1: the inline slots, and the true depth
        if (n < 8)
        {
            e.plus(16L + n * 8L).store(0L);                    // 0-terminate the backtrace
        }
        if (n > 8)
        {
            // Deeper than the slots: every frame, as stock. Only an exception newExc allocated without a
            // constructor gets here -- the JIT's implicit NPE / ArithmeticException / AIOOBE, so fillInTrace never
            // ran (DeepTraceProbe: 8 frames before this). Those paths have just allocated the exception itself,
            // so one more allocation is nothing new for them.
            long arr = StackTrace.newThrowableBacktrace(exc, n);
            if (arr != 0L)
            {
                throwFrames(e, pc, sp, Address.fromLong(arr)); // pass 2: the same walk, into the array
            }
        }
    }

    /**
     * {@link #captureTrace}'s walk from the throwing frame ({@code cpc}, {@code csp}) to the top of the
     * resolvable stack, below {@code main}, or {@link #MAX_TRACE_DEPTH}. With {@code arr == 0} the first eight pcs
     * go into the inline {@code bt0..bt7} and the stop state is recorded; otherwise every pc goes into the
     * {@code long[]} {@code arr}. Returns the number of frames. Allocates nothing.
     */
    private static int throwFrames(Address exc, Address cpc, Address csp, Address arr)
    {
        int n = 0;
        while (n < MAX_TRACE_DEPTH && cpc.toLong() > 0x1000L)
        {
            if (!arr.isZero())
            {
                arr.plus(24L + n * 8L).store(cpc);
            }
            else if (n < 8)
            {
                exc.plus(16L + n * 8L).store(cpc);
            }
            n += 1;
            long cfs = frameSizeAt(cpc);
            if (cfs == 0L)
            {
                // Top of the JIT/image stack -- OR a pc no frame table claims. Record both so the printer can
                // tell those apart instead of ending the trace identically for each.
                if (arr.isZero())
                {
                    traceStopPc = cpc;
                    traceStopWord = csp.loadAddress();
                }
                break;
            }
            cpc = csp.loadAddress().minus(4L);                 // caller's return address (the call site)
            csp = csp.plus(cfs);
            if (VM.isLaunchFrame(cpc))
            {
                break;                                         // below main(): the VM's launch frames, not the program's
            }
        }
        return n;
    }

    /**
     * {@code Throwable.fillInStackTrace0(Throwable)} native: record the CURRENT frame chain into {@code exc}'s
     * inline backtrace, as stock does when an exception is CONSTRUCTED -- so a trace names the line of the
     * {@code new}, and an exception that is never thrown still has one. The frames stock leaves out are skipped
     * first ({@link Loader#ctorFrameKind}): {@code fillInStackTrace}, then the exception's own {@code <init>}
     * chain. It REPLACES any earlier trace, as an explicit {@code fillInStackTrace()} call does on a JVM; the
     * throw-time {@link #captureTrace} then keeps it. Only an exception the VM allocates without a constructor
     * is filled at its throw; one whose class overrides {@code fillInStackTrace} to skip the capture, or that
     * was built with a false {@code writableStackTrace}, has no trace, as stock.
     */
    static void fillInTrace(ObjectReference exc)
    {
        long lr = Magic.readLR();                              // FIRST op: x30 = the return into fillInStackTrace0's caller
        long mysp = Magic.readSP();                            // this frame's base (SP is stable post-prologue)
        if (exc.toLong() <= 0x1000L)
        {
            return;                                            // boot force-compile passes 0
        }
        Address cpc = Address.fromLong(lr).minus(4L);
        Address csp = Address.fromLong(mysp).plus(frameSizeAt(Address.fromLong(VM.fillTraceAddr)));   // the caller's SP: ours plus our own frame
        int n = keptFrames(exc, cpc, csp, Address.zero());     // pass 1: the inline slots, and the true depth
        if (n < 8)
        {
            exc.toAddress().plus(16L + n * 8L).store(0L);         // 0-terminate (an empty trace stays all-zero)
        }
        if (n > 8)
        {
            long arr = StackTrace.newThrowableBacktrace(exc, n);   // deeper than the slots: every frame, as stock
            if (arr != 0L)
            {
                keptFrames(exc, cpc, csp, Address.fromLong(arr));   // pass 2: the same walk, into the array
            }
        }
        else
        {
            StackTrace.newThrowableBacktrace(exc, 0);              // fits the slots: clear an older deep trace
        }
    }

    /** Stock's {@code MaxJavaStackTraceDepth} default: a trace keeps at most this many frames. */
    static final int MAX_TRACE_DEPTH = 1024;

    /**
     * {@link #fillInTrace}'s walk from the caller's frame ({@code cpc}, {@code csp}): skip the frames stock leaves
     * out ({@link Loader#ctorFrameKind}), then keep every frame up to the top of the resolvable stack, below
     * {@code main}, or {@link #MAX_TRACE_DEPTH}. With {@code arr == 0} the first eight kept pcs go into the
     * inline {@code bt0..bt7}; otherwise every kept pc goes into the {@code long[]} {@code arr}, which pass 1
     * sized. Returns the number of frames kept. Allocates nothing, so the two passes see the same stack.
     */
    private static int keptFrames(ObjectReference exc, Address cpc, Address csp, Address arr)
    {
        Address e = exc.toAddress();
        int phase = Loader.FRAME_FILL;
        int n = 0;
        while (n < MAX_TRACE_DEPTH && cpc.toLong() > 0x1000L)
        {
            if (phase != Loader.FRAME_KEEP)
            {
                int kind = Loader.ctorFrameKind(cpc, exc);
                if (kind == Loader.FRAME_INIT)
                {
                    phase = Loader.FRAME_INIT;                 // fillInStackTrace frames end at the first <init>
                }
                else if (kind != phase)
                {
                    phase = Loader.FRAME_KEEP;                 // the first frame stock keeps
                }
            }
            if (phase == Loader.FRAME_KEEP)
            {
                if (!arr.isZero())
                {
                    arr.plus(24L + n * 8L).store(cpc);
                }
                else if (n < 8)
                {
                    e.plus(16L + n * 8L).store(cpc);
                }
                n += 1;
            }
            long cfs = frameSizeAt(cpc);
            if (cfs == 0L)
            {
                break;                                         // top of the resolvable stack
            }
            cpc = csp.loadAddress().minus(4L);                 // caller's return address (the call site)
            csp = csp.plus(cfs);
            if (VM.isLaunchFrame(cpc))
            {
                break;                                         // below main(): the VM's launch frames
            }
        }
        return n;
    }

    /** One report per boot: the first bad throw is the informative one; the rest are its wreckage. */
    private static boolean badThrowReported;

    /**
     * Entered by descriptor (the UNWIND helper, athrow, the fault path). {@code excWord} is the same reference as a
     * raw word: the guards and reports below must survive a value that is NOT an object -- catching that is their job.
     */
    static void unwind(ObjectReference exc, Address pc, Address sp)
    {
        long excWord = exc.toLong();
        Address ea = exc.toAddress();
        // A NON-THROWABLE reaching the unwinder is always a VM bug, so report it AT THE THROW SITE -- the one
        // place the original pc is still in hand. The uncaught report at the top of the stack cannot supply
        // this: by then the walk has reached VM.boot and the pc names the boot frame, not the thrower.
        //
        // Deliberately NOT folded into `unwindLog`, which caps at the first 24 throws: picocli and JUnit throw
        // ClassNotFoundException/NoSuchMethodException/NumberFormatException as ordinary CONTROL FLOW, so that
        // budget is spent long before anything interesting happens. This fires only on the broken case.
        if (excWord > 0x1000L && !badThrowReported)
        {
            long t = ea.loadLong();
            Address thrType = (Loader.throwableTypeAddr()).toAddress();
            if (t > 0x1000L && !thrType.isZero() && VM.instanceOf(exc, thrType) == 0)
            {
                badThrowReported = true;
                Uart.write(Magic.bytes("\n  BAD THROW: not a Throwable -- "));
                Loader.printClassName(Address.fromLong(t).loadAddress());
                Uart.write(Magic.bytes(" at pc="));
                printHex(pc);
                Uart.write(Magic.bytes("\n    thrown by "));
                StackTrace.printFrameAt(pc);
                Uart.putc(0x0A);
            }
        }
        if (unwindLog != 0 && unwindLogged < 24)            // #43: name the FIRST exceptions thrown (root NPE first)
        {
            unwindLogged += 1;
            Uart.write(Magic.bytes("\n  THROW exc="));
            printHex(excWord);
            if (excWord > 0x1000L && excWord < 0x40000000L)
            {
                long tib = ea.loadLong();
                if (tib > 0x1000L && tib < 0x40000000L)
                {
                    Loader.reportClassOfType(Address.fromLong(tib).loadAddress());
                }
            }
            Uart.write(Magic.bytes(" at 0x"));
            printHex(pc);
            Loader.reportMethodAt(pc);
            Uart.putc(0x0A);
        }
        // REFUSE to unwind something that is not a throwable. captureTrace WRITES an 8-slot backtrace into
        // exc+16.., so a bogus reference here does not merely fail to unwind -- it scribbles 64 bytes over
        // whatever occupies that address, and the corruption surfaces later somewhere unrelated. A garbage
        // value reaching athrow is a bug either way; the report names the throwing method while its pc is
        // still in hand, instead of the walk running to the top and printing UNWIND LOST with the evidence
        // already gone.
        long etib = excWord > 0x1000L ? ea.loadLong() : 0L;
        if (excWord <= 0x1000L || etib <= 0x1000L || etib >= 0x40000000L)
        {
            Uart.write(Magic.bytes("\nBAD THROW exc="));
            printHex(excWord);
            Uart.write(Magic.bytes(" tib="));
            printHex(etib);
            if (excWord > 0x1000L)
            {
                Uart.write(Magic.bytes(" status="));
                printHex(ea.plus(8L).loadLong());   // size | mark: is this a heap block at all?
                Uart.write(Magic.bytes(" inHeap="));
                printHex(excWord >= Heap.BASE && excWord < Address.fromLong(Heap.PTR_CELL).loadLong() ? 1L : 0L);
            }
            Uart.write(Magic.bytes(" thrownAt="));
            printHex(pc);
            Uart.putc(0x20);
            StackTrace.printFrameAt(pc);
            Uart.putc(0x0A);
            // HALT rather than return. The JIT emits `bl unwind` for athrow on the assumption it never comes
            // back; returning resumes the throwing method as though nothing was thrown, turning a diagnosable
            // VM error into silent wrong behaviour further on. "The VM cannot represent this exception" is not
            // recoverable, so stop here with the report still on the wire -- the same thing the uncaught path
            // below does.
            while (true)
            {
                Magic.wfe();
            }
        }
        // CALLEE-SAVED REGISTERS (O2-3). Every framed method keeps its locals in its own frame, which popping the
        // frames above it leaves intact (frames/GC arc S1). Baseline never touches x19..x28; opt code keeps
        // NON-REFERENCE values there across calls and saves its caller's copies in its frame. So the registers
        // the handler's frame must see are what the popped frames had saved -- the outermost saver of each wins --
        // and, for the rest, what they hold now (this method is Baseline: the thrower's values). Start from those
        // and fold in each popped frame's save area; resume reloads the result.
        // The image is per TASK: an unwind can block (the loader lock, a class load) and resume on another core.
        // IRQs masked while reading which task this is, or a migration between the core id and its task lies.
        long daif = Magic.readDaif();
        Magic.disableIrq();
        int task = VM.curTask();
        if ((daif & 0x80L) == 0L)
        {
            Magic.enableIrq();                                 // DAIF.I was clear: unmask again
        }
        Address regs = Address.fromLong(Heap.CALLEE_SAVED_CELLS + (long) task * 80L);
        Magic.saveCalleeSaved(regs.toLong());
        // The frames between THIS one and `sp` are popped too, without a walk ever visiting them: a helper that
        // throws on its caller's behalf (a type check, the fault path) passes the caller's pc and sp. Opt code
        // among them may hold x19..x28 -- fold what each saved, innermost first, before the walk proper starts.
        long mysp = Magic.readSP();
        Address csp = Address.fromLong(mysp);
        long cfs = frameSizeAt(Address.fromLong(VM.unwindAddr));
        int steps = 0;
        while (cfs > 0L && steps < 64)
        {
            Address cpc = csp.loadAddress().minus(4L);         // [sp+0] is each frame's saved LR
            csp = csp.plus(cfs);
            if (csp.toLong() >= sp.toLong())
            {
                break;                                         // reached the thrower's frame: the walk takes it
            }
            cfs = frameSizeAt(cpc);
            if (cfs > 0L)
            {
                restoreSaved(cpc, csp, cfs, regs);
            }
            steps += 1;
        }
        captureTrace(exc, pc, sp);                     // fill exc's backtrace if not already captured at the throw site
        while (true)
        {
            long h = findHandler(pc, exc);
            if (Loader.UNWIND_DUMP && h != 0L)
            {
                Uart.write(Magic.bytes("  UNW handler pc="));
                printHex(pc);
                Uart.write(Magic.bytes(" nrl="));
                printHex(gcMapAt(pc));      // the local table entry: -1 = none covers this pc
                // addJitFrame writes the frame and local tables in LOCKSTEP and both compaction sites treat
                // them together, so these counts must be equal. If they are not, the tables have desynced and
                // a pc can be in one and absent from the other -- which is exactly what the -1s above show.
                Uart.write(Magic.bytes(" jitFrameCount="));
                printHex(jitFrameCount);
                Uart.write(Magic.bytes(" jitLocalCount="));
                printHex(jitLocalCount);
                Uart.putc((byte) 0x0A);
            }
            if (h != 0L)
            {
                faultDepth = 0;                                            // fault resolved by a handler: a later fault
                                                                           //   (incl. one inside the handler) is FRESH,
                                                                           //   not a nested unwind fault
                StackGuard.rearm(sp.toLong());                             // a StackOverflowError caught clear of the red zone
                Magic.resume(h, sp.toLong(), excWord, 1L, regs.toLong());  // x19..x28 as the handler's frame needs
            }
            long fs = frameSizeAt(pc);
            if (fs == 0L)
            {
                // No frame entry for this pc: the exception reached the TOP uncaught (past main/boot). A valid
                // Throwable here is an EXPECTED uncaught exception (e.g. a JDK test throwing to signal failure) --
                // report it like a JVM ("Exception in thread \"main\" <class>: <message>"), not a VM error. Only
                // an absent/invalid exception object means a real frame-table gap (overflowed/unregistered method).
                long xt = ea.loadLong();
                // IS IT ACTUALLY A THROWABLE? Everything below reads Throwable's LAYOUT off this object -- the
                // backtrace at +16..+72 and detailMessage after it -- so on any other object those are unrelated
                // instance fields, and the "stack trace" is FABRICATED from whatever they hold. That is not
                // hypothetical: a thrown non-Throwable printed a plausible-looking frame at pc 0x060B9DB8,
                // which was simply a heap reference in one of its fields, and it sent the diagnosis chasing a
                // wild branch that had never happened. Say what the object IS instead.
                DataReference thrType = Loader.throwableTypeAddr();
                boolean isThrowable = xt > 0x1000L
                        && (thrType.isZero() || VM.instanceOf(exc, thrType.toAddress()) != 0);
                if (xt > 0x1000L && !isThrowable)
                {
                    Uart.write(Magic.bytes("\nUNWIND: THROWN OBJECT IS NOT A THROWABLE -- "));
                    Loader.printClassName(Address.fromLong(xt).loadAddress());
                    Uart.write(Magic.bytes(" at "));
                    printHex(excWord);
                    Uart.write(Magic.bytes("\n  (no backtrace decoded: this object has no Throwable layout,"));
                    Uart.write(Magic.bytes(" so its fields are NOT frame pcs)\n"));
                    // WHERE the unwind gave up -- the one fact the class and address do not supply. `pc` is
                    // the site athrow (or a helper) handed us; naming the method containing it says whether
                    // the bad operand came from a compiled body or from somewhere with no frame entry at all.
                    Uart.write(Magic.bytes("  raised at pc="));
                    printHex(pc);
                    Uart.write(Magic.bytes(" sp="));
                    printHex(sp);
                    Uart.write(Magic.bytes("\n  in "));
                    StackTrace.printFrameAt(pc);
                    // IS IT A MIS-TYPED EXCEPTION RATHER THAN A WRONG OPERAND? joe-ng has produced
                    // wrong-typed objects before -- a `new` of a class the compile could not resolve once took
                    // the CURRENT class's TIB. If this object carries a Throwable-shaped payload (a String
                    // after the slots, pcs in the backtrace slots) then it IS an exception wearing the wrong Type, which is
                    // a completely different bug from athrow being handed the wrong value. Dump the head.
                    Uart.write(Magic.bytes("\n  words:"));
                    int wi = 0;
                    while (wi < 12)
                    {
                        Uart.write(Magic.bytes(" +"));
                        printDec(wi * 8);
                        Uart.putc(0x3D);
                        printHex(ea.plus(wi * 8L).loadLong());
                        wi += 1;
                    }
                    Uart.putc(0x0A);
                    Uart.write(Magic.bytes("  last fault esr="));
                    printHex(fault0Esr);
                    Uart.write(Magic.bytes(" elr="));
                    printHex(fault0Elr);
                    Uart.write(Magic.bytes(" far="));
                    printHex(fault0Far);
                    Uart.putc(0x0A);
                    VM.spin();
                }
                if (xt > 0x1000L)
                {
                    Uart.write(Magic.bytes("\nException in thread \"main\" "));
                    Loader.printClassName(Address.fromLong(xt).loadAddress());
                    long msg = RuntimeEntrypoints.throwableMessage(exc);     // Throwable.detailMessage, by name
                    if (msg > 0x1000L)
                    {
                        Uart.write(Magic.bytes(": "));
                        printStr(ObjectReference.fromLong(msg));
                    }
                    Uart.putc(0x0A);
                }
                else
                {
                    Uart.write(Magic.bytes("\nUNWIND LOST pc="));   // no valid exception object -> a genuine
                    printHex(pc);                                    //   frame-table gap, not an uncaught throw
                    Uart.write(Magic.bytes(" exc="));
                    printHex(excWord);
                    Uart.putc(0x0A);
                }
                // print the captured stack trace (method + SourceFile + line) as printStackTrace does.
                int fi = 0;
                while (fi < 8)
                {
                    Address fpc = ea.plus(16L + fi * 8L).loadAddress();
                    if (fpc.isZero())
                    {
                        break;
                    }
                    Uart.write(Magic.bytes("  at "));
                    StackTrace.printFrameAt(fpc);
                    Uart.putc(0x0A);
                    fi += 1;
                }
                // A trace that ran out of frame entries looks EXACTLY like one that reached the top, so say
                // which happened -- and say it only when the evidence is there. A code-looking word under the
                // stopped frame means there WAS a caller and these frames are INCOMPLETE; at the true top
                // (frameless VM.boot) that word is not a return address, so a healthy trace stays silent.
                if (fi > 0 && !traceStopPc.isZero() && DynamicLinker.plausibleCode(traceStopWord))
                {
                    Uart.write(Magic.bytes("  ... TRACE TRUNCATED -- no frame-table entry for pc="));
                    printHex(traceStopPc);
                    Uart.write(Magic.bytes("; the caller below it is:\n      at "));
                    StackTrace.printFrameAt(traceStopWord.minus(4L));
                    Uart.putc(0x0A);
                }
                if (fi == 0)
                {
                    // An EMPTY backtrace means captureTrace was handed a pc it could not walk from -- in practice a
                    // wild branch (a null/garbage dispatch slot: `blr 0` aborts, throwFromFault turns an address trap
                    // into an NPE, and unwind is then called with ELR = 0). Reported bare, that is a bare exception
                    // name with NO location at all, which is the least diagnosable thing this VM can print. The
                    // syndrome of the fault that made it is still in fault0*, so say it.
                    Uart.write(Magic.bytes("  <no backtrace -- raised at a pc with no frame entry>\n"));
                    if (fault0Elr != 0L || fault0Esr != 0L)
                    {
                        Uart.write(Magic.bytes("  last fault esr="));
                        printHex(fault0Esr);
                        Uart.write(Magic.bytes(" elr="));
                        printHex(fault0Elr);
                        Uart.write(Magic.bytes(" far="));
                        printHex(fault0Far);
                        Uart.putc(0x0A);
                        Uart.write(Magic.bytes("  at "));
                        StackTrace.printFrameAt(Address.fromLong(fault0Elr));
                        Uart.putc(0x0A);
                    }
                }
                while (true)
                {
                    Magic.wfe();    // uncaught at the top
                }
            }
            // Diagnostics only: -1 = no local entry covers this pc (its third word is the reference map since S2).
            long nrl = gcMapAt(pc);
            if (Loader.UNWIND_DUMP && nrl == -1L && pc.toLong() >= Heap.CODE_BASE)
            {
                // A JIT pc the FRAME table covers but the LOCAL table does not, though addJitFrame writes
                // both at the same index with the same range. Find the frame entry's index and print the
                // LOCAL entry sitting at that same index: identical ranges would mean the lookup is at
                // fault, different ones that the local table's memory has been written by something else.
                long i = 0L;
                while (i < jitFrameCount)
                {
                    Address fe = jitFrameTable.plus(i * 24L);
                    if (pc.toLong() >= fe.loadLong() && pc.toLong() < fe.plus(8L).loadLong())
                    {
                        Address le = jitLocalTable.plus(i * 24L);
                        Uart.write(Magic.bytes("  UNW MISS idx="));
                        printHex(i);
                        Uart.write(Magic.bytes(" frame[lo="));
                        printHex(fe.loadLong());
                        Uart.write(Magic.bytes(" hi="));
                        printHex(fe.plus(8L).loadLong());
                        Uart.write(Magic.bytes("] local[lo="));
                        printHex(le.loadLong());
                        Uart.write(Magic.bytes(" hi="));
                        printHex(le.plus(8L).loadLong());
                        Uart.write(Magic.bytes(" val="));
                        printHex(le.plus(16L).loadLong());
                        Uart.write(Magic.bytes("] tabs[frame="));
                        printHex(jitFrameTable);
                        Uart.write(Magic.bytes(" local="));
                        printHex(jitLocalTable);
                        Uart.write(Magic.bytes(" expect_local="));
                        printHex(Heap.JIT_TABLES + VM.JIT_FRAME_MAX * 24L);
                        Uart.write(Magic.bytes("]\n"));
                        i = jitFrameCount;
                    }
                    else
                    {
                        i = i + 1L;
                    }
                }
            }
            if (Loader.UNWIND_DUMP)
            {
                // What a popped frame's save area ACTUALLY holds, for the frames the image lookup changes.
                // [sp+0] is the saved LR (the walk already relies on it), so [sp+8+k*8] should be the saved
                // x19.. -- printing both says whether that is true rather than assuming it.
                Uart.write(Magic.bytes("  UNW pc="));
                printHex(pc);
                Uart.write(Magic.bytes(" img="));
                printHex(pc.toLong() < 0x02400000L ? 1L : 0L);
                Uart.write(Magic.bytes(" fs="));
                printHex(fs);
                Uart.write(Magic.bytes(" nrl="));
                printHex(nrl);
                Uart.write(Magic.bytes(" lr@0="));
                printHex(sp.loadLong());
                Uart.write(Magic.bytes(" x19@8="));
                printHex(sp.plus(8L).loadLong());
                Uart.write(Magic.bytes(" x20@16="));
                printHex(sp.plus(16L).loadLong());
                Uart.putc((byte) 0x0A);
            }
            restoreSaved(pc, sp, fs, regs);         // what this frame saved of its caller's x19..x28
            ObjectReference held = VM.syncMonitorAt(pc, sp);   // a synchronized method's inline thin lock: no
            if (!held.isNull())                     //   record names it, its frame does (compiler.ThinLock)
            {
                VMScheduler.monExit(held);
            }
            pc = sp.loadAddress().minus(4L);        // the call site (return address - one instruction)
            sp = sp.plus(fs);                       // pop this frame
            // A SYNCHRONIZED METHOD whose frame just went away must drop its implicit monitor, or an
            // exception leaving it leaks the lock for the rest of the boot -- trading a missing lock for a
            // permanent deadlock, which is strictly worse than the bug ACC_SYNCHRONIZED support fixes.
            // STRICTLY below the new sp, so a handler INSIDE a synchronized method keeps its own monitor:
            // its frame is not popped, and its normal return still pairs with monExitSync.
            VM.monUnwindSync(sp);
        }
    }

    /**
     * O2-3: the frame at {@code sp} (size {@code fs}, executing {@code pc}) is being popped; if it is opt code that
     * saved callee-saved registers, they are its CALLER's values, so they replace those in {@code regs}. The saved
     * set is bits 16..25 of the GC map's header word 9 (x19..x28; a Baseline map's word 9 is its out-args count,
     * below 0x10000), stored in register order in the frame's top words.
     */
    static void restoreSaved(Address pc, Address sp, long fs, Address regs)
    {
        long ma = VM.gcMapAt(pc);
        if (ma <= 0L)
        {
            return;
        }
        Address map = Address.fromLong(ma);
        if (map.loadInt() != 0x50414D47)
        {
            return;
        }
        int mask = (map.plus(36L).loadInt() >>> 16) & 0x3FF;
        if (mask == 0)
        {
            return;
        }
        if (!savedAt(map, pc))
        {
            return;                                 // outside the saved region: it never touched x19..x28
        }
        int n = 0;
        for (int r = 0; r < 10; r++)
        {
            n += (mask >>> r) & 1;
        }
        Address area = sp.plus(fs - 8L * n);
        int k = 0;
        for (int r = 0; r < 10; r++)
        {
            if ((mask & (1 << r)) != 0)
            {
                regs.plus(r * 8L).store(area.plus(k * 8L).loadLong());
                k += 1;
            }
        }
    }

    /**
     * Whether an opt frame stopped at {@code pc} had saved its callee-saved registers (shrink-wrapping, O2-3): the
     * bit, in the bitmap after the map's unique maps, of the first call site past {@code pc}. That is the call itself
     * for a callee's throw (pc = return address - 4) and athrow's own call into the unwinder for an athrow, both
     * in pc's block. Searched here rather than through FrameMaps.site, whose answer is static fields: two cores
     * can unwind at once. No site past pc (no call in the rest of the method): not saved.
     */
    private static boolean savedAt(Address map, Address pc)
    {
        long start = VM.codeStartAt(pc);
        if (start == 0L)
        {
            return false;
        }
        int pcWord = (int) ((pc.toLong() - start) >> 2);
        int nSites = map.plus(4L).loadInt();
        int bitWords = map.plus(24L).loadInt();
        int nUnique = map.plus(28L).loadInt();
        Address sites = map.plus(40L);
        int lo = 0;
        int hi = nSites;
        while (lo < hi)
        {
            int mid = (lo + hi) >>> 1;
            if (sites.plus(mid * 8L).loadInt() > pcWord)
            {
                hi = mid;
            }
            else
            {
                lo = mid + 1;
            }
        }
        if (lo >= nSites)
        {
            return false;
        }
        Address bits = sites.plus(nSites * 8L).plus((long) nUnique * bitWords * 4L);
        return ((bits.plus((lo >> 5) * 4L).loadInt() >>> (lo & 31)) & 1) != 0;
    }

    private static long findHandler(Address pc, ObjectReference exc)
    {
        long h = findHandlerIn(handlerTable, handlerCount, pc, exc);   // image methods
        if (h != 0L)
        {
            return h;
        }
        return findHandlerIn(jitHandlerTable, jitHandlerCount, pc, exc);   // metal-built / JIT'd methods
    }

    private static long findHandlerIn(Address table, long count, Address pc, ObjectReference exc)
    {
        long i = 0L;
        while (i < count)
        {
            Address e = table.plus(i * 32L);
            if (pc.toLong() >= e.loadLong() && pc.toLong() < e.plus(8L).loadLong())
            {
                long catchType = e.plus(24L).loadLong();
                if (catchType == 0L)
                {
                    return e.plus(16L).loadLong();      // catch-all: a finally, or catch_type 0
                }
                if ((catchType & CATCH_BY_NAME) != 0L)
                {
                    // Unresolved when the method compiled: resolve NOW, by name. Not registered means no match
                    // (see Loader.catchTypeByName) -- never "catch everything", which is what 0 used to say.
                    catchType = Loader.catchTypeByName(catchType & ~CATCH_BY_NAME);
                }
                if (catchType != 0L && instanceOf(exc, Address.fromLong(catchType)) != 0)
                {
                    return e.plus(16L).loadLong();
                }
            }
            i = i + 1L;
        }
        return 0L;
    }}
