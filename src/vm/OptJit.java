/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-30
 */
package vm;

import board.Uart;
import classfile.ClassReader;
import compiler.Baseline;
import compiler.Symbols;
import asm.A64Enc;
import compiler.opt.OptCompiler;
import magic.Address;
import magic.DataReference;
import magic.Magic;

/**
 * The optimizing tier on the board (O4-1b): a method body compiled by {@code compiler.opt} instead of Baseline,
 * through the same {@link Symbols} the board's Baseline uses, with its implicit checks on (O4-1a). Until O4-2's
 * counters choose methods, {@code optjit=1} in {@code /etc/init} makes EVERY board compile try this tier first -- the
 * stress mode that proves the board's opt code behaves as Baseline's before anything relies on it.
 *
 * <p>A method the tier does not take -- an opcode or shape it does not cover, a class that must not be interrupted,
 * an internal failure -- answers null and Baseline compiles it, counted by outcome, so coverage is a number the board
 * reports (the /threads page).
 */
final class OptJit
{
    private OptJit()
    {
    }

    /**
     * Bodies longer than this many bytecode bytes stay on Baseline: HotSpot's {@code HugeMethodLimit} (8000) with
     * {@code DontCompileHugeMethods}. The tier's dataflow sets grow as blocks x values, and with the board's checks a
     * table initializer -- {@code jdk.internal.math.MathUtils.<clinit>}, 10,629 bytes of array stores -- exhausted the
     * heap compiling (ReflectArrayProbe under optjit=1, O4-1b).
     */
    static final int HUGE_METHOD = 8000;

    /** The most one compile's liveness sets may take ({@code OptCompiler.memoryBudget}): 4 MiB. */
    static final long MEMORY_BUDGET = 4L * 1024L * 1024L;

    /** {@code optjit=1}: every board compile tries the optimizing tier first. */
    static int on;

    /** {@code optjit=<prefix>}: only classes whose name starts with it (a bisect), as {u2 len}{bytes}; else null. */
    static byte[] prefix;

    /** Whether the current class is selected: every class, or one whose name starts with {@link #prefix}. */
    private static boolean selected(ClassFileView v)
    {
        if (prefix == null)
        {
            return true;
        }
        Address name = v.base.toAddress().plus(v.thisNameOff);
        int len = (name.loadUnsignedByte() << 8) | name.plus(1).loadUnsignedByte();
        int n = prefix.length;
        if (len < n)
        {
            return false;
        }
        int i = 0;
        while (i < n)
        {
            if (name.plus(2 + i).loadUnsignedByte() != (prefix[i] & 0xFF))
            {
                return false;
            }
            i += 1;
        }
        return true;
    }

    static int compiled;          // bodies the tier produced (counted on the real pass only)
    static int declined;          // ... it did not take: Baseline compiled them
    static int failed;            // ... where it failed inside (an allocation check, or a throw): Baseline again
    static long words;            // code words it produced
    static long ticks;            // CNTPCT ticks spent in it, every pass

    /** O4-3a: inline same-class callees ({@link BoardCallees}); {@code optinline=0} turns it off for an A/B. */
    static boolean inline = true;

    /** O5-2 D3: while an OSR body compiles, the length of its prologue -- the bci shift between the compiled code and
     *  the method's own, which the receiver profile and the no-speculation list are keyed by. */
    static int osrShift;

    /** After a relocatable {@link #compile}: something read the base that no fixup covers. */
    static boolean lastBaseRead;

