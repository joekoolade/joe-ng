/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-07-18
 */
package vm;

import magic.Address;
import magic.DataReference;
import magic.Magic;
import magic.Uninterruptible;
import objectmodel.ObjectModel;

/**
 * The heap — a bump allocator with a conservative mark-sweep collector
 * ({@link VM#gcCollect}). Every object records its own allocation size in the
 * status word (low bit reserved as the GC mark), so the heap is walkable and the
 * collector can size and trace objects without per-type maps. Freed objects go on
 * a free list that {@link #alloc} reuses (first fit) before bumping.
 *
 * <p>The MMU is off (flat RAM); objects stay 8-byte aligned so unaligned 8-byte
 * accesses don't fault.
 */
public final class Heap implements Uninterruptible
{
    private Heap() {}

    // PER-CORE ARENAS. Each core bump-allocates from its OWN region + free-list, so cores 1-3 can allocate
    // concurrently with core 0 (no shared-bump-pointer race), and core 0's between-batch demand-load heap
    // reclaim (Loader) only rewinds ITS arena — never under a secondary that's allocating. Core 0's arena is
    // the original heap (BASE, reclaimed); the secondaries only ever hold short-lived SMP-demo data, so their
    // 64 MiB arenas up high are plenty and are never GC'd. The MMU identity-maps the low 4 GiB (Pi 4 = 4 GiB).

    /** Base of the per-core bump-pointer cells: core c's cell is {@code PTR_CELL + c*8}. Core 0's stays at
     *  {@code PTR_CELL} so {@link VM#gcCollect} still reads it directly. */
    public static final long PTR_CELL  = 0x03FF_0000L;
    /** Base of the per-core free-list heads: core c's head is {@code FREE_CELL + c*8}. */
    public static final long FREE_CELL = 0x03FF_0100L;
    /**
     * Per-core EXACT-SIZE free lists for blocks of at most {@link #SMALL_MAX} bytes: core c's list of k*8-byte
     * blocks is headed at {@code SIZE_HEADS + (c * SIZE_CLASSES + k) * 8}. The {@code FREE_CELL} list keeps only
     * the larger blocks.
     *
     * <p>Why: with ONE first-fit list every allocation walked past every free block too small for it.
     * MEASURED on InvokeGapProbe (QEMU, 2026-10-28): 174.8 million blocks walked for 1.08 million
     * allocations, ~161 per allocation, and a bump allocation walked the whole list before bumping --
     * {@code allocLocked} was the largest self cost once the loader's name scans were indexed. Segregated by
     * exact size, a small request is one pop; a block from the large list fits any small request, so its
     * head is taken without a walk.
     *
     * <p>In the free page between the head cells and {@code CODE_BASE}: 4 cores x 65 heads, then each core's
     * byte total at {@link #SIZE_BYTES}.
     */
    public static final long SIZE_HEADS = 0x03FF_1000L;
    /** Largest block on an exact-size list. */
    static final int SMALL_MAX = 512;
    /** Heads per core: index k = size / 8, so 0 and 1 are never used (a block is at least a header). */
    static final int SIZE_CLASSES = SMALL_MAX / 8 + 1;
    /** Bytes on core c's exact-size lists, at {@code SIZE_BYTES + c*8} -- what the miss diagnostics add back. */
    static final long SIZE_BYTES = 0x03FF_1900L;
    /**
     * Which of core c's exact-size lists are non-empty: bit k of the two words at {@code SIZE_MASK + c*16} (k < 64 in
     * the first, k = 64 in the second). {@link #takeSized} wants the smallest non-empty class at or above a size,
     * and stepping through the heads to find it was ~58 empty heads per allocation once the lists ran dry -- the
     * usual state right after a collection, and so of every minor collection's copies (frames/GC arc S7-4d).
     */
    static final long SIZE_MASK = 0x03FF_1A00L;
    /** Start of CORE 0's allocation region (96 MiB) — above the image (from 0x80000, below IMAGE_CEILING), the
     *  48-64 MiB scratch band and the 64-96 MiB JIT code arena; grows up. */
    public static final long BASE      = 0x0600_0000L;   // 96 MiB: above the JIT code arena (see CODE_BASE)

    // ----- JIT code arena (#43) -------------------------------------------------------------------------
    // Demand-loaded methods are compiled into their OWN low arena, NOT interleaved with the data heap. Data
    // (TIBs, 4KiB imaps, interned strings, per-batch scratch) outweighs code ~400x and marches the data heap
    // pointer to ~200MiB; if code buffers rode along there, a JIT'd bl to the image's VM-helper island (~0.5MiB)
    // would exceed the A64 +-128MiB reach (FAIL_BL_RANGE). Placed at 32-48MiB (above the ~28MiB image, below
    // the 48MiB SEC_STUB scratch), every code buffer stays within ~48MiB of the helpers and of each other. The
    // whole boot's code is only a few MiB, so this simple no-reclaim bump arena has ample room.
    // 36 MiB. MUST STAY ABOVE THE END OF THE IMAGE: the image loads at 0x80000 and this arena bump-allocates
    // upward from here, so any overlap means the first compiled method overwrites the image's tail -- where
    // the bake stub table's Utf8 name runs live. That is exactly what happened at 0x0200_0000 once the image
    // passed 32 MiB (it reached 0x0200_2D48): class and descriptor names came back with a few bytes replaced
    // by machine code, in a different place on every boot. BootImageWriter.writeImage now FAILS THE BUILD on
    // the overlap, so this constant and the image size can never silently cross again.
    //
    // MOVED ABOVE THE SCRATCH BAND (2026-10-24): 64-96 MiB, the old data-heap base, with the heap moved up 32 MiB
    // to make room. At 36-48 MiB the arena had two walls closing on it: the image had grown to within ~674 KiB of
    // CODE_BASE (the build refuses the overlap), and 12 MiB overflowed in a 22-probe Regress batch
    // (`code arena OOM`). Every code buffer is still within ~96 MiB of the image's helpers, inside A64 `bl`'s
    // +-128 MiB. The image may now grow to IMAGE_CEILING, the code bitmaps sitting just below the scratch band.
    public static final long CODE_BASE     = 0x0400_0000L;   // 64 MiB
    public static final long CODE_LIMIT    = 0x0600_0000L;   // 96 MiB (= BASE) — overflow guard; 32 MiB arena
    /** The image (loaded at 0x80000) must end below this: the code bitmaps begin here (see VMGc.CODE_BITMAP). */
    public static final long IMAGE_CEILING = 0x02F0_0000L;   // 47 MiB
    public static final long CODE_PTR_CELL = 0x03FF_0200L;   // code-arena bump pointer (near PTR_CELL/FREE_CELL)

    // ----- the large-object region -----------------------------------------------------------------------
    /**
     * Core 0's arena is split: small objects below {@link #LARGE_BASE}, objects of {@link #LARGE_REQ} or
     * more above it, in blocks that are always a multiple of {@link #PAGE}.
     *
     * <p>Why a separate region rather than a quantum in the shared one — the previous attempt, which failed.
     * Rounding large REQUESTS to 4 KiB fixed nothing (2,500 failures became 2,392, for 44.8 MB of slack)
     * because supply stayed arbitrary: free blocks come from sweep-merged runs of adjacent dead blocks and
     * from split remainders, and in a region shared with arbitrary-size small objects both are arbitrary
     * sizes. The request landed on the 4 KiB lattice and the free blocks did not, so the near-miss simply
     * moved up one quantum — 69,632 needed, 69,600 available, 32 bytes short again.
     *
     * <p>In a region where EVERY block is a multiple of the page, merged runs and split remainders are page
     * multiples too. Demand and supply share one lattice, and exact reuse becomes structural instead of
     * coincidental. That is the property buddy allocators buy with alignment and this buys with segregation.
     */
    public static final long PAGE       = 4096L;
    public static final long LARGE_REQ  = 16384L;
    public static final long LARGE_BASE = 0x0E00_0000L;      // top 64 MiB of core 0's arena (moved up with BASE)
    public static final long LARGE_LIMIT = 0x1200_0000L;     // ... and where the secondaries' arenas begin
    /**
     * Largest byte size an array allocation may ask for. {@link #alloc} takes an INT and rounds it up to 8
     * ({@code (size + 7) & -8}), so this is the largest multiple of 8 that survives that rounding without
     * wrapping negative. It bounds REPRESENTABILITY, not capacity: an allocation that is expressible but
     * larger than the heap still fails in {@code alloc}'s own {@code heap OOM} path, which is where capacity
     * belongs. Guarding the wrong one of those two quantities is how a check ends up silent for years.
     */
    public static final int MAX_ARRAY_BYTES = 0x7FFF_FFF0;
    /** Bump pointer and free-list head for the large region, beside the small region's own cells. */
    public static final long LARGE_PTR_CELL  = 0x03FF_0208L;
    public static final long LARGE_FREE_CELL = 0x03FF_0210L;
    /**
     * How many tasks have a stop pending ({@link VM#taskStopExc}); 0 almost always. A stoppable program's loop
     * headers load it inline (Baseline.emitStopPoll) and call into the VM only while it is nonzero, so it is a
     * fixed cell the compiled code can name, beside the allocator's.
     */
    public static final long STOP_CELL = 0x03FF_0218L;
    /**
     * Each core's nursery bump pointer and the limit of its current gap: core c's pair is the two words at
     * {@code NURSERY_CELLS + c*16} (cur, then lim). Raw cells at a fixed address, not a Java array, so code that is
     * not Java -- an allocation stub -- can load the pair with one {@code ldp}. Owned by {@link Nursery}.
     */
    public static final long NURSERY_CELLS = 0x03FF_0240L;
    /** Each core's tenured buffer (a pretenured {@code new}'s, {@link #allocTenured}): core c's {cur, lim} at
     *  {@code OLD_CELLS + c*16}, read by the generated stub ({@link AllocStub#oldStub}). 0 0: no buffer. */
    public static final long OLD_CELLS = 0x03FF_0280L;
    /** Per-TASK x19..x28 images for the exception unwinder (O2-3): task t's ten words at
     *  {@code CALLEE_SAVED_CELLS + t*80}, VM.MAX_TASKS (40) of them in the unused 0x03FF_0300..0x03FF_0F80 stretch
     *  of this page. Per task, not per core: an unwind can block (the loader lock) and resume on another core. */
    public static final long CALLEE_SAVED_CELLS = 0x03FF_0300L;
    /**
     * The yieldpoint request word (frames/GC arc S3): byte {@code c} nonzero while core {@code c} is asked to reach
     * a safepoint. Every framed method's prologue and every loop header loads it (Baseline.emitYieldPoll) and calls
     * {@code VMScheduler.yieldpoint} only while it is nonzero. Zeroed by VM.boot before its first framed call,
     * since a poll runs from the very first one.
     */
    public static final long YIELD_CELL = compiler.Symbols.YIELD_CELL;
    /**
     * One bit per 8 bytes of the code arena, marking buffers that another buffer branches to DIRECTLY.
     *
     * <p>The collector learns that code is reachable by seeing a code address in a heap or stack word
     * ({@code tryMark}) or baked into code as a heap reference ({@code CODE_ROOTS}). Neither sees a
     * CODE->CODE edge: when {@code patchRelocsFrom} rewrites a {@code bl 0} into {@code bl target}, that
     * address exists only as a 26-bit displacement inside the caller's instruction stream, which nothing
     * scans. The cell that held it beforehand is then free to die, and the callee looks unreachable while
     * a live method still branches to it — measured as a fault executing zeros in a swept buffer.
     *
     * <p>Pinning rather than tracing the edge: a pinned buffer is never swept, which over-retains (the
     * callee outlives a caller that itself died) but cannot free something live. Tracing the edges properly
     * needs an owner-keyed table and a fixpoint over it; that is worth building only if the retention this
     * costs turns out to matter, which {@code codeLive} against {@code codeUsed} will show.
     */
    public static final long CODE_PIN_BITMAP = 0x02F8_0000L;
    static final long CODE_PIN_END           = 0x0300_0000L;   // 512 KiB = 1 bit per 8 B of the 32 MiB arena

    /**
     * One past the last byte of the code block containing {@code addr}, or 0 if no block does.
     *
     * <p>For bounding a pc -> method lookup. A compiled method's buffer IS a code block, so a pc lying in a
     * DIFFERENT block cannot belong to the method registered at {@code addr}, however close the two are.
     * Linear over the registry, which is fine: the only callers are fault reporting and stack traces.
     */
    /**
     * The START of the code block containing {@code addr}, or 0. Companion to {@link #codeBlockEndAt}, so a
     * caller that needs the whole extent pays ONE scan for each end rather than one per candidate -- see
     * {@code Loader.printFrameAt}, where calling the end-lookup per registry entry made a stack trace
     * O(rgCount * codeBlockN) and each printed frame visibly slower than the last.
     */
    public static Address codeBlockStartAt(Address addr)
    {
        long b = codeBlockIndexOf(addr);
        return b < 0L ? Address.zero() : Address.fromLong(CODE_BLOCKS + b * 16L).loadAddress();
    }

    public static Address codeBlockEndAt(Address addr)
    {
        long b = codeBlockIndexOf(addr);
        if (b < 0L)
        {
            return Address.zero();
        }
        Address e = Address.fromLong(CODE_BLOCKS + b * 16L);
        return e.loadAddress().plus(e.plus(8).loadLong() & ObjectModel.STATUS_SIZE_MASK);
    }

    /** The registry index of the code block containing {@code addr}, as {@link #codeBlockIndexScan}; see below. */
    static long codeBlockIndexOf(Address addr)
    {
        long fast = codeBlockIndexFast(addr);
        return fast != CB_UNKNOWN ? fast : codeBlockIndexScan(addr);
    }

    private static final long CB_UNKNOWN = -2L;
    private static final long CB_WALK_MAX = 65536L;      // bytes stepped back before giving up to the scan

    /**
     * The block containing {@code addr} WITHOUT the linear scan, or {@link #CB_UNKNOWN} when it cannot say for
     * certain. MEASURED (SslEngineProbe, QEMU 2026-11-07): the scan walked 15.6M entries for runPendingClinit's
     * swept-initializer guard and 11.8M for ctorFrameKind (codeBlockN reaches ~36,000); on the Pi these were
     * among the largest busy items inside <clinit> by tick sampling.
     *
     * <p>Two facts make it exact. Every block is carved from the code arena (bump allocation below CODE_LIMIT,
     * or a remainder inside a freed block), so an address outside it is in no block. And blocks TILE the arena
     * -- each starts where the previous one ends, which is what coalesceCodeFree walks -- so the block holding
     * {@code addr} is the one with the nearest start at or below it. That start is found by stepping back
     * through {@link #CODE_INDEX}, now kept current (noteCodeBlock inserts, compaction re-indexes), and an
     * entry is believed only when the LIVE table says it starts there and its live extent covers {@code addr}.
     * Anything short of that -- a map not yet built, a lost insert, a body larger than the walk -- answers
     * UNKNOWN and the caller scans, so a stale map costs time and never an answer. Checked against the scan
     * (temporary checker): 8,037 lookups over 30 probe boots and 990 on SslEngineProbe, every one answered
     * here and 0 different.
     */
    private static long codeBlockIndexFast(Address ad)
    {
        Address codeBase = Address.fromLong(CODE_BASE);
        if (ad.LT(codeBase) || ad.GE(Address.fromLong(CODE_LIMIT)))
        {
            return -1L;                                 // no block lies outside the arena
        }
        if (!codeIndexLive)
        {
            return CB_UNKNOWN;
        }
        Address a = Address.fromLong(ad.toLong() & -8L);
        Address stop = ad.minus(CB_WALK_MAX);
        if (stop.LT(codeBase))
        {
            stop = codeBase;
        }
        while (a.GE(stop))
        {
            long i = lookupCodeBlockChecked(a);
            if (i >= 0L)
            {
                long sz = Address.fromLong(CODE_BLOCKS + i * 16L + 8L).loadLong() & -8L;
                return ad.LT(a.plus(sz)) ? i : CB_UNKNOWN;  // nearest start found: it covers addr, or the map is stale
            }
            a = a.minus(8);
        }
        return CB_UNKNOWN;
    }

