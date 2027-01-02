/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-26
 */
package compiler.opt;

import asm.A64Enc;
import asm.CodeBuffer;
import compiler.Symbols;
import objectmodel.ObjectModel;

/**
 * AArch64 emission (O1-2b): allocated machine IR into instruction words through {@code asm.A64Enc}, blocks in
 * layout order, a jump to the next block dropped, branches patched once every block's first word is known.
 *
 * <p>The frame. A method that calls or polls (O1-3) saves the link register at {@code [sp]} -- where every stack
 * walk reads it -- with spill slot k at {@code [sp + 8 + 8k]}; a leaf saves none, slot k at {@code [sp + 8k]}, and
 * with no spill has no frame at all. {@code sub sp} on entry, {@code add sp} before {@code ret}.
 *
 * <p>The GC map (a {@code compiler.RefMaps} GMAP, after the last instruction): a site at every {@code BL}, keyed by
 * its return word, whose "locals" are the spill slots -- each typed by the spilled value's kind where it is live
 * across that call, dead elsewhere. Nothing else can hold a reference at a call: every allocatable register is
 * caller-saved, so the allocator spills whatever is live across one (PLAN.md: spill across calls).
 */
public final class A64Emit
{
    private static final int SCRATCH = 16;            // IP0: never allocated

    private final MFunc f;
    private final Symbols syms;
    private final boolean saveLR;
    private int slotBase;
    private CodeBuffer cb;
    // call sites: the BL's word, and the live spill slots after it (one word of bits per 32 slots)
    private int[] siteWord = new int[8];
    private int[][] siteLive = new int[8][];
    private int nSites;
    private long[] liveOutSlots;                       // scratch: slots live after the instruction being emitted
    public int gcMapWord;
    /** Dispatch sites (a BLR): its word and the Methodref / InterfaceMethodref it calls -- for writer.OptDiff. */
    public int[] dynWord = new int[8];
    public int[] dynCp = new int[8];
    public int nDyn;
    /** O4-5: patch points -- the NOP's word, the B to its dispatch arm that invalidation writes over it (PC-relative,
     *  so it holds wherever the code is placed), and the dependency (the PATCHPT's aux). */
    public int[] patchWord = new int[4];
    public int[] patchBranch = new int[4];
    public int[] patchDep = new int[4];
    public int nPatch;
    /** O5-1: implicit null checks -- the word of an access whose fault means "null", and the word of the throw block
     *  the fault resumes in (resolved with the branches). */
    /** O5-2: the trap records, back to back -- per trap its BL's word, bci, local and stack counts, two words for the
     *  resume body Deopt caches, a word for its reason (MState.STRESS..CHA) and the count of times it fired (Deopt
     *  keeps it, << 8), then one entry per JVM slot (kind | 0x10 if in the frame | location << 8: the
     *  x-register, or the byte offset from sp). */
    public int[] deoptWords = new int[0];
    /** O5-2 D2: word 0 is a NOP, so the body can be made not entrant (HotSpot's patchable verified entry). */
    public boolean entryNop;
    public int nDeoptWords;
    public int[] implicitWord = new int[4];
    public int[] implicitTarget = new int[4];
    private int[] implicitBlock = new int[4];
    public int nImplicit;
    private MBlock implicitPending;                    // the throw block of a check left to the next access, or null
    private int implicitReg;                           // ... and the register it tests
    private int[] blockWord;
    private int[] fixWord;
    private int[] fixBlock;
    private int nFix;
    public int frameSize;
    /** The frame offset of home slot {@code s}. */
    public int homeOffset(int s)
    {
        return slotBase + s * 8;
    }

    /** Spill slots [0, nHomes) are the homes (writer.OptDiff checks what the map says they hold). */
    public int nHomes;
    public int[] bcToWord;
    /**
     * The code-order bci map: {@code pcBci[2k]} is a word where the bytecode offset changes to {@code pcBci[2k+1]}.
     * Unlike {@link #bcToWord} (bci order, made monotone), it is exact when blocks are laid out out of bci order --
     * a switch's cases -- which is what an opt method's line table is built from.
     */
    public int[] pcBci = new int[16];
    public int nPcBci;
    /** O3-2b, the inline ranges: words [rStart, rEnd) came from inline site rSite at its callee's bci rBci. */
    public int[] rStart = new int[8];
    public int[] rEnd = new int[8];
    public int[] rSite = new int[8];
    public int[] rBci = new int[8];
    public int nRanges;
    /** Set when a branch did not reach (the method falls back to Baseline). */
    public boolean failed;
    /** A tbz/tbnz could not reach its target ({@link #patch}); set {@link #noTbz} on a fresh emitter and retry. */
    public boolean tbzFar;
    /** Bit tests as {@code tst} + {@code b.cond} instead of tbz/tbnz. */
    public boolean noTbz;

    public A64Emit(MFunc f, Symbols syms, boolean saveLR)
    {
        this.f = f;
        this.syms = syms;
        this.saveLR = saveLR;
    }

    /** O2-3: the callee-saved registers this method uses (a bit per register number), and how many. */
    public long savedMask;
    public int nSaved;

    /** By block id: whether the callee-saved registers are saved on entry to it (shrink-wrapping, O2-3). */
    private boolean[] inSaved;
    private boolean curSaved;
    /** By site: whether the frame's save area is valid there -- the per-site bitmap after the GC map. */
    private boolean[] siteSaved = new boolean[16];
    /** By site: the register map -- 2 bits per x19..x28 (bits 2r..2r+1 for x(19+r)), the GC types of RefMaps. */
    private int[] siteRegs = new int[16];
    private MInstr curInstr;

    /** O2-4b: what x19..x28 hold across call (or poll) {@code x} -- see {@link #registerLiveness}. */
    private static int regMap(MInstr x)
    {
        return x == null ? 0 : x.regMap;
    }

