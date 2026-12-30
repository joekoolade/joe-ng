/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-09
 */
package vm;

import magic.Address;
import compiler.Baseline;
import compiler.Symbols;
import magic.Magic;
import net.Link;
import net.NetStats;
import objectmodel.ObjectModel;

/**
 * The VM's run-time counters for guest code: {@code jdk.internal.misc.MetalStats.fill0(group, long[])} lands in
 * {@link #fill}, which writes one group's counters into the array IN A FIXED ORDER and answers how many it wrote.
 * MetalStats names each position; the two lists are kept in the same order, group by group, and a group grows
 * only at its end so an older reader still reads its own columns right.
 *
 * <p>Every value is a word read, with no lock: a counter another core is bumping may read one increment stale,
 * and the columns of one group can come from slightly different instants. That is what a statistics page means.
 * Nothing here allocates.
 */
public final class VMStats
{
    private VMStats()
    {
    }

    static final int GROUP_MEMORY = 0;
    static final int GROUP_GC = 1;
    static final int GROUP_LOCKS = 2;
    static final int GROUP_THREADS = 3;
    static final int GROUP_NET = 4;
    /** The board profiler ({@link Prof}): in, {cmd, n} -- 1 start with n samples per core (0: the default), 0 stop,
     *  2 neither; out, {samples, dropped, per-core capacity, on}. */
    static final int GROUP_PROF = 5;
    /** Samples from index arr[0] on, {core, pc, lr, [sp]} each; the words written. */
    static final int GROUP_PROF_SAMPLES = 6;
    /** The JIT code map's text ({@link CodeMap#read}), from byte arr[0] on, 8 bytes to an element; the bytes
     *  written. */
    static final int GROUP_CODEMAP = 7;
    /** The JIT code arena's words: in, {lo}; out, the 8-byte words from lo on, as many as fit and none past
     *  {@link Heap#CODE_LIMIT} (lo outside [CODE_BASE, CODE_LIMIT) answers 0) -- to disassemble a body the code
     *  map names on the host. */
    static final int GROUP_CODE = 8;
    /** Group 100 + t: task t's row of the scheduler's table. */
    static final int GROUP_TASK = 100;

    // ----- counters kept here (each bumped where it happens) ----------------------------------------
    static long monEnters;          // monitorenter acquisitions the thin-lock fast path did not serve
    static long monContended;      // ... of which found the monitor held by another task and had to wait
    static long monInflated;       // thin locks moved to the monitor table (contention, wait(), recursion limit)
    static long ctxSwitches;        // scheduler picks that moved a core to a DIFFERENT task
    static long gcPauseTicks;       // CNTPCT ticks spent inside collections, stop-the-world wait included
    static long gcLastTicks;        // ... in the last collection
    static long gcMaxTicks;         // ... in the longest one
    static long gcSkipped;          // collections abandoned because the world would not stop

    /** One collection's pause, measured by {@code VMGc.gcCollect} from entry until the world restarts. */
    static void gcPause(long ticks)
    {
        gcPauseTicks = gcPauseTicks + ticks;
        gcLastTicks = ticks;
        if (ticks > gcMaxTicks)
        {
            gcMaxTicks = ticks;
        }
    }

    /** Ticks of the generic timer as microseconds. */
    private static long ticksToUs(long t)
    {
        long f = Magic.readCNTFRQ_EL0();
        return (t / f) * 1000000L + (t % f) * 1000000L / f;
    }

    /**
     * Write group {@code group}'s counters into the guest {@code long[]} at {@code arr}; answer how many, or -1
     * for an unknown group or a task id outside the table. Writes nothing past the array's length.
     */
    static long fill(long group, long arr)
    {
        if (arr == 0L)
        {
            return -1L;
        }
        long len = Address.fromLong(arr).plus(ObjectModel.ARRAY_LENGTH_OFFSET).loadLong();
        int g = (int) group;
        if (g == GROUP_MEMORY)
        {
            return memory(arr, len);
        }
        if (g == GROUP_GC)
        {
            return gc(arr, len);
        }
        if (g == GROUP_LOCKS)
        {
            return locks(arr, len);
        }
        if (g == GROUP_THREADS)
        {
            return threads(arr, len);
        }
        if (g == GROUP_NET)
        {
            return net(arr, len);
        }
        if (g == GROUP_PROF)
        {
            return prof(arr, len);
        }
        if (g == GROUP_PROF_SAMPLES)
        {
            return profSamples(arr, len);
        }
        if (g == GROUP_CODEMAP)
        {
            return codeMap(arr, len);
        }
        if (g == GROUP_CODE)
        {
            return code(arr, len);
        }
        if (g >= GROUP_TASK)
        {
            return task(g - GROUP_TASK, arr, len);
        }
        return -1L;
    }

    private static long get(long arr, long len, int i)
    {
        if ((long) i >= len)
        {
            return 0L;
        }
        return Address.fromLong(arr).plus(ObjectModel.ARRAY_BASE_OFFSET + (long) i * 8L).loadLong();
    }

    private static long prof(long arr, long len)
    {
        long cmd = get(arr, len, 0);
        if (cmd == 1L)
        {
            Prof.start(get(arr, len, 1));
        }
        else if (cmd == 0L)
        {
            Prof.stop();
        }
        int i = 0;
        i = put(arr, len, i, Prof.total());
        i = put(arr, len, i, Prof.dropped);
        i = put(arr, len, i, Prof.cap);
        i = put(arr, len, i, (long) Prof.on);
        int k = 0;
        while (k < 4 * Pmu.N)
        {
            i = put(arr, len, i, Pmu.sum == null ? 0L : Pmu.sum[k]);   // per core: cycles, instr, L1I, mispredicts, iTLB
            k += 1;
        }
        return (long) i;
    }