    /** The scan the fast path replaces: first entry whose [start, start + usable) holds {@code addr}, or -1. */
    static long codeBlockIndexScan(Address ad)
    {
        long i = 0;
        while (i < codeBlockN)
        {
            Address e = Address.fromLong(CODE_BLOCKS + i * 16L);
            Address start = e.loadAddress();
            long usable = e.plus(8).loadLong() & ObjectModel.STATUS_SIZE_MASK;
            if (!start.isZero() && ad.GE(start) && ad.LT(start.plus(usable)))
            {
                return i;
            }
            i += 1;
        }
        return -1L;
    }

    /**
     * Bytes handed out since the last collection, and the volume at which to collect anyway.
     *
     * <p>Collections already happen mid-batch -- but only when an arena is EXHAUSTED, which is exactly why
     * the bump pointer ratchets: nothing asks for a collection until nothing is left. Triggering on
     * allocation VOLUME instead attacks the one quantity three earlier mechanisms could not touch. The code
     * trim, coalescing and the split floor all act at collection time or in placement policy, and the law
     * those three established is that **the high-water is set by demand BETWEEN collections** -- so no
     * collection-time mechanism reaches it. This one does, by collecting sooner.
     *
     * <p>Set to 0 to disable.
     */
    public static long allocSinceGc;

    /**
     * Bytes core 0's collected arena (small and large regions) has HANDED OUT since the last collection --
     * bump and free-list reuse alike, which is what separates it from {@link #allocSinceGc}: that one counts
     * only fresh volume, because it is a collection TRIGGER, and changing what it counts would move when
     * collections happen. This one moves nothing; it exists so {@code Runtime.freeMemory} can answer "live at
     * the last collection plus served since" ({@code VMNatives.runtimeFreeMemory}) without walking a free
     * list another core may be unlinking. Written only by core 0's allocator and reset by the collector.
     */
    public static long servedSinceGc;
    /** The volume trigger's threshold; {@code gcvolume=<MB>} in {@code /etc/init} sets it (an A/B). */
    static long gcTriggerBytes = 16L * 1024L * 1024L;

    /** True if enough has been allocated since the last collection to be worth collecting on volume. Promotions
     *  count too ({@link #allocInGc} bumps {@link #allocSinceGc}), so a minor phase asks this before it ends. */
    static boolean volumeTrigger()
    {
        if (noVolumeTrigger != 0)
        {
            return false;
        }
        if (gcStressBytes != 0L)
        {
            return allocSinceGc >= gcStressBytes;
        }
        return gcTriggerBytes != 0L && allocSinceGc >= gcTriggerBytes;
    }

    /** {@code gcmaps=2} in {@code /etc/init}: collect after this many bytes instead of {@link #gcTriggerBytes},
     *  so the reference-map shadow check sees many more stacks (frames/GC arc S4). 0 = off. */
    static long gcStressBytes;

    /** {@code gcvolume=0} in {@code /etc/init}: no volume-triggered collections, only an arena running full -- so a
     *  core 1-3 arena fills and that core collects (frames/GC arc S5a), which the volume trigger otherwise pre-empts. */
    static int noVolumeTrigger;

    /** Mark the code at {@code addr} as branched-to directly, so the sweep must keep it. */
    public static void pinCodeAt(Address ad)
    {
        if (ad.LT(Address.fromLong(CODE_BASE)) || ad.GE(Address.fromLong(CODE_LIMIT)))
        {
            return;
        }
        long bit = (ad.toLong() - CODE_BASE) >> 3;
        Address w = Address.fromLong(CODE_PIN_BITMAP + ((bit >> 6) << 3));
        w.store(w.loadLong() | (1L << (int) (bit & 63L)));
    }

    /** 1 if any address in {@code [start,start+size)} has been pinned. */
    public static int codePinnedIn(Address start, long size)
    {
        long b = (start.toLong() - CODE_BASE) >> 3;
        long bEnd = b + (size >> 3);
        while (b < bEnd)
        {
            if ((Address.fromLong(CODE_PIN_BITMAP + ((b >> 6) << 3)).loadLong() & (1L << (int) (b & 63L))) != 0L)
            {
                return 1;
            }
            b += 1L;
        }
        return 0;
    }

    /** Large allocations served from the free list vs forced to extend the region. */
    public static long largeReuse;
    public static long largeBump;

    /** Fixed scratch base for the JIT unwind tables (frame/local/handler). They must live OUTSIDE the managed
     *  heap [BASE, PTR): they are held only by VM static pointers for the whole run, but the mark-sweep GC
     *  reclaims dead blocks onto the free list and the demand-loader rewinds the bump pointer per batch -- either
     *  way a table allocated in the heap gets its memory reused by a later `new byte[]` (e.g. a loaded classfile
     *  copy) while addJitFrame keeps writing to it via the stale pointer, scribbling the live object. Sits in the
     *  free scratch window between {@code MARK_BITMAP}'s end (0x03E0_0000) and the heap cells (0x03FF_0000);
     *  needs 2*JIT_FRAME_MAX*24 + JIT_HANDLER_MAX*32 = 0x140000 bytes, inside the 0x1F0000 window with
     *  0xB0000 to spare. Raised from 0x50000 (4096 entries) because the console launcher OUTGREW it and the
     *  overflow was SILENT -- see VM.reportJitTableFull. */
    public static final long JIT_TABLES = 0x03E0_0000L;

    static int  lastFromFreeList;      // 1 if the last alloc reused a freed block (GC evidence)
    /** Collections triggered by allocation pressure, from EITHER arena's slow path. Both count: the demo
     *  that reports it is asking "did the program have to collect mid-computation?", and which region ran
     *  out is not part of that question. Missing the large path here read as "collections=0" during a demo
     *  whose own log showed eleven. */
    static int  gcPressure;

    /** Base of core {@code c}'s arena. Core 0 = {@link #BASE}; secondaries carve {@link #ARENA_SLOT} slots from {@link #LARGE_LIMIT} up. */
    static Address arenaBase(int core)
    {
        return Address.fromLong(core == 0 ? BASE : LARGE_LIMIT + (long) (core - 1) * ARENA_SLOT);
    }

    /**
     * A secondary's slot, and the block-start bitmap at its top: one bit per 8 bytes of the slot (slot / 64).
     * 128 MiB since 2026-12-19 (64 before): a secondary collects only when its arena cannot serve a request, and
     * at 64 MiB that was 8 of AWFY Havlak's 10 full collections a suite run (Pi, /gc/why). Everything above the
     * slots moved up with them: Symbols.LOG_SPAN, LOG_BITMAP, LOG_SUMMARY, NURSERY_BASE, SLOT_BITMAP and
     * VMGc.CROSS_MAP.
     */
    public static final long ARENA_SLOT = 0x0800_0000L;
    static final long ARENA_BITMAP_BYTES = ARENA_SLOT >> 6;

    /**
     * End of core {@code c}'s allocatable arena: core 0 runs up to the large region; each secondary has its
     * slot less the top {@link #ARENA_BITMAP_BYTES}, which holds the collector's block-start bitmap for that arena ({@link
     * #arenaBitmap}). Cores 1-3's arenas are collected since frames/GC arc S5a: core 0's bitmap band is full, so
     * each arena carries its own.
     */
    static Address arenaLimit(int core)
    {
        return core == 0 ? Address.fromLong(LARGE_BASE) : arenaBase(core).plus(ARENA_SLOT - ARENA_BITMAP_BYTES);
    }

    /** Secondary core {@code c}'s block-start bitmap: bit i = a block starts at {@code arenaBase(c) + 8*i}. */
    static long arenaBitmap(int core)
    {
        return arenaBase(core).toLong() + ARENA_SLOT - ARENA_BITMAP_BYTES;
    }

    /**
     * Above every managed arena. NOT {@link #LARGE_LIMIT}: that is only where the SECONDARIES' slots begin
     * (see {@link #arenaBase}), so a bound of LARGE_LIMIT excludes every object cores 1-3 ever allocate --
     * which is most objects touched by a spawned thread. Any check of the form "is this a heap reference"
     * must use this.
     */
    public static Address managedTop()
    {
        return arenaLimit(3);
    }

    /** Seed every core's bump pointer + free list. Call once, early in boot, before any {@code new}. */
    public static void init()
    {
        int c = 0;
        while (c < 4)
        {
            Address.fromLong(PTR_CELL + c * 8L).store(arenaBase(c));
            Address.fromLong(FREE_CELL + c * 8L).store(0L);
            Address.fromLong(NURSERY_CELLS + c * 16L).store(0L);         // no nursery gap: cur = lim = 0, so
            Address.fromLong(NURSERY_CELLS + c * 16L + 8L).store(0L);    //   nothing bumps until Nursery.arm
            Address.fromLong(OLD_CELLS + c * 16L).store(0L);             // no tenured buffer
            Address.fromLong(OLD_CELLS + c * 16L + 8L).store(0L);
            clearSizeLists(c);
            c += 1;
        }
        Address.fromLong(CODE_PTR_CELL).store(CODE_BASE);
        Address.fromLong(VM.GC_LOCK).store(0L);        // raw scratch RAM: free before any core can collect
        Address.fromLong(LARGE_PTR_CELL).store(LARGE_BASE);
        Address.fromLong(LARGE_FREE_CELL).store(0L);
        Address.fromLong(STOP_CELL).store(0L);
        Address pz = Address.fromLong(CODE_PIN_BITMAP);
        Address pzEnd = Address.fromLong(CODE_PIN_END);
        while (pz.LT(pzEnd))
        {
            pz.store(0L);                              // the pin bitmap persists across collections, so it
            pz = pz.plus(8);                           //   is cleared exactly once, here
        }
        // The crossing map persists across collections too, and RAM keeps the LAST boot's entries over a warm reboot:
        // a stale entry is a base that is not one here, so a window fill walks garbage (Pi, gcverify=2, 2026-12-08:
        // 1,352 wrong windows; virt passed, its RAM starts zeroed). 0 = not known: a fill walks up from below.
        Address xz = Address.fromLong(VMGc.CROSS_MAP);
        Address xzEnd = Address.fromLong(VMGc.CROSS_MAP_END);
        while (xz.LT(xzEnd))
        {
            xz.store(0L);
            xz = xz.plus(8);
        }
        // STATS is raw scratch that noteRequest read-modify-writes, and nothing ever initialised it. QEMU
        // hands out zeroed RAM so it looked right there; the Pi's DRAM comes up ALL-ONES, so every bucket
        // started at -1 and each count read one low, with an untouched bucket printing `16=-1`. Invisible
        // until #149: STUB_TAB used to overlay these exact words, so the corruption masked the omission.
        // Covers both histograms (STATS, STATS+128) and LARGE_RING (STATS+256, 8 entries x 32 bytes).
        Address gz = Address.fromLong(GROWTH_TAB);
        Address gzEnd = Address.fromLong(GROWTH_TAB + GROWTH_BUCKETS * 8L);
        while (gz.LT(gzEnd))
        {
            gz.store(0L);
            gz = gz.plus(8);
        }
        Address sz = Address.fromLong(STATS);
        Address szEnd = Address.fromLong(STATS + 640L);
        while (sz.LT(szEnd))
        {
            sz.store(0L);
            sz = sz.plus(8);
        }
    }

    /**
     * Allocate from the large region. Page-quantised first fit with splitting; the remainder is a page
     * multiple by construction, so it can serve any later large request that fits it exactly. Freeing and
     * coalescing are the sweep's job ({@code VMGc} walks this region like the small one).
     */
    private static Address allocLarge(long size)
    {
        long want = (size + PAGE - 1L) & -PAGE;
        if (noCollect == 0 && volumeTrigger())             // LARGE allocations are most of the volume, so
        {                                                  //   the trigger has to see them or it never
            allocSinceGc = 0L;                             //   fires during the churn and Lisp phases --
            VMGc.gcWhy[(int) (Magic.readMPIDR() & 3L)] = VMGc.WHY_VOLUME_LARGE;
            gcPressure += 1;                               //   measured: hooking only the small path left
            Magic.gc();                                    //   collections and the high-water UNCHANGED
        }
        allocSinceGc = allocSinceGc + want;
        Address head = Address.fromLong(LARGE_FREE_CELL);
        Address prev = Address.zero();
        Address f = head.loadAddress();
        while (!f.isZero())
        {
            long fsize = f.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;   // without FREE_FLAG
            if (fsize >= want)
            {
                Address next = f.loadAddress();
                if (prev.isZero())
                {
                    head.store(next);
                }
                else
                {
                    prev.store(next);
                }
                long rest = fsize - want;
                if (rest >= PAGE)                          // the remainder is a whole number of pages, so it
                {                                          //   stays on the same lattice as every request
                    f.plus(ObjectModel.STATUS_OFFSET).store(want);
                    addFreeLarge(f.plus(want), rest);
                }
                largeReuse = largeReuse + 1L;
                long served = f.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;
                servedSinceGc = servedSinceGc + served;
                zeroPayload(f, (int) served);
                return f;
            }
            prev = f;
            f = f.loadAddress();
        }
        Address ptr = Address.fromLong(LARGE_PTR_CELL);
        Address p = ptr.loadAddress();
        if (p.plus(want).GT(Address.fromLong(LARGE_LIMIT)))
        {
            return Address.zero();                         // caller collects and retries
        }
        ptr.store(p.plus(want));
        p.plus(ObjectModel.STATUS_OFFSET).store(want);
        largeBump = largeBump + 1L;
        servedSinceGc = servedSinceGc + want;
        zeroPayload(p, (int) want);
        return p;
    }

    /** Large requests the large region could not place after a collection, served from the small arena. */
    public static long largeOverflow;
    public static long largeOverflowBytes;
    /** {@code /etc/init largelog=1}: report the large region's state at each such request; 2: every block too. */
    public static int largeLog;

    /**
     * What the large region holds, read from its bump pointer and free list at the moment of the call: the
     * request, the room never handed out, and the free list's blocks, bytes and largest block. Live bytes
     * are the rest of the region.
     */
    static void largeReport(long want)
    {
        long bumped = Address.fromLong(LARGE_PTR_CELL).loadLong();
        long blocks = 0L;
        long bytes = 0L;
        long largest = 0L;
        Address f = Address.fromLong(LARGE_FREE_CELL).loadAddress();
        while (!f.isZero())
        {
            long fsize = f.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;
            blocks += 1L;
            bytes += fsize;
            if (fsize > largest)
            {
                largest = fsize;
            }
            f = f.loadAddress();
        }
        board.Uart.write(Magic.bytes("  large region: request "));
        VM.printDec((int) (want >> 10));
        board.Uart.write(Magic.bytes(" KB, never used "));
        VM.printDec((int) ((LARGE_LIMIT - bumped) >> 10));
        board.Uart.write(Magic.bytes(" KB, free list "));
        VM.printDec((int) blocks);
        board.Uart.write(Magic.bytes(" blocks "));
        VM.printDec((int) (bytes >> 10));
        board.Uart.write(Magic.bytes(" KB largest "));
        VM.printDec((int) (largest >> 10));
        board.Uart.write(Magic.bytes(" KB, live "));
        VM.printDec((int) ((bumped - LARGE_BASE - bytes) >> 10));
        board.Uart.write(Magic.bytes(" KB of "));
        VM.printDec((int) ((LARGE_LIMIT - LARGE_BASE) >> 10));
        board.Uart.write(Magic.bytes(" KB\n"));
        if (largeLog < 2)
        {
            return;
        }
        Address p = Address.fromLong(LARGE_BASE);          // largelog=2: every block, in address order
        while (p.toLong() < bumped)
        {
            long st = p.plus(ObjectModel.STATUS_OFFSET).loadLong();
            long size = st & ObjectModel.STATUS_SIZE_MASK;
            if (size <= 0L)
            {
                return;
            }
            board.Uart.write(Magic.bytes((st & FREE_FLAG) != 0L ? "  LR free " : "  LR live "));
            VM.printDec((int) (size >> 10));
            if ((st & FREE_FLAG) == 0L)
            {
                board.Uart.write(Magic.bytes(" KB "));
                HeapShadow.printTypeOf(p.loadLong());
            }
            board.Uart.putc((byte) 0x0A);
            p = p.plus(size);
        }
    }

