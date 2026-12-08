/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-05
 */
package vm;

import asm.A64Enc;
import magic.Address;
import magic.Uninterruptible;
import objectmodel.ObjectModel;

/**
 * The nursery's allocation fast path as a generated stub ({@link compiler.Symbols#ALLOC_FAST}): compiled code's
 * {@code new} branches here instead of calling {@link Heap#alloc}.
 *
 * <p><b>Contract.</b> In: x0 = the block size, already rounded to 8 and at least a header, at most
 * {@link #MAX_FAST}. Out: x0 = the block -- TIB word 0, status = its size, body zeroed, the card crossing map
 * updated -- or 0 when this core's current gap cannot hold it with room to spare; the caller then makes its
 * ordinary {@code Heap.alloc} call, which handles everything else (the next gap, a minor collection, the mature
 * heap). The stub clobbers only x1..x8, x16 and x17 and the flags: Baseline's operands live in x9..x15, so the
 * fast path needs no spill. It calls nothing and polls nothing, and an interrupt that stops it before its commit
 * moves it back to its first word ({@link #restart}), so a collection never finds it half done and the call needs
 * no stack map.
 *
 * <p><b>Why it restarts instead of masking IRQs.</b> The bump pointer is per CORE ({@link Heap#NURSERY_CELLS}),
 * and a task interrupted between its load and its store -- or moved to another core -- would hand the same block out
 * twice. The stub used to mask IRQs across the sequence, and on the Pi that cost was the hottest single item in Json
 * (16.6% of its core, 2026-12-06). Now it is a restartable sequence (Bershad's restartable atomic sequences, Linux's
 * rseq): it formats the block -- header, zeroed body, an array's length, the crossing map -- in the free space past
 * {@code cur}, and only then commits with ONE store of the new {@code cur}. Every interrupt passes through
 * {@link #restart} before anything else, which sends a context caught at or before the commit store back to the
 * sequence's start; nothing before the commit is visible, and a collection never sees an unformatted committed block.
 *
 * <p><b>Why "room to spare".</b> The fast path takes a block only when 16 bytes or more would remain in the gap:
 * {@link Nursery#alloc} never leaves an 8-byte hole (no header fits one), and declining the exact-fit and near-fit
 * cases keeps that rule out of the stub. With the nursery off the cells hold 0/0 and every call declines.
 *
 * <p>Where HotSpot, Jikes RVM and OpenJ9 bump a THREAD-local buffer found through a thread register, this VM's
 * nursery is per core and no register names a per-task allocation buffer: {@code TPIDR_EL1} is switched with each
 * task ({@link VMScheduler}) but holds the task's stack limit ({@link StackGuard}), which every interruptible
 * prologue compares with {@code sp}. Restarting is how a per-core bump stays atomic here.
 */
public final class AllocStub implements Uninterruptible
{
    private AllocStub() {}

    /** Largest block the fast path takes: a block of at most one card spans at most one card start, so the
     *  crossing map needs at most one store. */
    public static final int MAX_FAST = compiler.Symbols.ALLOC_FAST_MAX;

    /** The object entry's address ({@link compiler.Symbols#ALLOC_FAST}), 0 until {@link #build} runs. */
    static long addr;

    /** The array entry's address ({@link compiler.Symbols#ALLOC_FAST_ARRAY}), built with {@link #addr}. */
    static long arrayAddr;

    /** The tenured entry's address ({@link compiler.Symbols#ALLOC_FAST_OLD}), built with {@link #addr}. */
    static long oldAddr;

    /** {@code fastalloc=0} in {@code /etc/init}: compiled code calls {@code Heap.alloc} as before (A/B). */
    static int off;

    /**
     * Whether code compiled now should branch to the stubs: the nursery is on, the stubs are not switched off, and
     * arrays carry no allocation-site word ({@code gcheap=2}, {@link HeapShadow#sites}), which only
     * {@link Heap#allocArray} adds.
     */
    static boolean enabled()
    {
        return Nursery.on != 0 && off == 0 && HeapShadow.sites == 0;
    }

    /** The object entry, both entries built on first use (under the loader lock, like the generated trampolines). */
    static long stub()
    {
        if (addr == 0L)
        {
            build();
        }
        return addr;
    }

