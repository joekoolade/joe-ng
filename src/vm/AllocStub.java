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
 * heap). The stub clobbers only x1..x8, x16 and x17 and the flags: Baseline's operands live in x9..x15, so the fast
 * path needs no spill. It calls nothing and polls nothing, so no collection can happen inside it and the call needs
 * no stack map.
 *
 * <p><b>Why IRQs are masked</b> across the whole sequence, as {@link Heap#alloc} masks them: the bump pointer is
 * per CORE ({@link Heap#NURSERY_CELLS}), and a task preempted between its load and its store -- or moved to another
 * core -- would hand the same block out twice. Masked, no interrupt, switch or migration can split it. It stays
 * masked until the block is formatted, too: a collection walks the nursery by block size, and a committed bump over
 * an unformatted block would send that walk through stale words.
 *
 * <p><b>Why "room to spare".</b> The fast path takes a block only when 16 bytes or more would remain in the gap:
 * {@link Nursery#alloc} never leaves an 8-byte hole (no header fits one), and declining the exact-fit and near-fit
 * cases keeps that rule out of the stub. With the nursery off the cells hold 0/0 and every call declines.
 *
 * <p>Where HotSpot, Jikes RVM and OpenJ9 bump a THREAD-local buffer through a reserved thread register, this VM's
 * nursery is per core and it has no thread register; masking IRQs is how a per-core bump stays atomic here.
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
        Address buf = Heap.allocCode(512);
        Heap.pinCodeAt(buf);                                   // reached only by branches: the sweep must keep it
        int w = bump(buf, 0, false);
        long arr = buf.toLong() + (long) w * 4L;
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
        Heap.publishCode(buf, buf.plus((long) w * 4L));
        arrayAddr = arr;
        addr = buf.toLong();
    }

    /**
     * The bump itself, from word {@code w}: x0 = the rounded size in, x0 = the block or 0 out. For an array
     * ({@code array}), x7 = the length and x8 = the element size are stored once the body is zeroed.
     */
    private static int bump(Address buf, int w, boolean array)
    {
        w = put(buf, w, A64Enc.mrs(17, A64Enc.DAIF));          // x17 = the caller's mask
        w = put(buf, w, A64Enc.msrDaifSet(2));                 // IRQs off: nothing can split the bump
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
        w = put(buf, w, A64Enc.strx(4, 1, 0));                 // cur = the block's end
        w = put(buf, w, A64Enc.strx(31, 2, ObjectModel.TIB_OFFSET));      // TIB 0: a raw block until the caller's
        w = put(buf, w, A64Enc.strx(0, 2, ObjectModel.STATUS_OFFSET));    // store; status = its size
        w = put(buf, w, A64Enc.addImm(5, 2, ObjectModel.HEADER_SIZE));    // x5 = the body
        int loop = w;
        w = put(buf, w, A64Enc.cmpReg(5, 4));
        int fZeroed = w;
        w = put(buf, w, 0);                                    // b.hs zeroed
        w = put(buf, w, A64Enc.strx(31, 5, 0));
        w = put(buf, w, A64Enc.addImm(5, 5, 8));
        w = put(buf, w, A64Enc.b(loop - w));
        buf.plus((long) fZeroed * 4L).store(A64Enc.bcond(A64Enc.HS, w - fZeroed));
        if (array)
        {
            // Heap.arrayAs's header: the element size in the TIB word (tagArray replaces it with the array's TIB),
            // then the length.
            w = put(buf, w, A64Enc.strx(8, 2, ObjectModel.TIB_OFFSET));
            w = put(buf, w, A64Enc.strx(7, 2, ObjectModel.ARRAY_LENGTH_OFFSET));
        }
        // The crossing map (Nursery.cross): a card whose first byte falls in [cur, end) records cur. At most one
        // does (size <= MAX_FAST); (cur - 1) ^ (end - 1) has a bit at or above CARD_SHIFT exactly when one does,
        // and it is the card holding end - 1.
        w = put(buf, w, A64Enc.subImm(5, 2, 1));
        w = put(buf, w, A64Enc.subImm(6, 4, 1));
        w = put(buf, w, A64Enc.eorReg(5, 5, 6));
        w = put(buf, w, A64Enc.lsrImm(5, 5, Nursery.CARD_SHIFT));
        int fNoCard = w;
        w = put(buf, w, 0);                                    // cbz x5, done
        w = putAll(buf, w, A64Enc.loadImm64(7, Nursery.BASE));
        w = put(buf, w, A64Enc.subReg(6, 6, 7));
        w = put(buf, w, A64Enc.lsrImm(6, 6, Nursery.CARD_SHIFT));        // x6 = the card
        w = putAll(buf, w, A64Enc.loadImm64(7, Nursery.CROSS));
        w = put(buf, w, A64Enc.addRegLsl(6, 7, 6, 3));
        w = put(buf, w, A64Enc.strx(2, 6, 0));
        buf.plus((long) fNoCard * 4L).store(A64Enc.cbz(5, w - fNoCard));
        w = put(buf, w, A64Enc.msr(A64Enc.DAIF, 17));          // the caller's mask back
        w = put(buf, w, A64Enc.movReg(0, 2));
        w = put(buf, w, A64Enc.ret());
        buf.plus((long) fMiss * 4L).store(A64Enc.bcond(A64Enc.HI, w - fMiss));
        w = put(buf, w, A64Enc.msr(A64Enc.DAIF, 17));          // miss: x0 = 0, the caller's Heap.alloc decides
        w = put(buf, w, A64Enc.movz(0, 0, 0));
        w = put(buf, w, A64Enc.ret());
        return w;
    }
}