    /** Push a run onto the large region's free list. */
    public static void addFreeLarge(Address a, long size)
    {
        Address head = Address.fromLong(LARGE_FREE_CELL);
        a.store(head.loadAddress());
        a.plus(ObjectModel.STATUS_OFFSET).store(size | FREE_FLAG);
        head.store(a);
    }

    /**
     * Allocate a JIT code buffer from the low code arena (see {@link #CODE_BASE}). Kept separate from the data
     * heap so compiled code stays within the A64 {@code bl} reach of the image's VM helpers. Code is written in
     * full by the compiler, so no zeroing; {@link #publishCode} handles I-cache coherence. Core-0 only (the JIT
     * runs on core 0). No reclaim -- the whole boot's code is a few MiB, far under the 16 MiB arena.
     */
    public static Address allocCode(int size)
    {
        VM.loaderLock(VM.LOCK_ALLOC_CODE);                               // SMP: one bump pointer, and no atomic behind it
        Address buf;
        try
        {
            buf = allocCodeLocked(size);
        }
        finally
        {
            VM.loaderUnlock();   // see the note in Loader.lazyCompile: a throw here used to strand the lock
        }
        return buf;
    }

    /** {@link #allocCode}'s body, run under the loader lock (which the JIT paths already hold). */
    private static Address allocCodeLocked(int size)
    {
        int aligned = (size + 7) & -8;
        codeAllocCalls = codeAllocCalls + 1L;
        codeAllocSinceSweep = codeAllocSinceSweep + (long) aligned;
        Address codePtr = Address.fromLong(CODE_PTR_CELL);
        long cp = codePtr.loadLong();
        if (cp > codePeak)
        {
            codePeak = cp;                             // the arena's real high-water, sampled where it grows
        }
        noteRequest(STATS, (long) aligned);            // what sizes the JIT actually asks for
        Address bb = Address.fromLong(CODE_BYTES + bucketOf((long) aligned) * 8L);
        bb.store(bb.loadLong() + (long) aligned);      // ... and how many BYTES each class costs

        Address reused = Address.zero();
        if ((long) aligned <= codeFitBound)            // else no free block can fit: skip the walk entirely
        {
            reused = takeFreeCode(aligned);            // a swept method's buffer, before growing the arena
            if (reused.isZero())
            {
                codeFitBound = scanFreeMax;            // ran to the end, so this is the EXACT maximum
            }
        }
        if (!reused.isZero())
        {
            codeReuseCount = codeReuseCount + 1L;
            return reused;
        }
        codeBumpCount = codeBumpCount + 1L;             // nothing fit: the arena grows. Against a large free
        codeBumpBytes = codeBumpBytes + (long) aligned; //   total this is fragmentation, not real demand.
        noteBumpCause((long) aligned, 1);               // ... and this says WHICH of the two it was
        noteGrowthAge();                                // ... and HOW LONG since a sweep -- see codeAllocSinceSweep
        Address p = codePtr.loadAddress();
        if (p.plus(aligned).GT(Address.fromLong(CODE_LIMIT)))
        {
            board.Uart.write(Magic.bytes("code arena OOM\n"));
            while (true)
            {
                Magic.wfe();                            // the sweep + free list are what keep this from firing
                                                        //   now that batches no longer rewind the arena
            }
        }
        codePtr.store(p.plus(aligned));
        noteCodeBlock(p, aligned);
        Address last = Address.fromLong(CODE_BLOCKS + (codeBlockN - 1) * 16L + 8L);
        last.store(last.loadLong() | CODE_YOUNG);
        return p;
    }

    // ----- code-block registry (metadata lifetime arc, increment 7) --------------------------------------
    /**
     * Every JIT code buffer, as {@code {start, size}} pairs in fixed scratch. The code arena is a plain bump
     * region with no headers — unlike the data heap, whose status word makes it walkable — so nothing can
     * enumerate compiled methods after the fact. Reclaiming code by reachability needs that enumeration
     * first, and answering the question that decides whether reclaiming is worth building at all: how much
     * of the code ever compiled is still reachable?
     *
     * <p>Lives above the code-root table, below the secondary cores' stacks, and outside the managed heap
     * for the same reason: the collector must not be able to reclaim its own bookkeeping.
     */
    public static final long CODE_BLOCKS     = 0x0354_0000L;
    public static final long CODE_BLOCKS_END = 0x0364_0000L;   // 1 MiB = 65,536 blocks
    public static long codeBlockN;
    /** 1 = the registry filled; a code sweep must not run, since the unrecorded blocks cannot be found. */
    public static int codeBlockOverflow;

    /** Registry entry flag (bit 0 of the size word; sizes are 8-aligned): this buffer has been swept and
     *  its bytes are available again. */
    public static final long CODE_FREE = 1L;

    /**
     * Registry flag: this buffer was allocated since the last collection, so the sweep must keep it.
     *
     * <p>{@link #allocCode} hands back a buffer that nothing references yet — the compiler fills it and
     * only afterwards stores its address into a cell, a vtable slot or a static. A collection triggered
     * inside that window (any heap allocation the compiler makes can call {@code Magic.gc}) sees a buffer
     * no root reaches, frees it, and zeroes it; the compiler then publishes the address and the first call
     * through it executes zeros. That is the fault this arc chased for ten cycles: a stub freed at
     * collection 7 and branched into at 26, with no live holder at the time because the address was still
     * in flight.
     *
     * <p>One collection of grace is enough and is the standard answer (allocate black): a buffer is exempt
     * for the collection that follows its allocation, by which time it is either published or genuinely
     * garbage.
     */
    public static final long CODE_YOUNG = 2L;

    /**
     * Reuse a swept code buffer of at least {@code aligned} bytes, splitting the remainder into its own
     * free entry when it is worth tracking. First fit over the registry, which doubles as the free list —
     * the code arena has no headers to thread a list through, and the registry already enumerates every
     * buffer. Returns 0 if nothing fits.
     *
     * <p>Splitting matters here for the same reason it did in the data heap: without it a 4 KiB freed
     * method satisfying a 200-byte one wastes the difference, and the arena fills with buffers far larger
     * than what occupies them.
     */
    private static Address takeFreeCode(int aligned)
    {
        scanFreeBytes = 0L;                            // a scan that runs to the end has surveyed the whole
        scanFreeMax = 0L;                              //   list, which is exactly when the classification runs
        long i = 0;
        while (i < codeBlockN)
        {
            codeScanSteps = codeScanSteps + 1L;
            Address e = Address.fromLong(CODE_BLOCKS + i * 16L);
            long sz = e.plus(8).loadLong();
            if ((sz & CODE_FREE) != 0L)
            {
                long usable = sz & -8L;
                scanFreeBytes = scanFreeBytes + usable;
                if (usable > scanFreeMax)
                {
                    scanFreeMax = usable;
                }
                if (usable >= (long) aligned)
                {
                    Address start = e.loadAddress();
                    long rest = usable - (long) aligned;
                    e.plus(8).store((long) aligned | CODE_YOUNG);   // allocated, exact size
                    if (rest >= 64L)                                // a remainder too small to hold any
                    {                                               //   method is left inside the block
                        noteCodeBlock(start.plus(aligned), (int) rest);
                        Address.fromLong(CODE_BLOCKS + (codeBlockN - 1) * 16L + 8L).store(rest | CODE_FREE);
                    }
                    else
                    {
                        e.plus(8).store(usable | CODE_YOUNG);   // keep the slack with the allocation
                    }
                    return start;
                }
            }
            i += 1;
        }
        return Address.zero();
    }

    // ----- allocation-shape measurement -----------------------------------------------------------------
    /**
     * Request-size histograms and bump-failure classification, in fixed scratch above the coalescing index
     * map. Two questions this answers, both of which decide whether SIZE CLASSES would help:
     *
     * <p>(1) What sizes are actually asked for? Power-of-two classes round every request up, so their cost
     * is set by the size distribution — cheap if requests already cluster near class boundaries, expensive
     * if they sit just above one.
     *
     * <p>(2) When an allocation has to grow the arena, WHY? If the free list did not hold enough bytes at
     * all, the space simply was not there and no allocation policy invents it. If it held enough bytes but
     * no single block was big enough, that is external fragmentation — the failure size classes prevent by
     * construction. The two are indistinguishable in the arena total, and they point at opposite fixes.
     */
    public static final long STATS = 0x0374_0000L;
    /**
     * BYTES per code size-class, beside the existing COUNT histogram. Counts alone cannot say where the
     * arena's bytes are: 14,399 sixty-four-byte stubs and 8 half-megabyte buffers look nothing alike by
     * count and may be worlds apart by volume. Peak simultaneous liveness is a byte quantity, so if the
     * lever is "compile less per batch" this says what to compile less OF. Inside the STATS reservation
     * (1 KiB claimed, 512 bytes used), so the scratch map is unchanged.
     */
    private static final long CODE_BYTES = STATS + 512L;

    private static final long STATS_DATA = STATS + 128L;      // 16 buckets each, 8 bytes per bucket

    /** Bump-path failures where the free list held FEWER bytes than the request: a genuine shortage. */
    /**
     * Code bytes allocated since the last code sweep, and a histogram of that value SAMPLED AT EVERY ARENA
     * GROWTH EVENT.
     *
     * <p>This is the whole test for "collect during a batch". The arena grows when nothing on the free list
     * fits; a collection at that instant helps only if there is uncollected garbage to find. If growth
     * clusters at LOW values -- shortly after a sweep -- then nothing had died yet and collecting sooner
     * cannot help, which is the same wall the trim, coalescing, the split floor, the volume trigger and
     * compaction all hit. If it clusters HIGH, garbage accumulated before the arena was forced to grow, and
     * collecting sooner reclaims real space.
     *
     * <p>Buckets are powers of four from 16 KiB, so one line separates "just swept" from "long since swept".
     */
    /**
     * True running maximum of the code bump pointer -- the arena's ACTUAL peak, with no floor.
     *
     * <p>{@code Loader.codeHeapHigh} was reported as "high (max batch ever)" and is not one: it is seeded to
     * {@code codeHeapMark + CODE_ZERO_SPAN} (8 MiB) because it doubles as the upper bound of the rewind
     * path's re-zeroing loop, so it reads {@code mark + 8 MiB} whenever the real peak is below that -- which
     * it always was. Every "arena high-water unchanged" reading in this project's GC arcs came from that
     * constant, including the one headlined for #147 as byte-identical across QEMU and hardware. It was
     * identical because it is the same constant on both.
     *
     * <p>That field keeps its job. This one is the measurement.
     */
    public static long codePeak;

    public static long codeAllocSinceSweep;
    /** Set when the arena grows more than 1 MiB after a sweep -- the windows inc 1 could not rule out. */
    public static long lateGrowthSeen;
    public static final long GROWTH_BUCKETS = 8L;
    private static final long GROWTH_TAB = 0x0306_0000L - 128L;   // tail of the board drivers' slot (past Board.DRIVER_SCRATCH_END)

    /** Bucket the bytes-since-sweep at one growth event. */
    private static void noteGrowthAge()
    {
        long v = codeAllocSinceSweep >> 14;             // 16 KiB granularity
        long b = 0L;
        while (b + 1L < GROWTH_BUCKETS && v > 0L)
        {
            v = v >> 2;
            b += 1L;
        }
        Address g = Address.fromLong(GROWTH_TAB + b * 8L);
        g.store(g.loadLong() + 1L);
        if (codeAllocSinceSweep > 0x100000L)
        {
            lateGrowthSeen = 1L;
        }
    }

    /** Print the growth-age histogram: how long since a sweep, each time the arena was forced to grow. */
    public static void printGrowthAges()
    {
        board.Uart.write(Magic.bytes("  growthAge(16K,64K,256K,1M,4M,16M,64M,+):"));
        long b = 0L;
        while (b < GROWTH_BUCKETS)
        {
            board.Uart.putc(0x20);
            VM.printDec((int) Address.fromLong(GROWTH_TAB + b * 8L).loadLong());
            b += 1L;
        }
        board.Uart.putc(0x0A);
        board.Uart.write(Magic.bytes("  codeBytes:"));
        long cb = 0L;
        while (cb < 16L)
        {
            long v = Address.fromLong(CODE_BYTES + cb * 8L).loadLong();
            if (v != 0L)
            {
                board.Uart.putc(0x20);
                VM.printDec((int) cb);
                board.Uart.putc(0x3D);
                VM.printHex(v);
            }
            cb += 1L;
        }
        board.Uart.putc(0x0A);
        board.Uart.write(Magic.bytes("  codeGarbage sweeps="));
        VM.printDec((int) VMGc.sweepsTotal);
        board.Uart.write(Magic.bytes(" zeroFreed="));
        VM.printDec((int) VMGc.sweepsZeroFreed);
        board.Uart.write(Magic.bytes(" freedTotal="));
        VM.printHex(VMGc.codeFreedTotal);
        board.Uart.write(Magic.bytes(" bumped="));
        VM.printHex(codeBumpBytes);
        board.Uart.write(Magic.bytes(" lateSweeps="));
        VM.printDec((int) VMGc.lateSweeps);
        board.Uart.write(Magic.bytes(" lateFreed="));
        VM.printHex(VMGc.lateFreed);
        board.Uart.putc(0x0A);
    }

    public static long codeBumpNoSpace;
    public static long dataBumpNoSpace;
    /** Bump-path failures where the free list held ENOUGH bytes but no single block fit: fragmentation. */
    public static long codeBumpWrongShape;
    public static long dataBumpWrongShape;
    /** The same two, in BYTES. The arena's high-water is set by bytes, not by how many allocations took the
     *  bump path, so the counts alone cannot size the win: 287,329 events at 48 bytes and 287,329 events at
     *  8 KiB are the same count and two orders of magnitude apart in arena. `wrongShapeBytes` is the part a
     *  size-class or segregated-fit allocator could plausibly have served from the free list instead. */
    public static long codeNoSpaceBytes;
    public static long dataNoSpaceBytes;
    public static long codeWrongShapeBytes;
    public static long dataWrongShapeBytes;
    /** Totals seen by the most recent COMPLETE free-list scan, used to classify the failure that followed. */
    private static long scanFreeBytes;
    private static long scanFreeMax;
    private static long scanFreeMaxAddr;
    private static long scanFreeBlocks;

    /**
     * Adjacency sampling: at a large failure, would MERGING the largest free block with its free
     * neighbours have satisfied the request? The data heap coalesces adjacent dead blocks during the sweep
     * and never between collections, so a block 32 bytes short of the next request stays 32 bytes short
     * even when the block beside it is free too. This measures how often that is the whole story — and it
     * is the difference between a one-page fix (merge at free time) and building a compactor.
     *
     * <p>Sampled rather than exhaustive: the free list runs to tens of thousands of blocks and finding a
     * neighbour means scanning it, so this walks at most {@link #ADJ_HOPS} neighbours for at most
     * {@link #ADJ_MAX} failures.
     */
    private static final long ADJ_HOPS = 8L;
    private static final long ADJ_MAX = 32L;
    public static long adjSamples;
    public static long adjWouldFit;
    public static long adjMergedMax;
    public static long adjListLen;