    private static long profSamples(long arr, long len)
    {
        long from = get(arr, len, 0);
        int o = 0;
        while ((long) (o + 4) <= len && Prof.read(from, arr, o))
        {
            from += 1L;
            o += 4;
        }
        return (long) o;
    }

    private static long codeMap(long arr, long len)
    {
        return CodeMap.read(get(arr, len, 0), arr, len * 8L);
    }

    private static long code(long arr, long len)
    {
        long lo = get(arr, len, 0) & ~7L;
        if (lo < Heap.CODE_BASE || lo >= Heap.CODE_LIMIT)
        {
            return 0L;
        }
        int i = 0;
        while ((long) i < len && lo + (long) i * 8L < Heap.CODE_LIMIT)
        {
            i = put(arr, len, i, Address.fromLong(lo + (long) i * 8L).loadLong());
        }
        return (long) i;
    }

    /** Store {@code v} at index {@code i} if the array has room; answer i + 1. */
    public static int put(long arr, long len, int i, long v)
    {
        if ((long) i < len)
        {
            Address.fromLong(arr).plus(ObjectModel.ARRAY_BASE_OFFSET + (long) i * 8L).store(v);
        }
        return i + 1;
    }

    private static long memory(long arr, long len)
    {
        int i = 0;
        i = put(arr, len, i, VMNatives.runtimeTotalMemory());               // heap reservation
        i = put(arr, len, i, VMNatives.runtimeFreeMemory());                // free (an upper bound on use)
        i = put(arr, len, i, VMGc.liveBytes);                              // live at the last collection
        i = put(arr, len, i, Heap.servedSinceGc);                          // allocated since it
        i = put(arr, len, i, Heap.LARGE_LIMIT - Heap.BASE);                // core 0's collected arena
        i = put(arr, len, i, VMGc.largeLive);                              // ... live in its large region
        i = put(arr, len, i, Heap.CODE_LIMIT - Heap.CODE_BASE);            // code arena size
        i = put(arr, len, i, Address.fromLong(Heap.CODE_PTR_CELL).loadLong() - Heap.CODE_BASE); // ... bump pointer now
        i = put(arr, len, i, VMGc.codeUsed);                               // ... in use at the last collection
        i = put(arr, len, i, peakCode());                                  // ... bump pointer's peak
        i = put(arr, len, i, ticksToUs(Magic.readCNTPCT_EL0()) / 1000L);   // uptime, ms
        return (long) i;
    }

    /**
     * The code arena's peak use in bytes. {@code Heap.codePeak} is the bump pointer's highest ADDRESS (0 until
     * the arena first grows), not a size, and it is sampled on one growth path only -- MEASURED 96 bytes below
     * the live bump pointer on the Pi -- so the answer is the larger of it and the pointer now.
     * ({@code VMGc.codeLive} is not reported: it can count a block twice, once as reachable and again as young
     * or pinned. {@code codeUsed} counts each block once.)
     */
    private static long peakCode()
    {
        long now = Address.fromLong(Heap.CODE_PTR_CELL).loadLong();
        long peak = Heap.codePeak;
        if (now > peak)
        {
            peak = now;
        }
        return peak - Heap.CODE_BASE;
    }

