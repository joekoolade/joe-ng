/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-18
 */
package vm;

import compiler.Baseline;

/**
 * What one run of the shared compiler core produced for a class-load method body: {@code Loader.compileMethod}
 * returns one and {@code Loader.emitMethod} installs it (the words, the unwinder's frame entry, the try/catch
 * ranges and the stack-trace line table).
 *
 * <p>Before increment P2-5 these were eight statics ({@code gFrameSize}, {@code gRegLocals}, {@code gHN},
 * {@code gHStartW}, {@code gHEndW}, {@code gHandlerW}, {@code gHCatchCp}, {@code gBcToWord}) that the LAST compile
 * left behind -- so the sizing pass's dry-run compile and the real emit wrote the same cells, and the reader had to
 * run before any other compile. IMMUTABLE once returned.
 */
final class CompileResult
{
    final int[] words;        // the A64 instruction words, placed at the base compileMethod was given
    final int frameSize;      // frame size; 0 = no frame for VM.unwind to pop
    final int syncSlot;       // a synchronized method with an inline thin lock: its monitor's frame offset, else -1
    final int gcMapWord;      // word offset of the reference map after the code (RefMaps); 0 = none
    final int handlerCount;   // try/catch ranges, as machine word offsets into words ...
    final int[] hStartW;
    final int[] hEndW;
    final int[] handlerW;
    final int[] catchCp;      // ... and each one's catch_type cp index (0 = catch-all)
    final int[] bcToWord;     // bci -> machine word offset (-1 where no instruction starts), for the line table
    final compiler.MapInputs mapInputs;   // LazyMaps: the deferred reference map's inputs, or null
    final int[] pcBci;        // the optimizing tier's (word, bci) pairs in code order, or null (Baseline: bcToWord)
    final compiler.opt.OptCompiler.InlineRanges inline;   // O4-3a: what the optimizing tier inlined, or null
    final int[] implicitW;    // O5-1: implicit null checks -- an access's word ...
    final int[] implicitT;    // ... and the throw block's a fault there resumes in (empty for Baseline)
    final int[] deoptW;       // O5-2: the optimizing tier's trap records (A64Emit.deoptWords), empty for Baseline

    CompileResult(Baseline b, int[] words, int[] catchCp)
    {
        this(b, words, catchCp, 0);
    }

    /** A Baseline body whose bytecode had {@code bciShift} bytes put in front of the method's own (a deopt resume
     *  body, O5-2): its line table reads the method's bcis, so the map is shifted back by that much. */
    CompileResult(Baseline b, int[] words, int[] catchCp, int bciShift)
    {
        this.words = words;
        this.frameSize = b.frameSize();
        this.syncSlot = b.syncSlotOffset();
        this.gcMapWord = b.gcMapWord();
        int n = b.handlerCount();
        this.handlerCount = n;
        this.hStartW = new int[n];
        this.hEndW = new int[n];
        this.handlerW = new int[n];
        this.catchCp = new int[n];
        int h = 0;
        while (h < n)
        {
            this.hStartW[h] = b.handlerStartWord(h);
            this.hEndW[h] = b.handlerEndWord(h);
            this.handlerW[h] = b.handlerWord(h);
            this.catchCp[h] = catchCp[h];
            h += 1;
        }
        this.bcToWord = shifted(b.bcToWord(), bciShift);
        this.mapInputs = b.mapInputs();
        this.pcBci = null;
        this.inline = null;
        this.implicitW = new int[0];
        this.implicitT = new int[0];
        this.deoptW = new int[0];
    }

