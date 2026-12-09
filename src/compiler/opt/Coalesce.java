/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-09
 */
package compiler.opt;

/**
 * Copy coalescing after {@link PhiElim}: a move {@code d <- s} whose two virtual registers never interfere becomes
 * one register, and the move disappears. PhiElim leaves a copy per phi per predecessor; with no coalescing every
 * one of them was a {@code mov} between different registers -- the collector's sweep loop shuffled six values
 * through chains of moves on its back edge and at both joins (2026-12-09).
 *
 * <p>Interference is Chaitin's, by dataflow liveness, not the allocator's hulls: {@code a} and {@code b} interfere
 * when one is defined while the other is live after that instruction -- except at a move from one to the other,
 * which leaves them equal. A loop-carried value and its update ({@code o} and {@code o + size}) have overlapping
 * hulls but do not interfere, which is the case that matters.
 *
 * <p>Merging cannot raise register pressure under {@link Liveness}'s hulls: both hulls contain the move, so the
 * merged hull is exactly their union. Only plain registers merge: the same class and GC type, neither pinned to a
 * physical register, neither a spill temporary. Each round merges a matching (a register at most once), then the
 * liveness is recomputed for the next, until a round merges nothing.
 */
public final class Coalesce
{
    private static final int MAX_ROUNDS = 8;

    private Coalesce()
    {
    }

    /** Answers how many moves were removed. */
    public static int run(MFunc f, A64Target t)
    {
        int removed = 0;
        for (int round = 0; round < MAX_ROUNDS; round++)
        {
            int n = round(f, pinnedCopies(f, t));
            if (n == 0)
            {
                break;
            }
            removed += n;
        }
        return removed;
    }