    /**
     * Compile the current class's method body {@code code} with the optimizing tier at {@code base} (0 and
     * {@code relocatable} on the compile-once path), or answer null for Baseline. {@code real} is false on the
     * two-pass path's sizing compile, which must give the same answer and the same size as the real one.
     */
    static CompileResult compile(long codeAddr, byte[] code, int descOff, boolean isStatic, boolean isSync,
                                 int maxLocals, int[] es, int[] ee, int[] eh, int[] ec, int n, Symbols syms,
                                 long base, boolean relocatable, boolean real)
    {
        ClassFileView v = Loader.gView;
        long hotCell = firstCell;                    // read once: a nested compile sets its own
        firstCell = 0L;
        if (!selected(v))
        {
            return null;
        }
        if (code.length > HUGE_METHOD)
        {
            if (real)
            {
                declined += 1;                       // HotSpot's DontCompileHugeMethods
            }
            return null;
        }
        if (ClassReader.implementsDirectly(v.bytes, v.cp, v.afterCp, Baseline.UNINTERRUPTIBLE_HASH))
        {
            if (real)
            {
                declined += 1;                       // interrupt code stays on Baseline (2026-11-27)
            }
            return null;
        }
        long t0 = Magic.readCNTPCT_EL0();
        OptCompiler oc = new OptCompiler();
        int r;
        try
        {
            r = oc.compile(v.bytes, v.cp, v.cpTag, code, descOff, isStatic, isSync, maxLocals, es, ee, eh, ec, n);
            if (r == OptCompiler.ACCEPTED)
            {
                oc.inliner = inline ? new BoardCallees(codeAddr, syms) : null;   // O4-3a: same-class callees
                oc.relocatable = relocatable;
                oc.entryNop = Deopt.entryNop() || hotCell != 0L;   // O5-2 D2: so the body can be made not entrant
                oc.hotCell = hotCell;               // an opt-first body counts its entries (tier-up)
                oc.memoryBudget = MEMORY_BUDGET;
                r = oc.generateA64(syms, false, base, code.length);
            }
        }
        catch (RuntimeException e)
        {
            r = OptCompiler.MALFORMED;               // an internal check threw: the method is Baseline's
        }
        ticks += Magic.readCNTPCT_EL0() - t0;
        if (r != OptCompiler.ACCEPTED)
        {
            if (real)
            {
                if (r == OptCompiler.MALFORMED)
                {
                    failed += 1;
                }
                else
                {
                    declined += 1;
                }
            }
            return null;
        }
        lastBaseRead = relocatable && oc.baseRead;
        if (real && prefix != null)
        {
            Uart.write(Magic.bytes("optjit: "));                 // a bisect names what it compiled
            Loader.printNameAt(v.base.toAddress(), v.thisNameOff);
            Uart.putc(0x20);
            Loader.printNameAt(v.base.toAddress(), descOff);
            Uart.write(Magic.bytes(" bytes="));
            VM.printDec(code.length);
            Uart.write(Magic.bytes(" words="));
            VM.printDec(oc.words().length);
            Uart.write(Magic.bytes(" inlined="));
            VM.printDec(oc.inline() == null ? 0 : oc.inline().nSites);
            Uart.putc(0x0A);
        }
        if (real)
        {
            compiled += 1;
            words += oc.words().length;
            lastCompile = oc;                       // O4-5: its patch points, once the body is installed
        }
        return new CompileResult(oc, ec);
    }