    private static long gc(long arr, long len)
    {
        int i = 0;
        i = put(arr, len, i, VMGc.collections);                            // collections, every cause
        i = put(arr, len, i, (long) Heap.gcPressure);                      // ... of which allocation-triggered
        i = put(arr, len, i, VM.reclaimed);                                // bytes freed by the last one
        i = put(arr, len, i, ticksToUs(gcPauseTicks));                     // total pause, us
        i = put(arr, len, i, ticksToUs(gcLastTicks));                      // last pause, us
        i = put(arr, len, i, ticksToUs(gcMaxTicks));                       // longest pause, us
        i = put(arr, len, i, VMGc.codeFreedTotal);                         // compiled code bytes swept, total
        i = put(arr, len, i, VMGc.sweepsTotal);                            // code sweeps
        i = put(arr, len, i, VMGc.overflows);                              // mark-stack overflows
        i = put(arr, len, i, VMGc.probes);                                 // words examined by the last one
        i = put(arr, len, i, gcSkipped);                                   // skipped: the world would not stop
        i = put(arr, len, i, VMGc.liveBytes);                              // live after the last one
        i = put(arr, len, i, ticksToUs(VMGc.phaseStopTicks));              // last: stopping the world, us
        i = put(arr, len, i, ticksToUs(VMGc.phaseRootTicks));              // ... root scan, us
        i = put(arr, len, i, ticksToUs(VMGc.phaseTraceTicks));             // ... trace, us
        i = put(arr, len, i, ticksToUs(VMGc.phaseSweepTicks));             // ... sweep, us
        i = put(arr, len, i, VMGc.rootProbes);                             // ... root words examined
        int c = 1;
        while (c < 4)
        {
            i = put(arr, len, i, Address.fromLong(Heap.PTR_CELL + c * 8L).loadLong() - Heap.arenaBase(c).toLong());   // core c's arena use
            c += 1;
        }
        c = 0;
        while (c < 4)
        {
            i = put(arr, len, i, VMGc.gcByCore[c]);                       // collections core c ran (S5a)
            c += 1;
        }
        i = put(arr, len, i, VMGc.gcBusy);                                 // ... asked for while another core collected
        i = put(arr, len, i, VMGc.arenaLive);                              // cores 1-3 arenas: live after the last
        i = put(arr, len, i, VMGc.arenaFreed);                             // ... freed by it
        i = put(arr, len, i, VMGc.arenaTrimmed);                           // ... handed back by lowering bump pointers
        i = put(arr, len, i, GcMapShadow.checks);                          // S2 shadow check (gcmaps=1): passes
        i = put(arr, len, i, GcMapShadow.framesWalked);                    // ... frames walked
        i = put(arr, len, i, GcMapShadow.framesMapped);                    // ... with a map site
        i = put(arr, len, i, GcMapShadow.mapErrors);                       // ... map errors
        int k = 0;
        while (k < GcMapShadow.NCAT)                                       // ... live-looking words, by where
        {
            i = put(arr, len, i, GcMapShadow.hits != null ? GcMapShadow.hits[k] : 0L);
            k += 1;
        }
        i = put(arr, len, i, GcMapShadow.missedLive);                      // ... MISSES: kept by no precise root
        i = put(arr, len, i, (long) StackRoots.on);                        // S5: precise stack roots on
        i = put(arr, len, i, StackRoots.walks);                            // ... stacks walked
        i = put(arr, len, i, StackRoots.frames);                           // ... frames
        i = put(arr, len, i, StackRoots.mapped);                           // ... typed by a map site
        i = put(arr, len, i, StackRoots.stubs);                            // ... stub frames typed by a descriptor
        i = put(arr, len, i, StackRoots.refs);                             // ... reference words marked
        i = put(arr, len, i, StackRoots.consFrames);                       // ... frames scanned conservatively
        i = put(arr, len, i, StackRoots.consTails);                        // ... stack tails scanned conservatively
        i = put(arr, len, i, StackRoots.forced);                           // ... tasks stopped outside a safepoint
        i = put(arr, len, i, StackRoots.idle);                             // ... idle tasks stopped mid-loop: scanned whole
        i = put(arr, len, i, StackRoots.consWords);                        // ... words scanned conservatively
        i = put(arr, len, i, HeapShadow.checks);                           // S6 heap shadow (gcheap=2): checks
        int hk = 0;
        while (hk < 7)
        {
            i = put(arr, len, i, HeapShadow.total(hk));                    // ... primary misses by source kind
            hk += 1;
        }
        i = put(arr, len, i, HeapShadow.secondaries);                      // ... secondary misses
        i = put(arr, len, i, HeapShadow.codeTotal);                        // ... code words only the rescan kept
        i = put(arr, len, i, HeapShadow.total(7));                         // ... payloads held in reference slots
        i = put(arr, len, i, HeapShadow.total(8));                         // ... S6d roots: statics slots
        i = put(arr, len, i, HeapShadow.total(9));                         // ... S6d roots: code-root entries
        i = put(arr, len, i, (long) PreciseTrace.on);                      // S6c: precise heap trace on
        i = put(arr, len, i, PreciseTrace.fallbacks);                      // ... blocks it scanned conservatively
        i = put(arr, len, i, VMGc.bitmapBuilds);                           // S6d-3: collections that built the bitmap
        i = put(arr, len, i, VMGc.exactMarks);                             // ... exact marks (no bitmap)
        i = put(arr, len, i, (long) VMGc.verifyExact);                     // ... gcverify=1
        i = put(arr, len, i, VMGc.exactBad);                               // ... exact words gcverify refused
        i = put(arr, len, i, VMGc.badWord);
        i = put(arr, len, i, VMGc.badStatus);
        i = put(arr, len, i, VMGc.badHeader);
        i = put(arr, len, i, VMGc.badHolder);
        i = put(arr, len, i, VMGc.badHolderHeader);
        i = put(arr, len, i, VMGc.badHolderStatus);
        i = put(arr, len, i, VMGc.badSrc);
        i = put(arr, len, i, VMGc.badFrom);
        i = put(arr, len, i, VMGc.badMajor);
        i = put(arr, len, i, VMGc.badMinor);
        i = put(arr, len, i, VMGc.badKind);
        i = put(arr, len, i, VMGc.badAux);
        i = put(arr, len, i, VMGc.falseBases);                             // words markBlock refused: no block fits
        i = put(arr, len, i, (long) GenCensus.on);                         // S7-0: generational census on
        i = put(arr, len, i, GenCensus.collections);                       // ... collections it classified
        i = put(arr, len, i, GenCensus.youngAllocTotal);                   // ... young bytes, live + dead, summed
        i = put(arr, len, i, GenCensus.youngLiveTotal);                    // ... of which survived
        i = put(arr, len, i, GenCensus.youngLive);                         // ... last collection: young live
        i = put(arr, len, i, GenCensus.youngLive + GenCensus.youngDead);   // ... of young allocated
        i = put(arr, len, i, GenCensus.oldLive);                           // ... old live
        i = put(arr, len, i, GenCensus.oldToYoungMax);                     // ... most old->young edges
        i = put(arr, len, i, GenCensus.remsetMax);                         // ... most old blocks holding one
        i = put(arr, len, i, GenCensus.codeToYoungTotal);                  // ... code-root entries naming a young block
        i = put(arr, len, i, GenCensus.hashedYoungLiveTotal);              // ... hashed young survivors
        i = put(arr, len, i, VMNatives.identityHashes);                    // ... identity hashes taken
        i = put(arr, len, i, IdentityHash.liveNow());                      // S7-1: hash-table entries now
        i = put(arr, len, i, IdentityHash.liveMax);                        // ... most at once
        i = put(arr, len, i, IdentityHash.inserts);                        // ... entries made (first hashes)
        i = put(arr, len, i, IdentityHash.purged);                         // ... dropped by a collection
        i = put(arr, len, i, IdentityHash.moves);                          // ... re-keyed by a move
        i = put(arr, len, i, Symbols.WRITE_BARRIER ? 1L : 0L);             // S7-2: write barrier compiled in
        i = put(arr, len, i, (long) WriteBarrier.on);                      // ... gcbarrier=1 (cleared, counted)
        i = put(arr, len, i, WriteBarrier.loggedHeap);                     // ... heap objects logged, last cycle
        i = put(arr, len, i, WriteBarrier.loggedHeapMax);                  // ... most in one cycle
        i = put(arr, len, i, WriteBarrier.loggedImage);                    // ... image objects logged, last cycle
        i = put(arr, len, i, WriteBarrier.checked);                        // ... old->young edges checked (gcgen=1)
        i = put(arr, len, i, WriteBarrier.missesTotal);                    // ... whose source was NOT logged
        i = put(arr, len, i, WriteBarrier.missesToData);                   // ... of which into allocData blocks
        i = put(arr, len, i, WriteBarrier.fromStatics);                    // ... out of statics blocks (roots)
        i = put(arr, len, i, Heap.oldDataN);                               // S7-3: pretenured allocData blocks
        i = put(arr, len, i, Heap.oldDataBytes);                           // ... bytes
        i = put(arr, len, i, Heap.oldSiteN);                               // ... by site (mirrors, literals)
        i = put(arr, len, i, Heap.oldSiteBytes);                           // ... bytes
        i = put(arr, len, i, GenCensus.largeYoungTotal);                   // ... young large bytes, summed (gcgen=1)
        i = put(arr, len, i, GenCensus.largeYoungDeadTotal);               // ... dead at their first collection
        i = put(arr, len, i, (long) Nursery.on);                           // S7-4a: gcnursery (1, 2 = verify)
        i = put(arr, len, i, Nursery.slot >> 10);                          // ... KB per core
        i = put(arr, len, i, Nursery.minors);                              // ... minor phases
        i = put(arr, len, i, Nursery.fulls);                               // ... of which went on as full collections
        i = put(arr, len, i, Nursery.allocatedBytes());                        // ... bytes allocated young
        i = put(arr, len, i, Nursery.copiedBytes);                         // ... bytes copied (promoted)
        i = put(arr, len, i, Nursery.copiedObjects);                       // ... objects copied
        i = put(arr, len, i, Nursery.survivedLast);                        // ... bytes copied by the last one
        i = put(arr, len, i, Nursery.pinnedTotal);                         // ... blocks pinned
        i = put(arr, len, i, Nursery.promotionFailures);                   // ... copies that found no space
        i = put(arr, len, i, Nursery.remembered);                          // ... remembered objects, last one
        i = put(arr, len, i, Nursery.rememberedMax);                       // ... most
        i = put(arr, len, i, ticksToUs(Nursery.minorPauseTicks));          // ... minor-only pauses, summed (us)
        i = put(arr, len, i, ticksToUs(Nursery.minorPauseMax));            // ... longest (us)
        i = put(arr, len, i, Nursery.staleRefs);                           // ... stale references (gcnursery=2)
        i = put(arr, len, i, Nursery.unknownBlocks);                       // ... logged blocks with no layout
        i = put(arr, len, i, ticksToUs(Nursery.minorTicks));               // S7-4b: minor phases, summed (us)
        i = put(arr, len, i, ticksToUs(Nursery.tPin));                     // ... pin pass
        i = put(arr, len, i, ticksToUs(Nursery.tFwd));                     // ... forward pass (stacks)
        i = put(arr, len, i, ticksToUs(Nursery.tRoots));                   // ... statics and JIT maps
        i = put(arr, len, i, ticksToUs(Nursery.tRemset));                  // ... remembered set
        i = put(arr, len, i, ticksToUs(Nursery.tDrain));                   // ... drain
        i = put(arr, len, i, ticksToUs(Nursery.tAfter));                   // ... re-key and rebuild
        i = put(arr, len, i, ticksToUs(Nursery.tBits));                    // ... of the pin pass: block-start lookups (us)
        i = put(arr, len, i, Nursery.nBits);                               // ... blocks they walked
        i = put(arr, len, i, Nursery.remWindows);                          // S7-4d': dirty summary windows scanned
        i = put(arr, len, i, Nursery.remObjects);                          // ... logged objects scanned
        i = put(arr, len, i, Nursery.remSlots);                            // ... their reference slots
        i = put(arr, len, i, Nursery.remSlotBits);                         // ... slot-log elements forwarded
        i = put(arr, len, i, ticksToUs(Nursery.tRekey));                   // S7-4d'': re-key and rebuild: the re-key (us)
        i = put(arr, len, i, ticksToUs(Nursery.tPinMax));                  // S7-4c: the slowest pin pass (us)
        i = put(arr, len, i, ticksToUs(Nursery.slowTotal));                // ... the slowest minor phase (us)
        i = put(arr, len, i, ticksToUs(Nursery.slowPin));
        i = put(arr, len, i, ticksToUs(Nursery.slowFwd));
        i = put(arr, len, i, ticksToUs(Nursery.slowRoots));
        i = put(arr, len, i, ticksToUs(Nursery.slowRemset));
        i = put(arr, len, i, ticksToUs(Nursery.slowDrain));
        i = put(arr, len, i, ticksToUs(Nursery.slowAfter));
        i = put(arr, len, i, Nursery.slowCopied);
        i = put(arr, len, i, ticksToUs(Nursery.tPromoteAlloc));            // ... mature allocations for copies (us)
        i = put(arr, len, i, Heap.promoSized);                             // S7-4d: ... from an exact-size list
        i = put(arr, len, i, Heap.promoGeneral);                           // ... from the general list
        i = put(arr, len, i, Heap.promoBump);                              // ... by bumping
        i = put(arr, len, i, Heap.promoPlab);                              // 2026-12-05: ... carved from a promotion buffer
        i = put(arr, len, i, Heap.plabRefills);                            // ... promotion buffers taken
        i = put(arr, len, i, Heap.promoWalked);                            // ... general-list blocks walked
        i = put(arr, len, i, Heap.promoProbes);                            // ... size classes probed
        i = put(arr, len, i, FrameMaps.lookups);                           // ... frame lookups, all collections
        i = put(arr, len, i, FrameMaps.misses);                            // ... cache misses
        i = put(arr, len, i, ticksToUs(FrameMaps.missTicks));              // ... time resolving misses (us)
        i = put(arr, len, i, Heap.olabRefills);                            // 2026-12-07: tenured buffers taken
        i = put(arr, len, i, Heap.olabSlow);                               // ... tenured news through allocAs
        i = put(arr, len, i, VMGc.fullN);                                  // 2026-12-07: full collections' phases
        i = put(arr, len, i, ticksToUs(VMGc.fullRootTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullCodeClrTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullMinorTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullStacksTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullStaticsTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullResidentsTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullTraceTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullSweepTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullResetTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullWalkTicks));
        i = put(arr, len, i, VMGc.fullWalked);
        i = put(arr, len, i, VMGc.fullFreed);
        i = put(arr, len, i, VMGc.fullRuns);
        i = put(arr, len, i, ticksToUs(VMGc.fullLargeTicks));
        i = put(arr, len, i, ticksToUs(VMGc.fullArenasTicks));
        i = put(arr, len, i, ticksToUs(VMGc.bitmapTicks));
        i = put(arr, len, i, ticksToUs(StackRoots.tCode));
        i = put(arr, len, i, ticksToUs(StackRoots.tOwn));
        i = put(arr, len, i, ticksToUs(StackRoots.tUnwind));
        i = put(arr, len, i, ticksToUs(StackRoots.tSuspended));
        i = put(arr, len, i, StackRoots.consWordsFull);
        int bc = 0;
        while (bc < 16)
        {
            i = put(arr, len, i, VMGc.bitmapCause[bc]);
            bc += 1;
        }
        i = put(arr, len, i, VMGc.crossFills);
        i = put(arr, len, i, VMGc.crossSteps);
        i = put(arr, len, i, ticksToUs(VMGc.crossTicks));
        i = put(arr, len, i, VMGc.crossFallbacks);
        i = put(arr, len, i, VMGc.crossBad);
        int cb = 0;
        while (cb < 16)
        {
            i = put(arr, len, i, VMGc.crossBadSeen[cb]);
            cb += 1;
        }
        i = put(arr, len, i, ticksToUs(VMGc.traceDrain1Ticks));
        i = put(arr, len, i, ticksToUs(VMGc.traceMapsTicks));
        i = put(arr, len, i, ticksToUs(VMGc.traceCodeRootsTicks));
        i = put(arr, len, i, ticksToUs(VMGc.traceDrain2Ticks));
        i = put(arr, len, i, ticksToUs(VMGc.tracePurgeTicks));
        i = put(arr, len, i, ticksToUs(VMGc.traceCodeLiveTicks));
        i = put(arr, len, i, VMGc.traceMarks);
        i = put(arr, len, i, VMGc.traceExact);
        i = put(arr, len, i, VMGc.traceEdges);
        i = put(arr, len, i, VMGc.traceFallbacks);
        int pk = 0;
        while (pk < 5)
        {
            i = put(arr, len, i, Pmu.gcSum[pk]);
            pk += 1;
        }
        int tk = 0;
        while (tk < 9)
        {
            i = put(arr, len, i, VMGc.traceBlocks[tk]);
            i = put(arr, len, i, VMGc.traceBytes[tk]);
            tk += 1;
        }
        int ak = 1;                                                        // 2026-12-08: the arena sweep, per core
        while (ak < 4)
        {
            i = put(arr, len, i, ticksToUs(VMGc.arenaEndTicks[ak]));
            i = put(arr, len, i, ticksToUs(VMGc.arenaWalkTicks[ak]));
            i = put(arr, len, i, VMGc.arenaSpan[ak]);
            i = put(arr, len, i, VMGc.arenaRuns[ak]);
            i = put(arr, len, i, VMGc.arenaCrossed[ak]);
            ak += 1;
        }
        int sk = 0;
        while (sk < 5)
        {
            i = put(arr, len, i, Pmu.gcSweepSum[sk]);
            sk += 1;
        }
        i = put(arr, len, i, Nursery.remArrObjects);                       // 2026-12-10: remembered-set census
        i = put(arr, len, i, Nursery.remArrSlots);
        i = put(arr, len, i, Nursery.remBigObjects);
        i = put(arr, len, i, Nursery.remBigSlots);
        i = put(arr, len, i, Nursery.remYoungSlots);
        i = put(arr, len, i, Nursery.remKeptObjects);
        i = put(arr, len, i, Heap.logBirth);
        i = put(arr, len, i, Heap.logBirthBytes);
        i = put(arr, len, i, RawCopy.logArraycopy);
        i = put(arr, len, i, RawCopy.logArraycopySlots);
        i = put(arr, len, i, Nursery.logDrain);
        i = put(arr, len, i, Nursery.logFullEdge);
        i = put(arr, len, i, Nursery.remArrYoung);
        i = put(arr, len, i, Nursery.parRuns);                             // 2026-12-10: the parallel drain (gcpar=1)
        i = put(arr, len, i, Nursery.parWorkers);
        i = put(arr, len, i, Nursery.parTakes);
        i = put(arr, len, i, Nursery.parGives);
        i = put(arr, len, i, Nursery.parLost);
        i = put(arr, len, i, Nursery.parChunks);
        i = put(arr, len, i, ticksToUs(Nursery.parWallTicks));
        i = put(arr, len, i, ticksToUs(Nursery.parBusyTicks));
        i = put(arr, len, i, ticksToUs(Nursery.parIdleTicks));
        i = put(arr, len, i, ticksToUs(Nursery.parLockTicks));
        i = put(arr, len, i, Heap.plabRefills);
        int mk = 0;
        while (mk < 5)
        {
            i = put(arr, len, i, Pmu.gcMinorSum[mk]);
            mk += 1;
        }
        i = put(arr, len, i, Nursery.roomFulls);
        i = put(arr, len, i, Nursery.roomLast);
        i = put(arr, len, i, Nursery.slot * 4L);
        int wy = 0;
        while (wy < VMGc.WHY_N)
        {
            i = put(arr, len, i, VMGc.fullWhy[wy]);
            wy += 1;
        }
        i = put(arr, len, i, VMGc.fullWhyBytes);
        return (long) i;
    }

