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

import compiler.Symbols;

/**
 * The optimizing tier's front door (PLAN.md "The optimizing compiler"). O1-1: build a method's SSA graph and
 * verify it; nothing is emitted yet. The result says which of three things happened -- built and verified, not
 * accepted (a shape the tier does not cover: {@link #reason}), or built but malformed ({@link #error}: a builder
 * bug).
 */
public final class OptCompiler
{
    public static final int ACCEPTED = 0;
    public static final int REJECTED = 1;
    public static final int MALFORMED = 2;

    private Graph graph;
    private int reason;
    private int backReason;
    private int[] words;
    private int frameSize;
    private int[] bcToWord;
    private InlineRanges inline;
    private int[] pcBci;
    private int gcMapWord;
    private int[] dynWord;
    private int[] patchWord = new int[0];
    private int[] implicitWord = new int[0];
    private int[] deoptWords = new int[0];
    /** O5-2: the traps the last generate dropped (a state value with no code of its own). */
    public int trapsDropped;
    private int[] implicitTarget = new int[0];
    private int nImplicit;
    private int[] patchBranch = new int[0];
    private int[] patchDep = new int[0];
    private int nPatch;
    private int[] dynCp;
    private int nDyn;
    private int nHandlers;
    private int nHomes;
    private int[] hStart;
    private int[] hEnd;
    private int[] hHandler;
    private int[] hEntry;
    private int reasonBci;
    private String error;

    private SsaBuilder builder;

    /**
     * O5-2 D3: after {@link #compile} accepted the method, the deopt kind ({@code compiler.Baseline.DEOPT_*}, 0 = no
     * value) of each local entering the block at {@code bci} -- what an OSR prologue for that loop header must store.
     * Null when no block starts there or a local holds an unboxed kind a Baseline frame cannot hand over.
     */
    public byte[] osrKinds(int bci)
    {
        Instr[] l = builder == null ? null : builder.entryLocalsAt(bci);
        if (l == null)
        {
            return null;
        }
        byte[] out = new byte[l.length];
        for (int j = 0; j < l.length; j++)
        {
            Instr v = Instr.resolve(l[j]);
            if (v == null || v.removed)
            {
                continue;
            }
            int k = v.kind;
            if (k == Kind.I)
            {
                out[j] = compiler.Baseline.DEOPT_I;
            }
            else if (k == Kind.J)
            {
                out[j] = compiler.Baseline.DEOPT_J;
            }
            else if (k == Kind.F)
            {
                out[j] = compiler.Baseline.DEOPT_F;
            }
            else if (k == Kind.D)
            {
                out[j] = compiler.Baseline.DEOPT_D;
            }
            else if (k == Kind.A)
            {
                out[j] = compiler.Baseline.DEOPT_A;
            }
            else if (k == Kind.W || k == Kind.O || k == Kind.R)
            {
                return null;
            }
        }
        return out;
    }

    public int compile(byte[] cls, int[] cpOff, int[] cpTag, byte[] code, int descOff, boolean isStatic,
                       boolean isSynchronized, int maxLocals, int[] exStart, int[] exEnd, int[] exHandler,
                       int[] exCatch, int exCount)
    {
        SsaBuilder b = new SsaBuilder(cls, cpOff, cpTag, code, descOff, isStatic, isSynchronized, maxLocals,
                                      exStart, exEnd, exHandler, exCatch, exCount);
        graph = b.build();
        builder = b;
        if (graph == null)
        {
            reason = b.reason();
            reasonBci = b.reasonBci();
            return REJECTED;
        }
        error = checks == null ? null : checks.verify(graph);
        if (error != null)
        {
            return MALFORMED;
        }
        return ACCEPTED;
    }