    /** With {@code optjit=1}: {@code optjit: compiled=N declined=N failed=N words=N ms=N}, after a program's main. */
    static void report()
    {
        if (on == 0 && !hotReport)
        {
            return;
        }
        Uart.write(Magic.bytes("optjit: compiled="));
        VM.printDec(compiled);
        Uart.write(Magic.bytes(" declined="));
        VM.printDec(declined);
        Uart.write(Magic.bytes(" failed="));
        VM.printDec(failed);
        Uart.write(Magic.bytes(" words="));
        VM.printDec((int) words);
        Uart.write(Magic.bytes(" ms="));
        VM.printDec((int) (ticks * 1000L / Magic.readCNTFRQ_EL0()));
        Uart.write(Magic.bytes(" inlined="));
        VM.printDec(BoardCallees.inlined);
        Uart.write(Magic.bytes(" nested="));
        VM.printDec(BoardCallees.nestedInlined);
        Uart.write(Magic.bytes(" exact="));
        VM.printDec(compiler.opt.A64Select.exactTests);
        Uart.write(Magic.bytes(" castsElided="));
        VM.printDec(compiler.opt.A64Select.castsElided);
        Uart.write(Magic.bytes(" oldNews="));
        VM.printDec(compiler.opt.A64Select.pretenuredNews);
        Uart.write(Magic.bytes(" pretenuredTypes="));
        VM.printDec(Nursery.pretenuredTypes);
        Uart.write(Magic.bytes(" lambdas="));
        VM.printDec(compiler.opt.A64Select.lambdas);
        Uart.write(Magic.bytes(" litEq="));
        VM.printDec(compiler.opt.A64Select.literalEquals);
        Uart.write(Magic.bytes(" devirt="));
        VM.printDec(compiler.opt.A64Select.devirtualized);
        Uart.write(Magic.bytes(" sharedThrows="));
        VM.printDec(compiler.opt.A64Select.sharedThrows);
        Uart.write(Magic.bytes(" foreign="));
        VM.printDec(BoardCallees.inlinedForeign);
        Uart.write(Magic.bytes(" needsPool="));
        VM.printDec(BoardCallees.foreignNeedsPool);
        Uart.write(Magic.bytes(" pooled="));
        VM.printDec(BoardCallees.foreignPooled);
        Uart.write(Magic.bytes(" swaps="));
        VM.printDec((int) ForeignPool.swaps);
        Uart.write(Magic.bytes(" guarded="));
        VM.printDec(BoardCallees.guardedInlined);
        Uart.write(Magic.bytes(" gnoclass="));
        VM.printDec(BoardCallees.guardNoClass);
        Uart.write(Magic.bytes(" gdeclined="));
        VM.printDec(BoardCallees.guardDeclined);
        Uart.write(Magic.bytes(" cha="));
        VM.printDec(BoardCallees.chaInlined);
        Uart.write(Magic.bytes(" choverridden="));
        VM.printDec(BoardCallees.chaOverridden);
        Uart.write(Magic.bytes(" chdeclined="));
        VM.printDec(BoardCallees.chaDeclined);
        Uart.write(Magic.bytes(" chnoclass="));
        VM.printDec(BoardCallees.chaNoClass);
        Uart.write(Magic.bytes(" chnoentry="));
        VM.printDec(BoardCallees.chaNoEntry);
        Uart.write(Magic.bytes(" patchpts="));
        VM.printDec(ChaDeps.installed);
        Uart.write(Magic.bytes(" broken="));
        VM.printDec(ChaDeps.invalidated);
        Uart.write(Magic.bytes(" chq="));
        VM.printDec(ChaDeps.queries);
        Uart.write(Magic.bytes(" chus="));
        VM.printDec((int) (ChaDeps.checkTicks * 1000000L / Magic.readCNTFRQ_EL0()));
        Uart.write(Magic.bytes(" prof="));
        VM.printDec(ReceiverProfile.rows());
        Uart.write(Magic.bytes(" read="));
        VM.printDec(ReceiverProfile.sites);
        Uart.write(Magic.bytes(" unreached="));
        VM.printDec(ReceiverProfile.unreached);
        Uart.write(Magic.bytes(" mono="));
        VM.printDec(ReceiverProfile.mono);
        Uart.write(Magic.bytes(" major="));
        VM.printDec(ReceiverProfile.major);
        Uart.write(Magic.bytes(" poly="));
        VM.printDec(ReceiverProfile.poly);
        if (hotReport)
        {
            Uart.write(Magic.bytes(" counted="));
            VM.printDec(nCells);
            Uart.write(Magic.bytes(" hot="));
            VM.printDec(hot);
            Uart.write(Magic.bytes(" recompiled="));
            VM.printDec(recompiled);
            Uart.write(Magic.bytes(" reused="));
            VM.printDec(reused);
            Uart.write(Magic.bytes(" redirected="));
            VM.printDec(redirected);
            Uart.write(Magic.bytes(" kept="));
            VM.printDec(notRecompiled);
            Uart.write(Magic.bytes(" rms="));
            VM.printDec((int) (recompileTicks * 1000L / Magic.readCNTFRQ_EL0()));
            Uart.write(Magic.bytes(" bg="));
            VM.printDec(bgDone);
            Uart.write(Magic.bytes(" queued="));
            VM.printDec(queued);
            Uart.write(Magic.bytes(" qfull="));
            VM.printDec(queueFull);
            Uart.write(Magic.bytes(" waitmax="));
            VM.printDec((int) (bgWaitMax * 1000L / Magic.readCNTFRQ_EL0()));
            Uart.write(Magic.bytes(" null="));
            VM.printDec(implicitChecks);
            Uart.write(Magic.bytes(" traps="));
            VM.printDec((int) VM.implicitNullTraps);
            Uart.write(Magic.bytes(" trapsites="));
            VM.printDec(trapSites);
            Uart.write(Magic.bytes(" deopts="));
            VM.printDec((int) Deopt.traps);
            Uart.write(Magic.bytes(" resumes="));
            VM.printDec((int) Deopt.resumeCompiles);
            Uart.write(Magic.bytes(" osr="));
            VM.printDec(Osr.compiled);
            Uart.write(Magic.bytes(" osrdeclined="));
            VM.printDec(Osr.declined);
            Uart.write(Magic.bytes(" osrentered="));
            VM.printDec(Osr.entered);
            Uart.write(Magic.bytes(" osrdropped="));
            VM.printDec(Osr.dropped);
            Uart.write(Magic.bytes(" traparms="));
            VM.printDec(compiler.opt.Inliner.trapArms);
            Uart.write(Magic.bytes(" ctraps="));
            VM.printDec((int) Deopt.classTraps);
            Uart.write(Magic.bytes(" chatraps="));
            VM.printDec((int) Deopt.chaTraps);
            Uart.write(Magic.bytes(" notentrant="));
            VM.printDec(notEntrant);
            Uart.write(Magic.bytes(" nospec="));
            VM.printDec(Deopt.nNoSpec);
            Uart.write(Magic.bytes(" gaveup="));
            VM.printDec(gaveUp);
        }
        Uart.putc(0x0A);
    }

    // ---- O4-2: hotness counters in Baseline bodies -------------------------------------------------------------

    /**
     * The hotness threshold: Baseline bodies count entries and back edges down from it; {@code opthot=<n>} in
     * {@code /etc/init} sets it, {@code opthot=0} turns the counters off. ON BY DEFAULT since O4-2c, at 30,000 --
     * one counter for both kinds of event, so between HotSpot's {@code Tier4CompileThreshold} (15,000) and
     * {@code Tier4BackEdgeThreshold} (40,000). MEASURED on the Pi (FrameBench x3 in one boot, the /run define of its
     * 5 classes; counters only: define 388 ms): 1,000 -> define 617 ms (214 recompiles, 1,068 ms recompiling);
     * 10,000 -> 443 ms (88, 419 ms); 30,000 -> 395 ms (59, 252 ms), with fib(32) at 49-51 ms and the total at
     * 457-474 ms after the first run (Baseline: 65.0 and 514). The recompile is synchronous, so a lower threshold
     * charges the program the compiles of whatever it warms.
     */
    static long hotThreshold = 30000L;

