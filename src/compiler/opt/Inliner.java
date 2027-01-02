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
 * Inlining of direct callees, on the machine IR right after selection (O3-1). The caller block is split at the
 * call, the callee's blocks (vregs renamed into the caller) go between, its parameters become moves from the
 * call's arguments, and each return a move into the call's result and a jump to the continuation. The callee's
 * entry must have no predecessor.
 *
 * <p>Every inlined instruction keeps the CALL's bci and the caller block's handler coverage, so the caller's
 * line table and handlers see the call, and a throw from inlined code reaches the handlers that would have caught
 * it from the callee's frame (an inlined callee has none of its own). O3-2b: it also carries its INLINE SITE and
 * its bci in the callee ({@link MInstr#site}, {@link MInstr#siteBci}; the sites in {@link MFunc#addSite}), from
 * which the emitter's ranges give a stack trace the frames inlining removed.
 */
public final class Inliner
{
    private Inliner()
    {
    }

    /** Synchronized callees inlined without their monitor, the receiver being local (cumulative). */
    public static int locksElided;

    /** O5-2 D2: speculative inlines given a trap rather than the dispatch as their failing arm (cumulative). */
    public static int trapArms;

    /** Inline what {@code bodies} offers at each direct call of {@code f}; answers the Methodref cps inlined. */
    public static int[] run(MFunc f, CalleeBodies bodies)
    {
        int[] done = new int[8];
        int nDone = 0;
        MInstr[] guarded = new MInstr[8];                // O4-4b: dispatches already given a guarded arm
        int nGuarded = 0;
        int b = 0;
        while (b < f.nBlocks)
        {
            MBlock blk = f.blocks[b];
            int i = 0;
            while (i < blk.n)
            {
                MInstr x = blk.code[i];
                // a call that is itself inlined code names its callee's pool: depth 1 only, for now
                MFunc g = null;
                if (x.site < 0 && x.op == A64Select.CALL)
                {
                    g = bodies.leafBody(x.aux, x.imm != 0);
                }
                else if (x.site < 0 && (x.op == A64Select.VCALL || x.op == A64Select.CALLR))
                {
                    // O3-3: a dispatch that binds statically. CALLR is the CHECKED form (implicit checks: the
                    // board, OptDiff's checks mode): VTARGET loads the target, a guard tests it, and CALLR calls
                    // through it as its LAST use -- which is not an argument (O4-3b; until then the board never
                    // offered a virtual call, since it never selects VCALL). The VTARGET left behind is dead.
                    g = bodies.virtualBody(x.aux);
                    if (g == null && x.op == A64Select.CALLR && !among(guarded, nGuarded, x) && bodies.speculate(x.bci))
                    {
                        // O4-5: the one method the loaded classes select, behind a patch point; else O4-4b: the
                        // profile's one receiver type, behind a TIB compare. Either way x stays as the other arm.
                        long tib = 0L;
                        int dep = -1;
                        MFunc h = bodies.chaBody(x.aux);
                        if (h != null && fits(h, x))
                        {
                            dep = bodies.chaDep();
                        }
                        else
                        {
                            h = bodies.receiverBody(x.aux, x.bci);
                            tib = bodies.receiverTib();
                        }
                        if (h != null && fits(h, x))
                        {
                            if (nGuarded == guarded.length)
                            {
                                MInstr[] gg = new MInstr[nGuarded * 2];
                                for (int k = 0; k < nGuarded; k++)
                                {
                                    gg[k] = guarded[k];
                                }
                                guarded = gg;
                            }
                            guarded[nGuarded] = x;
                            nGuarded += 1;
                            guard(f, blk, i, x, h, tib, dep);
                            break;                           // blk now ends in the TIB compare
                        }
                    }
                }
                boolean direct = x.op == A64Select.CALL && x.imm != 0;
                boolean bound = x.op == A64Select.VCALL || x.op == A64Select.CALLR;
                if (g == null && x.site < 0 && (direct || bound) && among(f.localCalls, x.bci))
                {
                    g = bodies.unlockedBody(x.aux, bound);   // its receiver is local: no monitor to take
                    if (g != null && fits(g, x))
                    {
                        locksElided += 1;
                    }
                }
                if (g != null && fits(g, x))
                {
                    splice(f, blk, i, x, g);
                    dropTargetGuard(f, x);                   // nothing calls through the dispatch word now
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

    /** Target guards dropped because the dispatch they protected was inlined away (cumulative). */
    public static int targetGuardsDropped;

    /**
     * {@code call} no longer runs on any arm (spliced, or its slow arm is a deopt TRAP, which re-executes the invoke in
     * Baseline with Baseline's own guard): its target guard -- the test that the VTARGET/ITARGET word is code, and the
     * throw block behind it -- protects nothing. The guard's {@code CBZ} becomes a jump to the code after it and the
     * throw block leaves the layout; DeadCode then drops the word's load and the test. MEASURED why: every inlined
     * virtual call in Richards' hot methods kept ~10 instructions of it (2026-12-09). Kept when the throw block is not
     * a single block of its own (a handler-covered throw allocates in line).
     */
    private static void dropTargetGuard(MFunc f, MInstr call)
    {
        MInstr br = call.targetGuard;
        call.targetGuard = null;
        if (br == null || br.targets == null || br.targets.length != 2)
        {
            return;
        }
        MBlock ok = br.targets[0];
        MBlock thr = br.targets[1];
        if (thr.nSuccs != 0 || thr.nPreds != 1)
        {
            return;
        }
        MBlock from = thr.preds[0];
        if (from.n == 0 || from.code[from.n - 1] != br)
        {
            return;
        }
        MInstr j = MInstr.jump(ok);
        j.bci = br.bci;
        j.site = br.site;
        j.siteBci = br.siteBci;
        from.code[from.n - 1] = j;
        int w = 0;
        for (int k = 0; k < from.nSuccs; k++)
        {
            if (from.succs[k] != thr)
            {
                from.succs[w] = from.succs[k];
                w += 1;
            }
        }
        for (int k = w; k < from.nSuccs; k++)
        {
            from.succs[k] = null;
        }
        from.nSuccs = w;
        thr.nPreds = 0;
        thr.preds[0] = null;
        int at = 0;
        while (at < f.nBlocks && f.blocks[at] != thr)
        {
            at += 1;
        }
        if (at < f.nBlocks)
        {
            for (int k = at; k + 1 < f.nBlocks; k++)
            {
                f.blocks[k] = f.blocks[k + 1];
            }
            f.nBlocks -= 1;
            f.blocks[f.nBlocks] = null;
        }
        targetGuardsDropped += 1;
    }

    private static boolean among(int[] a, int v)
    {
        for (int k = 0; k < a.length; k++)
        {
            if (a[k] == v)
            {
                return true;
            }
        }
        return false;
    }

    private static boolean among(MInstr[] a, int n, MInstr x)
    {
        for (int k = 0; k < n; k++)
        {
            if (a[k] == x)
            {
                return true;
            }
        }
        return false;
    }

    /**
     * O4-4b: guarded inlining. blk is split at the dispatch {@code call}: blk ends in a compare of the receiver's TIB
     * with {@code tib}; equal, a copy of the call is spliced with {@code g} (the inlined arm, laid out next, so the
     * expected type falls through); not equal, the call itself runs (the slow arm). Both continue in a join block
     * holding what followed the call. The call's result is defined on both arms, as a multi-return splice defines
     * it in each return block. No deoptimization: the slow arm is the full dispatch, so a type the profile never
     * saw is only slower (HotSpot's guarded inline with a virtual-call fallback rather than an uncommon trap).
     *
     * <p>O5-2 D2: when the call carries a deopt state ({@link MInstr#callState}), the slow arm is a TRAP instead --
     * HotSpot's uncommon trap: the failing case re-executes the invoke in Baseline, and nothing after the inlined arm
     * has a call's clobbers or a second definition of its result to merge.
     */
    private static void guard(MFunc f, MBlock blk, int at, MInstr call, MFunc g, long tib, int dep)
    {
        MBlock join = tail(f, blk, at + 1);
        MBlock fast = f.newBlockAfter(blk);
        fast.cover = blk.cover;
        MBlock slow = f.newBlockAfter(join);
        slow.cover = blk.cover;
        blk.n = at;
        if (dep >= 0)
        {
            // O4-5: no test at all while the dependency holds -- a NOP into fast, B slow once it is broken
            MInstr pp = new MInstr(A64Select.PATCHPT, new int[0], new int[0]);
            pp.aux = dep;
            pp.term = true;
            pp.targets = new MBlock[] { slow, fast };
            at(pp, call);
            blk.add(pp);
        }
        else
        {
            guardTest(f, blk, call, slow, fast, tib);
        }
        blk.link(slow);
        blk.link(fast);
        arms(f, blk, call, g, join, fast, slow, dep >= 0 ? MState.CHA : MState.CLASS_CHECK);
    }

    /** O4-4b: end blk in a compare of the receiver's TIB with {@code tib}: not equal, slow; equal, fast. */
    private static void guardTest(MFunc f, MBlock blk, MInstr call, MBlock slow, MBlock fast, long tib)
    {
        int have = f.newVreg(RegFile.INT);
        MInstr lt = new MInstr(A64Select.LDRX, new int[] { have }, new int[] { call.uses[0] });
        lt.imm = objectmodel.ObjectModel.TIB_OFFSET;
        at(lt, call);
        blk.add(lt);
        int want = f.newVreg(RegFile.INT);
        MInstr li = new MInstr(A64Select.LIMM, new int[] { want }, new int[0]);
        li.imm = tib;
        at(li, call);
        blk.add(li);
        MInstr br = new MInstr(A64Select.BCMP, new int[0], new int[] { have, want });
        br.aux = asm.A64Enc.NE;
        br.term = true;
        br.targets = new MBlock[] { slow, fast };
        at(br, call);
        blk.add(br);
    }

    /** The two arms: slow is the original dispatch, fast a twin of it spliced with {@code g}; both go on to join. */
    private static void arms(MFunc f, MBlock blk, MInstr call, MFunc g, MBlock join, MBlock fast, MBlock slow,
                             int reason)
    {
        if (call.callState != null)
        {
            int[] u = new int[call.stateUses.length];
            for (int k = 0; k < u.length; k++)
            {
                u[k] = call.stateUses[k];
            }
            MInstr tr = new MInstr(A64Select.TRAP, new int[0], u);
            tr.term = true;
            tr.state = call.callState;
            tr.imm = reason;
            at(tr, call);
            slow.add(tr);                                    // D2: the failing case deoptimizes
            trapArms += 1;
            dropTargetGuard(f, call);                        // ... so no arm calls through the dispatch word
        }
        else
        {
            slow.add(call);
            MInstr js = MInstr.jump(join);
            at(js, call);
            slow.add(js);
            slow.link(join);
        }
        MInstr twin = new MInstr(call.op, call.defs, call.uses);
        twin.aux = call.aux;
        twin.imm = call.imm;
        at(twin, call);
        fast.add(twin);
        MInstr jf = MInstr.jump(join);
        at(jf, call);
        fast.add(jf);
        fast.link(join);
        splice(f, fast, 0, twin, g);                         // fast: the jump into g; its tail jumps to join
    }

    /**
     * Move blk's instructions from {@code from} on, and its successors, into a new block after it (the
     * successors' predecessor entries keep their index: phi operand order); answers the new block.
     */
    private static MBlock tail(MFunc f, MBlock blk, int from)
    {
        MBlock cont = f.newBlockAfter(blk);
        for (int i = from; i < blk.n; i++)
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
                    s.preds[p] = cont;
                    s.nPreds -= 1;
                    break;
                }
            }
        }
        blk.n = from;
        blk.nSuccs = 0;
        return cont;
    }

    /** The callee's PARAMS take exactly the call's arguments, and a value it returns has somewhere to go. */
    private static boolean fits(MFunc g, MInstr call)
    {
        MBlock entry = g.blocks[0];
        if (entry.nPreds != 0 || entry.n == 0 || entry.code[0].op != A64Select.PARAMS)
        {
            return false;
        }
        return entry.code[0].defs.length == args(call);
    }

    /** The call's argument count: a CALLR's last use is the dispatch target, not an argument. */
    private static int args(MInstr call)
    {
        return call.op == A64Select.CALLR ? call.uses.length - 1 : call.uses.length;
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
        // O3-2b: the site, and the callee's own sites (a body that was itself inlined into) under it
        int site = f.addSite(g.callee, call.site, call.site >= 0 ? call.siteBci : call.bci);
        int[] sites = new int[g.nSites];
        for (int s = 0; s < g.nSites; s++)
        {
            sites[s] = f.addSite(g.siteCallee[s], g.siteParent[s] < 0 ? site : sites[g.siteParent[s]],
                                 g.siteCallBci[s]);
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
                        dst.add(move(map[y.defs[p]], call.uses[p], call));
                    }
                    continue;
                }
                if (y.op == A64Select.RET)
                {
                    if (res >= 0 && y.uses.length > 0)
                    {
                        dst.add(move(res, map[y.uses[0]], call));
                    }
                    MInstr j = MInstr.jump(cont);
                    at(j, call);
                    dst.add(j);
                    continue;
                }
                MInstr c = copy(y, map, nb, g, call.bci);
                c.site = y.site >= 0 ? sites[y.site] : site;
                c.siteBci = y.site >= 0 ? y.siteBci : y.bci;
                dst.add(c);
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
        at(j, call);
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

    /** A move standing for the call itself: the call's bci and inline site. */
    private static MInstr move(int dst, int src, MInstr call)
    {
        MInstr m = MInstr.move(dst, src);
        at(m, call);
        return m;
    }

    private static void at(MInstr m, MInstr call)
    {
        m.bci = call.bci;
        m.site = call.site;
        m.siteBci = call.siteBci;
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