    private static long locks(long arr, long len)
    {
        int i = 0;
        i = put(arr, len, i, monEnters);                                   // acquisitions off the fast path
        i = put(arr, len, i, monContended);                                // ... that waited for another task
        i = put(arr, len, i, monInflated);                                 // thin locks moved to the table
        i = put(arr, len, i, monitorsHeld());                              // monitors held now
        i = put(arr, len, i, (long) VM.MAX_MON);                            // monitor table size
        i = put(arr, len, i, (long) VM.loaderReleases);                    // loader-lock outermost holds
        i = put(arr, len, i, (long) VM.loaderWaits);                       // ... that found it held
        i = put(arr, len, i, (long) VM.loaderWaitYields);                  // ... yields those waits cost
        i = put(arr, len, i, (long) VM.nextSem);                           // semaphores allocated
        i = put(arr, len, i, (long) VM.NUM_SEM);                           // semaphore table size
        return (long) i;
    }

    /** Monitors held right now: the live slots of the side table. */
    private static long monitorsHeld()
    {
        if (VM.monObj == null)
        {
            return 0L;
        }
        long n = 0L;
        int s = 0;
        while (s < VM.MAX_MON)
        {
            if (!VM.monObj.get(s).isNull())
            {
                n += 1L;
            }
            s += 1;
        }
        return n;
    }