    /**
     * O1-2b: after {@link #compile} accepted the method, generate AArch64 code for it at {@code base}. ACCEPTED with
     * {@link #words}, {@link #frameSize} and {@link #bcToWord}; REJECTED when the back end does not cover it yet
     * ({@link #backReason}, an {@link A64Select} reason); MALFORMED when the allocation fails its check (a back-end
     * bug -- the method falls back to Baseline either way).
     */
    /** O2-1: machine instructions {@link DeadCode} dropped in the last generate. */
    public int removed;
    /** Moves {@link Coalesce} removed. */
    public int coalesced;
    /** O3-1: where callee bodies come from (null: no inlining), and the Methodref cps the last generate inlined. */
    public CalleeBodies inliner;
    /** Lay throw blocks out of the hot path ({@link ColdLayout}): the board's {@code optcold=1}, off by default -- MEASURED
     *  neutral on the Pi's AWFY suite (geomean -0.3%, every benchmark within noise, 2026-12-06). */
    public static boolean coldLayout;
    public int[] inlinedCps = new int[0];
    /** The self-checks, given by the host ({@link HostChecks}) to each compile; null on the board (O4-1b). Per
     *  instance, not static: a static set on the host would be baked into the image by the static snapshot. */
    public Checks checks;
    /**
     * O4-1b: the most the liveness sets may take, in bytes (0 = no limit, the host). They are blocks x values bits, four
     * of them, so they grow as the square of a method's size -- and the board's checks add blocks -- so a large method
     * can exhaust the board's heap compiling (the web server under optjit=1). C2 bounds a compile the same way
     * ({@code MaxNodeLimit}). The board's driver sets it; a method over it stays on Baseline.
     */
    public long memoryBudget;
    /** O4-1b: compile relocatable (the board's compile-once path); after it, whether the base was read unfixed. */
    public boolean relocatable;
    /** O5-2 D2: start the body with a NOP that making it not entrant rewrites (the board, with guard traps on). */
    public boolean entryNop;
    public boolean baseRead;
    /** Dispatch target guards the last generate's inlining dropped with their calls ({@link Inliner}). */
    public int targetGuardsDropped;
    /** Null checks of a receiver `this` the last generate left out, inlined bodies included ({@link A64Select}). */
    public int thisChecksSkipped;
    /** O2-1: reloads {@link ReloadReuse} turned into moves or dropped. */
    public int reused;
    /** O2-2: spilled values whose slot is their home. */
    public int homesShared;

    /** Whether a synchronized callee is inlined without its monitor where {@link Escape} shows the receiver local. */
    public static boolean elideLocks = true;

    /** Whether {@link IfConvert} runs (off: the control for measuring it). */
    public static boolean ifConvert = true;

    public int generateA64(Symbols syms, boolean uninterruptible, long base, int codeLength)
    {
        int this0 = A64Select.thisChecksSkipped;
        A64Select sel = new A64Select(graph, syms, uninterruptible);
        MFunc f = sel.select();
        trapsDropped = sel.trapsDropped;
        if (f == null)
        {
            backReason = sel.reason;
            return REJECTED;
        }
        if (inliner != null && elideLocks)
        {
            f.localCalls = Escape.localReceiverCalls(graph, inliner);
        }
        int guards0 = Inliner.targetGuardsDropped;
        inlinedCps = inliner == null ? new int[0] : Inliner.run(f, inliner);
        targetGuardsDropped = Inliner.targetGuardsDropped - guards0;
        thisChecksSkipped = A64Select.thisChecksSkipped - this0;
        if (ifConvert)
        {
            IfConvert.run(f);                            // a branch round a cheap instruction: a conditional select
        }
        FpLegal.run(f);                                  // floating-point values meet integer operands here only
        if (coldLayout)
        {
            ColdLayout.run(f);                           // throw blocks out of the hot path's cache lines
        }
        if (memoryBudget > 0L && (long) f.nBlocks * ((f.nV + 63) / 64) * 8L * 4L > memoryBudget)
        {
            backReason = A64Select.R_OP;                 // too big to compile here: Baseline takes it
            return REJECTED;
        }
        PhiElim.run(f);
        f.calleeSavedOk = sel.nonLeaf;
        A64Target t = new A64Target();
        removed = DeadCode.run(f, t);
        coalesced = Coalesce.run(f, t);                     // PhiElim's copies between non-interfering registers
        Constraints.run(f);
        FpLegal.dropDeadClobbers(f);                        // a call no double is live across leaves them all alone
        homesShared = LinearScan.run(f, t.regs()).homesShared;
        reused = ReloadReuse.run(f, t.regs(), t);
        error = checks == null ? null : checks.alloc(f, t.regs());
        if (error != null)
        {
            return MALFORMED;
        }
        A64Emit e = new A64Emit(f, syms, sel.nonLeaf);
        e.relocatable = relocatable;
        e.entryNop = entryNop;
        words = e.emit(base, codeLength);
        if (words == null && e.tbzFar)
        {
            e = new A64Emit(f, syms, sel.nonLeaf);          // a bit test too far for tbz: tst + b.cond instead
            e.relocatable = relocatable;
            e.entryNop = entryNop;
            e.noTbz = true;
            words = e.emit(base, codeLength);
        }
        baseRead = e.cbBaseRead();
        if (words == null)
        {
            backReason = A64Select.R_OP;
            return REJECTED;
        }
        frameSize = e.frameSize;
        syncSlot = sel.syncHome() >= 0 ? e.homeOffset(sel.syncHome()) : -1;
        bcToWord = e.bcToWord;
        inline = new InlineRanges(f, e);
        pcBci = new int[2 * e.nPcBci];
        for (int i = 0; i < pcBci.length; i++)
        {
            pcBci[i] = e.pcBci[i];
        }
        gcMapWord = e.gcMapWord;
        dynWord = e.dynWord;
        patchWord = e.patchWord;
        patchBranch = e.patchBranch;
        patchDep = e.patchDep;
        nPatch = e.nPatch;
        implicitWord = e.implicitWord;
        deoptWords = new int[e.nDeoptWords];
        for (int k = 0; k < e.nDeoptWords; k++)
        {
            deoptWords[k] = e.deoptWords[k];
        }
        implicitTarget = e.implicitTarget;
        nImplicit = e.nImplicit;
        dynCp = e.dynCp;
        nDyn = e.nDyn;
        nHandlers = e.nHandlers;
        nHomes = e.nHomes;
        hStart = e.hStart;
        hEnd = e.hEnd;
        hHandler = e.hHandler;
        hEntry = e.hEntry;
        return ACCEPTED;
    }