    /** {@code opthot=} was given: print the counters after a program's main. */
    static boolean hotReport;

    /**
     * A counter cell, 48 bytes: what a recompile needs to find the method again without its compile's context.
     * <pre>
     *   +0   count            down from hotThreshold; OPT_HOT at zero
     *   +8   bytecode address the method's code, inside its class blob
     *   +16  class blob
     *   +24  Baseline entry   the counted body (its first word is the patchable NOP); 0 = not installed yet, or
     *                         given up on; tagged |1 = recompiled, the rest is the optimizing tier's body
     *   +32  blob length << 32 | the class's name offset
     *   +40  descriptor offset | isStatic << 32 | isSync << 33 | O5-2 D2: times made not entrant << 34
     *   +48  O4-4a: 1 + the index of the body's first receiver-profile row (0 = none; {@link ReceiverProfile})
     *   +56  O5-2 D2: the counted Baseline body, kept while +24 names the optimizing one (to go back to it)
     * </pre>
     */
    static final int CELL_BYTES = 64;
    static final long CELL_BASELINE = 56L;
    static final long CELL_ROWS = 48L;
    static final int MAX_CELLS = 16384;

    /** The cells, in one mature data block: their addresses are baked into code, so they must never move. */
    private static DataReference cells;
    private static int nCells;

    static int hot;               // counters that reached zero
    static int cellsFull;         // bodies compiled without a counter: the table was full
    static int recompiled;        // hot bodies the tier recompiled and whose Baseline entry now branches to it
    static int reused;            // ... whose method another body's recompile had already compiled
    static int notRecompiled;     // hot bodies the tier declined (or the entry could not be patched): Baseline stays
    static int redirected;        // lazy holders (memo, offset cell, stub literal) moved off a patched entry
    static long recompileTicks;   // CNTPCT ticks spent recompiling, under the loader lock

    /**
     * A counter cell for the Baseline body of the method at bytecode address {@code code} in the class blob at
     * {@code blob}, or 0 (counters off, or the table is full). Under the loader lock, like every compile.
     */
    static long newCell(long code, long blob, int blobLen, int nameOff, int descOff, int isStatic, int isSync)
    {
        if (hotThreshold == 0L)
        {
            return 0L;
        }
        if (cells.isZero())
        {
            cells = Heap.allocData(MAX_CELLS * CELL_BYTES);
        }
        if (nCells >= MAX_CELLS)
        {
            cellsFull += 1;
            return 0L;
        }
        Address c = cells.toAddress().plus((long) nCells * CELL_BYTES);
        nCells += 1;
        c.store(hotThreshold);
        c.plus(8L).store(code);
        c.plus(16L).store(blob);
        c.plus(24L).store(0L);
        c.plus(32L).store(((long) blobLen << 32) | ((long) nameOff & 0xFFFFFFFFL));
        c.plus(40L).store(((long) descOff & 0xFFFFFFFFL) | ((long) isStatic << 32) | ((long) isSync << 33));
        c.plus(CELL_ROWS).store(0L);
        c.plus(CELL_BASELINE).store(0L);
        return c.toLong();
    }

    // ---- Tier-up of opt-first bodies (optjit=1) ------------------------------------------------------------------

    /**
     * {@code opttier=0} turns this off. A body the tier compiles FIRST ({@code optjit=1}) has no profile and is
     * compiled before most classes are loaded, so its virtual calls stay calls -- MEASURED on the Pi, 2026-12-15,
     * AWFY against the default (Baseline first): Richards 844 -> 1940 ms, NBody 558 -> 1174, Towers 354 -> 526.
     * Such a body now counts its entries down in a counter cell like a Baseline body's (no call: the count is three
     * instructions), and the compiler task recompiles it once the count is used up, with the classes loaded by then.
     * HotSpot's tiered ahead-of-time code is the precedent: it carries invocation counters and is recompiled when
     * hot. NOT done: back edges are not counted, and the recompile has no receiver profile (only class hierarchy
     * analysis can inline its dispatches).
     */
    static boolean tierUp = true;

    /** Set by the loader just before {@link #compile}: the cell the opt-first body is to count in; 0 = none. */
    static long firstCell;

    static int firstBodies;       // opt-first bodies installed with a counter
    static int firstHot;          // ... whose count ran out and which the compiler task took
    private static final long FIRST = 1L << 63;       // cell +40: the counted body is an opt-first one