    /**
     * Large-allocation failures, sampled at the moment they happen. The cumulative byte split says most of
     * the arena growth comes from a few thousand LARGE requests that found enough free bytes but no block
     * big enough — which is the one failure compaction fixes and size classes do not. Cumulative totals
     * cannot decide whether to build a compactor, though, because the data heap TRIMS its bump pointer
     * after each collection: re-bumping afterwards is expected and healthy, not waste.
     *
     * <p>So sample the state AT each large failure instead: the request, the free list's total and largest
     * block, how many blocks that total is spread across, and where the arena's top was. A failure with a
     * big free total, a small largest block, and a high top is compactable arena. A failure with a low top
     * is just a growing heap doing what it should.
     */
    // (the threshold is LARGE_REQ above -- the same 16 KiB line that routes an allocation to the large
    //  region now also decides what counts as a "large failure" worth sampling, which is what we want:
    //  the instrument and the mechanism should not be able to disagree about what "large" means)
    /** Ring of the last 8 large failures: {size, freeTotal, freeMax, top} each. */
    private static final long LARGE_RING = STATS + 256L;
    private static long largeRingN;
    public static long largeFailCount;
    public static long largeFailBytes;
    /** The single worst sample: the failure whose free list held the most unusable bytes. */
    public static long worstFreeTotal;
    public static long worstFreeMax;
    public static long worstSize;
    public static long worstTop;

    /** The size the largest free block would reach if merged with the free blocks that follow it. */
    private static long mergedSizeOf(long start, long len, long head)
    {
        long hops = 0;
        while (hops < ADJ_HOPS)
        {
            Address f = Address.fromLong(head);
            long grew = 0;
            while (!f.isZero())
            {
                if (f.EQ(Address.fromLong(start + len)))    // the block immediately after this run is free
                {
                    len = len + (f.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK);
                    grew = 1;
                    f = Address.zero();
                }
                else
                {
                    f = f.loadAddress();
                }
            }
            if (grew == 0)
            {
                return len;
            }
            hops += 1L;
        }
        return len;
    }

    /** Start a fresh adjacency sample set, so every batch gets its own budget. */
    public static void resetAdjSampling()
    {
        adjSamples = 0L;
        adjWouldFit = 0L;
        adjMergedMax = 0L;
    }

    /** Sample whether merging would have satisfied this request. */
    private static void noteAdjacency(long size, long head)
    {
        adjSamples = adjSamples + 1L;
        adjListLen = scanFreeBlocks;
        long merged = mergedSizeOf(scanFreeMaxAddr, scanFreeMax, head);
        if (merged > adjMergedMax)
        {
            adjMergedMax = merged;
        }
        if (merged >= size)
        {
            adjWouldFit = adjWouldFit + 1L;                 // one page of allocator, not a compactor
        }
    }

    /**
     * Record one large bump-path failure and its free-list state.
     *
     * <p>READS ZERO NOW, and that is the point. This sampler measured large requests failing to find a fit
     * in the SMALL heap — the 2,500 near-misses that motivated the large-object region. Core 0 no longer
     * routes such a request through that path at all, so the failure it samples cannot occur; a nonzero
     * count here would mean the region had been removed or bypassed. Kept as exactly that regression
     * detector, and because secondary cores (which have no large region) still take the path.
     */
    private static void noteLargeFail(long size, long top)
    {
        largeFailCount = largeFailCount + 1L;
        largeFailBytes = largeFailBytes + size;
        if (scanFreeBytes > worstFreeTotal)
        {
            worstFreeTotal = scanFreeBytes;
            worstFreeMax = scanFreeMax;
            worstSize = size;
            worstTop = top;
        }
        Address e = Address.fromLong(LARGE_RING + (largeRingN & 7L) * 32L);
        e.store(size);
        e.plus(8).store(scanFreeBytes);
        e.plus(16).store(scanFreeMax);
        e.plus(24).store(top);
        largeRingN = largeRingN + 1L;
    }

    /** Print the sampled large failures: the worst one, then the most recent few. */
    public static void printLargeFails()
    {
        board.Uart.write(Magic.bytes("  largeFail n="));
        VM.printDec((int) largeFailCount);
        board.Uart.write(Magic.bytes(" worst: req="));
        VM.printHex(worstSize);
        board.Uart.write(Magic.bytes(" free="));
        VM.printHex(worstFreeTotal);
        board.Uart.write(Magic.bytes(" max="));
        VM.printHex(worstFreeMax);
        board.Uart.write(Magic.bytes(" top="));
        VM.printHex(worstTop);
        board.Uart.putc(0x0A);
        // Would merging the largest free block with its free neighbours have satisfied the request? This is
        // the question that separates a one-page allocator fix from building a compactor.
        board.Uart.write(Magic.bytes("  adj samples="));
        VM.printDec((int) adjSamples);
        board.Uart.write(Magic.bytes(" wouldFitAfterMerge="));
        VM.printDec((int) adjWouldFit);
        board.Uart.write(Magic.bytes(" mergedMax="));
        VM.printHex(adjMergedMax);
        board.Uart.write(Magic.bytes(" listLen="));
        VM.printDec((int) adjListLen);
        board.Uart.putc(0x0A);
        long i = 0;
        while (i < 8L && i < largeRingN)
        {
            Address e = Address.fromLong(LARGE_RING + ((largeRingN - 1L - i) & 7L) * 32L);
            board.Uart.write(Magic.bytes("    req="));
            VM.printHex(e.loadLong());
            board.Uart.write(Magic.bytes(" free="));
            VM.printHex(e.plus(8).loadLong());
            board.Uart.write(Magic.bytes(" max="));
            VM.printHex(e.plus(16).loadLong());
            board.Uart.write(Magic.bytes(" top="));
            VM.printHex(e.plus(24).loadLong());
            board.Uart.putc(0x0A);
            i += 1L;
        }
    }

    /** Bucket a size by power of two: 0 = up to 16 B, 1 = up to 32, ... 15 = 256 KiB and above. */
    private static long bucketOf(long size)
    {
        long b = 0;
        long v = size >> 4;
        while (v != 0L && b < 15L)
        {
            b = b + 1L;
            v = v >> 1;
        }
        return b;
    }

    /** Count one request of {@code size} in the histogram at {@code base}. */
    private static void noteRequest(long base, long size)
    {
        Address slot = Address.fromLong(base + bucketOf(size) * 8L);
        slot.store(slot.loadLong() + 1L);
    }

    /** Classify a bump-path allocation against what the free list held when the scan failed. */
    private static void noteBumpCause(long size, int isCode)
    {
        if (scanFreeBytes >= size)
        {
            if (isCode != 0)
            {
                codeBumpWrongShape = codeBumpWrongShape + 1L;
                codeWrongShapeBytes = codeWrongShapeBytes + size;
            }
            else
            {
                dataBumpWrongShape = dataBumpWrongShape + 1L;
                dataWrongShapeBytes = dataWrongShapeBytes + size;
            }
        }
        else
        {
            if (isCode != 0)
            {
                codeBumpNoSpace = codeBumpNoSpace + 1L;
                codeNoSpaceBytes = codeNoSpaceBytes + size;
            }
            else
            {
                dataBumpNoSpace = dataBumpNoSpace + 1L;
                dataNoSpaceBytes = dataNoSpaceBytes + size;
            }
        }
    }

    /** Print a histogram's non-zero buckets as {@code <=16=N <=32=N ...}. */
    public static void printHist(long base)
    {
        long b = 0;
        while (b < 16L)
        {
            long n = Address.fromLong(base + b * 8L).loadLong();
            if (n != 0L)
            {
                board.Uart.putc(0x20);
                long label = 16L << (int) b;
                if (label >= 1024L)
                {
                    VM.printDec((int) (label >> 10));
                    board.Uart.putc(0x4B);          // ...K, so a bucket label stays short
                }
                else
                {
                    VM.printDec((int) label);
                }
                board.Uart.putc(0x3D);
                VM.printDec((int) n);
            }
            b += 1L;
        }
    }

    /** The code-request histogram base, for reporting. */
    public static long codeHist()
    {
        return STATS;
    }

    /** The data-request histogram base, for reporting. */
    public static long dataHist()
    {
        return STATS_DATA;
    }

    /** How many {@link #allocCode} calls were served from the free list, and how many had to grow the arena
     *  because nothing fit. A high bump count against a large free total is fragmentation, not demand. */
    public static long codeReuseCount;
    public static long codeBumpCount;
    // WHERE allocCode's time goes, as plain int counters rather than timers -- the lesson this project has
    // paid for twice. `place` measures 6.981ms against `emit`'s 3.875ms at batch 209 though BOTH run the
    // same compileMethod, so the difference is allocCode; these say which half of it.
    public static long codeAllocCalls;                  // allocCodeLocked entries
    public static long codeScanSteps;                   // takeFreeCode iterations -- walks ALL codeBlockN

    /**
     * An UPPER BOUND on the largest usable free code block. When a request exceeds it, NO free block can
     * satisfy it and the walk is skipped outright.
     *
     * <p>`takeFreeCode` walks all `codeBlockN` entries -- allocated ones included, testing the free bit --
     * and `codeBlockN` grows with every method compiled all boot, shrinking only when a sweep coalesces.
     * TWELFTH instance of this file's most common defect, and the worst by count: MEASURED at **29.4 MILLION
     * scan steps against 7k allocations, ~4,200 steps per call**, on a 190-blob suite. It is O(n^2) over a
     * closure -- every allocation walks every block allocated before it.
     *
     * <p>The counters also say WHICH calls pay it: **5k of the 7k found nothing and bumped**, and a bump
     * happens exactly when no free block is big enough -- i.e. when the largest free block is smaller than
     * the request. So every one of those 5k walked the list to the END to learn something this bound
     * answers in one compare.
     *
     * <p>A BOUND rather than the exact maximum, because only a bound can be maintained cheaply:
     * <ul>
     *   <li>A full scan that returns 0 has surveyed every entry, so `scanFreeMax` is then EXACT -- that is
     *       the one place it is tightened.</li>
     *   <li>A successful take only SHRINKS the free set: the block is consumed and any remainder is smaller
     *       than it was, so the old bound still bounds. No update, which is what keeps the fast path free.</li>
     *   <li>Freeing (the sweep) and coalescing can RAISE the maximum, so both reset it to UNKNOWN and the
     *       next allocation re-derives it by scanning once.</li>
     * </ul>
     * Starting at 0 is correct rather than merely safe: at boot there are no free blocks at all.
     *
     * <p>DELIBERATELY NOT the survey's {@code codeFreeMax}, which is a diagnostic recomputed on demand by a
     * separate walk. That field is exact when it is written and says nothing about when it was written;
     * this one is a bound whose validity rests on being invalidated at every site that frees. Sharing them
     * would make a change to the report a silent change to allocation.
     */
    private static long codeFitBound;
    private static final long CODE_FIT_UNKNOWN = 0x7FFFFFFFFFFFFFFFL;
    /** Bytes requested by the allocations that had to bump — what fragmentation actually cost in arena. */
    public static long codeBumpBytes;

    /** Free-list survey, recomputed on demand: how many free blocks, how many bytes they hold, and the
     *  largest single one. Free bytes far above the largest block means the space is there but unusable —
     *  the shape that a compactor (or coalescing) fixes and that a bigger arena does not. */
    public static long codeFreeBlocks;
    public static long codeFreeBytes;
    public static long codeFreeMax;
    /** Free blocks under 256 bytes: too small for most methods, so effectively lost until merged. */
    public static long codeFreeTiny;

    /** Walk the registry and fill the survey fields. Cheap — the registry is a flat array of pairs. */
    public static void surveyCodeFree()
    {
        codeFreeBlocks = 0L;
        codeFreeBytes = 0L;
        codeFreeMax = 0L;
        codeFreeTiny = 0L;
        long i = 0;
        while (i < codeBlockN)
        {
            long sz = Address.fromLong(CODE_BLOCKS + i * 16L + 8L).loadLong();
            if ((sz & CODE_FREE) != 0L)
            {
                long usable = sz & -8L;
                codeFreeBlocks = codeFreeBlocks + 1L;
                codeFreeBytes = codeFreeBytes + usable;
                if (usable > codeFreeMax)
                {
                    codeFreeMax = usable;
                }
                if (usable < 256L)
                {
                    codeFreeTiny = codeFreeTiny + 1L;
                }
            }
            i += 1;
        }
    }

    // ----- coalescing adjacent free code (compaction arc, increment 2) ----------------------------------
    /**
     * Address → registry-index map, rebuilt each coalescing pass. The code arena has no headers, so unlike
     * the data heap it cannot be walked block by block; and the registry is in ALLOCATION order, with each
     * split appending its remainder at the end, so it is not in address order either. This map supplies
     * what the data heap gets from its status words: given the address a block starts at, which entry
     * describes it. 131,072 slots of 8 bytes, open-addressed — twice the registry's own capacity, so the
     * table never runs above half full.
     */
    private static final long CODE_INDEX = 0x0364_0000L;
    private static final long CODE_INDEX_SLOTS = 131072L;

    /** Free blocks merged into a neighbour by the last pass, and the bytes they carried. */
    public static long codeMergedBlocks;
    public static long codeMergedBytes;

    /** Scatter every live registry entry into {@link #CODE_INDEX}, keyed by its start address. */
    /** True once {@link #CODE_INDEX} has been fully built: before that its slots are unzeroed scratch. */
    private static boolean codeIndexLive;

    /** {@link #lookupCodeBlock}, refusing a slot value that does not name a current entry (no wild read). */
    private static long lookupCodeBlockChecked(Address addr)
    {
        long h = codeSlotOf(addr.toLong());
        long v = Address.fromLong(CODE_INDEX + h * 8L).loadLong();
        long probes = 0L;
        while (v != 0L && probes < CODE_INDEX_SLOTS)
        {
            if (v - 1L < codeBlockN && Address.fromLong(CODE_BLOCKS + (v - 1L) * 16L).loadAddress().EQ(addr))
            {
                return v - 1L;
            }
            h = (h + 1L) & (CODE_INDEX_SLOTS - 1L);
            v = Address.fromLong(CODE_INDEX + h * 8L).loadLong();
            probes += 1L;
        }
        return -1L;
    }

    /** Add entry {@code i} (starting at {@code start}) to the live map. */
    private static void indexOneCodeBlock(long start, long i)
    {
        long h = codeSlotOf(start);
        long probes = 0L;
        while (Address.fromLong(CODE_INDEX + h * 8L).loadLong() != 0L && probes < CODE_INDEX_SLOTS)
        {
            h = (h + 1L) & (CODE_INDEX_SLOTS - 1L);
            probes += 1L;
        }
        if (probes < CODE_INDEX_SLOTS)
        {
            Address.fromLong(CODE_INDEX + h * 8L).store(i + 1L);
        }
    }

    private static void indexCodeBlocks()
    {
        Address z = Address.fromLong(CODE_INDEX);
        Address zEnd = Address.fromLong(CODE_INDEX + CODE_INDEX_SLOTS * 8L);
        while (z.LT(zEnd))
        {
            z.store(0L);
            z = z.plus(8);
        }
        long i = 0;
        while (i < codeBlockN)
        {
            long start = Address.fromLong(CODE_BLOCKS + i * 16L).loadLong();
            if (start != 0L)
            {
                long h = codeSlotOf(start);
                while (Address.fromLong(CODE_INDEX + h * 8L).loadLong() != 0L)   // linear probe; the table is half empty
                {
                    h = (h + 1L) & (CODE_INDEX_SLOTS - 1L);
                }
                Address.fromLong(CODE_INDEX + h * 8L).store(i + 1L);       // +1 so that 0 can mean "empty"
            }
            i += 1;
        }
        codeIndexLive = true;
    }

    /** Hash an 8-aligned code address to a starting slot. */
    private static long codeSlotOf(long addr)
    {
        long h = addr >> 3;
        h = h ^ (h >> 15);
        h = h * 0x9E3779B1L;                              // knuth multiplicative, then take the high bits
        return (h >> 13) & (CODE_INDEX_SLOTS - 1L);
    }