    /**
     * The registers an instruction that OVERWRITES its uses reads (the write barrier, the inline word and byte
     * copies): the selector hands each a private copy that dies there, and merging that copy with its source would
     * let the instruction destroy a value still live. Without this exclusion OptDiff caught StackTrace.element
     * leaving the new StackTraceElement's TIB word unwritten where Baseline wrote it (2026-12-09); with it, 0
     * mismatches.
     */
    private static boolean[] pinnedCopies(MFunc f, A64Target t)
    {
        boolean[] keep = new boolean[f.nV];
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            for (int i = 0; i < blk.n; i++)
            {
                MInstr x = blk.code[i];
                if (t.overwritesUses(x))
                {
                    for (int k = 0; k < x.uses.length; k++)
                    {
                        keep[x.uses[k]] = true;
                    }
                }
            }
        }
        return keep;
    }

    private static int round(MFunc f, boolean[] keep)
    {
        int nv = f.nV;
        int nPairs = 0;
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            for (int i = 0; i < blk.n; i++)
            {
                if (candidate(f, blk.code[i], keep))
                {
                    nPairs += 1;
                }
            }
        }
        if (nPairs == 0)
        {
            return 0;
        }
        int[] pd = new int[nPairs];
        int[] ps = new int[nPairs];
        int[] head = new int[nv];                          // per register: its first pair, -1 if none
        int[] nextD = new int[nPairs];                     // the next pair whose d is the same register
        int[] nextS = new int[nPairs];                     // ... whose s is
        int[] headS = new int[nv];
        for (int v = 0; v < nv; v++)
        {
            head[v] = -1;
            headS[v] = -1;
        }
        int k = 0;
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            for (int i = 0; i < blk.n; i++)
            {
                MInstr x = blk.code[i];
                if (candidate(f, x, keep))
                {
                    pd[k] = x.defs[0];
                    ps[k] = x.uses[0];
                    nextD[k] = head[pd[k]];
                    head[pd[k]] = k;
                    nextS[k] = headS[ps[k]];
                    headS[ps[k]] = k;
                    k += 1;
                }
            }
        }
        boolean[] conflict = interference(f, pd, ps, head, nextD, headS, nextS);
        int[] map = new int[nv];
        for (int v = 0; v < nv; v++)
        {
            map[v] = v;
        }
        boolean[] taken = new boolean[nv];
        int merged = 0;
        for (int p = 0; p < nPairs; p++)
        {
            int d = pd[p];
            int s = ps[p];
            if (conflict[p] || taken[d] || taken[s] || d == s)
            {
                continue;
            }
            taken[d] = true;
            taken[s] = true;
            int rep = d < s ? d : s;
            map[d] = rep;
            map[s] = rep;
            merged += 1;
        }
        if (merged == 0)
        {
            return 0;
        }
        return rename(f, map);
    }

    /** A plain register-to-register move whose two registers may be merged. */
    private static boolean candidate(MFunc f, MInstr x, boolean[] keep)
    {
        if (x.op != MInstr.MOVE || x.defs.length != 1 || x.uses.length != 1 || x.fixedDefs != null
            || x.fixedUses != null || x.clobbers != null)
        {
            return false;
        }
        int d = x.defs[0];
        int s = x.uses[0];
        return d != s && !keep[d] && !keep[s] && plain(f, d) && plain(f, s) && f.vclass[d] == f.vclass[s]
               && f.vgc[d] == f.vgc[s];
    }

    private static boolean plain(MFunc f, int v)
    {
        return f.fixed[v] < 0 && !f.noSpill[v] && f.origin[v] == v;
    }

    /** Per pair: whether its two registers interfere (one defined where the other is live after). */
    private static boolean[] interference(MFunc f, int[] pd, int[] ps, int[] headD, int[] nextD, int[] headS,
                                          int[] nextS)
    {
        boolean[] conflict = new boolean[pd.length];
        long[][] liveOut = Liveness.liveSets(f)[1];
        int words = (f.nV + 63) / 64;
        long[] live = new long[words];
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            for (int w = 0; w < words; w++)
            {
                live[w] = liveOut[b][w];
            }
            for (int i = blk.n - 1; i >= 0; i--)
            {
                MInstr x = blk.code[i];
                boolean move = x.op == MInstr.MOVE && x.uses.length == 1 && x.defs.length == 1;
                for (int j = 0; j < x.defs.length; j++)
                {
                    int v = x.defs[j];
                    for (int p = headD[v]; p >= 0; p = nextD[p])
                    {
                        int other = ps[p];
                        if (Liveness.get(live, other) && !(move && x.uses[0] == other))
                        {
                            conflict[p] = true;
                        }
                    }
                    for (int p = headS[v]; p >= 0; p = nextS[p])
                    {
                        int other = pd[p];
                        if (Liveness.get(live, other) && !(move && x.uses[0] == other))
                        {
                            conflict[p] = true;
                        }
                    }
                }
                for (int j = 0; j < x.defs.length; j++)
                {
                    clear(live, x.defs[j]);
                }
                for (int j = 0; j < x.uses.length; j++)
                {
                    Liveness.set(live, x.uses[j]);
                }
            }
        }
        return conflict;
    }

    /** Applies {@code map} to every register an instruction names, and drops the moves it made {@code v <- v}. */
    private static int rename(MFunc f, int[] map)
    {
        int dropped = 0;
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            int w = 0;
            for (int i = 0; i < blk.n; i++)
            {
                MInstr x = blk.code[i];
                remap(x.defs, map);
                remap(x.uses, map);
                remap(x.stateUses, map);
                if (x.op == MInstr.MOVE && x.defs.length == 1 && x.uses.length == 1 && x.defs[0] == x.uses[0]
                    && x.fixedDefs == null && x.fixedUses == null)
                {
                    dropped += 1;
                    continue;
                }
                blk.code[w] = x;
                w += 1;
            }
            for (int i = w; i < blk.n; i++)
            {
                blk.code[i] = null;
            }
            blk.n = w;
        }
        return dropped;
    }

    private static void remap(int[] r, int[] map)
    {
        if (r == null)
        {
            return;
        }
        for (int i = 0; i < r.length; i++)
        {
            r[i] = map[r[i]];
        }
    }

    private static void clear(long[] s, int v)
    {
        s[v >>> 6] &= ~(1L << (v & 63));
    }
}