    /**
     * The opt-first body counting in {@code cell} is installed at {@code body}. Only the first install counts: the
     * recompile of the same method comes through the same install path. Under the loader lock.
     */
    static void setFirstBody(long cell, long body)
    {
        Address c = Address.fromLong(cell);
        if (c.plus(24L).loadLong() != 0L)
        {
            return;
        }
        c.plus(40L).store(c.plus(40L).loadLong() | FIRST);
        c.plus(24L).store(body);
        firstBodies += 1;
        if (compilerTask < 0)
        {
            startCompiler();                            // it is what reads the counts
        }
    }

    /** The compiler task, every 20 ms it has nothing queued: recompile the opt-first bodies whose count ran out. */
    private static void scanFirst()
    {
        int k = 0;
        while (k < nCells)
        {
            Address c = cells.toAddress().plus((long) k * CELL_BYTES);
            k += 1;
            if (c.plus(40L).loadLong() >= 0L || c.loadLong() > 0L)
            {
                continue;                               // not an opt-first body, or not hot yet
            }
            long body = c.plus(24L).loadLong();
            if (body == 0L || (body & 1L) != 0L)
            {
                continue;                               // given up on, or done
            }
            firstHot += 1;
            long t0 = Magic.readCNTPCT_EL0();
            VM.loaderLock(VM.LOCK_OPT_HOT);
            try
            {
                recompileLocked(c);
            }
            catch (Throwable t)
            {
                notRecompiled += 1;
                c.plus(24L).store(0L);                  // never again
            }
            finally
            {
                VM.loaderUnlock();
            }
            recompileTicks += Magic.readCNTPCT_EL0() - t0;
            bgDone += 1;
        }
    }

    /** Baseline bodies given a counter cell. */
    static int counted()
    {
        return nCells;
    }

    /** Cells allocated (CodeMap: {@link #cellBody} and {@link #cellBaseline} for k below this). */
    static int cellCount()
    {
        return nCells;
    }

    /** Cell {@code k}'s body word: the counted Baseline body, or the optimizing body with bit 0 set once recompiled. */
    static long cellBody(int k)
    {
        return cells.toAddress().plus((long) k * CELL_BYTES).plus(24L).loadLong();
    }

    /** Cell {@code k}'s Baseline body once it has been recompiled, else 0. */
    static long cellBaseline(int k)
    {
        return cells.toAddress().plus((long) k * CELL_BYTES).plus(CELL_BASELINE).loadLong();
    }

    /** Cells whose body has been recompiled by the optimizing tier. */
    static int recompiledCells()
    {
        int n = 0;
        int k = 0;
        while (k < nCells)
        {
            if ((cellBody(k) & 1L) != 0L)
            {
                n += 1;
            }
            k += 1;
        }
        return n;
    }

    /** The counted Baseline body of {@code cell} is installed at {@code body}. */
    static void setBody(long cell, long body)
    {
        Address.fromLong(cell).plus(24L).store(body);
    }

    /**
     * {@link compiler.Symbols#OPT_HOT}: the counter in {@code cell} reached zero. Recompile the method with the
     * optimizing tier and turn the Baseline body's entry NOP into a branch to it -- HotSpot's "not entrant": every
     * later call through any holder of the old entry (a registry buffer, a TIB slot, a cell, a baked BL) lands in
     * the new body, and the activation that got here finishes in Baseline. 0 is the boot's force-compile call.
     */
    static void hot(long cell)
    {
        if (cell == 0L)
        {
            return;
        }
        hot += 1;
        long body = Address.fromLong(cell).plus(24L).loadLong();
        if (body == 0L || (body & 1L) != 0L)
        {
            return;                                     // not installed yet, given up on, or done
        }
        if (background && enqueue(cell))
        {
            rearm(cell);
            return;                                     // the compiler task takes it; this activation stays Baseline
        }
        long t0 = Magic.readCNTPCT_EL0();
        VM.loaderLock(VM.LOCK_OPT_HOT);                 // the compile context is static: one compiler at a time
        try
        {
            recompileLocked(Address.fromLong(cell));
        }
        finally
        {
            VM.loaderUnlock();
        }
        recompileTicks += Magic.readCNTPCT_EL0() - t0;
        rearm(cell);
    }

    /**
     * O5-2 D3: count again from the threshold once the body is queued or compiled (not when it was given up). Calls
     * take the patched entry from then on, so only Baseline activations already running count down -- a second zero
     * at a loop header is a long-running loop, and {@link Osr} replaces it.
     */
    private static void rearm(long cell)
    {
        Address c = Address.fromLong(cell);
        if (Osr.on && c.plus(24L).loadLong() != 0L)
        {
            c.store(hotThreshold);
        }
    }

    // ---- O4-6: background compilation ----------------------------------------------------------------------------

    /**
     * {@code optbg=0}: recompile on the thread whose counter ran out, under the loader lock, as O4-2b did. Otherwise
     * a hot body is queued for the compiler task and its caller goes on in Baseline -- HotSpot's background
     * compilation ({@code BackgroundCompilation}, on by default): the program stops paying for the compiles of what
     * it warms, and the Pi's idle cores do them.
     */
    static boolean background = true;