    /** The registry index of the block starting at {@code addr}, or -1 if the map has no such block. */
    private static long lookupCodeBlock(Address addr)
    {
        long h = codeSlotOf(addr.toLong());
        long v = Address.fromLong(CODE_INDEX + h * 8L).loadLong();
        while (v != 0L)
        {
            if (Address.fromLong(CODE_BLOCKS + (v - 1L) * 16L).loadAddress().EQ(addr))
            {
                return v - 1L;
            }
            h = (h + 1L) & (CODE_INDEX_SLOTS - 1L);
            v = Address.fromLong(CODE_INDEX + h * 8L).loadLong();
        }
        return -1L;
    }

    /** Rebuild the address->index map, so a caller can walk the arena in ADDRESS order (blocks tile it). */
    static void indexBlocksForWalk()
    {
        indexCodeBlocks();
    }

    /** Registry index of the block STARTING at {@code start}, or -1. Needs {@link #indexBlocksForWalk} first. */
    static long blockIndexAt(Address start)
    {
        return lookupCodeBlock(start);
    }

    /**
     * Merge runs of adjacent free code blocks into one, the code-arena counterpart of the data sweep's
     * run merging. Without it, {@link #takeFreeCode}'s splitting has no inverse: every reuse can divide a
     * block and nothing ever puts the pieces back, so the arena fills with crumbs — measured at 88% of free
     * blocks under 256 bytes, while the allocations that had to grow the arena averaged 6,878 bytes each.
     *
     * <p>Walks the arena in ADDRESS order via {@link #CODE_INDEX} (blocks tile it contiguously, so the next
     * block always starts where this one ends), accumulating consecutive free blocks. The first entry of a
     * run takes the whole run's size; the others are marked dead (start 0) and removed by
     * {@link #compactCodeRegistry}. If the walk ever meets an address the registry does not describe it
     * stops rather than guessing — the merges already made are each individually sound.
     */
    public static void coalesceCodeFree()
    {
        codeMergedBlocks = 0L;
        codeMergedBytes = 0L;
        if (codeBlockN == 0L)
        {
            return;
        }
        indexCodeBlocks();
        Address cursor = Address.fromLong(CODE_BASE);
        Address end = Address.fromLong(CODE_PTR_CELL).loadAddress();
        long runIdx = -1L;                                 // entry that will absorb the current free run
        while (cursor.LT(end))
        {
            long i = lookupCodeBlock(cursor);
            if (i < 0L)
            {
                board.Uart.write(Magic.bytes("code coalesce: unmapped block\n"));
                runIdx = -1L;                              // an unknown block ends any run in progress
                break;
            }
            long sz = Address.fromLong(CODE_BLOCKS + i * 16L + 8L).loadLong();
            long usable = sz & -8L;
            if ((sz & CODE_FREE) != 0L && runIdx >= 0L)
            {
                mergeInto(runIdx, i, usable);              // adjacent free: fold this block into the run
            }
            else if ((sz & CODE_FREE) != 0L)
            {
                runIdx = i;                                // a free block starts a run
            }
            else
            {
                runIdx = -1L;                              // a live method ends it
            }
            cursor = cursor.plus(usable);
        }
        compactCodeRegistry();
        codeAllocSinceSweep = 0L;                      // the sweep+merge just ran: the clock restarts here
    }

    /** Fold block {@code i} of {@code usable} bytes into the run headed by {@code head}, and kill its entry. */
    private static void mergeInto(long head, long i, long usable)
    {
        Address e = Address.fromLong(CODE_BLOCKS + head * 16L);
        e.plus(8).store(((e.plus(8).loadLong() & ObjectModel.STATUS_SIZE_MASK) + usable) | CODE_FREE);
        codeFitBound = CODE_FIT_UNKNOWN;               // coalescing makes a BIGGER free block than either
        Address dead = Address.fromLong(CODE_BLOCKS + i * 16L);
        dead.store(0L);                                    // dead entry: compaction drops it
        dead.plus(8).store(0L);
        codeMergedBlocks = codeMergedBlocks + 1L;
        codeMergedBytes = codeMergedBytes + usable;
    }

    /** Drop the entries killed by merging, preserving the order of the rest. */
    private static void compactCodeRegistry()
    {
        long dst = 0;
        long src = 0;
        while (src < codeBlockN)
        {
            Address s = Address.fromLong(CODE_BLOCKS + src * 16L);
            long start = s.loadLong();
            if (start != 0L)
            {
                if (dst != src)
                {
                    Address d = Address.fromLong(CODE_BLOCKS + dst * 16L);
                    d.store(start);
                    d.plus(8).store(s.plus(8).loadLong());
                }
                dst += 1L;
            }
            src += 1L;
        }
        codeBlockN = dst;
        indexCodeBlocks();                              // entries moved: the start map is re-keyed to the new slots
    }

    /**
     * 1 if {@code addr} falls inside a code block the sweep has freed, 0 if it is inside a live one, -1 if
     * no block covers it. Lets a caller assert the invariant that matters after a code sweep: every address
     * something still dispatches through must lie in an allocated buffer.
     */
    public static int codeBlockFreeAt(Address addr)
    {
        long b = codeBlockIndexOf(addr);
        if (b < 0L)
        {
            return -1;
        }
        return (Address.fromLong(CODE_BLOCKS + b * 16L + 8L).loadLong() & CODE_FREE) != 0L ? 1 : 0;
    }

    /** Mark the registry entry for {@code start} free (the collector swept it). */
    public static void freeCodeBlock(long i)
    {
        Address e = Address.fromLong(CODE_BLOCKS + i * 16L);
        long sz = e.plus(8).loadLong();
        e.plus(8).store(sz | CODE_FREE);
        codeFitBound = CODE_FIT_UNKNOWN;               // freeing can RAISE the maximum: re-derive on next alloc
        CodeEdges.pruneRange(e.loadLong(), e.loadLong() + (sz & -8L));   // edges FROM this block die here:
    }                                                                    //   the one moment the range is exact

    private static void noteCodeBlock(Address start, int size)
    {
        Address e = Address.fromLong(CODE_BLOCKS + codeBlockN * 16L);
        if (e.GE(Address.fromLong(CODE_BLOCKS_END)))
        {
            codeBlockOverflow = 1;
            return;
        }
        e.store(start);
        e.plus(8).store((long) size);
        codeBlockN += 1;
        if (codeIndexLive)
        {
            indexOneCodeBlock(start.toLong(), codeBlockN - 1L);    // keep the start map current for codeBlockIndexFast
        }
    }

    /**
     * Make freshly-written code in {@code [start,end)} visible to instruction fetch:
     * clean each data-cache line to the point of unification, then invalidate the whole
     * instruction cache. Required before executing JIT'd code on real hardware — the Pi 4
     * boots with the caches enabled, so a bare {@code dsb;isb} leaves stale I-cache lines
     * over the just-written buffer and the CPU fetches garbage. QEMU models no I-cache, so
     * this is a no-op-shaped sequence there. (PLAN.md §D; M5.5c JIT publish.)
     */
    public static void publishCode(Address start, Address end)
    {
        // Both maintenance ops are BY VIRTUAL ADDRESS, which is what makes them broadcast to the whole
        // Inner Shareable domain -- i.e. to the other three cores. This used to end in IC IALLU, which is
        // local to the calling PE: fine while only core 0 ever ran JIT'd code, fatal the moment another core
        // executes a method core 0 compiled. The code arena REUSES swept buffers, so the other core's
        // I-cache genuinely holds stale (or zeroed) lines for that exact address, and it faults with
        // ESR EC=0 -- an undefined instruction -- at the entry of a method that looks perfectly good in
        // memory. Found on the first Pi boot that scheduled guest threads across all four cores.
        publishClean(start, end);
        publishMid();
        publishInval(start, end);
        publishEnd();
    }

    // ----- the same publish, SPLIT, for a set of scattered words rather than one range ---------------
    //
    // patchRelocsFrom rewrites one instruction per call site and two per static site, then has to make those
    // words visible. Publishing the WHOLE arena to cover a few thousand scattered words is the
    // O(everything-allocated) shape -- the arena grows all boot, so the cost grew with it while the number of
    // patched words did not. Doing a full publishCode PER SITE is the obvious alternative and is WRONG for a
    // different reason: the two DSBs and the ISB are the expensive part, and paying them per site is
    // thousands of full barriers where one pass needs two.
    //
    // So the ops are exposed without their barriers, and the caller runs the same discipline over a scattered
    // set: clean every line, ONE dsb, invalidate every line, ONE dsb + isb. Identical ordering to the range
    // version -- every clean reaches unified memory before any invalidate is issued -- just applied to the
    // lines that were actually written.

    /** Clean the D-cache lines covering {@code [start, end)} to PoU. NO barrier: see {@link #publishMid}. */
    public static void publishClean(Address start, Address end)
    {
        Address a = Address.fromLong(start.toLong() & ~63L);   // Cortex-A72 cache line = 64 bytes
        while (a.LT(end))
        {
            Magic.dcCVAU(a.toLong());          // clean the D-cache line to PoU (broadcast)
            a = a.plus(64);
        }
    }

    /** Drop the I-cache lines covering {@code [start, end)} on EVERY core. NO barrier. */
    public static void publishInval(Address start, Address end)
    {
        Address a = Address.fromLong(start.toLong() & ~63L);
        while (a.LT(end))
        {
            Magic.icIVAU(a.toLong());          // drop that line from EVERY core's I-cache
            a = a.plus(64);
        }
    }

    /** Between the clean pass and the invalidate pass: the cleans reach unified memory, everywhere. */
    public static void publishMid()
    {
        Magic.dsb();
    }

    /** After the invalidate pass: the invalidates complete, and this core refetches past here. */
    public static void publishEnd()
    {
        Magic.dsb();
        Magic.isb();                           // this core refetches past this point (others: their ERET)
    }

    /** Allocate {@code size} bytes: reuse a freed block if one fits, else bump; on core 0, an exhausted
     *  arena triggers a collection ({@link Magic#gc}) and one retry before halting out-of-memory. */
    public static Address alloc(int size)
    {
        if (AllocStub.addr != 0L && noCollect == 0 && AllocStub.enabled())
        {
            // The nursery stub first (AllocStub): what compiled code's `new` does inline. Image code -- the writer
            // has no stub to branch to, and its opt bodies are never recompiled -- reaches here for every object,
            // and allocAs's IRQ masking around the Java bump was 6.5% of Json's Pi profile (2026-12-06).
            long a = ((long) size + 7L) & -8L;
            if (a < (long) ObjectModel.HEADER_SIZE)
            {
                a = (long) ObjectModel.HEADER_SIZE;
            }
            if (a <= (long) AllocStub.MAX_FAST)
            {
                long p = Magic.call2(AllocStub.addr, a, 0L);
                if (p != 0L)
                {
                    return Address.fromLong(p);
                }
            }
        }
        return allocAs(size, YOUNG);
    }

    // ---- pretenuring (frames/GC arc S7-3) ----------------------------------------------------------------------
    // What a nursery must never hold, allocated "old" from birth: allocData blocks (Types, TIBs, statics, device
    // buffers -- metadata the VM stores into with raw writes, some of it shared with devices), and the objects
    // compiled code bakes as immediates -- Class mirrors and string literals (MetalSymbols.emitObject), which can
    // never move because no relocation record finds them. There is no nursery yet, so "old" lands in the same heap as
    // everything else; the census (gcgen=1) records the block as old from birth, and S7-4 sends everything else to
    // the nursery.
    //   LARGE objects (LARGE_REQ or more) are NOT pretenured, though the plan said so: measured (gcgen=1, FrameBench),
    // most large bytes are dead by their first collection, and pretenured they would be garbage only a full
    // collection reclaims. They must not be COPIED, which is a different thing from being old: S7-4 leaves them in
    // the large region and marks them in place, young until they survive a collection.

    /** An ordinary allocation: a nursery's, from S7-4. */
    static final int YOUNG = -1;
    /** Pretenured: an allocData block. */
    static final int OLD_DATA = 0;
    /** Pretenured by its allocation site ({@link #allocOld}, {@link #allocArrayOld}): baked into compiled code. */
    static final int OLD_SITE = 1;
    // Counts and bytes per reason, over the boot (VMStats). Every core adds without a lock: a lost add is a
    // statistics error only.
    public static long oldDataN;
    public static long oldDataBytes;
    public static long oldSiteN;
    public static long oldSiteBytes;

    /** Whether {@code a} lies where an OBJECT can: the managed heap (every core's region) or a nursery (S7-4a).
     *  A plausibility bound for reports and dispatch, not a block-base test. */
    public static boolean isObject(long a)
    {
        return a >= BASE && a < managedTop().toLong() || Nursery.contains(a);
    }

    /**
     * 1 = a minor collection's copies take {@link #allocInGc}'s fast path ({@code gcpromote=1}); OFF by default.
     * Measured on the Pi (S7-4c, FrameBench x3 per arm): it cut the longest minor pause 94-98 -> 82-84 ms, but it
     * bumps fresh arena where the general free list would have filled a hole, and fresh bumps feed the volume
     * trigger -- one more full collection per run (11 vs 10), full pauses 600 -> 701 ms, more than the minor
     * phases saved (790 -> 745 ms). The real cost is the general free list's first-fit walk; making that cheap
     * is the fix, not routing around it.
     */
    static int promoteFast = 0;

    // S7-4d probe: where a minor collection's copies find mature space (allocInGc, default path).
    static int lastPath;                                // 1 = exact-size list, 2 = general list, 3 = bump
    static long sizedProbes;                            // size classes looked at by takeSized, all callers
    static long promoProbes;
    static long logBirth;              // 2026-12-10 census: mature blocks logged at birth (nursery on)
    static long logBirthBytes;         // ... their bytes
    static long promoSized;
    static long promoGeneral;
    static long promoBump;
    static long promoWalked;                            // general-list blocks walked by copies

    /** 1 while a minor collection copies into the mature heap: an allocation that would collect returns zero. */
    static int noCollect;

    /**
     * The minor collection's copy: {@code size} bytes of mature heap, never collecting (zero when there is none).
     * The world is stopped and IRQs are masked.
     *
     * <p>A size-class list, then the bump pointer, and only then the general allocator. Through {@link
     * #allocLocked} alone, a copy whose class list was empty walked the WHOLE general free list first-fit: that
     * was 99% of a minor collection's drain, and its slowest pauses (frames/GC arc S7-4c). Copies are smaller than
     * {@link #LARGE_REQ} (a nursery never holds a large object).
     */
    static Address allocInGc(int size)
    {
        // THE PROMOTION BUFFER FIRST, inline: one compare and a bump, no further call (this runs once per copy, and the
        // VM's own code is Baseline-compiled -- each call level is a frame). Any core's arena may hold a copy.
        long want = ((long) size + 7L) & -8L;
        if (want < (long) ObjectModel.HEADER_SIZE)
        {
            want = (long) ObjectModel.HEADER_SIZE;
        }
        long rest = plabEnd - plabCur - want;
        if (rest >= 0L && want <= (long) PLAB_MAX_OBJ)
        {
            if (rest == 8L)
            {
                want = want + 8L;                          // never leave an 8-byte rest
            }
            long c = plabCur;
            plabCur = c + want;
            Address.fromLong(c + ObjectModel.STATUS_OFFSET).store(want);
            if (plabCur < plabEnd)
            {
                Address.fromLong(plabCur).store(0L);       // the rest: one unnamed block, so a walk crosses it
                Address.fromLong(plabCur + ObjectModel.STATUS_OFFSET).store(plabEnd - plabCur);
            }
            promoPlab = promoPlab + 1L;
            return Address.fromLong(c);
        }
        copyNoZero = 1;
        int own = (int) (Magic.readMPIDR() & 3L);
        Address got = allocInGcInner(size, own);
        int c = 0;
        while (got.isZero() && c < 4)
        {
            // THE COLLECTING CORE'S ARENA IS FULL: copy into another core's. A minor phase copies every nursery's
            // survivors into the arena of whichever core collects, and cores 1-3 never collect on volume -- only when
            // their arena runs out -- so a nursery that fills on a core sitting at that edge used to fail EVERY copy,
            // pinning each one until the 4096-entry pin list overflowed (AWFY Json via /run, Pi and virt: core 3's
            // arena full with 6.7 MB live in all three secondaries). The world is stopped, so the other cores' free
            // lists are safe to take from, and a secondary arena's block starts are rebuilt by walking at the next
            // collection, so a block may live in any arena -- one old generation, as in HotSpot, whoever promotes.
            if (c != own)
            {
                got = allocInGcInner(size, c);
                if (!got.isZero())
                {
                    promoOtherArena = promoOtherArena + 1L;
                }
            }
            c += 1;
        }
        copyNoZero = 0;
        return got;
    }