    private static long threads(long arr, long len)
    {
        int i = 0;
        i = put(arr, len, i, (long) VM.taskCount);                         // task slots used
        i = put(arr, len, i, (long) VM.MAX_TASKS);                         // task table size
        i = put(arr, len, i, VM.ticks);                                    // timer ticks serviced
        i = put(arr, len, i, ctxSwitches);                                 // context switches
        i = put(arr, len, i, (long) VM.curTask());                         // the calling task
        i = put(arr, len, i, (long) (1 - VM.noSafepoints));                // safepoints on (S3)
        i = put(arr, len, i, VMScheduler.yieldTaken);                      // yieldpoints that switched
        i = put(arr, len, i, ticksToUs(VMScheduler.ttsTicks / (VMScheduler.yieldTaken > 0L ? VMScheduler.yieldTaken : 1L)));
        i = put(arr, len, i, ticksToUs(VMScheduler.ttsMaxTicks));             // longest time-to-safepoint
        i = put(arr, len, i, VMScheduler.forcedPreempts);                  // preempted outside a safepoint
        i = put(arr, len, i, VMScheduler.idleSwitches);                    // idle task asked to yield at the interrupt
        i = put(arr, len, i, VMScheduler.yieldMasked);                     // polls left pending, IRQs masked
        i = put(arr, len, i, VMScheduler.yieldOther);                      // slow paths for another core
        i = put(arr, len, i, Baseline.yieldPollsEmitted);                  // yieldpoints JIT-compiled this boot
        i = put(arr, len, i, VMGc.stwStops);                               // stop-the-world waits
        i = put(arr, len, i, ticksToUs(VMGc.stwWaitTicks / (VMGc.stwStops > 0L ? VMGc.stwStops : 1L)));
        i = put(arr, len, i, ticksToUs(VMGc.stwWaitMaxTicks));                // longest stop-the-world wait
        long health = VM.boardHealthAddr != 0L ? Magic.call0(VM.boardHealthAddr) : 0L;
        i = put(arr, len, i, health & 0xFFFFL);                            // measured ARM clock, MHz (0 = no firmware)
        i = put(arr, len, i, (health >>> 16) & 0xFFFFL);                   // SoC temperature, C
        i = put(arr, len, i, (health >>> 32) & 0xFFFFFL);                  // firmware throttle flags
        i = put(arr, len, i, health >>> 52);                               // VPU core clock now, MHz (sets the UART baud)
        i = put(arr, len, i, (long) (board.Uart.coreHz / 1_000_000));      // ... as measured when the boot set the baud
        i = put(arr, len, i, (long) VM.irqOrphans);                        // IRQ ORPHAN: found stuck active, ended
        i = put(arr, len, i, VMScheduler.irqSpurious());                   // acknowledges that answered "none", all cores
        i = put(arr, len, i, (long) OptJit.on);                            // O4-1b: optjit (1 = every compile tries opt)
        i = put(arr, len, i, (long) OptJit.compiled);                      // ... bodies the opt tier compiled
        i = put(arr, len, i, (long) OptJit.declined);                      // ... it declined (Baseline compiled them)
        i = put(arr, len, i, (long) OptJit.failed);                        // ... it failed inside (Baseline again)
        i = put(arr, len, i, OptJit.words);                                // ... code words it produced
        i = put(arr, len, i, ticksToUs(OptJit.ticks) / 1000L);             // ... ms spent in it
        i = put(arr, len, i, OptJit.hotThreshold);                         // O4-2: opthot (0 = no counters)
        i = put(arr, len, i, (long) OptJit.counted());                     // ... Baseline bodies given a counter
        i = put(arr, len, i, (long) OptJit.hot);                           // ... counters that reached zero
        i = put(arr, len, i, (long) OptJit.recompiled);                    // ... bodies recompiled, entry patched
        i = put(arr, len, i, (long) OptJit.reused);                        // ... reusing another body's recompile
        i = put(arr, len, i, (long) OptJit.notRecompiled);                 // ... kept on Baseline
        i = put(arr, len, i, ticksToUs(OptJit.recompileTicks) / 1000L);    // ... ms recompiling
        i = put(arr, len, i, (long) BoardCallees.inlined);                 // O4-3a: callees inlined
        i = put(arr, len, i, (long) BoardCallees.inlinedForeign);          // O4-3b: ... of them, from another class
        i = put(arr, len, i, (long) BoardCallees.foreignNeedsPool);        // ... other-class callees declined: pool at emit
        i = put(arr, len, i, (long) BoardCallees.foreignPooled);           // O4-3c: other-class callees emitted in their pool
        i = put(arr, len, i, ForeignPool.swaps);                           // ... class-context changes emitting them
        i = put(arr, len, i, (long) ReceiverProfile.rows());               // O4-4a: call sites profiled
        i = put(arr, len, i, (long) ReceiverProfile.rowsFull);             // ... left unprofiled: the table was full
        i = put(arr, len, i, (long) ReceiverProfile.sites);                // ... read by recompiles
        i = put(arr, len, i, (long) ReceiverProfile.unreached);            // ... never ran
        i = put(arr, len, i, (long) ReceiverProfile.mono);                 // ... one receiver type
        i = put(arr, len, i, (long) ReceiverProfile.major);                // ... another type now and then
        i = put(arr, len, i, (long) ReceiverProfile.poly);                 // ... other types to the cap
        i = put(arr, len, i, (long) BoardCallees.guardedInlined);          // O4-4b: dispatches inlined behind a TIB guard
        i = put(arr, len, i, (long) BoardCallees.guardNoClass);            // ... declined: no class for the TIB
        i = put(arr, len, i, (long) BoardCallees.guardDeclined);           // ... declined: the method
        i = put(arr, len, i, (long) BoardCallees.chaInlined);              // O4-5: inlined behind a patch point
        i = put(arr, len, i, (long) BoardCallees.chaNestedInlined);        // ... inside an inlined callee
        i = put(arr, len, i, (long) BoardCallees.chaOverridden);           // ... declined: a loaded subclass overrides
        i = put(arr, len, i, (long) BoardCallees.chaDeclined);             // ... declined: the method
        i = put(arr, len, i, (long) ChaDeps.installed);                    // ... patch points installed
        i = put(arr, len, i, (long) ChaDeps.invalidated);                  // ... broken by a class that overrides
        i = put(arr, len, i, ticksToUs(ChaDeps.checkTicks));               // ... us checking registered classes
        i = put(arr, len, i, (long) OptJit.bgDone);                        // O4-6: recompiles by the compiler task
        i = put(arr, len, i, (long) OptJit.queueFull);                     // ... the caller compiled: queue full
        i = put(arr, len, i, ticksToUs(OptJit.bgWaitTicks) / 1000L);       // ... ms from queued to done, summed
        i = put(arr, len, i, ticksToUs(OptJit.bgWaitMax) / 1000L);         // ... the longest, ms
        i = put(arr, len, i, (long) OptJit.implicitChecks);                // O5-1: null checks left to the access
        i = put(arr, len, i, VM.implicitNullTraps);                        // ... faults resumed as an NPE
        i = put(arr, len, i, (long) OptJit.trapSites);                     // O5-2: deoptimization traps installed
        i = put(arr, len, i, Deopt.traps);                                 // ... taken
        i = put(arr, len, i, Deopt.resumeCompiles);                        // ... resume bodies compiled
        i = put(arr, len, i, (long) compiler.opt.Inliner.trapArms);        // O5-2 D2: speculations failing to a trap
        i = put(arr, len, i, Deopt.classTraps);                            // ... taken at a profile guard
        i = put(arr, len, i, Deopt.chaTraps);                              // ... taken at a broken CHA patch point
        i = put(arr, len, i, (long) OptJit.notEntrant);                    // ... bodies made not entrant
        i = put(arr, len, i, (long) Osr.compiled);                         // O5-2 D3: OSR bodies compiled
        i = put(arr, len, i, (long) Osr.entered);                          // ... Baseline loops moved into one
        i = put(arr, len, i, (long) Osr.declined);                         // ... loop headers the tier declined
        return (long) i;
    }