    private static final int QUEUE = 256;
    private static final long[] queue = new long[QUEUE];       // counter cells, oldest at qHead
    private static final long[] queuedAt = new long[QUEUE];    // ... and the CNTPCT each was queued at
    private static int qHead;
    private static int qCount;
    private static int qLock = -1;                             // kernel semaphore used as the queue's mutex
    private static int qReady = -1;                            // ... and one counting the queued cells
    private static int compilerTask = -1;

    static int queued;            // hot bodies handed to the compiler task
    static int queueFull;         // ... not: the queue was full, so the caller compiled
    static int bgDone;            // recompiles the compiler task ran
    static int implicitChecks;    // O5-1: null checks optimizing bodies left to their access (page 0 unmapped)
    static int trapSites;         // O5-2: deoptimization traps installed in optimizing bodies
    static long bgWaitTicks;      // CNTPCT from queued to the compile's end, summed
    static long bgWaitMax;        // ... the longest

    /** Queue {@code cell} for the compiler task (starting it on first use); false when the caller must compile. */
    private static boolean enqueue(long cell)
    {
        if (compilerTask < 0 && !startCompiler())
        {
            return false;
        }
        VMScheduler.semWait(qLock);
        boolean ok = qCount < QUEUE;
        if (ok)
        {
            int at = (qHead + qCount) % QUEUE;
            queue[at] = cell;
            queuedAt[at] = Magic.readCNTPCT_EL0();
            qCount += 1;
            queued += 1;
        }
        else
        {
            queueFull += 1;
        }
        VMScheduler.kernelPost(qLock);
        if (ok)
        {
            VMScheduler.kernelPost(qReady);
        }
        return ok;
    }

    /** Start the compiler task once; false (and background off) when the image holds no entry for it. */
    private static boolean startCompiler()
    {
        VM.loaderLock(VM.LOCK_OPT_HOT);                 // two first hots must not start two tasks
        try
        {
            if (compilerTask >= 0)
            {
                return true;
            }
            long entry = VM.optCompilerTaskAddr;
            if (entry == 1L)
            {
                compilerTask();                         // never runs: makes the writer compile + stash compilerTask
            }
            if (entry == 0L)
            {
                background = false;
                return false;
            }
            qLock = VMScheduler.kernelSem(1);
            qReady = VMScheduler.kernelSem(0);
            compilerTask = VMScheduler.spawnKernel(entry);
            return true;
        }
        finally
        {
            VM.loaderUnlock();
        }
    }

    /** The compiler task: take a queued cell, recompile it under the loader lock, repeat. Never returns. */
    static void compilerTask()
    {
        while (true)
        {
            if (firstBodies == 0)
            {
                VMScheduler.semWait(qReady);
            }
            else if (!VMScheduler.semWaitTimeout(qReady, 20L))
            {
                scanFirst();                            // nothing queued: read the opt-first bodies' counts
                continue;
            }
            VMScheduler.semWait(qLock);
            long cell = queue[qHead];
            long at = queuedAt[qHead];
            qHead = (qHead + 1) % QUEUE;
            qCount -= 1;
            VMScheduler.kernelPost(qLock);
            long t0 = Magic.readCNTPCT_EL0();
            VM.loaderLock(VM.LOCK_OPT_HOT);
            try
            {
                recompileLocked(Address.fromLong(cell));
            }
            catch (Throwable t)
            {
                notRecompiled += 1;                     // a compile that threw: the body stays Baseline
            }
            finally
            {
                VM.loaderUnlock();
            }
            long t1 = Magic.readCNTPCT_EL0();
            recompileTicks += t1 - t0;
            bgDone += 1;
            bgWaitTicks += t1 - at;
            if (t1 - at > bgWaitMax)
            {
                bgWaitMax = t1 - at;
            }
        }
    }

    /** O4-5: the optimizing compile the current recompile made; null when it made none (or reused a body). */
    private static compiler.opt.OptCompiler lastCompile;

    private static void recompileLocked(Address c)
    {
        long body = c.plus(24L).loadLong();
        if (body == 0L || (body & 1L) != 0L)
        {
            return;                                     // another core's counter got here first
        }
        long code = c.plus(8L).loadLong();
        ReceiverProfile.tally(c);                       // O4-4a: what the body's call sites saw
        long opt = doneFor(code);
        if (opt != 0L)
        {
            reused += 1;
        }
        else
        {
            ReceiverProfile.reading = c.toLong();       // O4-4b: the profile the guarded inlines read
            ChaDeps.clearPending();                     // O4-5: the dependencies this compile's inlines rest on
            lastCompile = null;
            try
            {
                opt = compileFor(c, code);
            }
            finally
            {
                ReceiverProfile.reading = 0L;
            }
        }
        if (opt == 0L || !patchEntry(body, opt))
        {
            c.plus(24L).store(0L);                      // never again: the count is below zero and stays there
            notRecompiled += 1;
            return;
        }
        c.plus(CELL_BASELINE).store(body);
        Heap.pinCodeAt(Address.fromLong(body));         // O5-2 D2: making opt not entrant branches back here
        c.plus(24L).store(opt | 1L);
        if (lastCompile != null)
        {
            // O4-5: the body is pinned now, so its patch points stay code; after the cell names it, so a dependency
            // already broken makes it not entrant (D2)
            ChaDeps.commit(lastCompile, opt);
            lastCompile = null;
        }
        recompiled += 1;
        redirected += LazyCompiler.redirectBody(body, opt);   // the holders that can name the new body directly
        if (dump != 0)
        {
            dumpBody(opt);
        }
    }

