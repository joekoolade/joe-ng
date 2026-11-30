/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-29
 */
package vm;

import asm.A64Enc;

/**
 * The address-dependent words of one RELOCATABLE compile: the board's JIT compiles a method ONCE, at base 0, and
 * these say what to fix when its exact-size buffer exists -- as HotSpot's CodeBuffer relocations and Jikes RVM's
 * position-independent baseline code avoid compiling twice. A BL's displacement depends on where the call sits,
 * a code-pc load ({@code Symbols.codePc}) on where the method sits, and a code edge is keyed by its site; each is
 * recorded here as a WORD OFFSET and applied by {@link #install}.
 *
 * <p>{@link #current} is the compile in progress (compiles nest: a demand-load inside one runs another), so each
 * has its own lists and restores its outer on {@link #end}.
 */
final class JitFixups
{
    /** The relocatable compile in progress, or null: the ordinary at-base compile. */
    static JitFixups current;

    /** Batch member 0's sentinel; member i's is {@link #sentinel}(i). A call to a member of the batch being
     *  compiled names it, as no buffer exists until {@link #install}. Never a real address (below the image), so
     *  pinCodeAt and CodeEdges ignore it. */
    static final long SELF = 8L;

    /** Members a batch may have: sentinels and placeholder owners stay below the image (0x80000). */
    static final int MAX_MEMBERS = 0x4000;

    /** Batch member {@code i}'s call target until its buffer exists. */
    static long sentinel(int i)
    {
        return SELF + 8L * i;
    }

    /** Batch member {@code i}'s placeholder code-root owner (0 means none; a real owner is a buffer). */
    static long owner(int i)
    {
        return 1L + i;
    }

    /** The member a placeholder owner names, or -1: a real owner. */
    static int ownerIndex(long owner)
    {
        return owner >= 1L && owner < 1L + MAX_MEMBERS ? (int) (owner - 1L) : -1;
    }

    /** Whether {@code a} is a batch member's sentinel: no buffer yet. */
    static boolean isSentinel(long a)
    {
        long d = a - SELF;
        return d >= 0L && d < 8L * MAX_MEMBERS && (d & 7L) == 0L;
    }

    /** {@code target} with a member's sentinel replaced by its buffer. */
    private static long resolve(long target, long[] bufs)
    {
        long d = target - SELF;
        if (d >= 0L && d < 8L * bufs.length && (d & 7L) == 0L)
        {
            return bufs[(int) (d >> 3)];
        }
        return target;
    }

    /** Tag on a Relocator site recorded during a relocatable compile: the rest is a byte offset into the body. */
    static final long REL_TAG = 1L << 62;

    private final JitFixups outer;
    private int[] blWord = new int[16];
    private long[] blTarget = new long[16];
    private int nBl;
    private int[] pcWord = new int[4];
    private int[] pcReg = new int[4];
    private int[] pcTarget = new int[4];
    private int nPc;
    private int[] edgeWord = new int[16];
    private long[] edgeTarget = new long[16];
    private int nEdge;

    private JitFixups(JitFixups outer)
    {
        this.outer = outer;
    }

    /** Start a relocatable compile. */
    static JitFixups begin()
    {
        JitFixups f = new JitFixups(current);
        current = f;
        return f;
    }

    /** End it: the outer compile (if any) is current again. */
    void end()
    {
        current = outer;
    }

    /** A BL at {@code word} to {@code target} (absolute, or a member's {@link #sentinel}). */
    void bl(int word, long target)
    {
        if (nBl == blWord.length)
        {
            blWord = grow(blWord);
            blTarget = grow(blTarget);
        }
        blWord[nBl] = word;
        blTarget[nBl] = target;
        nBl += 1;
    }

    /** A MOVZ/MOVK pair at {@code word} loading into {@code reg} the absolute pc of word {@code target}. */
    void pc(int word, int reg, int target)
    {
        if (nPc == pcWord.length)
        {
            pcWord = grow(pcWord);
            pcReg = grow(pcReg);
            pcTarget = grow(pcTarget);
        }
        pcWord[nPc] = word;
        pcReg[nPc] = reg;
        pcTarget[nPc] = target;
        nPc += 1;
    }

    /** A code edge from the call at {@code word} to {@code target} (CodeEdges is keyed by the site). */
    void edge(int word, long target)
    {
        if (nEdge == edgeWord.length)
        {
            edgeWord = grow(edgeWord);
            edgeTarget = grow(edgeTarget);
        }
        edgeWord[nEdge] = word;
        edgeTarget[nEdge] = target;
        nEdge += 1;
    }

    /**
     * Fix {@code words} for the buffer at {@code base} and record what was deferred. Answers false when a BL cannot
     * reach its target from there (the caller recompiles the ordinary way, which reports it).
     */
    boolean install(int[] words, long base, long[] bufs)
    {
        int k = 0;
        while (k < nBl)
        {
            long target = resolve(blTarget[k], bufs);
            if (target != blTarget[k])
            {
                // as the two-pass emit pinned a member it called: code reached only by a branch stays (#146)
                Heap.pinCodeAt(magic.Address.fromLong(target));
            }
            long d = target - (base + (long) blWord[k] * 4L);
            if (d > 0x07FFFFFFL || d < -0x08000000L)
            {
                return false;
            }
            words[blWord[k]] = A64Enc.bl((int) (d >> 2));
            k += 1;
        }
        k = 0;
        while (k < nPc)
        {
            long pc = base + (long) pcTarget[k] * 4L;
            words[pcWord[k]] = A64Enc.movz(pcReg[k], (int) (pc & 0xFFFF), 0);
            words[pcWord[k] + 1] = A64Enc.movk(pcReg[k], (int) ((pc >>> 16) & 0xFFFF), 1);
            k += 1;
        }
        k = 0;
        while (k < nEdge)
        {
            CodeEdges.note(base + (long) edgeWord[k] * 4L, resolve(edgeTarget[k], bufs));
            k += 1;
        }
        return true;
    }

    /** The Relocator site for the instruction at {@code word} of a relocatable compile (rebased by install). */
    static long relSite(int word)
    {
        return REL_TAG | ((long) word * 4L);
    }

    private static int[] grow(int[] a)
    {
        int[] b = new int[a.length * 2];
        int i = 0;
        while (i < a.length)
        {
            b[i] = a[i];
            i += 1;
        }
        return b;
    }

    private static long[] grow(long[] a)
    {
        long[] b = new long[a.length * 2];
        int i = 0;
        while (i < a.length)
        {
            b[i] = a[i];
            i += 1;
        }
        return b;
    }
}