    /** The array entry: x0 = the length (non-negative: the site checked it), x1 = the element size (1, 2, 4 or 8);
     *  x0 = the array -- element-size word, length, zeroed elements -- or 0, and the site calls Heap.allocArray. */
    static long arrayStub()
    {
        if (addr == 0L)
        {
            build();
        }
        return arrayAddr;
    }

    /** The tenured entry: x0 = the rounded size; the block, carved from this core's tenured buffer
     *  ({@link Heap#OLD_CELLS}), or 0, and the site calls Heap.allocTenured. */
    static long oldStub()
    {
        if (addr == 0L)
        {
            build();
        }
        return oldAddr;
    }

    private static int put(Address buf, int w, int insn)
    {
        buf.plus((long) w * 4L).store(insn);
        return w + 1;
    }

    private static int putAll(Address buf, int w, int[] insns)
    {
        int i = 0;
        while (i < insns.length)
        {
            w = put(buf, w, insns[i]);
            i += 1;
        }
        return w;
    }

    private static void build()
    {
        Address buf = Heap.allocCode(1024);
        Heap.pinCodeAt(buf);                                   // reached only by branches: the sweep must keep it
        long base = buf.toLong();
        int w = bump(buf, 0, false);
        objStart = base + (long) rStart * 4L;
        objCommit = base + (long) rCommit * 4L;
        long arr = base + (long) w * 4L;
        // The array entry: x7 = the length, x8 = the element size, x0 = ARRAY_BASE + length * size rounded to 8.
        // Too big for the fast path -- or a length that is not a canonical non-negative int, which compares as huge
        // -- declines before anything is masked or bumped.
        w = put(buf, w, A64Enc.sxtw(7, 0));
        w = put(buf, w, A64Enc.movReg(8, 1));
        w = put(buf, w, A64Enc.mulReg(0, 7, 8));
        w = put(buf, w, A64Enc.addImm(0, 0, ObjectModel.ARRAY_BASE_OFFSET + 7));
        w = put(buf, w, A64Enc.lsrImm(0, 0, 3));
        w = put(buf, w, A64Enc.lslImm(0, 0, 3));
        w = put(buf, w, A64Enc.movz(16, MAX_FAST, 0));
        w = put(buf, w, A64Enc.cmpReg(0, 16));
        w = put(buf, w, A64Enc.bcond(A64Enc.LS, 3));           // fits: on to the bump
        w = put(buf, w, A64Enc.movz(0, 0, 0));
        w = put(buf, w, A64Enc.ret());
        w = bump(buf, w, true);
        arrStart = base + (long) rStart * 4L;
        arrCommit = base + (long) rCommit * 4L;
        long old = base + (long) w * 4L;
        w = oldBump(buf, w);
        oldStart = base + (long) rStart * 4L;
        oldCommit = base + (long) rCommit * 4L;
        Heap.publishCode(buf, buf.plus((long) w * 4L));
        oldAddr = old;
        arrayAddr = arr;
        addr = buf.toLong();
    }

