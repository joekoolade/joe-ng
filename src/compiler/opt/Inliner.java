/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-28
 */
package compiler.opt;

/**
 * Inlining of leaf callees (O3-1), on the machine IR right after selection. A LEAF -- no call, yieldpoint,
 * allocation or throw (A64Select's own leaf decision) -- can never be on the stack when anything walks it: no
 * collection, unwind or stack trace sees its frame. So it needs no inline metadata, and its body can simply
 * replace the call: the caller block is split at the call, the callee's blocks (vregs renamed into the caller)
 * go between, its parameters become moves from the call's arguments, and each return a move into the call's
 * result and a jump to the continuation. Every inlined instruction takes the call's bci and the caller block's
 * handler coverage. The callee is acyclic (Baseline polls every loop, and a poll is a call), so its entry has no
 * predecessor.
 */
public final class Inliner
{
    private Inliner()
    {
    }

    /** Inline what {@code bodies} offers at each direct call of {@code f}; answers the Methodref cps inlined. */
    public static int[] run(MFunc f, CalleeBodies bodies)
    {
        int[] done = new int[8];
        int nDone = 0;
        int b = 0;
        while (b < f.nBlocks)
        {
            MBlock blk = f.blocks[b];
            int i = 0;
            while (i < blk.n)
            {
                MInstr x = blk.code[i];
                MFunc g = x.op == A64Select.CALL ? bodies.leafBody(x.aux, x.imm != 0) : null;
                if (g != null && fits(g, x))
                {
                    splice(f, blk, i, x, g);
                    if (nDone == done.length)
                    {
                        int[] d = new int[nDone * 2];
                        for (int k = 0; k < nDone; k++)
                        {
                            d[k] = done[k];
                        }
                        done = d;
                    }
                    done[nDone] = x.aux;
                    nDone += 1;
                    break;                                   // blk now ends in the jump into the callee
                }
                i += 1;
            }
            b += 1;
        }
        int[] out = new int[nDone];
        for (int k = 0; k < nDone; k++)
        {
            out[k] = done[k];
        }
        return out;
    }

    /** The callee's PARAMS take exactly the call's arguments, and a value it returns has somewhere to go. */
    private static boolean fits(MFunc g, MInstr call)
    {
        MBlock entry = g.blocks[0];
        if (entry.nPreds != 0 || entry.n == 0 || entry.code[0].op != A64Select.PARAMS)
        {
            return false;
        }
        return entry.code[0].defs.length == call.uses.length;
    }

    private static void splice(MFunc f, MBlock blk, int at, MInstr call, MFunc g)
    {
        int[] map = new int[g.nV];
        for (int v = 0; v < g.nV; v++)
        {
            map[v] = f.newVreg(g.vclass[v]);
            f.vgc[map[v]] = g.vgc[v];
        }
        // the continuation: everything after the call, with blk's successors
        MBlock cont = f.newBlockAfter(blk);
        for (int i = at + 1; i < blk.n; i++)
        {
            cont.add(blk.code[i]);
        }
        cont.cover = blk.cover;
        for (int k = 0; k < blk.nSuccs; k++)
        {
            MBlock s = blk.succs[k];
            cont.link(s);
            for (int p = 0; p < s.nPreds; p++)
            {
                if (s.preds[p] == blk)
                {
                    s.preds[p] = cont;                       // keep the predecessor's index (phi operand order)
                    s.nPreds -= 1;                           // link() appended a second entry: drop it
                    break;
                }
            }
        }
        blk.n = at;
        blk.nSuccs = 0;
        // the callee's blocks, in its layout order, between blk and cont
        MBlock[] nb = new MBlock[g.nBlocks];
        MBlock prev = blk;
        for (int k = 0; k < g.nBlocks; k++)
        {
            nb[k] = f.newBlockAfter(prev);
            nb[k].cover = blk.cover;
            prev = nb[k];
        }
        int res = call.defs.length > 0 ? call.defs[0] : -1;
        for (int k = 0; k < g.nBlocks; k++)
        {
            MBlock src = g.blocks[k];
            MBlock dst = nb[k];
            for (int i = 0; i < src.n; i++)
            {
                MInstr y = src.code[i];
                if (y.op == A64Select.PARAMS)
                {
                    for (int p = 0; p < y.defs.length; p++)
                    {
                        dst.add(move(map[y.defs[p]], call.uses[p], call.bci));
                    }
                    continue;
                }
                if (y.op == A64Select.RET)
                {
                    if (res >= 0 && y.uses.length > 0)
                    {
                        dst.add(move(res, map[y.uses[0]], call.bci));
                    }
                    MInstr j = MInstr.jump(cont);
                    j.bci = call.bci;
                    dst.add(j);
                    continue;
                }
                dst.add(copy(y, map, nb, g, call.bci));
            }
        }
        // the edges, mirroring the callee's own arrays: a phi's operand k belongs to predecessor k
        for (int k = 0; k < g.nBlocks; k++)
        {
            MBlock src = g.blocks[k];
            MBlock dst = nb[k];
            dst.succs = new MBlock[src.nSuccs + 1];
            dst.nSuccs = 0;
            for (int s = 0; s < src.nSuccs; s++)
            {
                dst.succs[dst.nSuccs] = nb[index(g, src.succs[s])];
                dst.nSuccs += 1;
            }
            dst.preds = new MBlock[src.nPreds + 1];
            dst.nPreds = 0;
            for (int p = 0; p < src.nPreds; p++)
            {
                dst.preds[dst.nPreds] = nb[index(g, src.preds[p])];
                dst.nPreds += 1;
            }
        }
        for (int k = 0; k < g.nBlocks; k++)
        {
            MBlock src = g.blocks[k];
            for (int i = 0; i < src.n; i++)
            {
                if (src.code[i].op == A64Select.RET)
                {
                    nb[k].link(cont);                        // cont has no phis: the order is free
                }
            }
        }
        MInstr j = MInstr.jump(nb[0]);
        j.bci = call.bci;
        blk.add(j);
        blk.link(nb[0]);                                     // the callee's entry had no predecessor
    }

    private static int index(MFunc g, MBlock b)
    {
        for (int k = 0; k < g.nBlocks; k++)
        {
            if (g.blocks[k] == b)
            {
                return k;
            }
        }
        throw new IllegalStateException("inliner: a successor outside the callee");
    }

    private static MInstr move(int dst, int src, int bci)
    {
        MInstr m = MInstr.move(dst, src);
        m.bci = bci;
        return m;
    }

    private static MInstr copy(MInstr y, int[] map, MBlock[] nb, MFunc g, int bci)
    {
        int[] defs = new int[y.defs.length];
        for (int i = 0; i < defs.length; i++)
        {
            defs[i] = map[y.defs[i]];
        }
        int[] uses = new int[y.uses.length];
        for (int i = 0; i < uses.length; i++)
        {
            uses[i] = map[y.uses[i]];
        }
        MInstr c = new MInstr(y.op, defs, uses);
        c.tied = y.tied;
        c.fixedDefs = y.fixedDefs;
        c.fixedUses = y.fixedUses;
        c.clobbers = y.clobbers;
        c.term = y.term;
        c.imm = y.imm;
        c.aux = y.aux;
        c.keys = y.keys;
        c.pinned = y.pinned;
        c.pool = y.pool;
        c.bci = bci;
        if (y.targets != null)
        {
            c.targets = new MBlock[y.targets.length];
            for (int i = 0; i < y.targets.length; i++)
            {
                c.targets[i] = nb[index(g, y.targets[i])];
            }
        }
        return c;
    }
}
