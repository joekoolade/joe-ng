/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2026-12-31
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package compiler.opt;

/**
 * Makes every operand's register class the one its instruction takes. The selector gives a float or double value
 * a floating-point register ({@link RegFile#FP}); the arithmetic, compares, conversions and the square root read
 * and write those directly ({@link A64Select#useClass}, {@link A64Select#defClass}). Everything else -- a call's
 * arguments and result (Baseline's convention passes the BITS in x registers), a narrow load or store, a
 * home slot, a trap's state -- still wants the bits in an integer register, so this pass puts an
 * {@link A64Select#FTOG} before such a use and a {@link A64Select#GTOF} after such a def. A 64- or 32-bit load,
 * the value of such a store and a constant take EITHER class ({@link A64Select#eitherDef},
 * {@link A64Select#eitherUse}): the emitter picks {@code ldr d}/{@code ldr s}, {@code str d}/{@code str s} or an
 * {@code fmov} by the register's class, so a double read from an array or a field never visits an integer register.
 *
 * <p>It is the one place the two classes meet, which is the point: an instruction the selector emits with a
 * floating-point value in an integer position is repaired here, not miscompiled. Runs after the inliner, so an
 * inlined call's arguments and result are plain moves between floating-point registers, and the trap a guard
 * turns a dispatch into is covered. A phi is left alone: its inputs have its own kind.
 */
public final class FpLegal
{
    private FpLegal()
    {
    }

    /** Bit moves between the classes the last run inserted (a statistic). */
    public static int inserted;

    public static void run(MFunc f)
    {
        inserted = 0;
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            int i = 0;
            while (i < blk.n)
            {
                i = one(f, blk, i);
            }
        }
    }

    /** Calls {@link #dropDeadClobbers} found no floating-point value live across, in the last run (a statistic). */
    public static int clobbersDropped;

    /**
     * Take the floating-point registers out of the clobbers of every call no floating-point value is live ACROSS,
     * by dataflow. Run right before the allocator, and for its sake: an interval is the hull of a value's live
     * range in LAYOUT order, every floating-point register is caller-saved, and a bounds check's throw block --
     * a call that never returns -- is laid out in the middle of the loop it guards. Left alone, that call put
     * every double live round the loop in the frame. MEASURED (SciMark 2.0a, virt): FFT 556 -> 367 and LU
     * 938 -> 570 before this, where the integer values such a call spans simply take callee-saved registers.
     * Sound because a register nothing live is in may be destroyed: the hull is the allocator's approximation,
     * not a use.
     */
    public static void dropDeadClobbers(MFunc f)
    {
        clobbersDropped = 0;
        int words = (f.nV + 63) / 64;
        long[] fp = new long[words];
        boolean any = false;
        for (int v = 0; v < f.nV; v++)
        {
            if (f.vclass[v] == RegFile.FP)
            {
                Liveness.set(fp, v);
                any = true;
            }
        }
        if (!any)
        {
            return;
        }
        long[][] liveOut = Liveness.liveSets(f)[1];
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            long[] live = Grid.copy(liveOut[b]);
            for (int i = blk.n - 1; i >= 0; i--)
            {
                MInstr x = blk.code[i];
                for (int k = 0; k < x.defs.length; k++)
                {
                    live[x.defs[k] >> 6] &= ~(1L << (x.defs[k] & 63));
                }
                if (x.clobbers != null && x.clobbers[RegFile.FP] != 0L && !meets(live, fp))
                {
                    x.clobbers = new long[] { x.clobbers[RegFile.INT], 0L };   // a fresh pair: the old one is shared
                    clobbersDropped += 1;
                }
                for (int k = 0; k < x.uses.length; k++)
                {
                    Liveness.set(live, x.uses[k]);
                }
            }
        }
    }

    private static boolean meets(long[] a, long[] b)
    {
        for (int w = 0; w < a.length; w++)
        {
            if ((a[w] & b[w]) != 0L)
            {
                return true;
            }
        }
        return false;
    }

    /** Repair the instruction at {@code i}; answer the index after it and what was put behind it. */
    private static int one(MFunc f, MBlock blk, int i)
    {
        MInstr x = blk.code[i];
        if (x.op == MInstr.PHI)
        {
            return i + 1;
        }
        if (x.op == MInstr.MOVE)
        {
            if (f.vclass[x.defs[0]] != f.vclass[x.uses[0]])
            {
                blk.code[i] = bits(f, x.defs[0], x.uses[0], x);
                inserted += 1;
            }
            return i + 1;
        }
        int at = i;
        for (int k = 0; k < x.uses.length; k++)
        {
            int want = A64Select.useClass(x, k);
            if (f.vclass[x.uses[k]] != want && !A64Select.eitherUse(x, k))
            {
                int t = f.newVreg(want);
                blk.insert(at, bits(f, t, x.uses[k], x));
                at += 1;
                inserted += 1;
                x.uses[k] = t;
            }
        }
        int after = at + 1;
        for (int k = 0; k < x.defs.length; k++)
        {
            int want = A64Select.defClass(x, k);
            if (f.vclass[x.defs[k]] != want && !A64Select.eitherDef(x))
            {
                if (x.term)
                {
                    throw new IllegalStateException("a terminator may not define a floating-point value");
                }
                int t = f.newVreg(want);
                blk.insert(after, bits(f, x.defs[k], t, x));
                after += 1;
                inserted += 1;
                x.defs[k] = t;
            }
        }
        return after;
    }

    /** {@code dst} = the bits of {@code src}, across the classes, placed with {@code at}. */
    private static MInstr bits(MFunc f, int dst, int src, MInstr at)
    {
        int op = f.vclass[dst] == RegFile.FP ? A64Select.GTOF : A64Select.FTOG;
        MInstr m = new MInstr(op, new int[] { dst }, new int[] { src });
        m.bci = at.bci;
        m.site = at.site;
        m.siteBci = at.siteBci;
        return m;
    }
}