    /**
     * The free bytes a minor phase's copies could be given -- every core's exact-size lists, its general free list
     * and the room above its bump pointer, the four places {@link #allocInGc} looks -- counted only until
     * {@code need} is reached, so with room to spare the walk ends after a few blocks. World stopped, promotion
     * buffers retired. Bytes, not fit: a free run smaller than a copy is counted and cannot hold it.
     */
    static long oldFreeUpTo(long need)
    {
        long free = 0L;
        int core = 0;
        while (core < 4 && free < need)
        {
            free = free + oldFreeOf(core, need - free);
            core += 1;
        }
        return free;
    }

    /** Core {@code core}'s share of {@link #oldFreeUpTo}: its free bytes, the general list walked until {@code need}. */
    static long oldFreeOf(int core, long need)
    {
        long free = arenaLimit(core).toLong() - Address.fromLong(PTR_CELL + core * 8L).loadLong();
        if (free < 0L)
        {
            free = 0L;
        }
        free = free + Address.fromLong(SIZE_BYTES + core * 8L).loadLong();
        Address f = Address.fromLong(FREE_CELL + core * 8L).loadAddress();
        while (!f.isZero() && free < need)
        {
            free = free + (f.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK);
            f = f.loadAddress();
        }
        return free;
    }

    /** Copies a minor phase put in another core's arena because the collecting core's was full (/gc). */
    static long promoOtherArena;

    /**
     * 1 while {@link #allocInGc} runs: {@link #zeroPayload} skips the payload, because the caller ({@code
     * Nursery.forward}) overwrites every word of it up to the copied size at once and zeroes what lies past that
     * (a block handed out whole can be 8 bytes over). Zeroing first was half the cost of a copy's allocation.
     */
    static int copyNoZero;

    private static Address allocInGcInner(int size, int core)
    {
        int aligned = (size + 7) & -8;
        if (aligned < ObjectModel.HEADER_SIZE)
        {
            aligned = ObjectModel.HEADER_SIZE;
        }
        boolean own = core == (int) (Magic.readMPIDR() & 3L);
        if (promoteFast == 0)
        {
            // allocLocked's order -- a size class, the general list first-fit, then the bump pointer -- without its
            // per-request statistics (the size histogram, the bump-cause scan totals) and the per-path timers this
            // used to wrap it in: 136 K bumps at ~225 ns each on the Pi were mostly that (S7-4d''''). The general
            // list is still walked first, so copies fill its holes: skipping it (gcpromote=1) costs a full
            // collection per run (S7-4c). The volume trigger never fires here (noCollect), and the served/allocated
            // byte counts it reads are kept exactly as allocLocked keeps them.
            if (aligned <= SMALL_MAX)
            {
                long probes0 = sizedProbes;
                Address sized = takeSized(core, aligned);
                promoProbes = promoProbes + (sizedProbes - probes0);
                if (!sized.isZero())
                {
                    zeroPayload(sized, aligned);
                    if (core == 0)
                    {
                        servedSinceGc = servedSinceGc + (sized.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK);
                    }
                    promoSized = promoSized + 1L;
                    return sized;
                }
            }
            if (aligned <= PLAB_MAX_OBJ)
            {
                Address pb = plabTake(core, aligned);
                if (!pb.isZero())
                {
                    promoPlab = promoPlab + 1L;
                    return pb;
                }
            }
            Address f = takeFirstFit(core, aligned);
            promoWalked = promoWalked + scanFreeBlocks;
            if (!f.isZero())
            {
                promoGeneral = promoGeneral + 1L;
                return f;
            }
            Address bp = Address.fromLong(PTR_CELL + core * 8L);
            Address q = bp.loadAddress();
            if (q.plus(aligned).LE(arenaLimit(core)))
            {
                bp.store(q.plus(aligned));
                q.plus(ObjectModel.STATUS_OFFSET).store((long) aligned);   // record size for the GC
                zeroPayload(q, aligned);
                allocSinceGc = allocSinceGc + (long) aligned;
                if (core == 0)
                {
                    servedSinceGc = servedSinceGc + (long) aligned;
                }
                promoBump = promoBump + 1L;
                return q;
            }
            return own ? allocLocked(size) : Address.zero();   // the arena is full: zero (noCollect), the copy stays
        }
        if (aligned <= SMALL_MAX)
        {
            Address sized = takeSized(core, aligned);
            if (!sized.isZero())
            {
                zeroPayload(sized, aligned);
                if (core == 0)
                {
                    servedSinceGc = servedSinceGc + (sized.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK);
                }
                return sized;
            }
        }
        Address ptrCell = Address.fromLong(PTR_CELL + core * 8L);
        Address p = ptrCell.loadAddress();
        if (p.plus(aligned).LE(arenaLimit(core)))
        {
            ptrCell.store(p.plus(aligned));
            p.plus(ObjectModel.STATUS_OFFSET).store((long) aligned);
            zeroPayload(p, aligned);
            allocSinceGc = allocSinceGc + (long) aligned;
            if (core == 0)
            {
                servedSinceGc = servedSinceGc + (long) aligned;
            }
            return p;
        }
        return own ? allocLocked(size) : Address.zero();   // the arena is full: the free list, or zero
    }

    // ---- the promotion buffer (2026-12-05) ----------------------------------------------------------------------
    // A minor phase used to find space for each copy in the general free list, one first-fit unlink-split-relink per
    // object. MEASURED (AWFY Havlak on the Pi, 10 iterations, /gc): 27 M of 30 M copies came from that list, and the
    // copies' mature allocations summed 5.5 s of a 52 s run. Now a copy of at most PLAB_MAX_OBJ bytes is carved off
    // a buffer by bumping a pointer -- HotSpot's promotion-local allocation buffer -- inline at the top of
    // allocInGc, and only the buffer goes through the free list: the first block that holds the copy, whole
    // (plabTake), so copies still fill its holes in first fit's order.
    // The minor collector is one core with the world stopped, so there is one buffer and no lock.
    //   THE HEAP STAYS WALKABLE BY SIZE: every carve writes its block's size, and the untouched rest of the chunk is
    // kept as one block {TIB 0, size} (nothing names it, so it is garbage to a trace). retirePlab hands that rest
    // back to the free list when the minor phase's copying ends (Nursery.collect, after the drain), before any
    // sweep or walk needs it free. A carve never leaves an 8-byte rest: no {TIB, status} header fits it.

    /** Bytes bumped off the arena for a buffer when no free block holds the copy. */
    static final int PLAB_BYTES = 64 * 1024;
    /** The largest copy carved from a buffer; larger ones take first fit, as before. */
    static final int PLAB_MAX_OBJ = 4 * 1024;
    static long plabCur;                          // package: Nursery.forward bumps it inline
    static long plabEnd;
    static int plabCore;                          // package: Nursery lends a worker's buffer for a slow copy
    /** Copies carved from a promotion buffer, and buffers taken (/gc). */
    static long promoPlab;
    static long plabRefills;

    /** {@code aligned} bytes carved from the promotion buffer for core {@code core}'s arena, refilling it when
     *  short; zero when no chunk can be had (the caller falls back to first fit). */
    private static Address plabTake(int core, int aligned)
    {
        if (plabEnd != 0L && plabCore == core)
        {
            Address a = plabCarve(aligned);
            if (!a.isZero())
            {
                return a;
            }
        }
        // A new chunk first, and only then retire the old buffer: when this core's arena is full the copies go to
        // another core's (allocInGc), and a failed refill here must not throw away that core's live buffer.
        // The buffer is the first general-list block that holds this copy, taken WHOLE: copies then fill the list in
        // exactly first fit's order -- its holes, small and large -- only by bumping instead of an unlink, split and
        // relink per object. Only when no block fits is a PLAB_BYTES chunk bumped off the arena.
        long bytes = (long) PLAB_BYTES;
        Address chunk = takeFirstFit(core, aligned, false);   // copyNoZero: not zeroed
        promoWalked = promoWalked + scanFreeBlocks;
        if (!chunk.isZero())
        {
            bytes = chunk.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;   // the block's own size is its extent
        }
        else
        {
            Address bp = Address.fromLong(PTR_CELL + core * 8L);
            Address q = bp.loadAddress();
            if (q.plus(PLAB_BYTES).GT(arenaLimit(core)))
            {
                return Address.zero();
            }
            bp.store(q.plus(PLAB_BYTES));
            allocSinceGc = allocSinceGc + bytes;
            if (core == 0)
            {
                servedSinceGc = servedSinceGc + bytes;
            }
            chunk = q;
        }
        retirePlab();
        plabRefills = plabRefills + 1L;
        plabCore = core;
        plabCur = chunk.toLong();
        plabEnd = plabCur + bytes;
        return plabCarve(aligned);
    }

    private static Address plabCarve(int aligned)
    {
        long c = plabCur;
        long want = (long) aligned;
        long rest = plabEnd - c - want;
        if (rest < 0L)
        {
            return Address.zero();
        }
        if (rest == 8L)
        {
            want = want + 8L;                              // never leave an 8-byte rest
        }
        plabCur = c + want;
        Address p = Address.fromLong(c);
        p.plus(ObjectModel.STATUS_OFFSET).store(want);
        if (plabCur < plabEnd)
        {
            Address t = Address.fromLong(plabCur);
            t.store(0L);                                   // the rest: one unnamed block, so a walk crosses it
            t.plus(ObjectModel.STATUS_OFFSET).store(plabEnd - plabCur);
        }
        return p;
    }

    // ---- the tenured buffer (2026-12-07) --------------------------------------------------------------------------
    // A pretenured new (Nursery's census flags its Type) used to call allocOld: allocAs with IRQs masked, a first-fit
    // walk of the core's free list, a split, the birth log. MEASURED (AWFY Havlak on the Pi, gcpretenure=1): Havlak
    // 25.9 -> 30.3 s while the collector's own time FELL ~0.5 s -- ~8 M old allocations at ~500 ns each. Now each
    // core bumps a buffer in the mature heap, as it bumps its nursery gap: compiled code through AllocStub's tenured
    // entry, the miss here. The buffer is a free-list block taken whole (first fit, so it fills holes) or, failing
    // that, OLAB_BYTES bumped off the arena.
    //   WALKABLE: the space past cur is always one block {TIB 0, size}; the stub and olabCarve write the new rest's
    // header before they turn the old rest into "block + rest" with the block's status store. A refill hands the
    // old rest back to the free list; a full collection drops every buffer before it marks (dropOldBuffers), and
    // the sweep reclaims the rest as the garbage it is (nothing names it).

    static final int OLAB_BYTES = 32 * 1024;
    /** Buffers taken, and tenured news the buffer could not serve (they took allocAs), for /gc. */
    static long olabRefills;
    static long olabSlow;

    /** A pretenured {@code new} ({@link compiler.Symbols#HEAP_ALLOC_OLD}): {@code size} bytes from this core's
     *  tenured buffer, refilled when short, else {@link #allocAs}. */
    public static Address allocTenured(int size)
    {
        long a = ((long) size + 7L) & -8L;
        if (a < (long) ObjectModel.HEADER_SIZE)
        {
            a = (long) ObjectModel.HEADER_SIZE;
        }
        if (Nursery.on != 0 && noCollect == 0 && a <= (long) PLAB_MAX_OBJ)
        {
            long daif = Magic.readDaif();
            Magic.disableIrq();                        // the cells are per core: no switch or migration mid-carve
            int core = (int) (Magic.readMPIDR() & 3L);
            Address p = olabCarve(core, a);
            if (p.isZero() && olabRefill(core, a))
            {
                p = olabCarve(core, a);
            }
            if ((daif & 0x80L) == 0L)
            {
                Magic.enableIrq();
            }
            if (!p.isZero())
            {
                return p;
            }
        }
        olabSlow = olabSlow + 1L;
        return allocAs(size, OLD_SITE);
    }

    /** {@code a} bytes from core {@code core}'s tenured buffer, the stub's sequence in Java; zero when fewer than
     *  {@code a} + a header remain. IRQs masked. */
    private static Address olabCarve(int core, long a)
    {
        Address cell = Address.fromLong(OLD_CELLS + (long) core * 16L);
        long c = cell.loadLong();
        long lim = cell.plus(8).loadLong();
        long end = c + a;
        if (lim == 0L || end + (long) ObjectModel.HEADER_SIZE > lim)
        {
            return Address.zero();
        }
        Address.fromLong(end).plus(ObjectModel.TIB_OFFSET).store(0L);
        Address.fromLong(end).plus(ObjectModel.STATUS_OFFSET).store(lim - end);
        long q = c + (long) ObjectModel.HEADER_SIZE;
        while (q < end)
        {
            Address.fromLong(q).store(0L);
            q = q + 8L;
        }
        Address.fromLong(c).plus(ObjectModel.STATUS_OFFSET).store(a);
        cell.store(end);
        return Address.fromLong(c);
    }

    /** A new tenured buffer for core {@code core} that holds {@code a} bytes and a rest; the old one's rest goes
     *  back to the free list. False -- the caller takes allocAs -- when the volume trigger is due (allocLocked
     *  collects) or the arena is full. IRQs masked. */
    private static boolean olabRefill(int core, long a)
    {
        if (core == 0 && volumeTrigger())
        {
            return false;
        }
        long need = a + (long) ObjectModel.HEADER_SIZE;
        Address chunk = takeFirstFit(core, (int) need, false);
        long bytes;
        if (!chunk.isZero())
        {
            bytes = chunk.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;   // whole: the block's own size
        }
        else
        {
            bytes = (long) OLAB_BYTES;
            Address bp = Address.fromLong(PTR_CELL + core * 8L);
            Address q = bp.loadAddress();
            if (q.plus(OLAB_BYTES).GT(arenaLimit(core)))
            {
                return false;
            }
            bp.store(q.plus(OLAB_BYTES));
            allocSinceGc = allocSinceGc + bytes;
            if (core == 0)
            {
                servedSinceGc = servedSinceGc + bytes;
            }
            chunk = q;
        }
        Address cell = Address.fromLong(OLD_CELLS + (long) core * 16L);
        long c = cell.loadLong();
        long lim = cell.plus(8).loadLong();
        if (lim != 0L && lim > c)
        {
            addFreeTo(core, Address.fromLong(c), lim - c);   // the old rest: at least a header, by the carve rule
        }
        chunk.plus(ObjectModel.TIB_OFFSET).store(0L);          // a free block's first word was its list link
        chunk.plus(ObjectModel.STATUS_OFFSET).store(bytes);
        cell.plus(8).store(chunk.toLong() + bytes);
        cell.store(chunk);
        olabRefills = olabRefills + 1L;
        return true;
    }

    /** Every core's tenured buffer dropped (a full collection, world stopped, before it marks): each rest is an
     *  unnamed block the sweep reclaims, and the next tenured new refills. */
    static void dropOldBuffers()
    {
        int c = 0;
        while (c < 4)
        {
            Address.fromLong(OLD_CELLS + (long) c * 16L).store(0L);
            Address.fromLong(OLD_CELLS + (long) c * 16L + 8L).store(0L);
            c += 1;
        }
    }