    /**
     * The bump itself, from word {@code w}: x0 = the rounded size in, x0 = the block or 0 out. For an array
     * ({@code array}), x7 = the length and x8 = the element size are stored once the body is zeroed. Records the
     * restartable range in {@link #rStart}/{@link #rCommit}: everything up to and including the commit store reads
     * only x0, x7 and x8, which it never writes, so it can start over from the top.
     */
    private static int bump(Address buf, int w, boolean array)
    {
        rStart = w;
        w = put(buf, w, A64Enc.mrs(16, A64Enc.MPIDR_EL1));
        w = put(buf, w, A64Enc.andLowBits(16, 16, 2));         // x16 = core
        w = putAll(buf, w, A64Enc.loadImm64(1, Heap.NURSERY_CELLS));
        w = put(buf, w, A64Enc.addRegLsl(1, 1, 16, 4));        // x1 = &this core's {cur, lim}
        w = put(buf, w, A64Enc.ldrx(2, 1, 0));                 // x2 = cur: the block
        w = put(buf, w, A64Enc.ldrx(3, 1, 8));                 // x3 = lim
        w = put(buf, w, A64Enc.addReg(4, 2, 0));               // x4 = cur + size: the block's end
        w = put(buf, w, A64Enc.addImm(5, 4, ObjectModel.HEADER_SIZE));
        w = put(buf, w, A64Enc.cmpReg(5, 3));
        int fMiss = w;
        w = put(buf, w, 0);                                    // b.hi miss: less than a header would remain
        w = put(buf, w, A64Enc.strx(31, 2, ObjectModel.TIB_OFFSET));      // TIB 0: a raw block until the caller's
        w = put(buf, w, A64Enc.strx(0, 2, ObjectModel.STATUS_OFFSET));    // store; status = its size
        w = put(buf, w, A64Enc.addImm(5, 2, ObjectModel.HEADER_SIZE));    // x5 = the body
        // Zero two words a store. An odd word count overruns the block by one word, into the gap's free space:
        // the miss test left at least a header's 16 bytes there, and nothing owns it until the commit below.
        w = put(buf, w, A64Enc.cmpReg(5, 4));
        int fEmpty = w;
        w = put(buf, w, 0);                                    // b.hs zeroed: no body
        int loop = w;
        w = put(buf, w, A64Enc.stpPostX(31, 31, 5, 16));
        w = put(buf, w, A64Enc.cmpReg(5, 4));
        w = put(buf, w, A64Enc.bcond(A64Enc.LO, loop - w));
        buf.plus((long) fEmpty * 4L).store(A64Enc.bcond(A64Enc.HS, w - fEmpty));
        if (array)
        {
            // Heap.arrayAs's header: the element size in the TIB word (tagArray replaces it with the array's TIB),
            // then the length.
            w = put(buf, w, A64Enc.strx(8, 2, ObjectModel.TIB_OFFSET));
            w = put(buf, w, A64Enc.strx(7, 2, ObjectModel.ARRAY_LENGTH_OFFSET));
        }
        // The crossing map (Nursery.cross): a card whose first byte falls in [cur, end) records cur. At most one
        // does (size <= MAX_FAST); (cur - 1) ^ (end - 1) has a bit at or above CARD_SHIFT exactly when one does,
        // and it is the card holding end - 1. Written before the commit: a restart that lays a different block at
        // cur leaves the entry naming cur, still a block start at or before the card -- or the card's own block
        // overwrites it. x16/x17 as scratch: x7 and x8 are an array's inputs, which a restart reads again.
        w = put(buf, w, A64Enc.subImm(5, 2, 1));
        w = put(buf, w, A64Enc.subImm(6, 4, 1));
        w = put(buf, w, A64Enc.eorReg(5, 5, 6));
        w = put(buf, w, A64Enc.lsrImm(5, 5, Nursery.CARD_SHIFT));
        int fNoCard = w;
        w = put(buf, w, 0);                                    // cbz x5, commit
        w = putAll(buf, w, A64Enc.loadImm64(16, Nursery.BASE));
        w = put(buf, w, A64Enc.subReg(6, 6, 16));
        w = put(buf, w, A64Enc.lsrImm(6, 6, Nursery.CARD_SHIFT));        // x6 = the card
        w = putAll(buf, w, A64Enc.loadImm64(17, Nursery.CROSS));
        w = put(buf, w, A64Enc.addRegLsl(6, 17, 6, 3));
        w = put(buf, w, A64Enc.strx(2, 6, 0));
        buf.plus((long) fNoCard * 4L).store(A64Enc.cbz(5, w - fNoCard));
        rCommit = w;
        w = put(buf, w, A64Enc.strx(4, 1, 0));                 // THE COMMIT: cur = the block's end
        w = put(buf, w, A64Enc.movReg(0, 2));
        w = put(buf, w, A64Enc.ret());
        buf.plus((long) fMiss * 4L).store(A64Enc.bcond(A64Enc.HI, w - fMiss));
        w = put(buf, w, A64Enc.movz(0, 0, 0));                 // miss: x0 = 0, the caller's Heap.alloc decides
        w = put(buf, w, A64Enc.ret());
        return w;
    }