    /**
     * O2-4b: the register map of every call and poll, by DATAFLOW liveness of the values in x19..x28. NOT by the
     * allocator's intervals: an interval is the hull of a value's live range in layout order, and a block laid out
     * inside it can be one the value is never defined on -- the else-branch between a then-branch's def and the
     * join. There the register holds whatever it held before (often the CALLER's value, saved at entry: maybe a
     * raw int), and typing that as a reference had the collector forward garbage -- MEASURED, a nursery block
     * header overwritten at the same address on every boot of one virt batch. A frame slot never had this:
     * SlotLiveness is dataflow too. Live after a call and not defined by it is live ACROSS it.
     */
    private void registerLiveness()
    {
        if (savedMask == 0)
        {
            return;
        }
        int[] idx = new int[f.nV];
        int[] reg = new int[f.nV];
        int nC = 0;
        for (int v = 0; v < f.nV; v++)
        {
            idx[v] = -1;
            int r = f.loc[v];
            if (f.vclass[v] == compiler.opt.RegFile.INT && r >= 19 && r <= 28)
            {
                idx[v] = nC;
                nC += 1;
            }
        }
        int[] vOf = new int[nC];
        for (int v = 0; v < f.nV; v++)
        {
            if (idx[v] >= 0)
            {
                vOf[idx[v]] = v;
            }
        }
        int words = (nC + 63) / 64 + 1;
        int maxId = maxBlockId();
        int[] index = new int[maxId + 1];
        for (int b = 0; b < f.nBlocks; b++)
        {
            index[f.blocks[b].id] = b;
        }
        long[][] liveIn = Grid.longs(f.nBlocks, words);
        long[][] liveOut = Grid.longs(f.nBlocks, words);
        boolean changed = true;
        while (changed)
        {
            changed = false;
            for (int b = f.nBlocks - 1; b >= 0; b--)
            {
                MBlock blk = f.blocks[b];
                long[] out = liveOut[b];
                for (int k = 0; k < blk.nSuccs; k++)
                {
                    long[] in = liveIn[index[blk.succs[k].id]];
                    for (int w = 0; w < words; w++)
                    {
                        out[w] |= in[w];
                    }
                }
                long[] live = Grid.copy(out);
                for (int i = blk.n - 1; i >= 0; i--)
                {
                    step(blk.code[i], live, idx);
                }
                for (int w = 0; w < words; w++)
                {
                    if (live[w] != liveIn[b][w])
                    {
                        liveIn[b][w] = live[w];
                        changed = true;
                    }
                }
            }
        }
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            long[] live = Grid.copy(liveOut[b]);
            for (int i = blk.n - 1; i >= 0; i--)
            {
                MInstr x = blk.code[i];
                if (x.clobbers != null)
                {
                    int bits = 0;
                    for (int c = 0; c < nC; c++)
                    {
                        int v = vOf[c];
                        if ((live[c >> 6] & (1L << (c & 63))) != 0 && !defines(x, v))
                        {
                            bits |= (f.vgc[v] & 3) << (2 * (f.loc[v] - 19));
                        }
                    }
                    x.regMap = bits;
                }
                step(x, live, idx);
            }
        }
    }

    /** Backward transfer: kill what {@code x} defines, then add what it reads. */
    private static void step(MInstr x, long[] live, int[] idx)
    {
        for (int d : x.defs)
        {
            int c = idx[d];
            if (c >= 0)
            {
                live[c >> 6] &= ~(1L << (c & 63));
            }
        }
        for (int u : x.uses)
        {
            int c = idx[u];
            if (c >= 0)
            {
                live[c >> 6] |= 1L << (c & 63);
            }
        }
    }

    private static boolean defines(MInstr x, int v)
    {
        for (int d : x.defs)
        {
            if (d == v)
            {
                return true;
            }
        }
        return false;
    }

    /**
     * Shrink-wrapping (O2-3). Saving the callee-saved registers in the prologue charges every invocation, also the
     * fast paths that never reach the code that needs them -- MEASURED: with prologue saves, 335 methods ran slower
     * than Baseline against 103 without callee-saved registers. So the saves run on entry to the SAVED REGION: the
     * blocks that touch a callee-saved register and everything reachable from them, closed so a handler and the
     * blocks it covers agree (an exception carries the state of its throw site into the handler). Each edge into
     * the region from outside gets a block that saves and jumps on (appended to the layout, so no covered range
     * is split); the entry block in the region saves in the prologue; only returns inside it restore. Each call
     * site records whether it is in the region, so VMUnwind restores from a frame only where it had saved.
     */
    private void savedRegion()
    {
        inSaved = new boolean[maxBlockId() + 1];
        if (nSaved == 0)
        {
            return;
        }
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            for (int i = 0; i < blk.n && !inSaved[blk.id]; i++)
            {
                MInstr x = blk.code[i];
                for (int v : x.defs)
                {
                    inSaved[blk.id] |= (regBit(v) & savedMask) != 0;
                }
                for (int v : x.uses)
                {
                    inSaved[blk.id] |= (regBit(v) & savedMask) != 0;
                }
            }
        }
        boolean changed = true;
        while (changed)
        {
            changed = false;
            for (int b = 0; b < f.nBlocks; b++)
            {
                MBlock blk = f.blocks[b];
                if (!inSaved[blk.id])
                {
                    continue;
                }
                for (int k = 0; k < blk.nSuccs; k++)
                {
                    if (!inSaved[blk.succs[k].id])
                    {
                        inSaved[blk.succs[k].id] = true;
                        changed = true;
                    }
                }
            }
            for (int e = 0; e < f.handlerOf.length; e++)
            {
                MBlock h = f.handlerOf[e];
                if (h == null)
                {
                    continue;
                }
                boolean any = inSaved[h.id];
                for (int b = 0; b < f.nBlocks && !any; b++)
                {
                    MBlock blk = f.blocks[b];
                    any = blk.cover != null && e < blk.cover.length && blk.cover[e] && inSaved[blk.id];
                }
                if (!any)
                {
                    continue;
                }
                if (!inSaved[h.id])
                {
                    inSaved[h.id] = true;
                    changed = true;
                }
                for (int b = 0; b < f.nBlocks; b++)
                {
                    MBlock blk = f.blocks[b];
                    if (blk.cover != null && e < blk.cover.length && blk.cover[e] && !inSaved[blk.id])
                    {
                        inSaved[blk.id] = true;
                        changed = true;
                    }
                }
            }
        }
        int n = f.nBlocks;
        for (int b = 0; b < n; b++)
        {
            MBlock p = f.blocks[b];
            if (inSaved[p.id] || p.n == 0)
            {
                continue;
            }
            MInstr t = p.last();
            for (int k = 0; t.targets != null && k < t.targets.length; k++)
            {
                MBlock to = t.targets[k];
                if (to != null && inSaved[to.id])
                {
                    MBlock e = f.newBlock();             // the save edge: appended, so covered ranges stay whole
                    MInstr save = new MInstr(A64Select.CSSAVE, null, null);
                    save.bci = t.bci;
                    e.add(save);
                    e.add(MInstr.jump(to));
                    for (int j = k; j < t.targets.length; j++)
                    {
                        if (t.targets[j] == to)
                        {
                            t.targets[j] = e;
                        }
                    }
                    for (int j = 0; j < p.nSuccs; j++)
                    {
                        if (p.succs[j] == to)
                        {
                            p.succs[j] = e;
                        }
                    }
                    e.preds[0] = p;
                    e.nPreds = 1;
                    e.succs[0] = to;
                    e.nSuccs = 1;
                    for (int j = 0; j < to.nPreds; j++)
                    {
                        if (to.preds[j] == p)
                        {
                            to.preds[j] = e;
                        }
                    }
                }
            }
        }
        boolean[] g = new boolean[maxBlockId() + 1];
        for (int i = 0; i < inSaved.length; i++)
        {
            g[i] = inSaved[i];
        }
        inSaved = g;
    }

    private int maxBlockId()
    {
        int m = 0;
        for (int b = 0; b < f.nBlocks; b++)
        {
            m = f.blocks[b].id > m ? f.blocks[b].id : m;
        }
        return m;
    }

    /** The floating-point registers a yieldpoint's call saves and reloads, and the frame offset of the first one's
     *  word: raw words no GC map names, used only between the poll's branch and the helper's return. */
    private long fpPollMask;
    private int fpPollBase;

    /** Every floating-point register this method's values occupy, when it has a yieldpoint; else 0. Not the ones
     *  live at each poll: the call is rare, and saving a dead register costs nothing that matters. */
    private long fpAtPolls()
    {
        long used = 0L;
        boolean polls = false;
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            for (int i = 0; i < blk.n; i++)
            {
                MInstr x = blk.code[i];
                polls |= x.op == A64Select.YIELD || stopPoll(x);
                for (int v : x.defs)
                {
                    used |= fpBit(v);
                }
                for (int v : x.uses)
                {
                    used |= fpBit(v);
                }
            }
        }
        return polls ? used : 0L;
    }

    /** A stoppable program's loop-header poll (A64Select.stopPoll): a helper call that clobbers no
     *  floating-point register, because {@link #fpAroundPoll} saves them round it. */
    private static boolean stopPoll(MInstr x)
    {
        return x.op == A64Select.HCALL && x.aux == Symbols.STOP_POLL;
    }

    private long fpBit(int v)
    {
        return f.vclass[v] == RegFile.FP && f.loc[v] >= 0 ? 1L << f.loc[v] : 0L;
    }

    /** Store ({@code store}) or reload the registers of {@link #fpPollMask} around a yieldpoint's call. */
    private void fpAroundPoll(boolean store)
    {
        int k = 0;
        for (int r = 0; r < 32; r++)
        {
            if ((fpPollMask & (1L << r)) != 0)
            {
                int off = fpPollBase + k * 8;
                cb.emit(store ? A64Enc.strd(r, 31, off) : A64Enc.ldrd(r, 31, off));
                k += 1;
            }
        }
    }

    /** Every callee-saved register an allocated value of this method occupies. */
    private long calleeSavedUsed()
    {
        long cs = new A64Target().regs().calleeSaved(compiler.opt.RegFile.INT);
        long used = 0L;
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            for (int i = 0; i < blk.n; i++)
            {
                MInstr x = blk.code[i];
                for (int v : x.defs)
                {
                    used |= regBit(v);
                }
                for (int v : x.uses)
                {
                    used |= regBit(v);
                }
            }
        }
        return used & cs;
    }

    private long regBit(int v)
    {
        return f.vclass[v] == compiler.opt.RegFile.INT && f.loc[v] >= 0 ? 1L << f.loc[v] : 0L;
    }

    /** Store (prologue) or reload (each return) the saved callee-saved registers: the frame's top words, in
     *  register order, where VMUnwind finds them by the map's mask. */
    private void saveCalleeSaved(boolean store)
    {
        int k = 0;
        for (int r = 19; r <= 28; r++)
        {
            if ((savedMask & (1L << r)) != 0)
            {
                int off = frameSize - 8 * nSaved + 8 * k;
                cb.emit(store ? A64Enc.strx(r, 31, off) : A64Enc.ldrx(r, 31, off));
                k += 1;
            }
        }
    }

    /** O4-1b: the board's compile-once path compiles at base 0 and fixes the body up at install
     *  ({@link CodeBuffer#relocatable}); {@link #baseRead} then says whether anything read the base no fixup covers. */
    public boolean relocatable;

    /** After {@link #emit}: whether a relocatable emit read the base that no fixup covers. */
    public boolean cbBaseRead()
    {
        return cb != null && cb.baseRead;
    }

    /** {@code Long.bitCount}, without reaching Long from image code (see SsaBuilder.FCONST_BITS). */
    private static int bitCount(long m)
    {
        int n = 0;
        while (m != 0L)
        {
            m &= m - 1L;
            n += 1;
        }
        return n;
    }

    public int[] emit(long base, int codeLength)
    {
        cb = new CodeBuffer(base);
        cb.relocatable = relocatable;
        bcToWord = new int[codeLength];
        for (int i = 0; i < codeLength; i++)
        {
            bcToWord[i] = -1;
        }
        slotBase = saveLR ? 8 : 0;
        nHomes = f.nHomes;
        savedMask = calleeSavedUsed();
        nSaved = bitCount(savedMask);
        fpPollMask = fpAtPolls();
        fpPollBase = slotBase + f.nSlots * 8;               // above the spill slots, below the saved registers
        int words = f.nSlots + (saveLR ? 1 : 0) + nSaved + bitCount(fpPollMask);
        frameSize = words == 0 ? 0 : A64Enc.align16(words * 8);
        savedRegion();
        registerLiveness();
        SlotLiveness sl = new SlotLiveness(f);
        if (frameSize >= 4096)
        {
            failed = true;
            return null;
        }
        int maxId = 0;
        for (int b = 0; b < f.nBlocks; b++)
        {
            if (f.blocks[b].id > maxId)
            {
                maxId = f.blocks[b].id;
            }
        }
        blockWord = new int[maxId + 1];
        fixWord = new int[16];
        fixBlock = new int[16];
        if (entryNop)
        {
            cb.emit(A64Enc.nop());                         // O5-2 D2: invalidation writes a B to Baseline over it
        }
        if (frameSize > 0)
        {
            cb.emit(A64Enc.subImm(31, 31, frameSize));
        }
        if (saveLR)
        {
            cb.emit(A64Enc.strx(30, 31, 0));
        }
        if (nSaved > 0 && inSaved[f.blocks[0].id])
        {
            saveCalleeSaved(true);
        }
        for (int s = 0; s < f.nHomes; s++)
        {
            if (f.homeGc[s] != MFunc.GC_RAW)
            {
                cb.emit(A64Enc.strx(A64Enc.XZR, 31, slotBase + s * 8));   // a reference home starts null
            }
        }
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            MBlock next = b + 1 < f.nBlocks ? f.blocks[b + 1] : null;
            blockWord[blk.id] = cb.wordCount();
            curSaved = nSaved > 0 && inSaved[blk.id];
            long[][] after = sl.afterEach(blk);
            for (int i = 0; i < blk.n; i++)
            {
                MInstr x = blk.code[i];
                if (x.bci >= 0 && x.bci < codeLength && bcToWord[x.bci] < 0)
                {
                    bcToWord[x.bci] = cb.wordCount();
                }
                liveOutSlots = after[i];
                int w0 = cb.wordCount();
                MBlock implicitOf = implicitPending;
                implicitPending = null;
                one(x, next);
                if (implicitOf != null)
                {
                    implicitAt(w0, implicitOf);
                }
                if (x.bci >= 0 && cb.wordCount() > w0 && (nPcBci == 0 || pcBci[2 * nPcBci - 1] != x.bci))
                {
                    if (2 * nPcBci == pcBci.length)
                    {
                        pcBci = grow(pcBci, pcBci.length * 2);
                    }
                    pcBci[2 * nPcBci] = w0;
                    pcBci[2 * nPcBci + 1] = x.bci;
                    nPcBci += 1;
                }
                if (x.site >= 0 && cb.wordCount() > w0)
                {
                    inlineRange(w0, cb.wordCount(), x.site, x.siteBci);
                }
            }
        }
        int end = cb.wordCount();
        patch();
        for (int k = 0; k < nImplicit; k++)
        {
            implicitTarget[k] = blockWord[implicitBlock[k]];
        }
        monotone();
        handlerRanges(end);
        if (failed)
        {
            return null;
        }
        gcMapWord = 0;
        if (nSites > 0)
        {
            emitMap();
        }
        return cb.toWords();
    }

    /**
     * O5-1: whether null check {@code x} can be left to the access that comes next: the code that goes on is the next
     * block, it starts with a load or store through the checked register at an offset inside the unmapped page, and
     * nothing (a move, a reload) comes between. Its fault then leaves every register as the check would have.
     */
    private boolean implicitFits(MInstr x, MBlock next)
    {
        if (next == null || x.targets[1] != next || next.n == 0)
        {
            return false;
        }
        MInstr m = next.code[0];
        int op = m.op;
        boolean mem = op == A64Select.LDRX || op == A64Select.STRX || (op >= A64Select.LDRSB && op <= A64Select.LDRSW)
                      || op == A64Select.LDRB || op == A64Select.STRB || op == A64Select.STRH || op == A64Select.STRW;
        return mem && m.uses != null && m.uses.length > 0 && r(m.uses[0]) == r(x.uses[0]) && m.imm >= 0L
               && m.imm < (long) (A64Select.NULL_PAGE - 8);
    }

    /**
     * O5-1: the access a null check was left to was emitted at word {@code w}: record it with throw block
     * {@code thr}. Its first word must be the load or store through the checked register, unsigned offset inside the
     * unmapped page -- what the fault handler's address test assumes; anything else fails the compile.
     */
    private void implicitAt(int w, MBlock thr)
    {
        int word = cb.wordCount() > w ? cb.get(w) : 0;
        boolean ls = (word & 0x3B000000) == 0x39000000;             // load/store register, unsigned immediate
                                                                    // (integer or floating point: bit 26 either way)
        long off = ((long) ((word >>> 10) & 0xFFF)) << (word >>> 30);
        if (!ls || ((word >>> 5) & 31) != implicitReg || off >= A64Select.NULL_PAGE)
        {
            failed = true;
            return;
        }
        if (nImplicit == implicitWord.length)
        {
            implicitWord = grow(implicitWord, nImplicit * 2);
            implicitTarget = grow(implicitTarget, nImplicit * 2);
            implicitBlock = grow(implicitBlock, nImplicit * 2);
        }
        implicitWord[nImplicit] = w;
        implicitBlock[nImplicit] = thr.id;
        nImplicit += 1;
    }

    private boolean isFp(int v)
    {
        return f.vclass[v] == RegFile.FP;
    }

    /**
     * The constant with these BITS in floating-point register {@code d}: zero from xzr, a value with an imm8
     * form by {@code fmov #imm}, anything else built in x16 (the emitter's scratch) and moved across. The float
     * forms leave the same 64 bits the integer route would -- the value in the low word, zeros above -- so the
     * choice needs no kind: a pattern with a clear high word is tried as a float.
     */
    private void fpConst(int d, long bits)
    {
        int dImm = A64Enc.fpImm8D(bits);
        int sImm = (bits >>> 32) == 0L ? A64Enc.fpImm8S((int) bits) : -1;
        if (bits == 0L)
        {
            cb.emit(A64Enc.fmovXtoD(d, A64Enc.XZR));
        }
        else if (dImm >= 0)
        {
            cb.emit(A64Enc.fmovDimm(d, dImm));
        }
        else if (sImm >= 0)
        {
            cb.emit(A64Enc.fmovSimm(d, sImm));
        }
        else
        {
            cb.emitAll(A64Enc.loadImm64(16, bits));
            cb.emit(A64Enc.fmovXtoD(d, 16));
        }
    }

    /** Extend the last inline range when this one continues it, or open a new one. */
    private void inlineRange(int from, int to, int site, int bci)
    {
        int k = nRanges - 1;
        if (k >= 0 && rEnd[k] == from && rSite[k] == site && rBci[k] == bci)
        {
            rEnd[k] = to;
            return;
        }
        if (nRanges == rStart.length)
        {
            int m = nRanges * 2;
            rStart = grow(rStart, m);
            rEnd = grow(rEnd, m);
            rSite = grow(rSite, m);
            rBci = grow(rBci, m);
        }
        rStart[nRanges] = from;
        rEnd[nRanges] = to;
        rSite[nRanges] = site;
        rBci[nRanges] = bci;
        nRanges += 1;
    }

    private static int[] grow(int[] a, int m)
    {
        int[] b = new int[m];
        for (int i = 0; i < a.length; i++)
        {
            b[i] = a[i];
        }
        return b;
    }

    private int r(int v)
    {
        return f.loc[v];
    }

    /**
     * COPYB: {@code n} bytes from {@code src} to {@code dst}, forward, one at a time through x16 (the inline arm of
     * System.arraycopy: distinct arrays, at most a few dozen bytes). CONSUMES its three registers, as COPYW does.
     * Byte accesses only: never unaligned, whatever the offsets.
     */
    private void emitCopyBytes(int dst, int src, int n)
    {
        int skip = cb.emit(A64Enc.cbz(n, 0));
        int loop = cb.emit(A64Enc.ldrb(16, src, 0));
        cb.emit(A64Enc.strb(16, dst, 0));
        cb.emit(A64Enc.addImm(src, src, 1));
        cb.emit(A64Enc.addImm(dst, dst, 1));
        cb.emit(A64Enc.subsImm(n, n, 1));
        cb.emit(A64Enc.bcond(A64Enc.NE, loop - cb.wordCount()));
        cb.set(skip, A64Enc.cbz(n, cb.wordCount() - skip));
    }

    private void one(MInstr x, MBlock next)
    {
        if (x.pool == null)
        {
            one(x, next, this.syms);
            return;
        }
        x.pool.enterPool();                                 // O4-3c: the board's pools swap the class context
        try
        {
            one(x, next, x.pool);                           // O3-2a: an inlined callee's own pool
        }
        finally
        {
            x.pool.leavePool();
        }
    }

    private void one(MInstr x, MBlock next, compiler.Symbols syms)
    {
        curInstr = x;
        int op = x.op;
        int d = x.defs.length > 0 ? r(x.defs[0]) : -1;
        int a = x.uses.length > 0 ? r(x.uses[0]) : -1;
        int b = x.uses.length > 1 ? r(x.uses[1]) : -1;
        if (op == MInstr.MOVE)
        {
            boolean fd = f.vclass[x.defs[0]] == RegFile.FP;
            boolean fa = f.vclass[x.uses[0]] == RegFile.FP;
            if (fd && fa)
            {
                if (d != a)
                {
                    cb.emit(A64Enc.fmovDD(d, a));           // all 64 bits: a float's upper half is zero
                }
            }
            else if (fd)
            {
                cb.emit(A64Enc.fmovXtoD(d, a));             // a phi's copy between kinds: the bits
            }
            else if (fa)
            {
                cb.emit(A64Enc.fmovDtoX(d, a));
            }
            else if (d != a)
            {
                cb.emit(A64Enc.movReg(d, a));
            }
        }
        else if (op == MInstr.SPILL)
        {
            if (f.vclass[x.uses[0]] == RegFile.FP)
            {
                cb.emit(A64Enc.strd(a, 31, slotBase + x.aux * 8));
            }
            else
            {
                cb.emit(A64Enc.strx(a, 31, slotBase + x.aux * 8));
            }
        }
        else if (op == MInstr.RELOAD)
        {
            if (f.vclass[x.defs[0]] == RegFile.FP)
            {
                cb.emit(A64Enc.ldrd(d, 31, slotBase + x.aux * 8));
            }
            else
            {
                cb.emit(A64Enc.ldrx(d, 31, slotBase + x.aux * 8));
            }
        }
        else if (op == A64Select.FTOG)
        {
            cb.emit(A64Enc.fmovDtoX(d, a));
        }
        else if (op == A64Select.GTOF)
        {
            cb.emit(A64Enc.fmovXtoD(d, a));
        }
        else if (op == A64Select.CALL)
        {
            syms.call(cb, x.aux, x.imm != 0);              // BL + its relocation, through the shared seam
            site(cb.wordCount() - 1);
        }
        else if (op == A64Select.HCALL)
        {
            int done = -1;
            if (x.imm == A64Select.THIN_ENTER || x.imm == A64Select.THIN_EXIT)
            {
                // the object is pinned in x0; x1 is the call's to clobber
                if (x.imm == A64Select.THIN_ENTER)
                {
                    compiler.ThinLock.emitEnter(cb, 0, 1);
                }
                else
                {
                    compiler.ThinLock.emitExit(cb, 0, 1);
                }
                done = cb.emit(A64Enc.cbz(1, 0));
            }
            boolean poll = stopPoll(x);
            if (poll)
            {
                fpAroundPoll(true);
            }
            syms.callHelper(cb, x.aux);
            site(cb.wordCount() - 1);
            if (poll)
            {
                fpAroundPoll(false);
            }
            if (done >= 0)
            {
                cb.set(done, A64Enc.cbz(1, cb.wordCount() - done));
            }
        }
        else if (op == A64Select.ALLOCF)
        {
            syms.callHelper(cb, x.aux);                    // no site: the stub never reaches a safepoint
        }
        else if (op == A64Select.TRAP)
        {
            long[] live = new long[liveOutSlots.length];
            for (int k = 0; k < live.length; k++)
            {
                live[k] = liveOutSlots[k];
            }
            int[] so = x.state.slotOf;
            for (int j = 0; j < so.length; j++)
            {
                if (so[j] >= 0)
                {
                    live[so[j] >> 6] |= 1L << (so[j] & 63);  // what the trap reads in place, typed at its site
                }
            }
            liveOutSlots = live;
            syms.callHelper(cb, Symbols.DEOPT_TRAP);
            int w = cb.wordCount() - 1;
            site(w);
            deoptRecord(w, x);
        }
        else if (op == A64Select.STATICADDR)
        {
            syms.staticField(cb, d, x.aux);                // a relocated address load, as Baseline's getstatic
        }
        else if (op == A64Select.LDCSTR)
        {
            syms.string(cb, d, x.aux);
        }
        else if (op == A64Select.LDCCLASS)
        {
            syms.classLiteral(cb, d, x.aux);
        }
        else if (op == A64Select.STRX)
        {
            cb.emit(isFp(x.uses[1]) ? A64Enc.strd(b, a, (int) x.imm) : A64Enc.strx(b, a, (int) x.imm));
        }
        else if (op == A64Select.STRB)
        {
            cb.emit(A64Enc.strb(b, a, 0));
        }
        else if (op == A64Select.STRH)
        {
            cb.emit(A64Enc.strh(b, a, 0));
        }
        else if (op == A64Select.STRW)
        {
            cb.emit(isFp(x.uses[1]) ? A64Enc.strs(b, a, 0) : A64Enc.strw(b, a, 0));
        }
        else if (op == A64Select.DMB)
        {
            cb.emit(A64Enc.dmbIsh());
        }
        else if (op == A64Select.BARRIER)
        {
            compiler.Baseline.emitWriteBarrier(cb, a, b, x.aux == 1);
        }
        else if (op == A64Select.COPYW)
        {
            compiler.Baseline.emitCopyWords(cb, a, b, r(x.uses[2]));
        }
        else if (op == A64Select.COPYB)
        {
            emitCopyBytes(a, b, r(x.uses[2]));
        }
        else if (op == A64Select.CSEL)
        {
            int nc = x.uses.length - 2;
            int yes = r(x.uses[nc]);
            int no = r(x.uses[nc + 1]);
            int cond = x.aux & 15;
            if ((x.aux & A64Select.SEL_DCMP) != 0)
            {
                cb.emit(A64Enc.fcmpd(a, b));
            }
            else if ((x.aux & A64Select.SEL_FCMP) != 0)
            {
                cb.emit(A64Enc.fcmps(a, b));
            }
            else
            {
                cb.emit(nc == 2 ? A64Enc.cmpReg(a, b) : A64Enc.cmpImm(a, (int) x.imm));
            }
            cb.emit(isFp(x.defs[0]) ? A64Enc.fcseld(d, yes, no, cond) : A64Enc.csel(d, yes, no, cond));
        }
        else if (op == A64Select.CSET)
        {
            cb.emit(x.uses.length == 2 ? A64Enc.cmpReg(a, b) : A64Enc.cmpImm(a, 0));
            cb.emit(A64Enc.cset(d, x.aux));
        }
        else if (op == A64Select.UBNOT)
        {
            cb.emit(A64Enc.movn(SCRATCH, 0, 0));
            cb.emit(A64Enc.eorReg(d, a, SCRATCH));
        }
        else if (op == A64Select.LDRB)
        {
            cb.emit(A64Enc.ldrb(d, a, 0));
        }
        else if (op == A64Select.SMULH)
        {
            cb.emit(A64Enc.smulh(d, a, b));
        }
        else if (op == A64Select.UMULH)
        {
            cb.emit(A64Enc.umulh(d, a, b));
        }
        else if (op == A64Select.FENCE)
        {
            int[] k = { A64Enc.dsb(), A64Enc.isb(), A64Enc.wfe(), A64Enc.sev(), A64Enc.icIallu(), A64Enc.tlbiVmalle1() };
            cb.emit(k[x.aux]);
        }
        else if (op == A64Select.FSQRT)
        {
            cb.emit(A64Enc.fsqrtd(d, a));
        }
        else if (op == A64Select.FPOP)
        {
            fpop(x.aux, d, a, b);
        }
        else if (op == A64Select.MSR)
        {
            cb.emit(A64Enc.msr(x.aux, a));
        }
        else if (op == A64Select.CACHEOP)
        {
            int[] k = { A64Enc.dcCvau(a), A64Enc.dcCvac(a), A64Enc.icIvau(a), A64Enc.dcCivac(a),
                        A64Enc.prfmPldl1keep(a) };
            cb.emit(k[x.aux]);
        }
        else if (op == A64Select.RCALL)
        {
            int target;
            if (x.aux == compiler.Intrinsics.CALL_N)
            {
                // Baseline's callN: x16 = the target, x17 = the argument buffer, then x0..x15 from the buffer
                cb.emit(A64Enc.movReg(SCRATCH, 0));
                cb.emit(A64Enc.movReg(17, 1));
                for (int i = 0; i < 16; i++)
                {
                    cb.emit(A64Enc.ldrx(i, 17, i * 8));
                }
                target = SCRATCH;
            }
            else
            {
                target = r(x.uses[x.uses.length - 1]);
            }
            raw(target, (int) x.imm);
        }
        else if (op == A64Select.MRS)
        {
            cb.emit(A64Enc.mrs(d, x.aux));
        }
        else if (op == A64Select.TIBSTORE)
        {
            syms.tib(cb, SCRATCH, x.aux);                  // x16 = the class's TIB (relocated)
            cb.emit(A64Enc.strx(SCRATCH, a, ObjectModel.TIB_OFFSET));
        }
        else if (op == A64Select.LAMBDATIB)
        {
            syms.lambdaTib(cb, SCRATCH, x.aux);            // x16 = the synthetic lambda class's TIB
            cb.emit(A64Enc.strx(SCRATCH, a, ObjectModel.TIB_OFFSET));
        }
        else if (op == A64Select.TAGARRAY)
        {
            syms.tagArray(cb, a, x.aux, x.imm != 0);
        }
        else if (op == A64Select.TAGUNBOXED)
        {
            syms.tagUnboxedArray(cb, a, x.aux);
        }
        else if (op == A64Select.TYPEADDR)
        {
            syms.type(cb, d, x.aux);
        }
        else if (op == A64Select.DESCADDR)
        {
            syms.arrayDescAddr(cb, d, x.aux);
        }
        else if (op == A64Select.VCALL)
        {
            // Baseline's vtable dispatch, writer form (no guards): the receiver is in x0
            cb.emit(A64Enc.ldrx(SCRATCH, 0, ObjectModel.TIB_OFFSET));
            cb.emit(A64Enc.ldrx(SCRATCH, SCRATCH, ObjectModel.tibSlotOffset(ObjectModel.tibVMethodSlot((int) x.imm))));
            dynamic(x.aux);
        }
        else if (op == A64Select.ICALL)
        {
            // Baseline's itableDispatch, writer form: x16 = the interface's Type, x17 walks the receiver's itable
            // directory (x18 the entry's interface), then the found table's slot is the target
            syms.interfaceType(cb, SCRATCH, x.aux);
            cb.emit(A64Enc.ldrx(17, 0, ObjectModel.TIB_OFFSET));
            cb.emit(A64Enc.ldrx(17, 17, ObjectModel.tibSlotOffset(ObjectModel.TIB_TYPE_SLOT)));
            cb.emit(A64Enc.ldrx(17, 17, ObjectModel.TYPE_ITABLE_DIR_OFFSET));
            int search = cb.wordCount();
            cb.emit(A64Enc.ldrx(18, 17, ObjectModel.ITABLE_ENTRY_IFACE_OFFSET));
            cb.emit(A64Enc.cmpReg(18, SCRATCH));
            int beq = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));
            cb.emit(A64Enc.addImm(17, 17, ObjectModel.ITABLE_ENTRY_SIZE));
            cb.emit(A64Enc.b(search - cb.wordCount()));
            cb.set(beq, A64Enc.bcond(A64Enc.EQ, cb.wordCount() - beq));
            cb.emit(A64Enc.ldrx(17, 17, ObjectModel.ITABLE_ENTRY_TABLE_OFFSET));
            cb.emit(A64Enc.ldrx(SCRATCH, 17, (int) x.imm * ObjectModel.WORD));
            dynamic(x.aux);
        }
        else if (op == A64Select.VTARGET)
        {
            // O4-1a: the board's dispatch loads the target first, so the guard can test it (Baseline's order)
            cb.emit(A64Enc.ldrx(d, a, ObjectModel.TIB_OFFSET));
            cb.emit(A64Enc.ldrx(d, d, ObjectModel.tibSlotOffset(ObjectModel.tibVMethodSlot((int) x.imm))));
        }
        else if (op == A64Select.ITARGET)
        {
            // Baseline's itableDispatch with the directory-sentinel test: reaching the 0 terminator answers 0, which
            // the call resolves late against the receiver (an interface named only by a lazily compiled body)
            syms.interfaceType(cb, SCRATCH, x.aux);
            cb.emit(A64Enc.ldrx(17, a, ObjectModel.TIB_OFFSET));
            cb.emit(A64Enc.ldrx(17, 17, ObjectModel.tibSlotOffset(ObjectModel.TIB_TYPE_SLOT)));
            cb.emit(A64Enc.ldrx(17, 17, ObjectModel.TYPE_ITABLE_DIR_OFFSET));
            int search = cb.wordCount();
            cb.emit(A64Enc.ldrx(18, 17, ObjectModel.ITABLE_ENTRY_IFACE_OFFSET));
            int miss = cb.emit(A64Enc.cbz(18, 0));
            cb.emit(A64Enc.cmpReg(18, SCRATCH));
            int beq = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));
            cb.emit(A64Enc.addImm(17, 17, ObjectModel.ITABLE_ENTRY_SIZE));
            cb.emit(A64Enc.b(search - cb.wordCount()));
            cb.set(beq, A64Enc.bcond(A64Enc.EQ, cb.wordCount() - beq));
            cb.emit(A64Enc.ldrx(17, 17, ObjectModel.ITABLE_ENTRY_TABLE_OFFSET));
            cb.emit(A64Enc.ldrx(d, 17, (int) x.imm * ObjectModel.WORD));
            int done = cb.emit(A64Enc.b(0));
            cb.set(miss, A64Enc.cbz(18, cb.wordCount() - miss));
            cb.emit(A64Enc.movReg(d, 31));                   // d = 0: resolve late
            cb.set(done, A64Enc.b(cb.wordCount() - done));
        }
        else if (op == A64Select.CALLR)
        {
            // the target is the last use; 0 = never compiled (a null vtable slot, an itable miss): Baseline's
            // null-slot path -- x17 = the site, x16 = the resolve trampoline, which preserves x0..x15
            int t = r(x.uses[x.uses.length - 1]);
            int nz = cb.emit(A64Enc.cbnz(t, 0));
            syms.virtualSite(cb, x.aux);
            syms.helperInto(cb, SCRATCH, Symbols.VIRTUAL_RESOLVE);
            int join = cb.emit(A64Enc.b(0));
            cb.set(nz, A64Enc.cbnz(t, cb.wordCount() - nz));
            cb.emit(A64Enc.movReg(SCRATCH, t));
            cb.set(join, A64Enc.b(cb.wordCount() - join));
            dynamic(x.aux);
        }
        else if (op == A64Select.YIELD)
        {
            // Baseline's poll (emitYieldPoll): load the request word; only when any core's byte is set, call the
            // helper, which takes this core's request -- a task switch or a park for a collection -- and returns.
            cb.emitAll(A64Enc.loadImm64(SCRATCH, syms.yieldCellAddr()));
            cb.emit(A64Enc.ldrx(SCRATCH, SCRATCH, 0));
            int over = cb.emit(A64Enc.cbz(SCRATCH, 0));
            fpAroundPoll(true);                              // the helper is VM code: it may use any of them
            syms.callHelper(cb, Symbols.YIELDPOINT);
            site(cb.wordCount() - 1);
            fpAroundPoll(false);
            cb.set(over, A64Enc.cbz(SCRATCH, cb.wordCount() - over));
        }
        else if (op == MInstr.JUMP || op == A64Select.DELIVER)
        {
            jumpTo(x.targets[0], next);                      // DELIVER: its exception is already in x9
        }
        else if (op == A64Select.HSTORE)
        {
            cb.emit(A64Enc.strx(a, 31, slotBase + x.aux * 8));
        }
        else if (op == A64Select.HLOAD)
        {
            cb.emit(A64Enc.ldrx(d, 31, slotBase + x.aux * 8));
        }
        else if (op == A64Select.CATCHX)
        {
            return;                                          // the exception arrives in its pinned register
        }
        else if (op == A64Select.CODEPC)
        {
            syms.codePc(cb, d, cb.wordCount());              // a pc in this method, inside the thrower's ranges
        }
        else if (op == A64Select.SPVAL)
        {
            cb.emit(A64Enc.movFromSp(d));
        }
        else if (op == A64Select.HALT)
        {
            int h = cb.emit(A64Enc.wfe());
            cb.emit(A64Enc.b(h - cb.wordCount()));          // unwind never returns: spin, as Baseline's emitHalt
        }
        else if (op == A64Select.PARAMS)
        {
            return;                                          // the arguments are already where they are pinned
        }
        else if (op == A64Select.LIMM)
        {
            if (isFp(x.defs[0]))
            {
                fpConst(d, x.imm);
            }
            else
            {
                cb.emitAll(A64Enc.loadImm64(d, x.imm));
            }
        }
        else if (op <= A64Select.ASRV && op >= A64Select.ADD)
        {
            cb.emit(binary(op, d, a, b));
        }
        else if (op == A64Select.MSUB)
        {
            cb.emit(A64Enc.msub(d, a, b, r(x.uses[2])));
        }
        else if (op == A64Select.NEG)
        {
            cb.emit(A64Enc.subReg(d, A64Enc.XZR, a));
        }
        else if (op >= A64Select.SXTW && op <= A64Select.UXTW)
        {
            cb.emit(op == A64Select.SXTW ? A64Enc.sxtw(d, a) : (op == A64Select.SXTB ? A64Enc.sxtb(d, a)
                    : (op == A64Select.SXTH ? A64Enc.sxth(d, a) : (op == A64Select.UXTH ? A64Enc.uxth(d, a)
                    : A64Enc.uxtw(d, a)))));
        }
        else if (op == A64Select.ANDLOW)
        {
            cb.emit(A64Enc.andLowBits(d, a, (int) x.imm));
        }
        else if (op == A64Select.LCMP)
        {
            cb.emit(A64Enc.cmpReg(a, b));
            cb.emit(A64Enc.cset(d, A64Enc.GT));             // 1 if a > b, else 0
            cb.emit(A64Enc.csinv(d, d, A64Enc.XZR, A64Enc.GE)); // ... and -1 if a < b
        }
        else if (op == A64Select.LOGI)
        {
            cb.emit(A64Enc.logicalImmOp(x.aux, d, a, (int) x.imm));
        }
        else if (op == A64Select.ADDI)
        {
            cb.emit(x.imm < 0 ? A64Enc.subImm(d, a, (int) -x.imm) : A64Enc.addImm(d, a, (int) x.imm));
        }
        else if (op == A64Select.ADDLSL)
        {
            cb.emit(A64Enc.addRegLsl(d, a, b, (int) x.imm));
        }
        else if (op == A64Select.LDRX)
        {
            cb.emit(isFp(x.defs[0]) ? A64Enc.ldrd(d, a, (int) x.imm) : A64Enc.ldrx(d, a, (int) x.imm));
            if (x.aux == 1)
            {
                cb.emit(A64Enc.dmbIsh());                    // a volatile load (JSR-133 on ARMv8, as Baseline)
            }
        }
        else if (op == A64Select.LDRSW && isFp(x.defs[0]))
        {
            cb.emit(A64Enc.ldrs(d, a, 0));                   // a float element: the rest of the register is zeroed
        }
        else if (op >= A64Select.LDRSB && op <= A64Select.LDRSW)
        {
            cb.emit(op == A64Select.LDRSB ? A64Enc.ldrsb(d, a, 0) : (op == A64Select.LDRH ? A64Enc.ldrh(d, a, 0)
                    : (op == A64Select.LDRSH ? A64Enc.ldrsh(d, a, 0) : A64Enc.ldrsw(d, a, 0))));
        }
        else if (op == A64Select.TBIT)
        {
            boolean set = x.imm != 0L;
            MBlock to = x.targets[0];
            MBlock other = x.targets[1];
            if (to == next && other != next)
            {
                set = !set;                                         // as BCMP: fall into the taken side
                to = other;
                other = next;
            }
            if (noTbz)
            {
                cb.emit(A64Enc.logicalImmOp(3, A64Enc.XZR, a, A64Enc.logicalImm(1L << x.aux)));   // tst a, #1 << k
                fixup(A64Enc.bcond(set ? A64Enc.NE : A64Enc.EQ, 0), to);
            }
            else
            {
                fixup(set ? A64Enc.tbnz(a, (int) x.aux, 0) : A64Enc.tbz(a, (int) x.aux, 0), to);
            }
            jumpTo(other, next);
        }
        else if (op == A64Select.BCMP || op == A64Select.FBCMP)
        {
            if (op == A64Select.FBCMP)
            {
                cb.emit(x.imm == 1L ? A64Enc.fcmps(a, b) : A64Enc.fcmpd(a, b));
            }
            else
            {
                cb.emit(x.uses.length == 2 ? A64Enc.cmpReg(a, b) : A64Enc.cmpImm(a, (int) x.imm));
            }
            if (x.targets[0] == next && x.targets[1] != next)
            {
                fixup(A64Enc.bcond(x.aux ^ 1, 0), x.targets[1]);   // the taken side falls through: branch on the
            }                                                        //   inverse (cond ^ 1) to the other
            else
            {
                fixup(A64Enc.bcond(x.aux, 0), x.targets[0]);
                jumpTo(x.targets[1], next);
            }
        }
        else if (op == A64Select.PATCHPT)
        {
            if (nPatch == patchWord.length)
            {
                int[] w = new int[nPatch * 2];
                int[] bw = new int[nPatch * 2];
                int[] dp = new int[nPatch * 2];
                for (int i = 0; i < nPatch; i++)
                {
                    w[i] = patchWord[i];
                    bw[i] = patchBranch[i];
                    dp[i] = patchDep[i];
                }
                patchWord = w;
                patchBranch = bw;
                patchDep = dp;
            }
            patchWord[nPatch] = cb.wordCount();
            patchDep[nPatch] = x.aux;
            nPatch += 1;
            fixup(A64Enc.b(0), x.targets[0]);            // resolved with the rest, then kept aside for a NOP (patch)
            jumpTo(x.targets[1], next);
        }
        else if (op == A64Select.CBZ && x.aux == A64Select.IMPLICIT_NULL && implicitFits(x, next))
        {
            implicitPending = x.targets[0];             // O5-1: the access that follows is the check
            implicitReg = a;
        }
        else if (op == A64Select.CBZ || op == A64Select.CBNZ)
        {
            boolean zero = op == A64Select.CBZ;
            if (x.targets[0] == next && x.targets[1] != next)
            {
                zero = !zero;                                       // as BCMP: fall into the taken side
                fixup(zero ? A64Enc.cbz(a, 0) : A64Enc.cbnz(a, 0), x.targets[1]);
            }
            else
            {
                fixup(zero ? A64Enc.cbz(a, 0) : A64Enc.cbnz(a, 0), x.targets[0]);
                jumpTo(x.targets[1], next);
            }
        }
        else if (op == A64Select.SWITCH)
        {
            for (int k = 0; k < x.keys.length; k++)
            {
                int key = x.keys[k];
                if (key >= 0 && key < 4096)
                {
                    cb.emit(A64Enc.cmpImm(a, key));
                }
                else
                {
                    cb.emitAll(A64Enc.loadImm64(SCRATCH, key));
                    cb.emit(A64Enc.cmpReg(a, SCRATCH));
                }
                fixup(A64Enc.bcond(A64Enc.EQ, 0), x.targets[k + 1]);
            }
            jumpTo(x.targets[0], next);
        }
        else if (op == A64Select.CSSAVE)
        {
            saveCalleeSaved(true);
        }
        else if (op == A64Select.RET)
        {
            if (curSaved)
            {
                saveCalleeSaved(false);                      // only where the region's saves have run
            }
            if (saveLR)
            {
                cb.emit(A64Enc.ldrx(30, 31, 0));
            }
            if (frameSize > 0)
            {
                cb.emit(A64Enc.addImm(31, 31, frameSize));
            }
            cb.emit(A64Enc.ret());
        }
        else if (op == A64Select.SOEXIT)
        {
            // the stack check's exit: undo the prologue as a return would, then leave for SOE_ENTRY, which throws
            // from the caller's call site (Baseline's tail; no call, so no site and no map)
            if (curSaved)
            {
                saveCalleeSaved(false);
            }
            if (saveLR)
            {
                cb.emit(A64Enc.ldrx(30, 31, 0));
            }
            if (frameSize > 0)
            {
                cb.emit(A64Enc.addImm(31, 31, frameSize));
            }
            syms.helperInto(cb, SCRATCH, Symbols.SOE_ENTRY);
            cb.emit(A64Enc.br(SCRATCH));
        }
        else
        {
            failed = true;
        }
    }

    /** Handler ranges, in exception-table order: per entry, a range for every run of blocks (in layout order)
     *  whose code its try range covers. Several ranges for one entry keep its place in the search, since the
     *  unwinder tries the table front to back. */
    public int nHandlers;
    public int[] hStart = new int[4];
    public int[] hEnd = new int[4];
    public int[] hHandler = new int[4];
    public int[] hEntry = new int[4];

    private void handlerRanges(int end)
    {
        for (int e = 0; e < f.handlerOf.length; e++)
        {
            MBlock h = handlerBlock(e);
            int start = -1;
            for (int b = 0; b <= f.nBlocks; b++)
            {
                boolean in = b < f.nBlocks && f.blocks[b].cover != null && f.blocks[b].cover[e];
                int w = b < f.nBlocks ? blockWord[f.blocks[b].id] : end;
                if (in && start < 0)
                {
                    start = w;
                }
                else if (!in && start >= 0)
                {
                    if (w > start)
                    {
                        if (h == null)
                        {
                            failed = true;                   // covered code with no handler to enter
                            return;
                        }
                        addRange(start, w, blockWord[h.id], e);
                    }
                    start = -1;
                }
            }
        }
    }

    /** The handler entry an exception-table entry names: recorded on the block by the selector. */
    private MBlock handlerBlock(int e)
    {
        return e < f.handlerOf.length ? f.handlerOf[e] : null;
    }

    private void addRange(int s, int e, int h, int entry)
    {
        if (nHandlers == hStart.length)
        {
            hStart = grow(hStart);
            hEnd = grow(hEnd);
            hHandler = grow(hHandler);
            hEntry = grow(hEntry);
        }
        hStart[nHandlers] = s;
        hEnd[nHandlers] = e;
        hHandler[nHandlers] = h;
        hEntry[nHandlers] = entry;
        nHandlers += 1;
    }

    private static int[] grow(int[] a)
    {
        int[] b = new int[a.length * 2];
        for (int i = 0; i < a.length; i++)
        {
            b[i] = a[i];
        }
        return b;
    }

    /** {@code blr x16}, its GC map site, and the dispatch-site record. */
    /** A float/double bytecode on the registers the allocator gave it: {@code d}, {@code a} and {@code b} are
     *  floating-point or integer register numbers as {@link A64Select#useClass} and {@code defClass} say. A float
     *  uses the S view of its register; every S operation zeroes the upper half, so the 64-bit moves stay right. */
    private void fpop(int code, int d, int a, int b)
    {
        boolean dbl = (code & 1) != 0;
        if (code >= 0x62 && code <= 0x6F)
        {
            int kind = (code - 0x62) >> 2;                   // 0 add, 1 sub, 2 mul, 3 div
            if (dbl)
            {
                cb.emit(kind == 0 ? A64Enc.faddd(d, a, b) : kind == 1 ? A64Enc.fsubd(d, a, b)
                        : kind == 2 ? A64Enc.fmuld(d, a, b) : A64Enc.fdivd(d, a, b));
            }
            else
            {
                cb.emit(kind == 0 ? A64Enc.fadds(d, a, b) : kind == 1 ? A64Enc.fsubs(d, a, b)
                        : kind == 2 ? A64Enc.fmuls(d, a, b) : A64Enc.fdivs(d, a, b));
            }
        }
        else if (code == 0x76 || code == 0x77)
        {
            cb.emit(dbl ? A64Enc.fnegd(d, a) : A64Enc.fnegs(d, a));
        }
        else if (code >= 0x95 && code <= 0x98)
        {
            cb.emit(code >= 0x97 ? A64Enc.fcmpd(a, b) : A64Enc.fcmps(a, b));
            if (code == 0x96 || code == 0x98)                // ...g: NaN (unordered, HI) -> +1
            {
                cb.emit(A64Enc.cset(d, A64Enc.HI));
                cb.emit(A64Enc.csinv(d, d, A64Enc.XZR, A64Enc.PL));
            }
            else                                             // ...l: NaN -> -1
            {
                cb.emit(A64Enc.cset(d, A64Enc.GT));
                cb.emit(A64Enc.csinv(d, d, A64Enc.XZR, A64Enc.GE));
            }
        }
        else if (code == 0x86)
        {
            cb.emit(A64Enc.scvtfSW(d, a));
        }
        else if (code == 0x87)
        {
            cb.emit(A64Enc.scvtfDW(d, a));
        }
        else if (code == 0x89)
        {
            cb.emit(A64Enc.scvtfSX(d, a));
        }
        else if (code == 0x8A)
        {
            cb.emit(A64Enc.scvtfDX(d, a));
        }
        else if (code == 0x8B)
        {
            cb.emit(A64Enc.fcvtzsWS(d, a));
            cb.emit(A64Enc.sxtw(d, d));
        }
        else if (code == 0x8C)
        {
            cb.emit(A64Enc.fcvtzsXS(d, a));
        }
        else if (code == 0x8D)
        {
            cb.emit(A64Enc.fcvtDS(d, a));
        }
        else if (code == 0x8E)
        {
            cb.emit(A64Enc.fcvtzsWD(d, a));
            cb.emit(A64Enc.sxtw(d, d));
        }
        else if (code == 0x8F)
        {
            cb.emit(A64Enc.fcvtzsXD(d, a));
        }
        else if (code == 0x90)
        {
            cb.emit(A64Enc.fcvtSD(d, a));
        }
        else
        {
            throw new IllegalStateException("FPOP: an unknown bytecode");
        }
    }

    /** A Magic raw call: the BLR, its map site, and its cp in the dispatch table (writer.OptDiff names it). */
    private void raw(int target, int cp)
    {
        int w = cb.emit(A64Enc.blr(target));
        site(w);
        noteDynamic(w, cp);
    }

    private void dynamic(int cp)
    {
        int w = cb.emit(A64Enc.blr(SCRATCH));
        site(w);
        noteDynamic(w, cp);
    }

    /** Record the BLR at word {@code w} as a call of Methodref {@code cp} (for writer.OptDiff). */
    private void noteDynamic(int w, int cp)
    {
        if (nDyn == dynWord.length)
        {
            int[] a = new int[nDyn * 2];
            int[] b = new int[nDyn * 2];
            for (int i = 0; i < nDyn; i++)
            {
                a[i] = dynWord[i];
                b[i] = dynCp[i];
            }
            dynWord = a;
            dynCp = b;
        }
        dynWord[nDyn] = w;
        dynCp[nDyn] = cp;
        nDyn += 1;
    }

    /** O5-2: append trap {@code x}'s record (see {@link #deoptWords}); its BL is word {@code w}. */
    private void deoptRecord(int w, MInstr x)
    {
        MState st = x.state;
        int n = st.kind.length;
        int need = nDeoptWords + 7 + n;
        if (need > deoptWords.length)
        {
            int[] g = new int[need * 2];
            for (int k = 0; k < nDeoptWords; k++)
            {
                g[k] = deoptWords[k];
            }
            deoptWords = g;
        }
        int at = nDeoptWords;
        deoptWords[at] = w;
        deoptWords[at + 1] = st.bci;
        deoptWords[at + 2] = st.nLocals;
        deoptWords[at + 3] = st.nStack;
        deoptWords[at + 4] = 0;
        deoptWords[at + 5] = 0;
        deoptWords[at + 6] = (int) x.imm;
        for (int j = 0; j < n; j++)
        {
            int e = 0;
            if (st.kind[j] != 0)
            {
                if (st.slotOf[j] >= 0)
                {
                    e = st.kind[j] | 0x10 | ((slotBase + st.slotOf[j] * 8) << 8);
                }
                else
                {
                    e = st.kind[j] | (f.loc[x.uses[st.useIdx[j]]] << 8);
                }
            }
            deoptWords[at + 7 + j] = e;
        }
        nDeoptWords = need;
    }

    /** Record a GC map site at the BL in word {@code w}: the spill slots live after it. */
    private void site(int w)
    {
        if (nSites == siteSaved.length)
        {
            boolean[] g = new boolean[nSites * 2 + 16];
            int[] rg = new int[nSites * 2 + 16];
            for (int i = 0; i < nSites; i++)
            {
                g[i] = siteSaved[i];
                rg[i] = siteRegs[i];
            }
            siteSaved = g;
            siteRegs = rg;
        }
        siteSaved[nSites] = curSaved;
        siteRegs[nSites] = regMap(curInstr);
        if (nSites == siteWord.length)
        {
            int[] sw = new int[nSites * 2];
            int[][] sv = new int[nSites * 2][];
            for (int i = 0; i < nSites; i++)
            {
                sw[i] = siteWord[i];
                sv[i] = siteLive[i];
            }
            siteWord = sw;
            siteLive = sv;
        }
        int bitWords = (2 * f.nSlots + 31) / 32;
        int[] bits = new int[bitWords];
        for (int s = 0; s < f.nHomes; s++)
        {
            int t = f.homeGc[s] == MFunc.GC_RAW ? 0 : f.homeGc[s];   // a raw home is never needed by the collector
            int bit = 2 * s;
            bits[bit >> 5] |= t << (bit & 31);
        }
        for (int s = f.nHomes; s < f.nSlots; s++)
        {
            if ((liveOutSlots[s >> 6] & (1L << (s & 63))) != 0)
            {
                int t = f.vgc[f.slotVreg[s]];
                int bit = 2 * s;
                bits[bit >> 5] |= t << (bit & 31);
            }
        }
        siteWord[nSites] = w;
        siteLive[nSites] = bits;
        nSites += 1;
    }

    /** The GMAP map in {@code compiler.RefMaps}'s format: header, sites by return word, then the unique maps. The
     *  spill slots are its "locals" (based at {@link #slotBase}); there are no operand slots. */
    private void emitMap()
    {
        int bitWords = (2 * f.nSlots + 31) / 32;
        int[] uniq = new int[nSites];
        int nUnique = 0;
        for (int i = 0; i < nSites; i++)
        {
            int u = 0;
            while (u < nUnique && !same(siteLive[uniq[u]], siteLive[i]))
            {
                u += 1;
            }
            if (u == nUnique)
            {
                uniq[nUnique] = i;
                nUnique += 1;
            }
            siteWord[i] = (siteWord[i] + 1) | (u << 20);   // return word | its map index, unpacked below
        }
        gcMapWord = cb.emit(0x50414D47);                   // RefMaps.MAGIC, "GMAP"
        cb.emit(nSites);
        cb.emit(f.nSlots);                                 // "locals": the spill slots
        cb.emit(0);                                        // no operand slots
        cb.emit(slotBase);
        cb.emit(slotBase);
        cb.emit(bitWords);
        cb.emit(nUnique);
        cb.emit(0);                                        // no out-args area
        cb.emit((int) (savedMask >>> 19) << 16);           // bits 16..25: the saved x19..x28 (VMUnwind, O2-3)
        for (int i = 0; i < nSites; i++)
        {
            cb.emit(siteWord[i] & 0xFFFFF);
            cb.emit(siteWord[i] >>> 20);                   // map index | live depth 0 | entering depth 0
        }
        for (int u = 0; u < nUnique; u++)
        {
            int[] bits = siteLive[uniq[u]];
            for (int k = 0; k < bitWords; k++)
            {
                cb.emit(bits[k]);
            }
        }
        if (savedMask != 0)
        {
            // O2-3: a bit per site, in site order -- is the frame's callee-saved save area valid there
            for (int k = 0; k < (nSites + 31) / 32; k++)
            {
                int bits = 0;
                for (int i = 32 * k; i < nSites && i < 32 * k + 32; i++)
                {
                    bits |= siteSaved[i] ? 1 << (i & 31) : 0;
                }
                cb.emit(bits);
            }
            for (int i = 0; i < nSites; i++)
            {
                cb.emit(siteRegs[i]);                  // O2-4b: the site's register map, a word per site
            }
        }
    }

    private static boolean same(int[] a, int[] b)
    {
        for (int i = 0; i < a.length; i++)
        {
            if (a[i] != b[i])
            {
                return false;
            }
        }
        return true;
    }

    private static int binary(int op, int d, int a, int b)
    {
        if (op == A64Select.ADD)
        {
            return A64Enc.addReg(d, a, b);
        }
        if (op == A64Select.SUB)
        {
            return A64Enc.subReg(d, a, b);
        }
        if (op == A64Select.MUL)
        {
            return A64Enc.mulReg(d, a, b);
        }
        if (op == A64Select.SDIV)
        {
            return A64Enc.sdivReg(d, a, b);
        }
        if (op == A64Select.AND)
        {
            return A64Enc.andReg(d, a, b);
        }
        if (op == A64Select.ORR)
        {
            return A64Enc.orrReg(d, a, b);
        }
        if (op == A64Select.EOR)
        {
            return A64Enc.eorReg(d, a, b);
        }
        if (op == A64Select.LSLV)
        {
            return A64Enc.lslv(d, a, b);
        }
        if (op == A64Select.LSRV)
        {
            return A64Enc.lsrv(d, a, b);
        }
        return A64Enc.asrv(d, a, b);
    }

    private void jumpTo(MBlock t, MBlock next)
    {
        if (t != next)
        {
            fixup(A64Enc.b(0), t);
        }
    }

    /** Emit {@code word} (a branch with offset 0) and remember to point it at {@code t}. */
    private void fixup(int word, MBlock t)
    {
        if (nFix == fixWord.length)
        {
            int[] w = new int[nFix * 2];
            int[] bl = new int[nFix * 2];
            for (int i = 0; i < nFix; i++)
            {
                w[i] = fixWord[i];
                bl[i] = fixBlock[i];
            }
            fixWord = w;
            fixBlock = bl;
        }
        fixWord[nFix] = cb.emit(word);
        fixBlock[nFix] = t.id;
        nFix += 1;
    }

    private void patch()
    {
        for (int i = 0; i < nFix; i++)
        {
            int at = fixWord[i];
            int off = blockWord[fixBlock[i]] - at;
            int w = cb.get(at);
            if ((w & 0xFC00_0000) == 0x1400_0000)
            {
                cb.set(at, A64Enc.b(off));
            }
            else if ((w & 0x7E00_0000) == 0x3600_0000)
            {
                if (off < -(1 << 13) || off >= (1 << 13))
                {
                    failed = true;                                  // past tbz's +-32 KB: the caller emits again
                    tbzFar = true;                                  //   with noTbz (tst + b.cond, +-1 MB)
                    return;
                }
                int bit = ((w >>> 26) & 0x20) | ((w >>> 19) & 0x1F);
                cb.set(at, (w & 0x0100_0000) != 0 ? A64Enc.tbnz(w & 0x1F, bit, off) : A64Enc.tbz(w & 0x1F, bit, off));
            }
            else if (off < -(1 << 18) || off >= (1 << 18))
            {
                failed = true;
                return;
            }
            else if ((w & 0xFF00_0010) == 0x5400_0000)
            {
                cb.set(at, A64Enc.bcond(w & 0xF, off));
            }
            else if ((w & 0x7F00_0000) == 0x3400_0000)
            {
                cb.set(at, A64Enc.cbz(w & 0x1F, off));
            }
            else
            {
                cb.set(at, A64Enc.cbnz(w & 0x1F, off));
            }
        }
        for (int i = 0; i < nPatch; i++)
        {
            patchBranch[i] = cb.get(patchWord[i]);       // the B to the dispatch arm, for invalidation to write
            cb.set(patchWord[i], A64Enc.nop());          // valid: the inlined arm, which follows
        }
    }

    /** Keep only bci entries whose word does not go backwards: the line table reads the map in bci order. */
    private void monotone()
    {
        int last = -1;
        for (int i = 0; i < bcToWord.length; i++)
        {
            if (bcToWord[i] < 0)
            {
                continue;
            }
            if (bcToWord[i] < last)
            {
                bcToWord[i] = -1;
            }
            else
            {
                last = bcToWord[i];
            }
        }
    }
}