    /** The machine-PC handler ranges, in the order the unwinder must try them: word range [start, end), the
     *  handler's word, and the exception-table entry it stands for (whose catch type it carries). */
    /** The home slots: GMAP "locals" [0, homeCount()). */
    public int homeCount()
    {
        return nHomes;
    }

    /** O4-5: the patch points of the last generate: each one's NOP word, the B invalidation writes over it, and its
     *  dependency. */
    public int patchCount()
    {
        return nPatch;
    }

    public int patchWord(int i)
    {
        return patchWord[i];
    }

    public int patchBranch(int i)
    {
        return patchBranch[i];
    }

    public int patchDep(int i)
    {
        return patchDep[i];
    }

    /** O5-2: the last generate's trap records ({@code A64Emit.deoptWords}'s format), empty when it has none. */
    public int[] deoptWords()
    {
        return deoptWords;
    }

    /** O5-1: the implicit null checks of the last generate: each access's word and its throw block's word. */
    public int implicitCount()
    {
        return nImplicit;
    }

    public int implicitWord(int i)
    {
        return implicitWord[i];
    }

    public int implicitTarget(int i)
    {
        return implicitTarget[i];
    }

    public int handlerCount()
    {
        return nHandlers;
    }

    public int handlerStartWord(int i)
    {
        return hStart[i];
    }

    public int handlerEndWord(int i)
    {
        return hEnd[i];
    }

    public int handlerWord(int i)
    {
        return hHandler[i];
    }

    public int handlerEntry(int i)
    {
        return hEntry[i];
    }

    public int backReason()
    {
        return backReason;
    }

    public int[] words()
    {
        return words;
    }

    public int frameSize()
    {
        return frameSize;
    }

    /** A synchronized method compiled with an inline thin lock: the frame offset of the slot that holds its monitor
     *  while it is held, for the unwinder (as Baseline.syncSlotOffset); -1 for every other method. */
    public int syncSlotOffset()
    {
        return syncSlot;
    }

    private int syncSlot = -1;

    public int[] bcToWord()
    {
        return bcToWord;
    }

    /** {word, bci} pairs in code order, where the bytecode offset changes (A64Emit.pcBci). */
    public int[] pcBci()
    {
        return pcBci;
    }

    /** O3-2b: the inline sites and the machine-word ranges each covers, after {@link #generateA64}. */
    public InlineRanges inline()
    {
        return inline;
    }

    /** The inline sites of an emitted method ({@link MFunc#addSite}) and the emitter's word ranges. */
    public static final class InlineRanges
    {
        public final Object[] siteCallee;
        public final int[] siteParent;
        public final int[] siteCallBci;
        public final int nSites;
        public final int[] start;
        public final int[] end;
        public final int[] site;
        public final int[] bci;
        public final int n;

        InlineRanges(MFunc f, A64Emit e)
        {
            siteCallee = f.siteCallee;
            siteParent = f.siteParent;
            siteCallBci = f.siteCallBci;
            nSites = f.nSites;
            start = e.rStart;
            end = e.rEnd;
            site = e.rSite;
            bci = e.rBci;
            n = e.nRanges;
        }
    }

    /** The cp index of the dispatch (BLR) at word {@code w}, or -1 -- for writer.OptDiff. */
    public int dispatchCpAt(int w)
    {
        for (int i = 0; i < nDyn; i++)
        {
            if (dynWord[i] == w)
            {
                return dynCp[i];
            }
        }
        return -1;
    }

    /** Word offset of the GC map after the code (0 = none: a leaf). */
    public int gcMapWord()
    {
        return gcMapWord;
    }

    public Graph graph()
    {
        return graph;
    }

    public int reason()
    {
        return reason;
    }

    public int reasonBci()
    {
        return reasonBci;
    }

    public String error()
    {
        return error;
    }
}