    /** O4-1b: an optimizing-tier body ({@link OptJit}). Its map is always built (never deferred: LazyMaps rebuilds a
     *  BASELINE map), and its lines come from the code-order pairs, since its block order is not bci order. */
    CompileResult(compiler.opt.OptCompiler oc, int[] catchCp)
    {
        this.words = oc.words();
        this.frameSize = oc.frameSize();
        this.syncSlot = oc.syncSlotOffset();
        this.gcMapWord = oc.gcMapWord();
        int n = oc.handlerCount();
        this.handlerCount = n;
        this.hStartW = new int[n];
        this.hEndW = new int[n];
        this.handlerW = new int[n];
        this.catchCp = new int[n];
        int h = 0;
        while (h < n)
        {
            this.hStartW[h] = oc.handlerStartWord(h);
            this.hEndW[h] = oc.handlerEndWord(h);
            this.handlerW[h] = oc.handlerWord(h);
            this.catchCp[h] = catchCp[oc.handlerEntry(h)];
            h += 1;
        }
        this.bcToWord = oc.bcToWord();
        this.mapInputs = null;
        this.pcBci = oc.pcBci();
        this.inline = oc.inline() != null && oc.inline().nSites > 0 ? oc.inline() : null;
        int ni = oc.implicitCount();
        this.implicitW = new int[ni];
        this.implicitT = new int[ni];
        for (int k = 0; k < ni; k++)
        {
            this.implicitW[k] = oc.implicitWord(k);
            this.implicitT[k] = oc.implicitTarget(k);
        }
        this.deoptW = oc.deoptWords();
    }

    /**
     * O5-2 D3: an optimizing body compiled over {@code shift} bytes of OSR prologue in front of the method's code,
     * read back in the method's own bcis -- its line table and code-order pairs (the prologue's pairs read bci 0),
     * its inline sites' call bcis, and its trap records' bcis, so a trap in it resumes in the method's bytecode.
     */
    CompileResult(CompileResult o, int shift)
    {
        this.words = o.words;
        this.frameSize = o.frameSize;
        this.syncSlot = o.syncSlot;
        this.gcMapWord = o.gcMapWord;
        this.handlerCount = o.handlerCount;
        this.hStartW = o.hStartW;
        this.hEndW = o.hEndW;
        this.handlerW = o.handlerW;
        this.catchCp = o.catchCp;
        this.bcToWord = shifted(o.bcToWord, shift);
        this.mapInputs = o.mapInputs;
        int[] pb = o.pcBci;
        if (pb != null)
        {
            int[] q = new int[pb.length];
            int k = 0;
            while (k + 1 < pb.length)
            {
                q[k] = pb[k];
                q[k + 1] = pb[k + 1] >= shift ? pb[k + 1] - shift : 0;
                k += 2;
            }
            pb = q;
        }
        this.pcBci = pb;
        compiler.opt.OptCompiler.InlineRanges in = o.inline;
        if (in != null)
        {
            int s = 0;
            while (s < in.nSites)
            {
                if (in.siteParent[s] < 0 && in.siteCallBci[s] >= shift)
                {
                    in.siteCallBci[s] -= shift;         // a call in the method's own code (callee sites keep theirs)
                }
                s += 1;
            }
        }
        this.inline = in;
        this.implicitW = o.implicitW;
        this.implicitT = o.implicitT;
        int[] dw = new int[o.deoptW.length];
        int k = 0;
        while (k < dw.length)
        {
            dw[k] = o.deoptW[k];
            k += 1;
        }
        k = 0;
        while (k + 7 <= dw.length)
        {
            dw[k + 1] -= shift;
            k += 7 + dw[k + 2] + dw[k + 3];
        }
        this.deoptW = dw;
    }

    /** {@code bcToWord} for the bytecode after the first {@code shift} bytes, indexed from 0. */
    private static int[] shifted(int[] bcToWord, int shift)
    {
        if (shift == 0 || bcToWord == null)
        {
            return bcToWord;
        }
        int n = bcToWord.length - shift;
        int[] r = new int[n < 0 ? 0 : n];
        int k = 0;
        while (k < r.length)
        {
            r[k] = bcToWord[k + shift];
            k += 1;
        }
        return r;
    }
}