    /** Task {@code t}'s row: state, priority, base priority, core running it (-1), idle, done, waitOn, affinity. */
    private static long task(int t, long arr, long len)
    {
        if (VM.taskState == null || t < 0 || t >= VM.taskCount)
        {
            return -1L;
        }
        int i = 0;
        i = put(arr, len, i, (long) VM.taskState[t]);
        i = put(arr, len, i, (long) VM.taskPrio[t]);
        i = put(arr, len, i, (long) VM.taskBasePrio[t]);
        i = put(arr, len, i, (long) runningOn(t));
        i = put(arr, len, i, (long) VM.taskIdle[t]);
        i = put(arr, len, i, (long) VM.taskDone[t]);
        i = put(arr, len, i, (long) VM.taskWaitOn[t]);
        i = put(arr, len, i, (long) VM.taskCore[t]);
        return (long) i;
    }

    /** The core running task {@code t} right now, or -1. */
    private static int runningOn(int t)
    {
        if (VM.coreTask == null || VM.taskState[t] != VM.TASK_RUNNING)
        {
            return -1;
        }
        int c = 0;
        while (c < VM.coreTask.length)
        {
            if (VM.coreTask[c] == t)
            {
                return c;
            }
            c += 1;
        }
        return -1;
    }

    /**
     * {@code MetalStats.taskThread0(t)}: task {@code t}'s java.lang.Thread, or null when it has none (a kernel
     * task, a core's idle loop) or {@code t} is out of range.
     */
    static long taskThread(long t)
    {
        if (VM.taskThreadObj == null || t < 0L || t >= (long) VM.taskCount)
        {
            return 0L;
        }
        return VM.taskThreadObj.get((int) t).toLong();
    }