    /** Hand the promotion buffer's unused rest back to its arena's free list (end of a minor phase's copying). */
    static void retirePlab()
    {
        if (plabEnd == 0L)
        {
            return;
        }
        long rest = plabEnd - plabCur;
        if (rest > 0L)
        {
            addFreeTo(plabCore, Address.fromLong(plabCur), rest);
            if (plabCore == 0)
            {
                servedSinceGc = servedSinceGc - rest;
            }
        }
        plabEnd = 0L;
        plabCur = 0L;
    }

    /**
     * First fit in core {@code core}'s general free list: unlink the first block of at least {@code aligned} bytes,
     * zero it ({@link #zeroPayload}), split off the remainder, and count it served. Zero when none fits. Leaves the
     * walk's totals in {@code scanFree*} for the bump-cause statistics.
     */
    private static Address takeFirstFit(int core, int aligned)
    {
        return takeFirstFit(core, aligned, true);
    }

    /** {@link #takeFirstFit(int, int)}; with {@code split} false the block is handed out whole, its size word
     *  without the free flag (a promotion buffer: {@link #plabTake}). */
    private static Address takeFirstFit(int core, int aligned, boolean split)
    {
        Address freeCell = Address.fromLong(FREE_CELL + core * 8L);
        Address prev = Address.zero();
        Address f = freeCell.loadAddress();
        scanFreeBytes = 0L;
        scanFreeMax = 0L;
        scanFreeBlocks = 0L;
        while (!f.isZero())                                 // first fit in this core's free list
        {
            long fsize = f.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;   // without FREE_FLAG
            scanFreeBytes = scanFreeBytes + fsize;
            scanFreeBlocks = scanFreeBlocks + 1L;
            if (fsize > scanFreeMax)
            {
                scanFreeMax = fsize;
                scanFreeMaxAddr = f.toLong();
            }
            if (fsize >= aligned)
            {
                Address next = f.loadAddress();
                if (prev.isZero())
                {
                    freeCell.store(next);
                }
                else
                {
                    prev.store(next);
                }
                zeroPayload(f, aligned);                    // Java requires 0/default fields+elements
                // SPLIT the remainder off rather than handing back the whole block. Without this a
                // 64 KiB free block servicing a 32-byte cons cell stays 64 KiB, and the arena's usable
                // capacity collapses to "one allocation per freed block" -- invisible while the loader
                // rewound the heap every batch (the free list was discarded and allocation was
                // essentially pure bump), fatal the moment reclamation is by reachability. The remainder
                // must itself be a legal block: at least a {TIB, status} header, so its status word lies
                // inside its own extent.
                long rest = fsize - (long) aligned;
                if (!split)
                {
                    f.plus(ObjectModel.STATUS_OFFSET).store(fsize);                // whole, and no longer free
                }
                else if (rest >= (long) ObjectModel.HEADER_SIZE)
                {
                    f.plus(ObjectModel.STATUS_OFFSET).store((long) aligned);       // this block's size
                    addFreeTo(core, f.plus(aligned), rest);                        // ... and the rest
                }
                if (core == 0)
                {
                    servedSinceGc = servedSinceGc + (f.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK);
                }
                return f;
            }
            prev = f;
            f = f.loadAddress();
        }
        return Address.zero();
    }

    /** Allocate {@code size} bytes straight into the mature heap: an object compiled code will name as an immediate. */
    public static Address allocOld(int size)
    {
        return allocAs(size, OLD_SITE);
    }

    /** Record block {@code p}, just allocated, as pretenured for {@code reason}. IRQs masked (alloc's caller). */
    private static void tenured(Address p, int reason)
    {
        long size = p.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;
        if (reason == OLD_DATA)
        {
            oldDataN = oldDataN + 1L;
            oldDataBytes = oldDataBytes + size;
        }
        else
        {
            oldSiteN = oldSiteN + 1L;
            oldSiteBytes = oldSiteBytes + size;
        }
        if (GenCensus.on != 0)
        {
            GenCensus.born(p.toLong());                // old from birth: never young to the census
        }
    }

    private static Address allocAs(int size, int reason)
    {
        // The free-list unlink and the bump-pointer load..store below MUST NOT be preempted: the timer
        // scheduler switches tasks on this core, and a task switched in mid-alloc allocates the SAME
        // address (a lost bump) — overlapping objects and size-walk holes that break the GC's heap scan.
        // Save/restore the I-bit so a caller that already masked (e.g. the collector) stays masked.
        long daif = Magic.readDaif();
        Magic.disableIrq();
        Address p = Address.zero();
        if (reason == YOUNG && Nursery.on != 0 && (long) size < LARGE_REQ && noCollect == 0)
        {
            p = Nursery.alloc(size);                   // S7-4: young objects in this core's nursery
        }
        if (p.isZero())
        {
            p = allocLocked(size);
        }
        if (p.isZero() && noCollect == 0)
        {
            if ((daif & 0x80L) == 0L)                      // out of memory: as the caller had interrupts, then throw
            {
                Magic.enableIrq();
            }
            throw outOfMemory((long) size);
        }
        if (reason != YOUNG)
        {
            tenured(p, reason);
        }
        if (Nursery.on != 0 && !Nursery.contains(p.toLong()))
        {
            // A MATURE block handed out while the nursery is on -- pretenured, large, or a young request the
            // nursery could not serve -- is logged at birth. Code that fills a fresh object with raw stores, on
            // the assumption that it is young, skips the barrier: a lambda's captures (Baseline.lowerLambda), a
            // proxy instance, VM natives. Without this the old block names young objects unlogged, and the
            // minor collection leaves its references stale (S7-4c, a VERIFY report). The first minor phase that
            // finds it names nothing young clears the bit.
            WriteBarrier.log(p.toLong());
            logBirth = logBirth + 1L;
            logBirthBytes = logBirthBytes + (long) size;
        }
        if ((daif & 0x80L) == 0L)
        {
            Magic.enableIrq();
        }
        return p;
    }

    private static Address allocLocked(int size)
    {
        int aligned = (size + 7) & -8;
        if (aligned < ObjectModel.HEADER_SIZE)
        {
            // Never carve a block smaller than the {TIB, status} header: an 8-byte block's status word
            // (at +8) lies OUTSIDE its own extent, so the NEXT allocation starts at +8 and its header
            // zeroing clobbers this block's status to 0 -- which breaks the GC's walk-by-size heap scan
            // (it stops at the first size-0 status and sweeps nothing beyond).
            aligned = ObjectModel.HEADER_SIZE;
        }
        noteRequest(STATS_DATA, (long) aligned);            // the object-size distribution, for size classes
        int core = (int) (Magic.readMPIDR() & 3L);          // this core's arena (low 2 bits of MPIDR)
        boolean collected = false;                          // a full collection this call asked for has ended
        if (core == 0 && (long) aligned >= LARGE_REQ)
        {
            Address big = allocLarge((long) aligned);
            if (!big.isZero() || noCollect != 0)
            {
                return big;
            }
            VMGc.gcWhy[core] = VMGc.WHY_LARGE_FULL;
            VMGc.fullWhyBytes = (long) aligned;
            gcPressure += 1;                                // an allocation-pressure collection like any
            long largeBefore = VMGc.collections;            //   other: count it, or the churn demo reports
            Magic.gc();                                     //   "collections=0" while collecting elevenfold
            collected = VMGc.collections != largeBefore;
            big = allocLarge((long) aligned);
            if (!big.isZero())
            {
                return big;
            }
            // No block of the large region fits, after a collection: it does not move its objects, so free
            // space in pieces is no use to a request larger than the largest piece. The request goes to the
            // small arena below instead, which takes a block of any size (cores 1-3 have no large region and
            // allocate every large object that way). It used to halt here with "large region OOM".
            largeOverflow = largeOverflow + 1L;
            largeOverflowBytes = largeOverflowBytes + (long) aligned;
            if (largeLog != 0)
            {
                board.Uart.write(Magic.bytes("large region full\n"));
                largeReport((long) aligned);
            }
        }
        Address freeCell = Address.fromLong(FREE_CELL + core * 8L);
        Address ptrCell = Address.fromLong(PTR_CELL + core * 8L);
        int attempt = 0;
        while (attempt < 4)
        {
            if (core == 0 && noCollect == 0 && volumeTrigger())   // collect on VOLUME, not on running out: the
            {                                               //   ratchet exists because nothing asks for a
                allocSinceGc = 0L;                          //   collection until the arena is exhausted.
                VMGc.gcWhy[core] = VMGc.WHY_VOLUME;
                gcPressure += 1;                            // BEFORE serving, never after: a block handed
                Magic.gc();                                 //   out and then collected in the same call is
            }                                               //   live only in a register the sweep may not
            Address prev = Address.zero();                  //   scan -- the caller would get freed memory

            if (aligned <= SMALL_MAX)
            {
                Address sized = takeSized(core, aligned);
                if (!sized.isZero())
                {
                    lastPath = 1;
                    lastFromFreeList = 1;
                    zeroPayload(sized, aligned);
                    if (core == 0)
                    {
                        servedSinceGc = servedSinceGc + (sized.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK);
                    }
                    return sized;
                }
            }
            Address f = takeFirstFit(core, aligned);
            if (!f.isZero())
            {
                lastPath = 2;
                lastFromFreeList = 1;
                return f;                                   // status holds the size actually handed out
            }
            scanFreeBytes = scanFreeBytes + Address.fromLong(SIZE_BYTES + core * 8L).loadLong();   // the general
            Address p = ptrCell.loadAddress();                                     //   list was walked; the sized
            if (p.plus(aligned).LE(arenaLimit(core)))           //   lists are counted
            {
                noteBumpCause((long) aligned, 0);            // shortage, or space of the wrong shape?
                if ((long) aligned >= LARGE_REQ)             // and if it was large, snapshot the moment: the
                {                                            //   cumulative totals cannot separate healthy
                    noteLargeFail((long) aligned, p.toLong());   //   re-bumping after a trim from real waste
                    if (scanFreeBytes >= (long) aligned && adjSamples < ADJ_MAX)
                    {
                        noteAdjacency((long) aligned, freeCell.loadLong());
                    }
                }
                ptrCell.store(p.plus(aligned));
                p.plus(ObjectModel.STATUS_OFFSET).store((long) aligned);   // record size for the GC
                lastFromFreeList = 0;
                zeroPayload(p, aligned);
                allocSinceGc = allocSinceGc + (long) aligned;
                if (core == 0)
                {
                    servedSinceGc = servedSinceGc + (long) aligned;
                }
                return p;
            }
            // ARENA FULL, on any core: every arena is collected since frames/GC arc S5a, so a secondary collects
            // too instead of halting. Collect; if that found another core collecting (it returns at once), wait for
            // that collection and retry; then collect once more before giving up.
            prev = Address.zero();                          // a free-list block, dead from here on: not a root
            if (noCollect != 0)
            {
                return Address.zero();                      // a minor collection's copy: the object stays put
            }
            if (collected)
            {
                // A full collection this call asked for has ended and the request still does not fit: another
                // would trace the same heap and free nothing. It used to run up to three here, interrupts masked
                // throughout -- seconds on a full 576 MB heap (MEASURED 2026-12-24, OomProbe beside three other
                // QEMUs: `IRQ SILENT ... 3929ms`, `SCHED GAP ... 3676ms`).
                return Address.zero();
            }
            if (attempt == 1)
            {
                waitForCollection();
            }
            else
            {
                VMGc.gcWhy[core] = VMGc.WHY_ARENA_FULL + core;
                VMGc.fullWhyBytes = (long) aligned;
                gcPressure += 1;                            // arena full: collect (Magic.gc spills x19..x28 so
                long before = VMGc.collections;             //   callee-saved refs are on the scannable stack)
                Magic.gc();
                collected = VMGc.collections != before;     // not when another core was collecting: that returns at once
            }
            attempt += 1;
        }
        return Address.zero();                              // out of memory after the collections: allocAs throws
    }

    /** {@code java.lang.OutOfMemoryError}s thrown by {@link #outOfMemory}, and how many of them were the spare. */
    public static long oomThrown;
    public static long oomSpareThrown;
    /**
     * An {@code OutOfMemoryError} made while there was room, for a failure that leaves none to make one in
     * (HotSpot keeps such preallocated errors too). Made by {@code Loader.pullSupportClasses}; a static, so a root.
     */
    static OutOfMemoryError oomSpare;
    /** A failed request below this is a heap with no room left: the spare is thrown, nothing is allocated. */
    static final long OOM_FRESH_MIN = 4096L;

    /** Make the spare error (again after a loader reset: the class may be a new one). */
    static void makeOomSpare()
    {
        oomSpare = (OutOfMemoryError) Magic.fromAddr(RuntimeEntrypoints.newExcWithMessage(
                Magic.bytes("java/lang/OutOfMemoryError"), Magic.bytes("Java heap space")));
    }

    /**
     * The error for a request of {@code bytes} that the heap could not serve after collecting; it used to print
     * {@code heap OOM} and halt, on cores 1-3 with whatever lock the task held. Called with interrupts as the
     * allocation's caller had them. A large request can fail with plenty of room for small objects, so that case
     * gets a fresh error; a small one means the heap is full, and making an error would fail the same way and
     * come back here, so it gets the spare. The line on the console says which, and what was asked.
     */
    static OutOfMemoryError outOfMemory(long bytes)
    {
        boolean fresh = bytes >= OOM_FRESH_MIN || oomSpare == null;
        oomThrown = oomThrown + 1L;
        board.Uart.write(Magic.bytes("OutOfMemoryError: request "));
        VM.printDec((int) (bytes >> 10));
        board.Uart.write(Magic.bytes(" KB on core "));
        VM.printDec((int) (Magic.readMPIDR() & 3L));
        board.Uart.write(Magic.bytes(fresh ? "\n" : " (the spare error)\n"));
        if (fresh)
        {
            return (OutOfMemoryError) Magic.fromAddr(RuntimeEntrypoints.newExcWithMessage(
                    Magic.bytes("java/lang/OutOfMemoryError"), Magic.bytes("Java heap space")));
        }
        oomSpareThrown = oomSpareThrown + 1L;
        return oomSpare;
    }

    /**
     * Wait out a collection another core is running. This core must PARK for it -- the collector stops the world
     * and waits for every other scheduling core -- and parking happens in the scheduler, so once the stop is
     * raised the wait yields (taskYield -> pickNext -> gcPark, which saves this task's context for the root scan).
     * Before then it spins: the collector raises the stop right after taking its lock. Bounded, so a lock that is
     * never released ends in the caller's OOM report rather than a silent hang.
     */
    private static void waitForCollection()
    {
        long deadline = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * 5L;
        while (VMGc.collecting() && Magic.readCNTPCT_EL0() < deadline)
        {
            if (VM.gcStop != 0)
            {
                VMScheduler.kernelYield();
            }
        }
    }

    /**
     * Status-word bit 2: the block is on a free list (frames/GC arc S6d-3). Bits 0 and 1 are the collector's marks;
     * every size reader masks with {@code -8}. A conservative probe refuses a block carrying it: a free block's first
     * word is its free-list link, and the precise trace would read that as a TIB and mark junk exactly -- without the
     * block-start bitmap to refuse it, a corrupting {@code +1} on an interior word. Set by {@link #addFreeTo} and
     * {@link #addFreeLarge}, cleared by {@link #zeroPayload} on every hand-out.
     */
    static final long FREE_FLAG = 4L;

