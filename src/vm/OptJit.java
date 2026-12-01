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

    /** After a relocatable {@link #compile}: something read the base that no fixup covers. */
    static boolean lastBaseRead;

    /**
     * Compile the current class's method body {@code code} with the optimizing tier at {@code base} (0 and
     * {@code relocatable} on the compile-once path), or answer null for Baseline. {@code real} is false on the
     * two-pass path's sizing compile, which must give the same answer and the same size as the real one.
     */
    static CompileResult compile(byte[] code, int descOff, boolean isStatic, boolean isSync, int maxLocals,
                                 int[] es, int[] ee, int[] eh, int[] ec, int n, Symbols syms, long base,
                                 boolean relocatable, boolean real)
    {
        ClassFileView v = Loader.gView;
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
                oc.relocatable = relocatable;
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
            Uart.putc(0x0A);
        }
        if (real)
        {
            compiled += 1;
            words += oc.words().length;
        }
        return new CompileResult(oc, ec);
    }

    /** With {@code optjit=1}: {@code optjit: compiled=N declined=N failed=N words=N ms=N}, after a program's main. */
    static void report()
    {
        if (on == 0 && hotThreshold == 0L)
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
        if (hotThreshold != 0L)
        {
            Uart.write(Magic.bytes(" counted="));
            VM.printDec(nCells);
            Uart.write(Magic.bytes(" hot="));
            VM.printDec(hot);
        }
        Uart.putc(0x0A);
    }

    // ---- O4-2: hotness counters in Baseline bodies -------------------------------------------------------------

    /** {@code opthot=<n>} in {@code /etc/init}: Baseline bodies count entries and back edges down from n; 0 = none. */
    static long hotThreshold;

    /** A counter cell: {count, the method's bytecode address, its class blob}, 24 bytes. */
    static final int CELL_BYTES = 24;
    static final int MAX_CELLS = 16384;

    /** The cells, in one mature data block: their addresses are baked into code, so they must never move. */
    private static DataReference cells;
    private static int nCells;

    static int hot;               // counters that reached zero
    static int cellsFull;         // bodies compiled without a counter: the table was full

    /**
     * A counter cell for the Baseline body of the method at bytecode address {@code code} in the class blob at
     * {@code blob}, or 0 (counters off, or the table is full). Under the loader lock, like every compile.
     */
    static long newCell(long code, long blob)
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
        return c.toLong();
    }

    /**
     * {@link compiler.Symbols#OPT_HOT}: the counter in {@code cell} reached zero. O4-2a counts it; O4-2b recompiles
     * the method with the optimizing tier and patches the Baseline entry. 0 is the boot's force-compile call.
     */
    static void hot(long cell)
    {
        if (cell == 0L)
        {
            return;
        }
        hot += 1;
    }
}