    /** {@link NetStats} in its declaration order, then the link driver's counters ({@code netLinkStats}). */
    private static long net(long arr, long len)
    {
        int i = 0;
        i = put(arr, len, i, NetStats.ipInReceives);
        i = put(arr, len, i, NetStats.ipInHdrErrors);
        i = put(arr, len, i, NetStats.ipInAddrErrors);
        i = put(arr, len, i, NetStats.ipInUnknownProtos);
        i = put(arr, len, i, NetStats.ipInDiscards);
        i = put(arr, len, i, NetStats.ipInDelivers);
        i = put(arr, len, i, NetStats.ipReasmFails);
        i = put(arr, len, i, NetStats.ipOutRequests);
        i = put(arr, len, i, NetStats.icmpInMsgs);
        i = put(arr, len, i, NetStats.icmpOutMsgs);
        i = put(arr, len, i, NetStats.tcpActiveOpens);
        i = put(arr, len, i, NetStats.tcpPassiveOpens);
        i = put(arr, len, i, NetStats.tcpAttemptFails);
        i = put(arr, len, i, NetStats.tcpEstabResets);
        i = put(arr, len, i, NetStats.tcpInSegs);
        i = put(arr, len, i, NetStats.tcpOutSegs);
        i = put(arr, len, i, NetStats.tcpRetransSegs);
        i = put(arr, len, i, NetStats.tcpInErrs);
        i = put(arr, len, i, NetStats.tcpInCsumErrors);
        i = put(arr, len, i, NetStats.tcpOutRsts);
        i = put(arr, len, i, NetStats.tcpNoConn);
        i = put(arr, len, i, NetStats.tcpOfoQueue);
        i = put(arr, len, i, NetStats.tcpOfoDrop);
        i = put(arr, len, i, NetStats.tcpOfoMerge);
        i = put(arr, len, i, NetStats.tcpDupData);
        i = put(arr, len, i, NetStats.tcpPartialDup);
        i = put(arr, len, i, NetStats.tcpWndDrop);
        i = put(arr, len, i, NetStats.tcpDupAcksOut);
        i = put(arr, len, i, NetStats.tcpChallengeAcks);
        i = put(arr, len, i, NetStats.tcpRstIgnored);
        i = put(arr, len, i, NetStats.tcpWinUpdates);
        i = put(arr, len, i, NetStats.tcpSynAckRetrans);
        i = put(arr, len, i, NetStats.ms(NetStats.rxBusyTicks));
        i = put(arr, len, i, NetStats.ms(NetStats.rxSdioTicks));
        i = put(arr, len, i, NetStats.ms(NetStats.rxTcpTicks));
        i = put(arr, len, i, NetStats.tcpAppReads);
        i = put(arr, len, i, NetStats.ms(NetStats.tcpAppWaitTicks));
        i = put(arr, len, i, NetStats.ms(NetStats.tcpAppCopyTicks));
        i = put(arr, len, i, NetStats.udpInDatagrams);
        i = put(arr, len, i, NetStats.udpNoPorts);
        i = put(arr, len, i, NetStats.udpInErrors);
        i = put(arr, len, i, NetStats.udpInCsumErrors);
        i = put(arr, len, i, NetStats.udpRcvbufErrors);
        i = put(arr, len, i, NetStats.udpOutDatagrams);
        i = (int) Magic.call3(Link.hwLinkStatsAddr, arr, len, i);   // the link driver's own counters (WiFi)
        return (long) i;
    }
}