    /**
     * Zero an allocation's payload (past the {TIB, status} header), so freshly-allocated
     * objects and arrays honour Java's default initialization. Real hardware RAM comes up
     * with garbage; without this, uninitialized-but-assumed-zero fields (e.g. a compiler's
     * counter) hold junk and code that ran on QEMU (whose RAM starts zeroed) hangs on metal.
     */
    private static void zeroPayload(Address base, int aligned)
    {
        if (copyNoZero != 0)
        {
            base.plus(ObjectModel.TIB_OFFSET).store(0L);
            Address cst = base.plus(ObjectModel.STATUS_OFFSET);
            cst.store(cst.loadLong() & ~FREE_FLAG);
            return;                                         // a minor collection's copy: see copyNoZero
        }
        base.plus(ObjectModel.TIB_OFFSET).store(0L);        // Also zero offset 0 (the TIB slot). A RAW allocation
        // (TIB / itableDir / imap / a code buffer) that reads offset 0 before its caller sets it would otherwise get
        // garbage on a warm reboot (RAM isn't cleared on a guest-triggered reset) -> intermittent wild branches.
        // Offset 8 is STATUS (deterministically the block size, set by alloc), so it needs no zeroing -- only its
        // FREE_FLAG cleared, for a free-list block handed out whole.
        Address st = base.plus(ObjectModel.STATUS_OFFSET);
        st.store(st.loadLong() & ~FREE_FLAG);
        Address z = base.plus(ObjectModel.HEADER_SIZE);
        Address end = base.plus(aligned);
        while (z.LT(end))
        {
            z.store(0L);
            z = z.plus(8);
        }
    }

    /**
     * Allocate a RAW data buffer whose payload legally occupies its first words (on-metal Types, TIBs,
     * imaps, itable directories, statics blocks): the payload starts one {TIB, status} header past the
     * block base, so the header stays intact and the GC's walk-by-size heap scan stays sound — a raw
     * struct that stored e.g. {@code superType = 0} at +8 used to zero its own status word and stop the
     * sweep dead at that block. All references naturally hold the PAYLOAD address; {@code VM.markRange}
     * probes {@code w - 16} so a payload pointer marks its block, and the trace phase scans marked
     * blocks from +16 — exactly the payload — so refs inside these structs keep their targets alive.
     */
    public static DataReference allocData(int size)
    {
        long site = Magic.readLR();                      // first: the call below overwrites x30
        return dataBlock(size, 0L, site);
    }

    // ---- structs that HOLD POINTERS (frames/GC arc S6b-2): the header word names the layout, see
    // ObjectModel.LAYOUT_TAG. Each reads its own caller as the allocation site, so the heap shadow names the real one.

    /** A Type node ({@link ObjectModel#LAYOUT_TYPE}). */
    public static DataReference allocType()
    {
        long site = Magic.readLR();
        return dataBlock(ObjectModel.TYPE_SIZE, ObjectModel.layoutWord(ObjectModel.LAYOUT_TYPE, 0L), site);
    }

    /** A TIB of {@code bytes} ({@link ObjectModel#LAYOUT_TIB}): the Type, then code addresses. */
    public static DataReference allocTib(int bytes)
    {
        long site = Magic.readLR();
        return dataBlock(bytes, ObjectModel.layoutWord(ObjectModel.LAYOUT_TIB, 0L), site);
    }

    /** {@code bytes} of data references ({@link ObjectModel#LAYOUT_DATA_REFS}): an itable directory, a display. */
    public static DataReference allocDataRefs(int bytes)
    {
        long site = Magic.readLR();
        return dataBlock(bytes, ObjectModel.layoutWord(ObjectModel.LAYOUT_DATA_REFS, 0L), site);
    }

    /** {@code bytes} of code addresses ({@link ObjectModel#LAYOUT_CODE}): an itable, a lazy-compile cell. */
    public static DataReference allocCodeTable(int bytes)
    {
        long site = Magic.readLR();
        return dataBlock(bytes, ObjectModel.layoutWord(ObjectModel.LAYOUT_CODE, 0L), site);
    }

    /** A statics block of {@code slots} zeroed statics, its kind bitmaps empty ({@link ObjectModel#LAYOUT_STATICS}):
     *  the caller marks each reference slot with {@link #markStatic}. */
    public static DataReference allocStatics(int slots)
    {
        long site = Magic.readLR();
        return dataBlock(ObjectModel.staticsBlockSize(slots), ObjectModel.layoutWord(ObjectModel.LAYOUT_STATICS, (long) slots),
                         site);
    }

    /** Record that static slot {@code slot} of the {@code slots}-slot block {@code statics} holds an object reference
     *  ({@code kind} 1: the reference bitmap), a data reference (3: the data bitmap) or a code address (2: both, as in
     *  a Type's kinds); any other kind is raw and leaves the bitmaps alone. */
    public static void markStatic(DataReference statics, int slots, int slot, int kind)
    {
        if (kind != 1 && kind != 2 && kind != 3)
        {
            return;
        }
        int words = ObjectModel.staticsMapWords(slots);
        long bit = 1L << (slot & 63);
        if (kind != 3)
        {
            Address r = statics.toAddress().plus(((slots + 1) + (slot >> 6)) * 8L);
            r.store(r.loadLong() | bit);
        }
        if (kind != 1)
        {
            Address d = statics.toAddress().plus(((slots + 1) + words + (slot >> 6)) * 8L);
            d.store(d.loadLong() | bit);
        }
    }

    /** An allocData block of {@code size} payload bytes whose header word is {@code layout} (0: no pointers). */
    private static DataReference dataBlock(int size, long layout, long site)
    {
        Address q;
        long keep = 0L;                                 // trailing words that are not slack
        if (HeapShadow.sites != 0)
        {
            // gcheap=2: one word more, at the block's end, recording where the struct came from (HeapShadow).
            q = allocAs(size + ObjectModel.HEADER_SIZE + 8, OLD_DATA);
            q.plus((q.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK) - 8L).store(site);
            keep = 8L;
        }
        else
        {
            q = allocAs(size + ObjectModel.HEADER_SIZE, OLD_DATA);
        }
        // A first-fit block can be a word or so bigger than asked, and alloc zeroes only what was asked: the slack
        // keeps whatever the block held before. A layout is read to the BLOCK's end (PreciseTrace), so a stale word
        // there would be followed as a data reference -- found by gcverify=1 as an interior pointer in an itable
        // directory's trailing word (frames/GC arc S6d-3). Zero it.
        Address end = q.plus((q.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK) - keep);
        Address z = q.plus(((long) size + (long) ObjectModel.HEADER_SIZE + 7L) & -8L);
        while (z.LT(end))
        {
            z.store(0L);
            z = z.plus(8);
        }
        q.plus(ObjectModel.TIB_OFFSET).store(layout);
        return DataReference.fromAddress(q.plus(ObjectModel.HEADER_SIZE));
    }

    /**
     * Allocate an array of {@code length} elements of {@code elemSize} bytes.
     *
     * <p>THE LENGTH IS RE-CHECKED HERE, AND THE REASON IT IS NOT MERELY DEFENSIVE: the sign of the length is
     * what makes a bounds check mean anything. The length is stored as a sign-extended 64-bit word and
     * {@code Baseline.boundsCheck} compares it UNSIGNED (so a negative INDEX becomes a huge one and throws) --
     * so a length of {@code -1} reads back as {@code 0xFFFF_FFFF_FFFF_FFFF} and EVERY index is below it.
     * {@code new int[-1]} allocated 20 bytes and then accepted a load or store at any index at all.
     *
     * <p>{@code Baseline.negativeSizeCheck} throws the {@code NegativeArraySizeException} JVMS 6.5 requires,
     * but it is emitted ONLY by the metal JIT: {@code implicitChecks()} is false for the writer, so every
     * WRITER-BAKED {@code newarray} in {@code java/}, {@code jdk/}, {@code sun/} and {@code zip/} reaches this
     * method unchecked -- and the baked zip inflater takes its lengths from the archive. Reaching here is a VM
     * invariant violation rather than a program error (the JIT would have thrown first), so it HALTS by name
     * instead of corrupting the heap silently.
     *
     * <p>The size is computed in LONG arithmetic for the same reason, and it closes a second door into the
     * same hole: {@code ARRAY_BASE_OFFSET + length * elemSize} in int arithmetic OVERFLOWS for a large
     * positive length -- {@code new long[0x20000000]} wrapped to a 24-byte allocation carrying a length of
     * 2^29, which is the identical unbounded-access shape arrived at from the other end. A real JVM answers
     * that with OutOfMemoryError; {@code alloc} takes an int, so anything that will not fit is refused here.
     */
    public static Address allocArray(int length, int elemSize)
    {
        long site = Magic.readLR();                      // first: the calls below overwrite x30
        if (AllocStub.arrayAddr != 0L && noCollect == 0 && AllocStub.enabled())
        {
            // The array stub first (see alloc): x0 = the length, x1 = the element size; it declines a length that is
            // negative or too big for it, which arrayAs then reports or serves.
            long p = Magic.call2(AllocStub.arrayAddr, (long) length, (long) elemSize);
            if (p != 0L)
            {
                return Address.fromLong(p);
            }
        }
        return arrayAs(length, elemSize, site, YOUNG);
    }

    /** {@link #allocArray} straight into the mature heap (S7-3): the value array of a string literal. */
    public static Address allocArrayOld(int length, int elemSize)
    {
        long site = Magic.readLR();
        return arrayAs(length, elemSize, site, OLD_SITE);
    }

    private static Address arrayAs(int length, int elemSize, long site, int reason)
    {
        long bytes = (long) ObjectModel.ARRAY_BASE_OFFSET + (long) length * (long) elemSize;
        if (length >= 0 && bytes > (long) MAX_ARRAY_BYTES)
        {
            throw outOfMemory(bytes);                        // more than alloc can be asked for: HotSpot throws too
        }
        if (length < 0)
        {
            board.Uart.write(Magic.bytes("BAD ARRAY LENGTH len="));
            VM.printHex((long) length);
            board.Uart.write(Magic.bytes(" elemSize="));
            VM.printHex((long) elemSize);
            board.Uart.write(Magic.bytes(" bytes="));
            VM.printHex(bytes);
            board.Uart.write(Magic.bytes("\n  (a negative length is a BOUNDS-CHECK BYPASS -- the"));
            board.Uart.write(Magic.bytes(" length is compared unsigned. JIT-compiled code throws\n"));
            board.Uart.write(Magic.bytes("   NegativeArraySizeException before reaching here, so this"));
            board.Uart.write(Magic.bytes(" is a WRITER-BAKED newarray or a VM caller.)\n  allocated at "));
            StackTrace.printFrameAt(Address.fromLong(site - 4L));   // the allocating call: which method asked
            while (true)
            {
                Magic.wfe();
            }
        }
        Address p = allocAs((int) bytes + 8 * HeapShadow.sites, reason);   // gcheap=2: + a word for the site
        // The array's TIB slot holds its element size (1/2/4/8) — small, so it's distinguishable from an
        // object's TIB (a heap pointer), and it lets a generic System.arraycopy compute byte offsets. The
        // conservative GC never derefs this slot (it scans from +16), so a non-pointer here is safe.
        p.plus(ObjectModel.TIB_OFFSET).store((long) elemSize);
        p.plus(ObjectModel.ARRAY_LENGTH_OFFSET).store((long) length);
        if (HeapShadow.sites != 0)
        {
            p.plus((p.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK) - 8L).store(site);   // ... recorded
        }
        return p;
    }

    /** Reset core 0's free lists and the large region's (start of a sweep -- whichever core collects). */
    static void resetFreeList()
    {
        int core = 0;
        Address.fromLong(FREE_CELL + core * 8L).store(0L);
        clearSizeLists(core);
        Address.fromLong(LARGE_FREE_CELL).store(0L);   // the large sweep rebuilds this list too, and old
    }                                                  //   entries are re-walked as dead blocks anyway

    /** Empty core {@code core}'s free lists -- the general one and every exact-size one. */
    public static void clearCoreFreeLists(int core)
    {
        Address.fromLong(FREE_CELL + core * 8L).store(0L);
        clearSizeLists(core);
    }

    /** Empty core {@code core}'s exact-size lists and zero their byte total. */
    private static void clearSizeLists(int core)
    {
        Address h = Address.fromLong(SIZE_HEADS + (long) core * SIZE_CLASSES * 8L);
        int k = 0;
        while (k < SIZE_CLASSES)
        {
            h.plus(k * 8).store(0L);
            k += 1;
        }
        Address.fromLong(SIZE_BYTES + core * 8L).store(0L);
        Address.fromLong(SIZE_MASK + core * 16L).store(0L);
        Address.fromLong(SIZE_MASK + core * 16L + 8L).store(0L);
    }

    /**
     * A block for a request of {@code aligned} (at most {@link #SMALL_MAX}) bytes from core {@code core}'s
     * exact-size lists, or 0. Its own size first; failing that the smallest larger size held, split so the rest
     * goes back on the list its size names -- or handed out whole when the rest could not be a block (8 bytes
     * over), as the first-fit list did. The status word holds the size actually handed out.
     */
    private static Address takeSized(int core, int aligned)
    {
        Address heads = Address.fromLong(SIZE_HEADS + (long) core * SIZE_CLASSES * 8L);
        Address mask = Address.fromLong(SIZE_MASK + (long) core * 16L);
        int k = sizedClassAtLeast(mask, aligned >> 3);
        if (k < 0)
        {
            return Address.zero();
        }
        sizedProbes = sizedProbes + 1L;
        Address cell = heads.plus(k * 8);
        Address f = cell.loadAddress();
        long size = (long) k * 8L;
        Address next = f.loadAddress();
        cell.store(next);                                                 // pop
        if (next.isZero())
        {
            Address w = mask.plus((long) (k >> 6) * 8L);
            w.store(w.loadLong() & ~(1L << (k & 63)));                    // that list is empty now
        }
        Address bytes = Address.fromLong(SIZE_BYTES + core * 8L);
        bytes.store(bytes.loadLong() - size);
        long rest = size - (long) aligned;
        if (rest >= (long) ObjectModel.HEADER_SIZE)
        {
            f.plus(ObjectModel.STATUS_OFFSET).store((long) aligned);
            addFreeTo(core, f.plus(aligned), rest);
        }
        return f;
    }

    /** The smallest size class at or above {@code k} whose list is non-empty, by the core's {@link #SIZE_MASK}
     *  words at {@code mask}; -1 if none. */
    private static int sizedClassAtLeast(Address mask, int k)
    {
        if (k < 64)
        {
            long lo = mask.loadLong() & (-1L << k);
            if (lo != 0L)
            {
                return Nursery.lowBit(lo);
            }
        }
        if (k <= 64 && (mask.plus(8L).loadLong() & 1L) != 0L)
        {
            return 64;
        }
        return -1;
    }

    /** Add a reclaimed block to the current core's free list: its exact-size list when small, else the general one. */
    static void addFree(Address a, long size)
    {
        addFreeTo((int) (Magic.readMPIDR() & 3L), a, size);
    }

    /** Add a reclaimed block to core {@code core}'s free lists -- the sweep, run on whichever core collects. */
    static void addFreeTo(int core, Address a, long size)
    {
        Address freeCell = Address.fromLong(FREE_CELL + core * 8L);
        if (size >= (long) ObjectModel.HEADER_SIZE && size <= (long) SMALL_MAX && (size & 7L) == 0L)
        {
            freeCell = Address.fromLong(SIZE_HEADS + ((long) core * SIZE_CLASSES + (size >> 3)) * 8L);
            Address bytes = Address.fromLong(SIZE_BYTES + core * 8L);
            bytes.store(bytes.loadLong() + size);
            int k = (int) (size >> 3);
            Address w = Address.fromLong(SIZE_MASK + (long) core * 16L + (long) (k >> 6) * 8L);
            w.store(w.loadLong() | (1L << (k & 63)));
        }
        a.store(freeCell.loadAddress());                      // next
        a.plus(ObjectModel.STATUS_OFFSET).store(size | FREE_FLAG);   // size, and "on a free list"
        freeCell.store(a);
    }
}