    /** {@code optdump=1}: print every recompiled body's words (a debug aid; name them with codemap=1). */
    static int dump;

    /** {@code optdump <start> <word> <word> ...} up to the end of the body's code block, 8 words a line. */
    private static void dumpBody(long opt)
    {
        long end = Heap.codeBlockEndAt(Address.fromLong(opt)).toLong();
        long a = opt;
        while (a < end)
        {
            Uart.write(Magic.bytes("optdump "));
            VM.printHex(a);
            int k = 0;
            while (k < 8 && a < end)
            {
                Uart.putc(0x20);
                VM.printHex((long) Address.fromLong(a).loadInt() & 0xFFFFFFFFL);
                a += 4L;
                k += 1;
            }
            Uart.putc(0x0A);
        }
    }

    /** The optimizing tier's body for the method at {@code code}, if another counted body of it got one; else 0. */
    private static long doneFor(long code)
    {
        Address c = cells.toAddress();
        int k = 0;
        while (k < nCells)
        {
            long b = c.plus(24L).loadLong();
            if ((b & 1L) != 0L && c.plus(8L).loadLong() == code)
            {
                return b & ~1L;
            }
            c = c.plus((long) CELL_BYTES);
            k += 1;
        }
        return 0L;
    }

    /**
     * O5-2: a deopt resume body for the method whose optimizing body starts at {@code opt}: Baseline, its bytecode
     * {@code prologue} followed by the method's own (Loader.compileDeopt), compiled in the class context of the
     * counter cell the body was installed through. 0 when no cell names that body, or the class is gone. The
     * caller holds the loader lock.
     */
    static long compileResume(long opt, byte[] prologue)
    {
        long cell = cellOf(opt);                        // D2: also a body made not entrant, a frame still in it
        if (cell == 0L)
        {
            return 0L;
        }
        Address c = Address.fromLong(cell);
        long blob = c.plus(16L).loadLong();
        long w32 = c.plus(32L).loadLong();
        long w40 = c.plus(40L).loadLong();
        int blobLen = (int) (w32 >>> 32);
        int nameOff = (int) w32;
        int reg = ClassRegistry.classRegByNameAt(Address.fromLong(blob), nameOff);
        if (reg < 0 || ClassRegistry.clTab[reg].base.toAddress().toLong() != blob)
        {
            return 0L;
        }
        LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(Address.fromLong(blob)), blobLen, reg);
        return Loader.compileDeopt(c.plus(8L).loadLong(), (int) w40, (int) ((w40 >>> 32) & 1L), prologue);
    }

    // ---- O5-2 D2: not entrant ----------------------------------------------------------------------------------

    /** A body made not entrant this many times stays Baseline (HotSpot's {@code PerMethodRecompilationCutoff}). */
    static final int MAX_INVALIDATIONS = 8;

    static int notEntrant;        // optimizing bodies made not entrant
    static int gaveUp;            // ... whose method then stayed Baseline (MAX_INVALIDATIONS)

    /** Bodies made not entrant, and the cell each was installed through: a frame still in one may trap. */
    private static long[] deadOpt = new long[16];
    private static long[] deadCell = new long[16];
    private static int nDead;

    /** The cell an optimizing body was installed through -- current, or made not entrant since; 0 if none. */
    private static long cellOf(long opt)
    {
        int k = 0;
        while (k < nCells)
        {
            Address c = cells.toAddress().plus((long) k * CELL_BYTES);
            if (c.plus(24L).loadLong() == (opt | 1L))
            {
                return c.toLong();
            }
            k += 1;
        }
        int i = 0;
        while (i < nDead)
        {
            if (deadOpt[i] == opt)
            {
                return deadCell[i];
            }
            i += 1;
        }
        return 0L;
    }

    /** The bytecode address of the method the optimizing body {@code opt} compiles; 0 if no cell names it. */
    static long codeOf(long opt)
    {
        long c = cellOf(opt);
        return c == 0L ? 0L : Address.fromLong(c).plus(8L).loadLong();
    }

    /**
     * Make the optimizing body {@code opt} not entrant (HotSpot's make_not_entrant): its entry NOP becomes a B to the
     * Baseline body it replaced, whose entry is a NOP again, so every holder of either lands in Baseline; the holders
     * redirected to {@code opt} go back; and the counter starts over, so the method is recompiled -- without what
     * failed -- once it is hot again. A frame already in {@code opt} finishes there (its failed speculation traps).
     * Under the loader lock. False when no cell names the body as installed (made not entrant already).
     */
    static boolean invalidate(long opt)
    {
        if (cells.isZero())
        {
            return false;
        }
        long base = 0L;
        Address c = cells.toAddress();
        int k = 0;
        while (k < nCells)
        {
            if (c.plus(24L).loadLong() == (opt | 1L))
            {
                long b = c.plus(CELL_BASELINE).loadLong();
                Address entry = Address.fromLong(b);
                if (b != 0L && entry.loadInt() == A64Enc.b((int) ((opt - b) >> 2)))
                {
                    entry.store(A64Enc.nop());          // B and NOP: both safe to swap under a running core
                    Heap.publishCode(entry, entry.plus(4L));
                }
                if (b != 0L)
                {
                    LazyCompiler.redirectBody(opt, b);  // the holders a recompile moved to opt
                }
                long w40 = c.plus(40L).loadLong();
                long times = ((w40 >>> 34) & 0xFFL) + 1L;
                c.plus(40L).store((w40 & (FIRST | 0x3_FFFF_FFFFL)) | (times << 34));
                if (times >= MAX_INVALIDATIONS || b == 0L)
                {
                    c.plus(24L).store(0L);              // given up: Baseline for good
                    c.store(-1L);
                    gaveUp += 1;
                }
                else
                {
                    c.plus(24L).store(b);               // counted again: hot once more, it recompiles
                    c.store(hotThreshold);
                }
                if (base == 0L)
                {
                    base = b;
                }
                dead(opt, c.toLong());
            }
            c = c.plus((long) CELL_BYTES);
            k += 1;
        }
        if (base == 0L)
        {
            return false;
        }
        Address at = Address.fromLong(opt);
        long delta = (base - opt) >> 2;
        if (at.loadInt() == A64Enc.nop() && delta < (1L << 25) && delta >= -(1L << 25))
        {
            at.store(A64Enc.b((int) delta));
            Heap.publishCode(at, at.plus(4L));
        }
        notEntrant += 1;
        return true;
    }

    /** O5-2 D3: the OSR body {@code osr} is the method of {@code cell}'s: its trap resumes and failed guards find it. */
    static void alias(long osr, long cell)
    {
        dead(osr, cell);
    }

    /** O5-2 D3: the optimizing compile the last recompile or OSR compile made (its patch points), and forget it. */
    static OptCompiler takeLastCompile()
    {
        OptCompiler oc = lastCompile;
        lastCompile = null;
        return oc;
    }

    private static void dead(long opt, long cell)
    {
        if (nDead == deadOpt.length)
        {
            long[] o = new long[nDead * 2];
            long[] c = new long[nDead * 2];
            for (int i = 0; i < nDead; i++)
            {
                o[i] = deadOpt[i];
                c[i] = deadCell[i];
            }
            deadOpt = o;
            deadCell = c;
        }
        deadOpt[nDead] = opt;
        deadCell[nDead] = cell;
        nDead += 1;
    }

    /** Restore the cell's class context and compile its method with the optimizing tier: the body, or 0. */
    private static long compileFor(Address c, long code)
    {
        long blob = c.plus(16L).loadLong();
        long w32 = c.plus(32L).loadLong();
        long w40 = c.plus(40L).loadLong();
        int blobLen = (int) (w32 >>> 32);
        int nameOff = (int) w32;
        int reg = ClassRegistry.classRegByNameAt(Address.fromLong(blob), nameOff);
        if (reg < 0 || ClassRegistry.clTab[reg].base.toAddress().toLong() != blob)
        {
            return 0L;                                  // the class is not (or no longer) the one this body was
        }
        LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(Address.fromLong(blob)), blobLen, reg);
        return Loader.recompileOpt(code, (int) w40, (int) ((w40 >>> 32) & 1L), (int) ((w40 >>> 33) & 1L));
    }

    /**
     * Rewrite the Baseline entry NOP at {@code body} as {@code B opt}, and make every core's instruction fetch see
     * it. The optimizing body is pinned: the branch is its only holder the code collector does not follow. False
     * when the entry is not the NOP this body was compiled with, or {@code opt} is out of a B's reach.
     */
    private static boolean patchEntry(long body, long opt)
    {
        Address entry = Address.fromLong(body);
        if (entry.loadInt() != A64Enc.nop())
        {
            return false;
        }
        long delta = (opt - body) >> 2;
        if (delta >= (1L << 25) || delta < -(1L << 25))
        {
            return false;                               // B reaches +-128 MiB; the code arena is 32
        }
        Heap.pinCodeAt(Address.fromLong(opt));
        Magic.dsb();                                    // the body is published before the branch to it can be seen
        entry.store(A64Enc.b((int) delta));
        Heap.publishCode(entry, entry.plus(4L));        // by VA: cleaned and invalidated on every core
        return true;
    }
}