    /**
     * The tenured buffer's bump, from word {@code w}: x0 = the rounded size in, x0 = the block or 0 out. The buffer
     * lives in the MATURE heap, which a full collection walks block by block, so it must be walkable at every
     * instruction: the space past {@code cur} is always one unnamed block {TIB 0, size} (Heap.olabCarve keeps the
     * same rule). The sequence writes the NEW rest's header at the block's end first, then zeroes the body, then
     * stores the block's size over the old rest's status -- one store turns "one rest" into "block + rest" -- and
     * commits {@code cur}. No crossing map: the mature heap has none. No birth log: the object is filled by its
     * constructor's putfields, whose barriers log it (an old object storing any heap reference is logged).
     */
    private static int oldBump(Address buf, int w)
    {
        rStart = w;
        w = put(buf, w, A64Enc.mrs(16, A64Enc.MPIDR_EL1));
        w = put(buf, w, A64Enc.andLowBits(16, 16, 2));         // x16 = core
        w = putAll(buf, w, A64Enc.loadImm64(1, Heap.OLD_CELLS));
        w = put(buf, w, A64Enc.addRegLsl(1, 1, 16, 4));        // x1 = &this core's {cur, lim}
        w = put(buf, w, A64Enc.ldrx(2, 1, 0));                 // x2 = cur: the block
        w = put(buf, w, A64Enc.ldrx(3, 1, 8));                 // x3 = lim (0 0: no buffer, every call misses)
        w = put(buf, w, A64Enc.addReg(4, 2, 0));               // x4 = cur + size: the block's end
        w = put(buf, w, A64Enc.addImm(5, 4, ObjectModel.HEADER_SIZE));
        w = put(buf, w, A64Enc.cmpReg(5, 3));
        int fMiss = w;
        w = put(buf, w, 0);                                    // b.hi miss: less than a header would remain
        w = put(buf, w, A64Enc.strx(31, 4, ObjectModel.TIB_OFFSET));      // the new rest: TIB 0,
        w = put(buf, w, A64Enc.subReg(5, 3, 4));
        w = put(buf, w, A64Enc.strx(5, 4, ObjectModel.STATUS_OFFSET));    //   status = lim - end
        w = put(buf, w, A64Enc.addImm(5, 2, ObjectModel.HEADER_SIZE));    // x5 = the body
        // Two words a store; an odd count's overrun is the new rest's TIB word, which is 0 already.
        w = put(buf, w, A64Enc.cmpReg(5, 4));
        int fEmpty = w;
        w = put(buf, w, 0);                                    // b.hs zeroed: no body
        int loop = w;
        w = put(buf, w, A64Enc.stpPostX(31, 31, 5, 16));
        w = put(buf, w, A64Enc.cmpReg(5, 4));
        w = put(buf, w, A64Enc.bcond(A64Enc.LO, loop - w));
        buf.plus((long) fEmpty * 4L).store(A64Enc.bcond(A64Enc.HS, w - fEmpty));
        w = put(buf, w, A64Enc.strx(0, 2, ObjectModel.STATUS_OFFSET));    // the block's size (its TIB word is the
        rCommit = w;                                                       //   old rest's 0 until the caller's)
        w = put(buf, w, A64Enc.strx(4, 1, 0));                 // THE COMMIT: cur = the block's end
        w = put(buf, w, A64Enc.movReg(0, 2));
        w = put(buf, w, A64Enc.ret());
        buf.plus((long) fMiss * 4L).store(A64Enc.bcond(A64Enc.HI, w - fMiss));
        w = put(buf, w, A64Enc.movz(0, 0, 0));
        w = put(buf, w, A64Enc.ret());
        return w;
    }

    /** The last {@link #bump}'s restartable range, as word indices: its first word and its commit store. */
    private static int rStart;
    private static int rCommit;

    /** Each entry's restartable range as addresses: [start, commit] (0 until {@link #build}). */
    private static long objStart;
    private static long objCommit;
    private static long arrStart;
    private static long arrCommit;
    private static long oldStart;
    private static long oldCommit;

    /** Interrupts that found an allocation in its range and restarted it (approximate: per-core races). */
    static long restarts;

    /**
     * Every interrupt, first thing ({@link VMScheduler#schedule}), with the interrupted context's saved frame: an
     * allocation caught before its commit store goes back to its first word. Its stores so far went to free space
     * past {@code cur}; started over it re-reads which core it is on and that core's cells, so neither the
     * handler's own allocations on this core nor a switch or migration before it resumes can give the block out
     * twice.
     */
    static void restart(long frame)
    {
        if (addr == 0L)
        {
            return;
        }
        Address elr = Address.fromLong(frame).plus(248L);
        long pc = elr.loadLong();
        if (pc > objStart && pc <= objCommit)
        {
            elr.store(objStart);
            restarts += 1L;
        }
        else if (pc > arrStart && pc <= arrCommit)
        {
            elr.store(arrStart);
            restarts += 1L;
        }
        else if (pc > oldStart && pc <= oldCommit)
        {
            elr.store(oldStart);
            restarts += 1L;
        }
    }
}
