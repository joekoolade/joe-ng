/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-06
 */
package compiler.opt;

/**
 * Move the throw blocks -- every block that ends in {@link A64Select#HALT}, after its call to the unwinder -- out of
 * the straight-line hot path. Selection lays most of them out right after their check ({@code A64Select.guard}), so
 * the hot path of a body with many checks, and above all of one with inlined callees, is spread over many more
 * instruction-cache lines than it executes. HotSpot places uncommon code out of line the same way. Every block ends in
 * an explicit terminator (the emitter drops only a jump to the very next block), so any order is a correct one.
 *
 * <p><b>How far.</b> A throw block goes right after the last hot block that uses or defines any value it uses -- and
 * no further. {@link LinearScan}'s interval is a value's live range as a hull in LAYOUT order, so a block that reads
 * a value moved past that value's last other use would stretch the interval over everything between: MEASURED (Pi,
 * AWFY, 2026-12-06), moving every throw block to the very end took Json's steady state 1.86 -> 1.74 s but slowed the
 * loop benchmarks by up to 13.5% (Permute), geomean +0.6%. Bounded, no interval grows.
 */
public final class ColdLayout
{
    private ColdLayout()
    {
    }

    /** Blocks moved, over every compile (a statistic). */
    public static int moved;

    public static void run(MFunc f)
    {
        int n = f.nBlocks;
        MBlock[] hot = new MBlock[n];
        MBlock[] cold = new MBlock[n];
        int[] after = new int[n];                    // per cold block: the hot index it was laid out after
        int nh = 0;
        int nc = 0;
        for (int b = 0; b < n; b++)
        {
            MBlock blk = f.blocks[b];
            if (b > 0 && blk.n > 0 && blk.code[blk.n - 1].op == A64Select.HALT)
            {
                cold[nc] = blk;
                after[nc] = nh - 1;
                nc += 1;
            }
            else
            {
                hot[nh] = blk;
                nh += 1;
            }
        }
        if (nc == 0)
        {
            return;
        }
        // The last hot block (index in hot[]) that touches each value.
        int[] last = new int[f.nV];
        for (int v = 0; v < f.nV; v++)
        {
            last[v] = -1;
        }
        for (int h = 0; h < nh; h++)
        {
            MBlock blk = hot[h];
            for (int i = 0; i < blk.n; i++)
            {
                MInstr x = blk.code[i];
                mark(last, x.defs, h);
                mark(last, x.uses, h);
                mark(last, x.stateUses, h);
            }
        }
        // Each cold block's place: after the later of its own check's block and every hot use of what it reads.
        int[] at = new int[nc];
        for (int c = 0; c < nc; c++)
        {
            int p = after[c];
            MBlock blk = cold[c];
            for (int i = 0; i < blk.n; i++)
            {
                MInstr x = blk.code[i];
                p = latest(last, x.uses, p);
                p = latest(last, x.stateUses, p);
            }
            at[c] = p;
        }
        int w = 0;
        for (int h = 0; h < nh; h++)
        {
            f.blocks[w] = hot[h];
            w += 1;
            for (int c = 0; c < nc; c++)
            {
                if (at[c] == h)
                {
                    f.blocks[w] = cold[c];
                    w += 1;
                    if (h != after[c])
                    {
                        moved += 1;
                    }
                }
            }
        }
    }

    private static void mark(int[] last, int[] vs, int h)
    {
        if (vs == null)
        {
            return;
        }
        for (int k = 0; k < vs.length; k++)
        {
            if (vs[k] >= 0 && vs[k] < last.length)
            {
                last[vs[k]] = h;
            }
        }
    }

    private static int latest(int[] last, int[] vs, int p)
    {
        if (vs == null)
        {
            return p;
        }
        for (int k = 0; k < vs.length; k++)
        {
            if (vs[k] >= 0 && vs[k] < last.length && last[vs[k]] > p)
            {
                p = last[vs[k]];
            }
        }
        return p;
    }
}
