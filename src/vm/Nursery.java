/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-23
 */
package vm;

import board.Uart;
import compiler.Symbols;
import magic.Address;
import magic.DataReference;
import magic.Magic;
import magic.Uninterruptible;
import objectmodel.ObjectModel;

/**
 * The nursery and the minor collection (frames/GC arc S7-4a, {@code gcnursery=1}). Each core bump-allocates its
 * young objects in its own nursery, fixed RAM above the write barrier's log bitmap ({@link #BASE}); a minor
 * collection copies the reachable ones into the mature heap (the existing non-moving one) and the nursery is
 * empty again. Pretenured blocks (S7-3: allocData, Class mirrors, string literals) and large objects never enter it.
 * <p><b>Mostly-copying.</b> A word the collector can only guess at -- a conservatively scanned stack range, an
 * untyped stub argument -- cannot be updated, so the block it names is PINNED: it stays where it is for this cycle
 * (a RESIDENT), its own slots are forwarded like any root, and its space is skipped by the allocator until the next
 * minor collection, which treats it as young again. A first pass pins (before anything moves, so nothing is copied
 * that a guess names); a second forwards every exact slot: typed stack slots, typed stub arguments, the image
 * statics by their kind maps, heap statics blocks, JIT map entries, and the REMEMBERED SET -- every object the write
 * barrier logged (S7-2), scanned and its bit cleared unless it still names a resident. Copies are queued and
 * scanned in turn (a worklist, since the mature heap is not contiguous). A copy that finds no mature space stays
 * resident instead: promotion failure costs space, not correctness.
 * <p>A FORWARDED block keeps its size in its status word (bit 0 set) and the new address in its TIB word, so the
 * nursery stays walkable by size. Nothing outside a collection sees either flag.
 * <p>Every collection begins with this minor phase; a full one then continues with residents as roots ({@link
 * #markResidents}), clears the heap's log bits (blocks it frees must not leave stale bits) and has its trace re-log
 * every live heap block that names a resident ({@link #fullEdge}). {@code gcnursery=2} makes every collection full
 * and POISONS the evacuated space, so a stale copy of an address -- a raw {@code long} or {@code Address} the
 * collector could not see -- faults where it is used instead of reading plausible junk; the full trace reports any
 * reference into evacuated space.
 */
final class Nursery implements Uninterruptible
{
    private Nursery()
    {
    }

    /** 1 = {@code gcnursery=1}; 2 = verify (every collection full, evacuated space poisoned). */
    static int on;

    /** Core {@code c}'s nursery is [{@code BASE + c * SLOT_MAX}, + {@link #slot}). Above the log bitmap, so the
     *  barrier skips young sources for free: it logs only objects below {@link Symbols#LOG_SPAN}. */
    static final long BASE = Symbols.NURSERY_BASE;
    static final long SLOT_MAX = 0x0080_0000L;                  // 8 MiB per core
    static final long END = BASE + 4L * SLOT_MAX;               // 0x2CC0_0000
    /** The crossing map: per 4 KiB card of the nurseries, a block start at or below the card's first byte, kept by
     *  every header written there ({@link #cross}); the pin pass walks forward from it (S7-4d'). */
    static final long CROSS = END;
    static final long CROSS_END = CROSS + ((END - BASE) >> 12) * 8L;   // 64 KiB
    static final int CARD_SHIFT = 12;
    /** The copy worklist: copied and resident blocks whose slots are still to be forwarded. */
    static final long WORK = CROSS_END;
    static final long WORK_END = WORK + 0x0040_0000L;            // 4 MiB = 512k entries
    /** Blocks pinned this collection (for a full collection's roots). */
    static final long PINS = WORK_END;
    static final long PINS_END = PINS + 0x8000L;                 // 4096 entries
    /**
     * A copy worker's state, one block per core at {@code CTX + core * CTX_SIZE}: its promotion buffer, its
     * worklist and its counters -- what a parallel minor phase cannot share (2026-12-10). The collecting core's is
     * {@link #CTX}; every function on the copy path takes the block's address. Words, at the C_ offsets.
     */
    static final long CTX = PINS_END;
    static final long CTX_SIZE = 0x400L;
    static final long CTX_END = CTX + 4L * CTX_SIZE;
    private static final long C_PLAB_CUR = 0L;                   // the promotion buffer (Heap.plabCur/plabEnd/plabCore
    private static final long C_PLAB_END = 8L;                   //   while a slow allocation runs)
    private static final long C_PLAB_CORE = 16L;
    private static final long C_SP = 24L;                        // the worklist: next free entry,
    private static final long C_BASE = 32L;                      //   its first,
    private static final long C_END = 40L;                       //   and its end
    private static final long C_YOUNG = 48L;                     // 1: the last slot forwarded still names a nursery
    private static final long C_ARRAY = 56L;                     // 1: the block scanSlots just scanned was a reference array
    private static final long C_COPIED_BYTES = 64L;              // counters, folded into the totals after the copying
    private static final long C_COPIED_OBJECTS = 72L;
    private static final long C_SLOTS = 80L;                     // slots seen
    private static final long C_YOUNG_SLOTS = 88L;               // ... that named a nursery
    private static final long C_PLAB_CARVES = 96L;               // copies carved from the buffer
    /** A worker's own worklist while the drain is parallel: 32k entries each; more spills to the pool. */
    static final long LSTACK = CTX_END;
    static final long LSTACK_BYTES = 0x0004_0000L;
    static final long LSTACK_END = LSTACK + 4L * LSTACK_BYTES;

    // ---- the parallel drain (2026-12-10) ------------------------------------------------------------------------
    // The parallel drain (off with gcpar=0): the cores a stop-the-world parked (VMScheduler.gcPark) drain the copy worklist with the collecting
    // core, as HotSpot's parallel young collections do. Roots and the remembered set are still the collecting
    // core's alone; when it reaches the drain its worklist becomes the POOL, every worker (it is worker 0) takes
    // chunks of it onto its own stack, and a worker with work to spare while another idles gives half back. A copy
    // is made into the worker's own buffer first and then claimed with ONE compare-and-swap of the old block's
    // status word to `copy | FWD`; the loser gives its copy up and uses the winner's. Done when every worker is
    // idle with the pool empty. Off in VERIFY mode and in a census phase, which keep single-core state.
    static int par;                                              // workers: 4 by default; gcpar=0 serial, 1..3 a cap
    // Bumped to start the parked cores, which poll it in gcPark's spin loop. A raw word on a cache line of its own,
    // NOT a static: three spinning cores keep the line they poll in the shared state, so every store the collector
    // made to a static beside it had to take the line back. MEASURED (Pi, AWFY Havlak, 2026-12-10): as a Nursery
    // static, the SERIAL minor phases went 6.32 s -> 8.1 s with gcpar off.
    static final long PAR_SEQ = 0x0302_0200L;
    static long parRuns;                                         // drains run in parallel
    static long parWorkers;                                      // ... workers in them, summed
    static long parTakes;                                        // chunks taken from the pool
    static long parGives;                                        // chunks given to it
    static long parLost;                                         // copies given up: another worker claimed first
    private static boolean parOn;                                // the drain running now is parallel
    private static boolean parPlan;                              // this minor phase's drain will be: the remembered set only queues
    private static int parN;                                     // its workers
    private static int parIdle;                                  // ... of them idle (under PAR_LOCK)
    private static int parExited;                                // ... parked cores that have left it (under PAR_LOCK)
    private static int parCap;                                   // worker indexes below this join the drain (4 = all parked cores)
    private static long poolSp;                                  // the pool is [poolBase, poolSp) (under PAR_LOCK)
    private static long poolBase;                                // ... above the roots: [WORK, poolBase), what the
    private static long rootNext;                                //   remembered set queued, handed out in order from here
    private static final long ROOT_BATCH = 32L;                  // root entries a worker claims at a time
    private static final long PAR_LOCK = 0x0302_01C0L;           // a spinlock word beside GC_LOCK and IdentityHash's
    private static final long GIVE_MIN = 16L;                    // entries a worker keeps to itself
    private static final long AHEAD = 4L;                        // elements an array scan prefetches ahead
    private static final long CHUNK = 256L;                      // slots of a large array one pool entry stands for
    static long parChunks;                                       // array chunks queued
    static long parBusyTicks;                                    // workers' time draining, summed over workers
    static long parIdleTicks;                                    // ... idle, waiting for the pool or the end
    static long parLockTicks;                                    // ... waiting for PAR_LOCK
    static long parWallTicks;                                    // the parallel drains' wall time

    private static void parLock()
    {
        long t0 = Magic.readCNTPCT_EL0();
        while (true)
        {
            if (Address.fromLong(PAR_LOCK).loadLong() == 0L && Magic.cas64(PAR_LOCK, 0L, 1L))
            {
                Magic.dsb();
                parLockTicks = parLockTicks + (Magic.readCNTPCT_EL0() - t0);   // under the lock
                return;
            }
        }
    }

    /** The {@code dsb} first: what this holder wrote -- pool entries, the copies they name -- is complete before
     *  the next holder can read it. */
    private static void parUnlock()
    {
        Magic.dsb();
        Address.fromLong(PAR_LOCK).store(0L);
    }

    /** The drain, on every core the stop-the-world parked as well as this one unless {@code gcpar=0}. */
    private static void drainAll()
    {
        int n = 1;
        int all = 1;
        if (parPlan)
        {
            n = 1 + VMGc.parkedCores();
            all = n;
            parCap = 4;
            if (par < n)
            {
                n = n == 4 ? par : 1;                  // gcpar=1..3 caps the workers (by index: needs all three parked)
                parCap = n;
            }
        }
        if (n == 1 && !parPlan)
        {
            drain(CTX);
            return;
        }
        poolSp = Address.fromLong(CTX + C_SP).loadLong();     // the collecting core's worklist: the roots, the pool above
        poolBase = poolSp;
        rootNext = WORK;
        int k = 0;
        while (k < 4)
        {
            Address c = Address.fromLong(CTX + (long) k * CTX_SIZE);
            long base = LSTACK + (long) k * LSTACK_BYTES;
            c.plus(C_SP).store(base);
            c.plus(C_BASE).store(base);
            c.plus(C_END).store(base + LSTACK_BYTES);
            k += 1;
        }
        parN = n;
        parIdle = 0;
        parExited = 0;
        parOn = true;
        parRuns = parRuns + 1L;
        parWorkers = parWorkers + (long) n;
        Magic.dsb();
        Address seq = Address.fromLong(PAR_SEQ);
        seq.store(seq.loadLong() + 1L);                // the parked cores see this and call worker()
        Magic.dsb();
        long tw = Magic.readCNTPCT_EL0();
        work(CTX);
        while (parExited != all - 1)                   // EVERY parked core answers, a capped-out one too: a core that
        {                                              //   met this drain's PAR_SEQ late would take it for the next
        }
        parWallTicks = parWallTicks + (Magic.readCNTPCT_EL0() - tw);
        parOn = false;
        Address c0 = Address.fromLong(CTX);
        c0.plus(C_SP).store(WORK);
        c0.plus(C_BASE).store(WORK);
        c0.plus(C_END).store(WORK_END);
    }

    /** VMScheduler.gcPark: this parked core joins the parallel drain. Worker 0 is the collecting core. */
    static void worker(int core)
    {
        int k = (core - VM.gcCore) & 3;
        if (k < parCap)                                // gcpar=1..3: the rest only answer
        {
            work(CTX + (long) k * CTX_SIZE);
        }
        parLock();
        parExited = parExited + 1;
        parUnlock();
    }

    /** One worker: drain its own stack, refill from the pool, and stop when every worker is idle with the pool empty. */
    private static void work(long cx)
    {
        Address c = Address.fromLong(cx);
        long t0 = Magic.readCNTPCT_EL0();
        long idle = 0L;
        rootsPar(cx);
        while (true)
        {
            drainPar(cx);
            parLock();
            if (poolSp > poolBase)
            {
                take(c);
                parUnlock();
                continue;
            }
            parIdle = parIdle + 1;
            parUnlock();
            long ti = Magic.readCNTPCT_EL0();
            // Idle. A worker leaves idle only by taking from the pool under the lock, and the pool is filled only
            // by a worker that is not idle: once every worker is idle none can leave, so the count is final.
            while (true)
            {
                if (poolSp > poolBase)
                {
                    parLock();
                    if (poolSp > poolBase)
                    {
                        parIdle = parIdle - 1;
                        take(c);
                        parUnlock();
                        idle = idle + (Magic.readCNTPCT_EL0() - ti);
                        break;
                    }
                    parUnlock();
                }
                if (parIdle == parN)
                {
                    long now = Magic.readCNTPCT_EL0();
                    idle = idle + (now - ti);
                    parLock();
                    parIdleTicks = parIdleTicks + idle;
                    parBusyTicks = parBusyTicks + (now - t0 - idle);
                    parUnlock();
                    return;
                }
            }
        }
    }

    /** Under PAR_LOCK, the worker's stack empty: move a chunk of the pool onto it. */
    private static void take(Address c)
    {
        long have = (poolSp - poolBase) >> 3;
        long k = have / (long) (2 * parN);                 // a share, so a short pool -- a few array chunks -- is
        if (k < 1L)                                        //   not one worker's
        {
            k = 1L;
        }
        if (k > 4096L)
        {
            k = 4096L;
        }
        long from = poolSp - k * 8L;
        long to = c.plus(C_BASE).loadLong();
        long i = 0L;
        while (i < k * 8L)
        {
            Address.fromLong(to + i).store(Address.fromLong(from + i).loadLong());
            i += 8L;
        }
        poolSp = from;
        c.plus(C_SP).store(to + k * 8L);
        parTakes = parTakes + 1L;
    }

    /** Give the top {@code k} entries of this worker's stack to the pool. */
    private static void give(Address c, long k)
    {
        parLock();
        long sp = c.plus(C_SP).loadLong() - k * 8L;
        if (poolSp + k * 8L > WORK_END)
        {
            halt(Magic.bytes("nursery: copy worklist full"));
        }
        long i = 0L;
        while (i < k * 8L)
        {
            Address.fromLong(poolSp + i).store(Address.fromLong(sp + i).loadLong());
            i += 8L;
        }
        poolSp = poolSp + k * 8L;
        c.plus(C_SP).store(sp);
        parGives = parGives + 1L;
        parUnlock();
    }

    /**
     * The remembered set, queueing for a parallel drain: entry {@code e} -- a logged object, or a logged slot with
     * bit 0 set -- onto the collecting core's worklist, which becomes the pool. With the worklist half full the
     * entry is done here and now instead, as the serial remembered set does it.
     */
    private static void queue(long e)
    {
        Address c = Address.fromLong(CTX);
        long sp = c.plus(C_SP).loadLong();
        if (sp < WORK + ((WORK_END - WORK) >> 1))
        {
            Address.fromLong(sp).store(e);
            c.plus(C_SP).store(sp + 8L);
            return;
        }
        Address young = c.plus(C_YOUNG);
        young.store(0L);
        if ((e & 1L) != 0L)
        {
            queuedSlot(e - 1L, CTX);
            return;
        }
        scanSlots(e, CTX);
        if (young.loadLong() != 0L)
        {
            WriteBarrier.log(e);
        }
    }

    /**
     * A large reference array's slots [{@code a}, {@code e}) in a parallel drain: every whole CHUNK of them goes to
     * the pool as one entry, its first slot's address with bit 1 set, so the array is not one worker's -- Havlak's
     * vectors are ~5,000 slots of young nodes, 62% of what its remembered set copies. HotSpot does the same with
     * its partial-array tasks. The chunks are counted back from {@code e}; the caller does what is left at the front.
     */
    private static void chunks(long a, long e)
    {
        long n = (e - a) / (CHUNK * 8L);
        parLock();
        if (poolSp + n * 8L > WORK_END)
        {
            halt(Magic.bytes("nursery: copy worklist full"));
        }
        long i = 0L;
        while (i < n)
        {
            Address.fromLong(poolSp).store((e - (i + 1L) * CHUNK * 8L) | 2L);
            poolSp = poolSp + 8L;
            i += 1L;
        }
        parChunks = parChunks + n;
        parUnlock();
    }

    /** Slots [{@code a}, {@code e}) of an array, each forwarded and logged in the slot log if it still names a
     *  resident: a chunk, which has no whole object to log. */
    private static void chunkTail(long a, long e, long cx)
    {
        Address young = Address.fromLong(cx + C_YOUNG);
        long pe = e - AHEAD * 8L;
        while (a < e)
        {
            if (a < pe)                                // as scanSlots' array loop: prefetch the block named ahead
            {
                long p = Address.fromLong(a + AHEAD * 8L).loadLong();
                if (p >= BASE && p < END)
                {
                    Magic.prefetch(p);
                }
            }
            long w = Address.fromLong(a).loadLong();
            if (w >= BASE && w < END)
            {
                young.store(0L);
                fwdYoung(a, w, cx);
                if (young.loadLong() != 0L)
                {
                    WriteBarrier.logSlot(a);
                    young.store(0L);
                }
            }
            a += 8L;
        }
    }

    /** A queued slot-log entry: forward the slot, and log it again if it still names a resident. */
    private static void queuedSlot(long a, long cx)
    {
        Address young = Address.fromLong(cx + C_YOUNG);
        young.store(0L);
        fwdSlot(a, cx);
        if (young.loadLong() != 0L)
        {
            WriteBarrier.logSlot(a);
        }
    }

    /** A worker's stack is full: half of it to the pool when the drain is parallel; else there is nowhere to go. */
    private static long overflow(long cx)
    {
        Address c = Address.fromLong(cx);
        if (!parOn)
        {
            halt(Magic.bytes("nursery: copy worklist full"));
        }
        give(c, (c.plus(C_SP).loadLong() - c.plus(C_BASE).loadLong()) >> 4);
        return c.plus(C_SP).loadLong();
    }

    /**
     * The roots of a parallel drain -- the residents and what the remembered set queued -- in the order they were
     * queued, a batch at a time, and every one scanned BEFORE this worker scans any copy: the serial order (remset,
     * then drain), so the blocks one logged object names are copied side by side. Popping the queue instead copied
     * each root's whole subtree between two roots' children, and the program ran 7-9% slower on what that laid
     * out (DeltaBlue, MEASURED 2026-12-11: the same with one worker as with four).
     */
    private static void rootsPar(long cx)
    {
        Address c = Address.fromLong(cx);
        Address young = c.plus(C_YOUNG);
        while (true)
        {
            parLock();
            long r = rootNext;
            long e = r + ROOT_BATCH * 8L;
            if (e > poolBase)
            {
                e = poolBase;
            }
            rootNext = e;
            parUnlock();
            if (r >= e)
            {
                return;
            }
            while (r < e)
            {
                long b = Address.fromLong(r).loadLong();
                young.store(0L);
                if ((b & 3L) != 0L)
                {
                    if ((b & 1L) != 0L)
                    {
                        queuedSlot(b - 1L, cx);
                    }
                    else
                    {
                        chunkTail(b - 2L, b - 2L + CHUNK * 8L, cx);
                    }
                }
                else
                {
                    scanSlots(b, cx);
                    if (young.loadLong() != 0L)
                    {
                        WriteBarrier.log(b);
                    }
                }
                r += 8L;
            }
            if (parIdle != 0 && poolSp == poolBase)
            {
                long n = (c.plus(C_SP).loadLong() - c.plus(C_BASE).loadLong()) >> 3;
                if (n >= GIVE_MIN)
                {
                    give(c, n >> 1);
                }
            }
        }
    }

    /** {@link #drain} for a parallel worker: the same, and it gives half its stack up when the pool is empty and
     *  another worker is idle. */
    private static void drainPar(long cx)
    {
        Address c = Address.fromLong(cx);
        Address young = c.plus(C_YOUNG);
        long base = c.plus(C_BASE).loadLong();
        while (true)
        {
            long sp = c.plus(C_SP).loadLong();
            if (sp <= base)
            {
                break;
            }
            sp = sp - 8L;
            c.plus(C_SP).store(sp);
            long b = Address.fromLong(sp).loadLong();
            young.store(0L);
            if ((b & 3L) != 0L)
            {
                if ((b & 1L) != 0L)
                {
                    queuedSlot(b - 1L, cx);
                }
                else
                {
                    chunkTail(b - 2L, b - 2L + CHUNK * 8L, cx);
                }
            }
            else
            {
                scanSlots(b, cx);
                if (young.loadLong() != 0L)
                {
                    WriteBarrier.log(b);               // atomic: the remembered set is not being scanned now
                }
            }
            if (parIdle != 0 && poolSp == poolBase)
            {
                long n = (c.plus(C_SP).loadLong() - base) >> 3;
                if (n >= GIVE_MIN)
                {
                    give(c, n >> 1);
                }
            }
        }
    }

    /** Bytes per core's nursery ({@code nursery=<KB>}, default 8 MiB = {@link #SLOT_MAX}, the whole reserved
     *  slot). S7-5 measured 2/4/8 MiB on the Pi: 8 had one full collection fewer, the shortest minor pauses (longest
     *  12 ms vs 34 at 4 MiB) and the same FrameBench. */
    static long slot = SLOT_MAX;

    static final long FWD = 1L;                                  // status bit 0: forwarded; the word is `copy | FWD`
    static final long RESIDENT = 2L;                             // status bit 1: pinned this collection
    static final long FILLER = 4L;                               // status bit 2: a gap's header, never a block to pin
    static final long POISON = 0x00DE_AD00_DEAD_0000L;           // far above mapped RAM: a use faults

    private static final int GAPS = 512;                        // free runs per core between residents
    // Each core's bump pointer and the limit of its gap live in raw cells (Heap.NURSERY_CELLS), read and
    // written through cur/setCur/lim/setLim below.
    private static long[] mark;                                  // per core: cur when allocBytes last counted it
    private static int[] gapIdx;
    private static int[] gapN;
    private static long[] gapLo;                                 // core * GAPS + i
    private static long[] gapHi;

    /** The full collection that follows a minor phase: tryMarkExact hands nursery words to {@link #fullEdge}. */
    static int fullTrace;
    /** 1 asks the next collection for the minor phase only. */
    static int minorOnly;

    private static int pinN;

    // Statistics (/gc): over the boot unless noted.
    static long minors;
    static long fulls;                                           // collections that continued as full ones
    static long roomFulls;                                       // ... only because the mature heap could not take every nursery
    static int roomTest;                                         // roomtest=1: the need is the whole address space (every minor goes full)
    static long roomLast;                                        // mature free bytes at the last check (counted up to the need)
    static long copiedBytes;
    static long copiedObjects;
    static long pinnedTotal;
    static long promotionFailures;
    static long copiedAtMinor;                                   // copiedBytes when this minor phase began
    static long remembered;                                      // logged objects scanned, last minor phase
    static long rememberedMax;
    static long survivedLast;                                    // bytes copied by the last minor phase
    static long allocBytes;                                      // bytes bumped past, counted at gap ends
    static long staleRefs;                                       // gcnursery=2: references into evacuated space
    static long unknownBlocks;                                   // logged objects with no precise layout
    static long minorTicks;                                      // minor phases' time, summed (counter ticks)
    static long minorPauseTicks;                                 // minor-only collections' pauses, summed
    static long minorPauseMax;
    // S7-4b: where a minor phase's time goes (counter ticks, summed)
    static long tPin;                                            // pass 1: pin ambiguous roots
    static long tFwd;                                            // pass 2: forward exact stack slots
    static long tRoots;                                          // image statics, heap statics, JIT map entries
    static long tRemset;                                         // the logged objects
    static long tDrain;                                          // residents and copies, scanned
    static long tAfter;
    static long tRekey;                                          // ... of which the identity re-key (S7-4d'')
    static long tPinMax;
    static long slowTotal;                                       // the slowest minor phase and its parts (ticks)
    static long slowPin;
    static long slowFwd;
    static long slowRoots;
    static long slowRemset;
    static long slowDrain;
    static long slowAfter;
    static long slowCopied;
    static long tPromoteAlloc;                                   // mature allocations for copies, summed (S7-4c probe)
    static long tBits;                                           // ... of the pin pass: block-start lookups (S7-4d')
    static long nBits;                                           // ... the blocks those lookups walked
    static long remWindows;                                      // dirty summary windows scanned, summed (S7-4d')
    static long remObjects;                                      // logged objects scanned, summed
    static long remSlots;                                        // ... the slots they held, summed
    static long remSlotBits;                                     // slot-log bits (aastore elements) forwarded
    // 2026-12-10 census: which logged objects the remembered set's whole-object scan reads (Havlak: 53 M slots).
    static long remArrObjects;                                   // reference arrays scanned whole
    static long remArrSlots;                                     // ... their slots
    static long remBigObjects;                                   // ... of them 256 slots or more
    static long remBigSlots;                                     // ... their slots
    static long remYoungSlots;                                   // slots of whole-scanned objects that named the nursery
    static long remArrYoung;                                     // young slots the whole-array scans found
    static long remKeptObjects;                                  // logged objects whose bit was kept (still name a resident)
    static long logDrain;                                        // whole-object logs: a copy naming a resident (drain)
    static long logFullEdge;                                     // ... a full trace's edge into the nursery
    private static int stalePrinted;

    /** VMGc.finishMinor: a minor-only collection's pause, entry to restart. */
    static void minorPause(long ticks)
    {
        minorPauseTicks = minorPauseTicks + ticks;
        if (ticks > minorPauseMax)
        {
            minorPauseMax = ticks;
        }
    }

    /** {@code gcnursery=1|2} and {@code nursery=<KB>}: allocate the tables (still mature: {@link #on} is 0), lay a
     *  filler over each nursery, clear the log bitmap (nothing logged before can name a young object). */
    static void arm(int mode, long kb)
    {
        Address.fromLong(PAR_LOCK).store(0L);          // the parallel drain's lock: free
        if (pretenureOff == 0)
        {
            // Held by a DataReference static, a root: as a raw long only, a full collection freed the block and the
            // next allocation wrote over the rows (keys like 0x1000 in a census, 2026-12-07).
            cenRef = Heap.allocData(CEN_N * CEN_ROW);
            cenTab = cenRef.toAddress().toLong();      // data: never moved, never scanned
            long z = 0L;
            while (z < (long) CEN_N * CEN_ROW)
            {
                Address.fromLong(cenTab + z).store(0L);   // empty rows: allocData does not promise zeroes
                z += 8L;
            }
        }
        if (kb >= 64L && kb * 1024L <= SLOT_MAX)
        {
            slot = (kb * 1024L) & -4096L;
        }
        mark = new long[4];
        gapIdx = new int[4];
        gapN = new int[4];
        gapLo = new long[4 * GAPS];
        gapHi = new long[4 * GAPS];
        int c = 0;
        while (c < 4)
        {
            long b = BASE + (long) c * SLOT_MAX;
            filler(b, slot);
            gapLo[c * GAPS] = b;
            gapHi[c * GAPS] = b + slot;
            gapN[c] = 1;
            gapIdx[c] = 0;
            setCur(c, b);
            setLim(c, b + slot);
            mark[c] = b;
            c += 1;
        }
        WriteBarrier.clearAll();
        on = mode;
    }

    private static long cur(int core)
    {
        return Address.fromLong(Heap.NURSERY_CELLS + (long) core * 16L).loadLong();
    }

    private static void setCur(int core, long v)
    {
        Address.fromLong(Heap.NURSERY_CELLS + (long) core * 16L).store(v);
    }

    private static long lim(int core)
    {
        return Address.fromLong(Heap.NURSERY_CELLS + (long) core * 16L + 8L).loadLong();
    }

    private static void setLim(int core, long v)
    {
        Address.fromLong(Heap.NURSERY_CELLS + (long) core * 16L + 8L).store(v);
    }

    /**
     * Count what core {@code core} bumped since the last count into {@link #allocBytes}. Called where a gap is
     * left (filled, sealed) -- not per object, so a bump needs no counter and code other than {@link #alloc} can
     * bump the same cells.
     */
    private static void account(int core)
    {
        long c = cur(core);
        allocBytes = allocBytes + (c - mark[core]);
        mark[core] = c;
    }

    /** Bytes allocated young over the boot: those counted, plus what each core has bumped in its current gap. */
    static long allocatedBytes()
    {
        long n = allocBytes;
        if (on != 0)
        {
            int c = 0;
            while (c < 4)
            {
                n = n + (cur(c) - mark[c]);
                c += 1;
            }
        }
        return n;
    }

    static boolean contains(long w)
    {
        return w >= BASE && w < END;
    }

    /**
     * A block that holds nothing: a gap's header, so the nursery stays walkable by size. Its FILLER bit tells it
     * apart from a fresh raw block (also TIB 0, status = size): a raw word naming a gap -- the allocator's own
     * {@code cur}/{@code lim} locals on the collecting stack do -- pins nothing, where it used to idle the whole
     * rest of the nursery for a cycle (S7-4c).
     */
    private static void filler(long at, long size)
    {
        Address.fromLong(at).store(0L);
        Address.fromLong(at).plus(ObjectModel.STATUS_OFFSET).store(size | FILLER);
        cross(at, size);
    }

    /** The block [at, at + size) begins every card whose first byte it holds: record it there. */
    private static void cross(long at, long size)
    {
        long k = (at - BASE + (1L << CARD_SHIFT) - 1L) >> CARD_SHIFT;
        long last = (at + size - 1L - BASE) >> CARD_SHIFT;
        while (k <= last)
        {
            Address.fromLong(CROSS + (k << 3)).store(at);
            k += 1L;
        }
    }

    // ---- allocation --------------------------------------------------------------------------------------------

    /**
     * {@code size} bytes in this core's nursery, header zeroed and status = size; zero when the nursery cannot
     * serve it (the caller allocates mature). IRQs masked (Heap.allocAs). An exhausted nursery asks for a minor
     * collection once.
     */
    static Address alloc(int size)
    {
        if (closed != 0)
        {
            return Address.zero();                     // see afterFull: the mature heap could not take the nurseries
        }
        int core = (int) (Magic.readMPIDR() & 3L);
        long aligned = ((long) size + 7L) & -8L;
        if (aligned < (long) ObjectModel.HEADER_SIZE)
        {
            aligned = (long) ObjectModel.HEADER_SIZE;
        }
        int tries = 0;
        while (true)
        {
            long c = cur(core);
            long l = lim(core);
            long want = aligned;
            if (l - c - want == 8L)
            {
                want = want + 8L;                      // never leave an 8-byte hole: no header fits it
            }
            if (c + want <= l)
            {
                setCur(core, c + want);
                Address p = Address.fromLong(c);
                p.store(0L);
                p.plus(ObjectModel.STATUS_OFFSET).store(want);
                Address z = p.plus(ObjectModel.HEADER_SIZE);
                Address e = p.plus(want);
                while (z.LT(e))
                {
                    z.store(0L);
                    z = z.plus(8);
                }
                if (((c - 1L) ^ (c + want - 1L)) >= (1L << CARD_SHIFT))
                {
                    cross(c, want);                    // a card's first byte falls in this block
                }
                return p;
            }
            if (l > c)
            {
                filler(c, l - c);                      // the rest of this gap, so a walk can cross it
            }
            account(core);                             // this gap's bumps, before cur leaves it
            setCur(core, l);
            mark[core] = l;
            int g = gapIdx[core] + 1;
            if (g < gapN[core])
            {
                gapIdx[core] = g;
                setCur(core, gapLo[core * GAPS + g]);
                setLim(core, gapHi[core * GAPS + g]);
                mark[core] = gapLo[core * GAPS + g];
                continue;
            }
            if (tries > 0)
            {
                return Address.zero();
            }
            tries += 1;
            minorOnly = 1;
            Heap.gcPressure += 1;
            Magic.gc();                                // spills x19..x28: the callers' frames are walkable
            minorOnly = 0;
        }
    }

    /** 1 while the nurseries take no allocation ({@link #afterFull}); how often that began, and the room seen last. */
    static int closed;
    static long closedN;
    static long roomAfterFull;

    /**
     * The end of a full collection, the world still stopped: can the mature heap take every nursery whole? If
     * not even now, the nurseries CLOSE: each core's gap is filled, so compiled code's inline allocation finds
     * no room and comes to {@link #alloc}, which answers zero, and every object is allocated mature until a later
     * full collection finds the room again. Without this the survivors of the next minor phase had nowhere to
     * go, stayed pinned, and more than the pin list holds halted the VM ({@code nursery: pin list full},
     * MEASURED 2026-12-24 with OomProbe: 537 MB live in 576 MB). With it a heap that is filling up runs out in
     * the mature allocator, which throws {@code OutOfMemoryError} (Heap.outOfMemory). HotSpot's version of the
     * same decision is the full collection it runs when a young one could not be promoted.
     */
    static void afterFull()
    {
        if (on == 0)
        {
            return;
        }
        long need = slot * 4L;
        roomAfterFull = Heap.oldFreeUpTo(need);
        if (roomAfterFull >= need)
        {
            closed = 0;                                // the minor phase of this collection left fresh gaps
            return;
        }
        if (closed == 0)
        {
            closedN = closedN + 1L;
        }
        closed = 1;
        int c = 0;
        while (c < 4)
        {
            if (lim(c) > cur(c))
            {
                filler(cur(c), lim(c) - cur(c));
            }
            account(c);
            setCur(c, lim(c));
            mark[c] = lim(c);
            c += 1;
        }
    }

    /** Before a minor phase: the unused rest of each core's current gap gets its header. */
    private static void seal()
    {
        int c = 0;
        while (c < 4)
        {
            if (lim(c) > cur(c))
            {
                filler(cur(c), lim(c) - cur(c));
            }
            account(c);
            c += 1;
        }
    }

    // ---- the minor phase ---------------------------------------------------------------------------------------

    /** VMGc.gcCollect, the world stopped: evacuate every nursery. */
    static void collect(long scanFrom, long stackTop)
    {
        long t0 = Magic.readCNTPCT_EL0();
        seal();
        cenActive = cenTab != 0L && (minors & (CEN_EVERY - 1L)) == 0L;
        if (cenActive)
        {
            censusWalk();                              // what each Type allocated since the last minor phase
        }
        ctxReset();
        pinN = 0;
        long copied0 = copiedBytes;
        copiedAtMinor = copied0;
        Heap.noCollect = 1;
        // 1. PIN: every word only a guess names, before anything moves.
        StackRoots.minor = 1;
        StackRoots.markStacks(scanFrom, stackTop);
        long t1 = Magic.readCNTPCT_EL0();
        tPin = tPin + (t1 - t0);
        if (t1 - t0 > tPinMax)
        {
            tPinMax = t1 - t0;
        }
        // 2. FORWARD every exact slot.
        StackRoots.minor = 2;
        StackRoots.markStacks(scanFrom, stackTop);
        StackRoots.minor = 0;
        long t2 = Magic.readCNTPCT_EL0();
        tFwd = tFwd + (t2 - t1);
        // Statics are no longer scanned whole (S7-4d''): putstatic, and every raw static store, logs its cell in
        // the slot log, so the remembered set forwards those that changed. VERIFY checks them all after the drain.
        gcMaps();
        long t3 = Magic.readCNTPCT_EL0();
        tRoots = tRoots + (t3 - t2);
        int i = 0;
        while (i < pinN)
        {
            push(Address.fromLong(PINS + (long) i * 8L).loadLong(), CTX);   // residents: scanned in place
            i += 1;
        }
        parPlan = par != 0 && on == 1 && !cenActive && VMGc.parkedCores() > 0;
        if (Pmu.gcInitStub != 0L)
        {
            Pmu.gcBegin();                             // gcpmu=1: this core's copying, counted
        }
        remset();
        long t4 = Magic.readCNTPCT_EL0();
        tRemset = tRemset + (t4 - t3);
        drainAll();
        if (Pmu.gcInitStub != 0L)
        {
            Pmu.gcEndTo(Pmu.gcMinorSum);
        }
        parPlan = false;
        ctxFold();                                     // the workers' counters into the totals; each promotion
                                                       //   buffer's rest back to the free list
        if (on == 2)
        {
            staticCheck = true;                        // every static must now name no evacuated block
            statics();
            heapStatics();
            staticCheck = false;
        }
        Heap.noCollect = 0;
        long t5 = Magic.readCNTPCT_EL0();
        tDrain = tDrain + (t5 - t4);
        IdentityHash.afterMinor();
        long t5b = Magic.readCNTPCT_EL0();
        tRekey = tRekey + (t5b - t5);
        rebuild();
        long t6 = Magic.readCNTPCT_EL0();
        tAfter = tAfter + (t6 - t5);
        if (t6 - t0 > slowTotal)
        {
            slowTotal = t6 - t0;                       // the slowest minor phase, phase by phase (S7-4c)
            slowPin = t1 - t0;
            slowFwd = t2 - t1;
            slowRoots = t3 - t2;
            slowRemset = t4 - t3;
            slowDrain = t5 - t4;
            slowAfter = t6 - t5;
            slowCopied = copiedBytes - copied0;
        }
        minors = minors + 1L;
        if (cenActive)
        {
            cenActive = false;
            censusDecide();
            if (census != 0 && ((minors - 1L) & 127L) == 0L)
            {
                censusPrint();
            }
        }
        survivedLast = copiedBytes - copied0;
        minorTicks = minorTicks + (Magic.readCNTPCT_EL0() - t0);
    }

    /** Pin pass: the stack range [lo, hi) was scanned conservatively. */
    static void pinRange(long lo, long hi)
    {
        long a = lo & -8L;
        while (a < hi)
        {
            pinWord(Address.fromLong(a).loadLong());
            a += 8L;
        }
    }

    /** Pin pass: {@code w} may be a reference -- to any byte of a nursery block. */
    static void pinWord(long w)
    {
        if (!contains(w))
        {
            return;
        }
        long b = blockOf(w);
        if (b == 0L)
        {
            return;
        }
        Address st = Address.fromLong(b).plus(ObjectModel.STATUS_OFFSET);
        long s = st.loadLong();
        if ((s & (RESIDENT | FILLER)) != 0L)
        {
            return;                                    // already pinned, or a gap: nothing lives there
        }
        st.store(s | RESIDENT);
        pinnedTotal = pinnedTotal + 1L;
        addPin(b);
    }

    private static void addPin(long b)
    {
        if (pinN < (int) ((PINS_END - PINS) >> 3))
        {
            Address.fromLong(PINS + (long) pinN * 8L).store(b);
            pinN += 1;
        }
        else
        {
            board.Uart.write(Magic.bytes("nursery: pins this minor="));   // which kind filled it: guesses, or
            VM.printDec(pinN);                                              //   copies that found no mature space
            board.Uart.write(Magic.bytes(" promotion failures (all minors)="));
            VM.printDec((int) promotionFailures);
            board.Uart.write(Magic.bytes(" minors="));
            VM.printDec((int) minors);
            board.Uart.write(Magic.bytes(" fulls="));
            VM.printDec((int) fulls);
            int core = (int) (Magic.readMPIDR() & 3L);                     // the collecting core: copies go to ITS arena
            board.Uart.write(Magic.bytes(" core="));
            VM.printDec(core);
            board.Uart.write(Magic.bytes(" bumpKB="));
            VM.printDec((int) ((Address.fromLong(Heap.PTR_CELL + core * 8L).loadLong()
                    - Heap.arenaBase(core).toLong()) >> 10));
            board.Uart.write(Magic.bytes(" limitKB="));
            VM.printDec((int) ((Heap.arenaLimit(core).toLong() - Heap.arenaBase(core).toLong()) >> 10));
            board.Uart.write(Magic.bytes(" allocSinceGcKB="));
            VM.printDec((int) (Heap.allocSinceGc >> 10));
            board.Uart.write(Magic.bytes(" sizedFreeKB="));               // the arena's swept space: exact-size lists
            VM.printDec((int) (Address.fromLong(Heap.SIZE_BYTES + core * 8L).loadLong() >> 10));
            long general = 0L;                                             // ... and the general first-fit list
            long blocks = 0L;
            long largest = 0L;
            Address f = Address.fromLong(Heap.FREE_CELL + core * 8L).loadAddress();
            while (!f.isZero() && blocks < 10_000_000L)
            {
                long fs = f.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;
                general = general + fs;
                if (fs > largest)
                {
                    largest = fs;
                }
                blocks = blocks + 1L;
                f = f.loadAddress();
            }
            board.Uart.write(Magic.bytes(" generalFreeKB="));
            VM.printDec((int) (general >> 10));
            board.Uart.write(Magic.bytes(" generalBlocks="));
            VM.printDec((int) blocks);
            board.Uart.write(Magic.bytes(" largestFree="));
            VM.printDec((int) largest);
            board.Uart.write(Magic.bytes(" lastFullLiveKB="));
            VM.printDec((int) (VMGc.liveBytes >> 10));
            board.Uart.write(Magic.bytes(" copiedThisMinorKB="));
            VM.printDec((int) ((copiedBytes - copiedAtMinor) >> 10));
            board.Uart.write(Magic.bytes(" survivedLastKB="));
            VM.printDec((int) (survivedLast >> 10));
            board.Uart.write(Magic.bytes(" arenas1to3 liveKB="));
            VM.printDec((int) (VMGc.arenaLive >> 10));
            board.Uart.write(Magic.bytes(" freedKB="));
            VM.printDec((int) (VMGc.arenaFreed >> 10));
            board.Uart.write(Magic.bytes(" trimmedKB="));
            VM.printDec((int) (VMGc.arenaTrimmed >> 10));
            board.Uart.write(Magic.bytes(" promoOtherArena="));
            VM.printDec((int) Heap.promoOtherArena);
            int fc = 0;
            while (fc < 4)                                                 // every place a copy looks, not only this core's
            {
                board.Uart.write(Magic.bytes(" freeKB"));
                VM.printDec(fc);
                board.Uart.putc(0x3D);
                VM.printDec((int) (Heap.oldFreeOf(fc, Long.MAX_VALUE) >> 10));
                fc += 1;
            }
            board.Uart.write(Magic.bytes(" roomAtLastCheckKB="));
            VM.printDec((int) (roomLast >> 10));
            board.Uart.write(Magic.bytes(" roomFulls="));
            VM.printDec((int) roomFulls);
            board.Uart.putc(0x0A);
            halt(Magic.bytes("nursery: pin list full"));
        }
    }

    /** The nursery block holding {@code w}, or 0 (no block). */
    private static long blockOf(long w)
    {
        int core = (int) ((w - BASE) / SLOT_MAX);
        long top = BASE + (long) core * SLOT_MAX + slot;
        if (w >= top)
        {
            return 0L;                                 // past this core's nursery
        }
        long tb = Magic.readCNTPCT_EL0();
        // From the card's recorded start, forward by size: at most a card's worth of blocks. This replaced a
        // whole-nursery walk building a block-start bitmap on the first pin of each core (S7-4d').
        long a = Address.fromLong(CROSS + (((w - BASE) >> CARD_SHIFT) << 3)).loadLong();
        if (a < BASE + (long) core * SLOT_MAX || a > w)
        {
            Uart.write(Magic.bytes("nursery: crossing map names "));
            VM.printHex(a);
            Uart.write(Magic.bytes(" for "));
            VM.printHex(w);
            Uart.putc((byte) 0x0A);
            halt(Magic.bytes("nursery: crossing map"));
            return 0L;
        }
        long n = 0L;
        while (true)
        {
            long size = Address.fromLong(a).plus(ObjectModel.STATUS_OFFSET).loadLong();
            if ((size & FWD) != 0L)
            {
                size = Address.fromLong(a).loadLong();  // forwarded: the status word is the copy, the size is here
            }
            size = size & ObjectModel.STATUS_SIZE_MASK;
            if (size < (long) ObjectModel.HEADER_SIZE || a + size > top)
            {
                corrupt(a, size);
                a = 0L;
                break;
            }
            n += 1L;
            if (w < a + size)
            {
                break;                                 // a filler too: pinWord tells it by its FILLER bit
            }
            a = a + size;
        }
        nBits = nBits + n;
        tBits = tBits + (Magic.readCNTPCT_EL0() - tb);
        return a;
    }

    /** Forward pass: the exact reference slot at {@code a}. */
    static void fwdSlot(long a)
    {
        fwdSlot(a, CTX);                               // a root, forwarded by the collecting core
    }

    /** ... for the copy worker whose context is {@code cx}. */
    private static void fwdSlot(long a, long cx)
    {
        Address sl = Address.fromLong(cx + C_SLOTS);
        sl.store(sl.loadLong() + 1L);
        long w = Address.fromLong(a).loadLong();
        if (w < BASE || w >= END)                      // contains(w), inline: this runs for every slot scanned
        {
            return;
        }
        fwdYoung(a, w, cx);
    }

    /**
     * {@link #fwdSlot} for a slot already read and found to name the nursery ({@code w} in [BASE, END)). The array
     * scan tests the range inline and calls this only for a young slot: MEASURED (Pi, AWFY Havlak, 2026-12-06), the
     * remembered set's logged arrays were 52.9 M slots over 409 minor phases, nearly all mature or null, each a call.
     */
    private static void fwdYoung(long a, long w, long cx)
    {
        Address ys = Address.fromLong(cx + C_YOUNG_SLOTS);
        ys.store(ys.loadLong() + 1L);
        if (staticCheck)
        {
            checkStatic(a, w);
            return;
        }
        long s = Address.fromLong(w + ObjectModel.STATUS_OFFSET).loadLong();
        long n;
        if ((s & FWD) != 0L)                           // forward(), inline: MEASURED (Pi, AWFY Havlak, 2026-12-10)
        {                                              //   many young slots name a block already copied
            n = s & -8L;
        }
        else if ((s & RESIDENT) != 0L)
        {
            n = w;
        }
        else
        {
            n = copy(w, s, cx);
        }
        if (n != w)
        {
            Address.fromLong(a).store(n);
        }
        if (contains(n))
        {
            Address.fromLong(cx + C_YOUNG).store(1L);
        }
    }

    /**
     * The parallel halves of {@link #forward}, OUT OF LINE on purpose. MEASURED (Pi, AWFY Havlak, 2026-12-10): with
     * these loops inside forward's body the SERIAL minor phases took 8.1 s against 6.35 s with them compiled out --
     * the flag off, the branches never taken.
     *
     * <p>A promotion failed in a parallel drain: make the block resident, unless another worker got to it first.
     */
    private static long failPar(long w, long cx, Address st, long s)
    {
        while (!st.attempt(s, s | RESIDENT))           // LL/SC can fail with the word unchanged: only a change loses
        {
            long s2 = st.loadLong();
            if (s2 != s)
            {
                return (s2 & FWD) != 0L ? s2 & -8L : w;   // another worker copied it, or made it resident
            }
        }
        parLock();
        addPin(w);
        promotionFailures = promotionFailures + 1L;
        parUnlock();
        push(w, cx);
        return w;
    }

    /**
     * The copy {@code n} of young block {@code w} is complete; claim the block with it: one compare-and-swap of the
     * status word from {@code s} to {@code n | FWD}. The TIB word is left alone: another worker may be copying this
     * block too, and its copy must carry the Type even if it is then given up. 0 if this worker won; otherwise the
     * address the block lives at (the winner's copy, or itself made resident), with this worker's copy given up.
     */
    private static long claim(Address st, long s, Address n, Address c, long pc, long pe, long w)
    {
        while (!st.attempt(s, n.toLong() | FWD))       // LL/SC can fail with the word unchanged: only a change loses
        {
            long s2 = st.loadLong();
            if (s2 != s)
            {
                if (pc != 0L)
                {
                    c.store(pc);                       // hand the carve back: the buffer's rest starts here again
                    Address.fromLong(pc).store(0L);
                    Address.fromLong(pc + ObjectModel.STATUS_OFFSET).store(pe - pc);
                }
                else
                {
                    n.store(0L);                       // an unnamed block: the next full collection sweeps it
                }
                parLost = parLost + 1L;
                return (s2 & FWD) != 0L ? s2 & -8L : w;
            }
        }
        return 0L;
    }

    /** The address young block {@code w} lives at after this collection: its copy, or itself if resident. */
    private static long forward(long w, long cx)
    {
        long s = Address.fromLong(w + ObjectModel.STATUS_OFFSET).loadLong();
        if ((s & FWD) != 0L)
        {
            return s & -8L;                            // the copy: the status word is `copy | FWD`
        }
        if ((s & RESIDENT) != 0L)
        {
            return w;
        }
        return copy(w, s, cx);
    }

    /**
     * Copy young block {@code w}, whose status word read {@code s} (neither forwarded nor resident), out of the
     * nursery; the address it lives at afterwards. Apart from {@link #forward}'s two tests so a slot naming a block
     * already forwarded -- {@link #fwdYoung} makes the same tests inline -- does not pay this method's frame.
     */
    private static long copy(long w, long s, long cx)
    {
        Address o = Address.fromLong(w);
        Address st = o.plus(ObjectModel.STATUS_OFFSET);
        long size = s & ObjectModel.STATUS_SIZE_MASK;
        if (size < (long) ObjectModel.HEADER_SIZE || size > slot || (w & 7L) != 0L)
        {
            corrupt(w, size);
            return w;
        }
        // The promotion buffer's bump inline (Heap.allocInGc's first case, without the call); anything else -- the
        // buffer spent, a block too big for one -- is the call, timed. MEASURED why (Pi, AWFY Havlak, 2026-12-06): 29.8 M
        // copies in one run, each paying a call and two counter reads that were the timer for the call.
        Address n;
        Address c = Address.fromLong(cx);
        long pc = c.loadLong();                        // C_PLAB_CUR: this worker's buffer
        long pe = c.plus(C_PLAB_END).loadLong();
        long rest = pe - pc - size;
        if (rest >= 0L && size <= (long) Heap.PLAB_MAX_OBJ)
        {
            long want = rest == 8L ? size + 8L : size; // never leave an 8-byte rest
            long nc = pc + want;
            c.store(nc);
            Address.fromLong(pc + ObjectModel.STATUS_OFFSET).store(want);
            if (nc < pe)
            {
                Address.fromLong(nc).store(0L);        // the rest: one unnamed block, so a walk crosses it
                Address.fromLong(nc + ObjectModel.STATUS_OFFSET).store(pe - nc);
            }
            Address pn = c.plus(C_PLAB_CARVES);
            pn.store(pn.loadLong() + 1L);
            n = Address.fromLong(pc);
        }
        else
        {
            pc = 0L;                                   // not carved: nothing to hand back if the claim is lost
            n = slowAlloc(cx, size);
        }
        if (n.isZero())
        {
            if (parOn)
            {
                return failPar(w, cx, st, s);
            }
            st.store(s | RESIDENT);                    // promotion failed: it stays, scanned in place
            addPin(w);                                 // ... so rebuild() keeps it (and a full trace roots it)
            promotionFailures = promotionFailures + 1L;
            push(w, cx);
            return w;
        }
        if (cenActive)
        {
            cenAdd(cenKey(o.loadLong()), 0L, size);    // promoted: this Type's survivors
        }
        n.store(o.loadLong());                         // the TIB
        long k = (long) ObjectModel.HEADER_SIZE;       // the status word is the allocator's (the size handed out)
        Magic.copyWords(n.toLong() + k, w + k, size - k);   // ldp/stp, not a word at a time (S7-4d'''')
        k = size;
        long got = n.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;
        while (k < got)
        {
            n.plus(k).store(0L);                       // past the copy: allocInGc did not zero the block
            k += 8L;
        }
        if ((s & ObjectModel.STATUS_LOCK_MASK) != 0L)  // a locked object: its copy is locked the same (thin locks)
        {
            Address ns = n.plus(ObjectModel.STATUS_OFFSET);
            ns.store(ns.loadLong() | (s & ObjectModel.STATUS_LOCK_MASK));
        }
        // The forwarding address goes in the STATUS word, whole, with FWD: one word, so a parallel collection can
        // install it with one CAS and a reader needs no second load ordered after it. The size it replaces moves
        // to the TIB word, dead now, for the one walk that crosses forwarded blocks: VERIFY's checkStatic, after
        // the drain (blockOf). The pin pass's walks are over before anything is forwarded.
        if (parOn)
        {
            long other = claim(st, s, n, c, pc, pe, w);
            if (other != 0L)
            {
                return other;
            }
        }
        else
        {
            st.store(n.toLong() | FWD);
            o.store(size);
        }
        Address cb = c.plus(C_COPIED_BYTES);
        cb.store(cb.loadLong() + size);
        Address cn = c.plus(C_COPIED_OBJECTS);
        cn.store(cn.loadLong() + 1L);
        long sp = c.plus(C_SP).loadLong();
        if (sp >= c.plus(C_END).loadLong())
        {
            sp = overflow(cx);
        }
        Address.fromLong(sp).store(n.toLong());        // push, inline
        c.plus(C_SP).store(sp + 8L);
        return n.toLong();
    }

    /**
     * A copy the worker's buffer cannot serve -- the buffer spent, a block too big for one: {@link Heap#allocInGc},
     * with this worker's buffer lent to Heap's statics for the call (a refill replaces it there), timed.
     */
    private static Address slowAlloc(long cx, long size)
    {
        long ta = Magic.readCNTPCT_EL0();
        Address c = Address.fromLong(cx);
        boolean locked = parOn;                        // Heap's free lists and its buffer statics: one worker at a time
        if (locked)
        {
            parLock();
        }
        Heap.plabCur = c.loadLong();
        Heap.plabEnd = c.plus(C_PLAB_END).loadLong();
        Heap.plabCore = (int) c.plus(C_PLAB_CORE).loadLong();
        Address n = Heap.allocInGc((int) size);
        c.store(Heap.plabCur);
        c.plus(C_PLAB_END).store(Heap.plabEnd);
        c.plus(C_PLAB_CORE).store((long) Heap.plabCore);
        Heap.plabCur = 0L;
        Heap.plabEnd = 0L;
        if (locked)
        {
            parUnlock();
        }
        tPromoteAlloc = tPromoteAlloc + (Magic.readCNTPCT_EL0() - ta);
        return n;
    }

    /** Before a minor phase's copying: every worker's worklist empty, its flags and counters zero. The collecting
     *  core's worklist is the whole region while it copies alone. */
    private static void ctxReset()
    {
        int k = 0;
        while (k < 4)
        {
            Address c = Address.fromLong(CTX + (long) k * CTX_SIZE);
            long off = 0L;
            while (off < CTX_SIZE)
            {
                c.plus(off).store(0L);
                off += 8L;
            }
            k += 1;
        }
        Address c0 = Address.fromLong(CTX);
        c0.plus(C_SP).store(WORK);
        c0.plus(C_BASE).store(WORK);
        c0.plus(C_END).store(WORK_END);
    }

    /** After the copying: each worker's counters into the totals, and its buffer's rest back to the free list. */
    private static void ctxFold()
    {
        int k = 0;
        while (k < 4)
        {
            Address c = Address.fromLong(CTX + (long) k * CTX_SIZE);
            copiedBytes = copiedBytes + c.plus(C_COPIED_BYTES).loadLong();
            copiedObjects = copiedObjects + c.plus(C_COPIED_OBJECTS).loadLong();
            remYoungSlots = remYoungSlots + c.plus(C_YOUNG_SLOTS).loadLong();
            Heap.promoPlab = Heap.promoPlab + c.plus(C_PLAB_CARVES).loadLong();
            c.plus(C_COPIED_BYTES).store(0L);
            c.plus(C_COPIED_OBJECTS).store(0L);
            c.plus(C_YOUNG_SLOTS).store(0L);
            c.plus(C_PLAB_CARVES).store(0L);
            if (c.plus(C_PLAB_END).loadLong() != 0L)
            {
                Heap.plabCur = c.loadLong();
                Heap.plabEnd = c.plus(C_PLAB_END).loadLong();
                Heap.plabCore = (int) c.plus(C_PLAB_CORE).loadLong();
                Heap.retirePlab();
                c.store(0L);
                c.plus(C_PLAB_END).store(0L);
            }
            k += 1;
        }
    }

    // ---- pretenuring by Type ----------------------------------------------------------------------------------
    // One minor phase in CEN_EVERY walks the nurseries first and counts, per Type, the bytes allocated since the last
    // phase, then the bytes its copies promote. A Type with CEN_MIN_ALLOC allocated in those phases and at least
    // CEN_PCT% of it promoted is PRETENURED: every `new` of it the board's opt tier compiled tests the Type's flag
    // word (flagCell) and, set, calls Heap.allocOld (A64Select, Symbols.HEAP_ALLOC_OLD), so its objects never take a
    // copy. Tested at each allocation, not decided at compile time: hot code compiles before the census has seen
    // enough (MEASURED: decided at compile time, Havlak on the Pi promoted the same 1.46 GB). HotSpot and V8 pretenure by allocation
    // site; by Type is the first step. MEASURED why (virt, AWFY Havlak, 2026-12-07): UnionFindNode, IdentityDictionary
    // $IdEntry, SimpleLoop, Set and IdentitySet survive 93-100% and were 30% of the 1.14 GB promoted; Object[] (68%)
    // and Vector (41%) are mixed and stay young. A flag is never cleared. Rows: {key, allocated, promoted, flag};
    // key = the Type, or a raw array's element size. OFF BY DEFAULT: gcpretenure=1 turns it on, gccensus=1 also
    // prints the table. MEASURED on the Pi (Havlak, 2026-12-07): promoted 1.46 -> 1.13 GB and the drain 5.18 -> 3.56
    // s, but the remembered set 3.39 -> 4.65 s (old objects logged at birth, then holding young ones) and every
    // pretenured object paid Heap.allocOld's masked free-list path instead of a nursery bump: Havlak 25.9 -> 30.3 s.
    // What would make it pay: a mutator-side old bump buffer (the nursery stub's twin) and a cheaper birth log.
    static int census;
    static int pretenureOff = 1;                 // off unless gcpretenure=1: MEASURED a net loss as it stands (below)
    static int pretenuredTypes;
    private static DataReference cenRef;
    private static long cenTab;
    private static boolean cenActive;
    private static final int CEN_N = 2048;
    private static final int CEN_ROW = 32;
    private static final long CEN_EVERY = 16L;
    private static final long CEN_MIN_ALLOC = 1L << 20;          // in the sampled phases: ~16 MB allocated in all
    private static final long CEN_PCT = 90L;

    /**
     * The address of Type {@code type}'s flag word -- its census row, made now if it has none -- or 0 (census off,
     * table full). Compiled code loads it at each {@code new}: rows never move, so the address is a constant.
     */
    static long flagCell(long type)
    {
        if (cenTab == 0L || on == 0 || type == 0L)
        {
            return 0L;
        }
        cenAdd(type, 0L, 0L);
        int h = (int) ((type >>> 3) * 0x9E3779B1L) & (CEN_N - 1);
        int probes = 0;
        while (probes < CEN_N)
        {
            long row = cenTab + (long) h * CEN_ROW;
            if (Address.fromLong(row).loadLong() == type)
            {
                return row + 24L;
            }
            h = (h + 1) & (CEN_N - 1);
            probes += 1;
        }
        return 0L;
    }

    /** After a census phase: flag each class Type (not an array, not raw) that has earned it. */
    private static void censusDecide()
    {
        int i = 0;
        while (i < CEN_N)
        {
            Address row = Address.fromLong(cenTab + (long) i * CEN_ROW);
            long key = row.loadLong();
            if (key > (long) ObjectModel.MAX_RAW_ARRAY_TIB && row.plus(24).loadLong() == 0L)
            {
                long al = row.plus(8).loadLong();
                long pr = row.plus(16).loadLong();
                boolean array = (Address.fromLong(key).loadLong() & ObjectModel.ARRAY_TYPE_TAG_MASK)
                                == ObjectModel.ARRAY_TYPE_TAG;
                if (!array && al >= CEN_MIN_ALLOC && pr * 100L >= al * CEN_PCT)
                {
                    row.plus(24).store(1L);
                    pretenuredTypes += 1;
                }
            }
            i += 1;
        }
    }

    /** A block's census key from its TIB word, or 0 when the word is no TIB (scanSlots' checks): never a guess. */
    private static long cenKey(long tib)
    {
        if (tib <= (long) ObjectModel.MAX_RAW_ARRAY_TIB)
        {
            return tib;
        }
        if (tib < VMGc.META_LOW || tib >= VMGc.META_HIGH || (tib & 7L) != 0L)
        {
            return 0L;
        }
        long type = Address.fromLong(tib).plus(ObjectModel.TIB_TYPE_SLOT * ObjectModel.WORD).loadLong();
        if (type < VMGc.META_LOW || type >= VMGc.META_HIGH || (type & 7L) != 0L)
        {
            return 0L;
        }
        return type;
    }

    private static void cenAdd(long key, long alloc, long prom)
    {
        if (key == 0L)
        {
            return;
        }
        int h = (int) ((key >>> 3) * 0x9E3779B1L) & (CEN_N - 1);
        int probes = 0;
        while (probes < CEN_N)
        {
            Address row = Address.fromLong(cenTab + (long) h * CEN_ROW);
            long k = row.loadLong();
            if (k == key || k == 0L)
            {
                row.store(key);
                row.plus(8).store(row.plus(8).loadLong() + alloc);
                row.plus(16).store(row.plus(16).loadLong() + prom);
                return;
            }
            h = (h + 1) & (CEN_N - 1);
            probes += 1;
        }
    }

    /** Walk each core's nursery from its base to its bump pointer, block by block, counting what was allocated. */
    private static void censusWalk()
    {
        int c = 0;
        while (c < 4)
        {
            long a = BASE + (long) c * SLOT_MAX;
            long e = cur(c);
            while (a < e)
            {
                long st = Address.fromLong(a).plus(ObjectModel.STATUS_OFFSET).loadLong();
                long size = st & ObjectModel.STATUS_SIZE_MASK;
                if (size < (long) ObjectModel.HEADER_SIZE || size > slot)
                {
                    break;                             // not a block start: stop this core's walk
                }
                if ((st & (FILLER | RESIDENT | FWD)) == 0L)
                {
                    cenAdd(cenKey(Address.fromLong(a).loadLong()), size, 0L);
                }
                a = a + size;
            }
            c += 1;
        }
    }

    /** The 20 Types that promoted the most, with what they allocated (no allocation: printing only). */
    private static void censusPrint()
    {
        Uart.write(Magic.bytes("\ngccensus after minor "));
        VM.printDec((int) minors);
        Uart.write(Magic.bytes(": promotedKB allocatedKB survival% Type\n"));
        long done = 0L;                                // bit per printed row is too many: mark by negating
        int n = 0;
        while (n < 20)
        {
            int best = -1;
            long bestP = 0L;
            int i = 0;
            while (i < CEN_N)
            {
                Address row = Address.fromLong(cenTab + (long) i * CEN_ROW);
                long p = row.plus(16).loadLong();
                if (row.loadLong() != 0L && p > bestP)
                {
                    best = i;
                    bestP = p;
                }
                i += 1;
            }
            if (best < 0)
            {
                break;
            }
            Address row = Address.fromLong(cenTab + (long) best * CEN_ROW);
            long key = row.loadLong();
            long al = row.plus(8).loadLong();
            VM.printDec((int) (bestP >> 10));
            Uart.putc(0x20);
            VM.printDec((int) (al >> 10));
            Uart.putc(0x20);
            VM.printDec(al == 0L ? -1 : (int) (bestP * 100L / al));
            Uart.write(row.plus(24).loadLong() != 0L ? Magic.bytes(" OLD ") : Magic.bytes(" "));
            if (key <= (long) ObjectModel.MAX_RAW_ARRAY_TIB)
            {
                Uart.write(Magic.bytes("raw-array/"));
                VM.printDec((int) key);
            }
            else
            {
                long el = Address.fromLong(key).plus(ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET).loadLong();
                long isz = Address.fromLong(key).loadLong();
                if ((isz & ObjectModel.ARRAY_TYPE_TAG_MASK) == ObjectModel.ARRAY_TYPE_TAG)
                {
                    if (el != 0L)
                    {
                        Loader.printTypeName(Address.fromLong(el));
                    }
                    else
                    {
                        Uart.write(Magic.bytes("prim/"));
                        VM.printDec((int) (isz & 0xFFFFL));
                    }
                    Uart.write(Magic.bytes("[]"));
                }
                else
                {
                    Loader.printTypeName(Address.fromLong(key));
                }
            }
            Uart.putc(0x0A);
            row.plus(16).store(-bestP);                // printed: out of the next pick
            done = done + 1L;
            n += 1;
        }
        int i = 0;
        while (i < CEN_N)
        {
            Address row = Address.fromLong(cenTab + (long) i * CEN_ROW);
            long p = row.plus(16).loadLong();
            if (p < 0L)
            {
                row.plus(16).store(-p);
            }
            i += 1;
        }
    }

    private static void push(long b, long cx)
    {
        Address c = Address.fromLong(cx);
        long sp = c.plus(C_SP).loadLong();
        if (sp >= c.plus(C_END).loadLong())
        {
            sp = overflow(cx);
        }
        Address.fromLong(sp).store(b);
        c.plus(C_SP).store(sp + 8L);
    }

    /** Scan each queued block's slots; a copy that still names a resident is remembered (logged). */
    private static void drain(long cx)
    {
        Address c = Address.fromLong(cx);
        Address young = c.plus(C_YOUNG);
        while (true)
        {
            long sp = c.plus(C_SP).loadLong();
            if (sp <= c.plus(C_BASE).loadLong())
            {
                break;
            }
            sp = sp - 8L;
            c.plus(C_SP).store(sp);
            long b = Address.fromLong(sp).loadLong();
            young.store(0L);
            if ((b & 1L) != 0L)
            {
                queuedSlot(b - 1L, cx);
                continue;
            }
            scanSlots(b, cx);
            if (young.loadLong() != 0L)
            {
                WriteBarrier.log(b);                   // mature (a copy) -> a resident: next cycle's remembered set
                logDrain = logDrain + 1L;
            }
        }
    }

    /** The image statics by their kind maps: the reference slots (not data, not code). */
    private static void statics()
    {
        long start = VM.staticsStart;
        long end = VM.staticsEnd;
        long map = VM.staticsMap;
        if (map == 0L || PreciseTrace.on == 0)
        {
            halt(Magic.bytes("nursery: the statics have no kind map"));
        }
        int slots = (int) ((end - start) >> 3);
        long longs = (long) ((slots + 63) >> 6);
        Address refs = Address.fromLong(map);
        Address datas = refs.plus(longs * 8L);
        int s = 0;
        while (s < slots)
        {
            long rw = refs.plus((long) (s >> 6) * 8L).loadLong();
            long dw = datas.plus((long) (s >> 6) * 8L).loadLong();
            if (rw == 0L && (s & 63) == 0)
            {
                s += 64;
                continue;
            }
            long bit = 1L << (s & 63);
            if ((rw & bit) != 0L && (dw & bit) == 0L)
            {
                fwdSlot(start + (long) s * 8L);
            }
            s += 1;
        }
    }

    private static boolean staticCheck;

    /**
     * VERIFY, after the drain: a static naming a young block that is not resident was never forwarded -- a raw
     * static store nothing logged (S7-4d''). Its block has been copied, so the static names the stale original.
     */
    private static void checkStatic(long a, long w)
    {
        long b = blockOf(w);
        if (b != 0L && (Address.fromLong(b).plus(ObjectModel.STATUS_OFFSET).loadLong() & RESIDENT) != 0L)
        {
            return;
        }
        Uart.write(Magic.bytes("nursery: an UNLOGGED STATIC at "));
        VM.printHex(a);
        Uart.write(Magic.bytes(" names "));
        VM.printHex(w);
        if (a >= VM.staticsStart && a < VM.staticsEnd)
        {
            Uart.write(Magic.bytes(" (image statics, offset "));
            VM.printDec((int) (a - VM.staticsStart));
            Uart.write(Magic.bytes(" in out/statics-map.txt)"));
        }
        else
        {
            Uart.write(Magic.bytes(" (a heap statics block)"));
        }
        Uart.putc((byte) 0x0A);
        halt(Magic.bytes("nursery: a static store was not logged"));
    }

    /** Heap statics blocks (classes loaded on the metal); since S7-4d'' only VERIFY's check walks them. */
    private static void heapStatics()
    {
        int i = 0;
        while (i < ClassRegistry.clCount)
        {
            RVMClass cb = ClassRegistry.clTab[i];
            if (cb != null && !cb.statics.isZero())
            {
                long p = cb.statics.toLong() - (long) ObjectModel.HEADER_SIZE;   // the block
                if (p >= Heap.BASE && p < VMGc.META_HIGH)
                {
                    scanSlots(p, CTX);
                }
            }
            i += 1;
        }
    }

    /** The JIT local table's map entries: each names a heap int[] by its first element. */
    private static void gcMaps()
    {
        if (VM.jitLocalTable.isZero())
        {
            return;
        }
        long i = 0L;
        while (i < VM.jitLocalCount)
        {
            Address e = VM.jitLocalTable.plus(i * 24L + 16L);
            long m = e.loadLong();
            if (m > 0L && contains(m - (long) ObjectModel.ARRAY_BASE_OFFSET))
            {
                long n = forward(m - (long) ObjectModel.ARRAY_BASE_OFFSET, CTX);
                e.store(n + (long) ObjectModel.ARRAY_BASE_OFFSET);
            }
            i += 1L;
        }
    }

    /**
     * The remembered set: every object the barrier logged since the last collection (image and heap, below
     * {@link Symbols#LOG_SPAN}). Its slots are forwarded; its bit is cleared unless one still names a resident.
     */
    private static void remset()
    {
        remN = 0L;
        Address.fromLong(CTX + C_SLOTS).store(0L);
        if (on == 2)
        {
            sumPhase = 1;
            outsideRanges();                                               // before: every writer set the summary too
            sumPhase = 2;
        }
        remsetRange(0x80000L, Heap.IMAGE_CEILING);                         // the image's objects
        int c = 0;
        while (c < 4)
        {
            remsetRange(Heap.arenaBase(c).toLong(), Address.fromLong(Heap.PTR_CELL + c * 8L).loadLong());
            c += 1;
        }
        remsetRange(Heap.LARGE_BASE, Address.fromLong(Heap.LARGE_PTR_CELL).loadLong());
        if (on == 2)
        {
            outsideRanges();
        }
        remembered = remN;
        remObjects = remObjects + remN;
        remSlots = remSlots + Address.fromLong(CTX + C_SLOTS).loadLong();
        if (remN > rememberedMax)
        {
            rememberedMax = remN;
        }
    }

    private static long remN;
    private static int sumPhase;                                          // VERIFY: 1 = before the scan, 2 = after

    /**
     * The logged objects in {@code [lo, hi)}: S7-4b scans only where objects can be -- the image, each arena up to
     * its bump pointer, the large region up to its top -- not the whole 480 MiB span (7.5 MiB of bitmap, 53% of a
     * minor phase on virt). S7-4d reads the SUMMARY first ({@link Symbols#LOG_SUMMARY}, one byte per 32 KiB, dirtied (zeroed)
     * with every bit) and scans only the 64 bitmap words of a window it marks. A window that ends with nothing
     * logged has its byte cleared -- but only when it lies wholly inside this range, since the rest of it belongs
     * to a range scanned separately (or to none).
     */
    private static void remsetRange(long lo, long hi)
    {
        if (hi <= lo)
        {
            return;
        }
        long wLo = Symbols.LOG_BITMAP + ((lo >> 9) << 3);
        long wHi = Symbols.LOG_BITMAP + (((hi + 511L) >> 9) << 3);
        long s = lo >> 15;
        long sEnd = (hi + 32767L) >> 15;
        while (s < sEnd)
        {
            if ((s & 7L) == 0L && s + 8L <= sEnd
                && Address.fromLong(Symbols.LOG_SUMMARY + s).loadLong() == -1L)
            {
                s += 8L;                               // eight clean windows in one load (S7-4d')
                continue;
            }
            Address sb = Address.fromLong(Symbols.LOG_SUMMARY + s);
            if (sb.loadByte() == 0)                    // zero = dirty
            {
                remWindows = remWindows + 1L;
                long w0 = Symbols.LOG_BITMAP + (s << 9);  // the window's 64 bitmap words
                long w1 = w0 + 512L;
                boolean whole = w0 >= wLo && w1 <= wHi;
                long w = w0 > wLo ? w0 : wLo;
                long e = w1 < wHi ? w1 : wHi;
                boolean kept = false;
                long slotDelta = Symbols.SLOT_BITMAP - Symbols.LOG_BITMAP;
                while (w < e)
                {
                    // Test the two words here and call only for a set one: most of a dirty window's 128 words
                    // are zero, and a call per word was most of this scan (S7-4d'''').
                    if (Address.fromLong(w).loadLong() != 0L && remsetWord(w, CTX))
                    {
                        kept = true;
                    }
                    if (Address.fromLong(w + slotDelta).loadLong() != 0L && remsetSlots(w + slotDelta, CTX))
                    {
                        kept = true;
                    }
                    w += 8L;
                }
                if (whole && !kept)
                {
                    sb.store((byte) -1);                // clean
                }
            }
            s += 1L;
        }
    }

    /** One bitmap word at {@code w}: scan each logged object; keep the bits of those that still name a resident.
     *  True if any bit is kept. */
    private static boolean remsetWord(long w, long cx)
    {
        Address c = Address.fromLong(cx);
        Address wa = Address.fromLong(w);
        long bits = wa.loadLong();
        if (bits == 0L)
        {
            return false;
        }
        long base = (w - Symbols.LOG_BITMAP) << 6;     // word k (byte 8k) covers [512k, 512k+512)
        if (parPlan)
        {
            // The drain will be parallel: only QUEUE each logged object here, and clear its bit. The worker that
            // scans it logs it again if it still names a resident (as the drain does for a copy), which dirties the
            // summary byte this window may be about to lose.
            while (bits != 0L)
            {
                int b = lowBit(bits);
                bits = bits & (bits - 1L);
                long o = base + ((long) b << 3);
                remN = remN + 1L;
                if (o >= Heap.BASE && (Address.fromLong(o).plus(ObjectModel.STATUS_OFFSET).loadLong()
                                       & Heap.FREE_FLAG) != 0L)
                {
                    continue;                          // freed since (a full collection clears these)
                }
                queue(o);
            }
            wa.store(0L);
            return false;
        }
        long keep = 0L;
        while (bits != 0L)
        {
            int b = lowBit(bits);
            bits = bits & (bits - 1L);
            long o = base + ((long) b << 3);
            remN = remN + 1L;
            if (o >= Heap.BASE && (Address.fromLong(o).plus(ObjectModel.STATUS_OFFSET).loadLong()
                                   & Heap.FREE_FLAG) != 0L)
            {
                continue;                              // freed since (a full collection clears these)
            }
            c.plus(C_YOUNG).store(0L);
            c.plus(C_ARRAY).store(0L);
            long s0 = c.plus(C_SLOTS).loadLong();
            long y0 = c.plus(C_YOUNG_SLOTS).loadLong();
            scanSlots(o, cx);
            if (c.plus(C_ARRAY).loadLong() != 0L)
            {
                remArrYoung = remArrYoung + (c.plus(C_YOUNG_SLOTS).loadLong() - y0);
                long n = c.plus(C_SLOTS).loadLong() - s0;
                remArrObjects = remArrObjects + 1L;
                remArrSlots = remArrSlots + n;
                if (n >= 256L)
                {
                    remBigObjects = remBigObjects + 1L;
                    remBigSlots = remBigSlots + n;
                }
            }
            if (c.plus(C_YOUNG).loadLong() != 0L)
            {
                keep = keep | (1L << b);
                remKeptObjects = remKeptObjects + 1L;
            }
        }
        wa.store(keep);
        return keep != 0L;
    }

    /**
     * One slot-log word at {@code w} (S7-4d'): each bit is an array ELEMENT an {@code aastore} wrote, forwarded on its
     * own; keep the bits of those that still name a resident. True if any bit is kept. Nothing in the mature heap is
     * freed between full collections, and a full collection clears these, so a bit always names a live element.
     */
    private static boolean remsetSlots(long w, long cx)
    {
        Address young = Address.fromLong(cx + C_YOUNG);
        Address wa = Address.fromLong(w);
        long bits = wa.loadLong();
        if (bits == 0L)
        {
            return false;
        }
        long base = (w - Symbols.SLOT_BITMAP) << 6;
        if (parPlan)
        {
            while (bits != 0L)                         // as remsetWord: queue each logged slot, tagged with bit 0
            {
                int b = lowBit(bits);
                bits = bits & (bits - 1L);
                remSlotBits = remSlotBits + 1L;
                queue((base + ((long) b << 3)) | 1L);
            }
            wa.store(0L);
            return false;
        }
        long keep = 0L;
        while (bits != 0L)
        {
            int b = lowBit(bits);
            bits = bits & (bits - 1L);
            remSlotBits = remSlotBits + 1L;
            young.store(0L);
            fwdSlot(base + ((long) b << 3), cx);
            if (young.loadLong() != 0L)
            {
                keep = keep | (1L << b);
            }
        }
        wa.store(keep);
        return keep != 0L;
    }

    /** VERIFY: a logged bit outside the ranges {@link #remset} scans would be a remembered object it never saw. */
    private static void outsideRanges()
    {
        outsideRanges(Symbols.LOG_BITMAP);
        outsideRanges(Symbols.SLOT_BITMAP);                               // ... and the slot log's (S7-4d')
    }

    private static void outsideRanges(long bitmap)
    {
        long w = bitmap;
        long end = bitmap + (Symbols.LOG_SPAN >> 6);
        while (w < end)
        {
            if (Address.fromLong(w).loadLong() != 0L)
            {
                long a = (w - bitmap) << 6;
                if (Address.fromLong(Symbols.LOG_SUMMARY + (a >> 15)).loadByte() != 0)
                {
                    Uart.write(Magic.bytes(bitmap == Symbols.SLOT_BITMAP
                        ? "nursery: a logged SLOT its summary byte does not mark @"
                        : "nursery: a logged object its summary byte does not mark @"));
                    VM.printHex(a);
                    Uart.write(Magic.bytes(sumPhase == 1 ? " (before the scan: a writer skipped it) word=" : " (after the scan) word="));
                    VM.printHex(Address.fromLong(w).loadLong());
                    long bits = Address.fromLong(w).loadLong();
                    long o = a + ((long) lowBit(bits) << 3);
                    Uart.write(Magic.bytes(" obj="));
                    VM.printHex(o);
                    Uart.write(Magic.bytes(" tib="));
                    VM.printHex(Address.fromLong(o).loadLong());
                    Uart.write(Magic.bytes(" status="));
                    VM.printHex(Address.fromLong(o).plus(8L).loadLong());
                    Uart.write(Magic.bytes(" minors="));
                    VM.printHex(minors);
                    Uart.putc(0x0A);
                    halt(Magic.bytes("nursery: log summary misses a logged object"));
                }
                if (!inScanned(a))
                {
                    Uart.write(Magic.bytes(bitmap == Symbols.SLOT_BITMAP
                        ? "nursery: a logged SLOT outside the remembered-set ranges @"
                        : "nursery: a logged object outside the remembered-set ranges @"));
                    VM.printHex(a);
                    Uart.putc(0x0A);
                    halt(Magic.bytes("nursery: remembered-set ranges miss a logged object"));
                }
            }
            w += 8L;
        }
    }

    private static boolean inScanned(long a)
    {
        if (a + 512L > 0x80000L && a < Heap.IMAGE_CEILING)
        {
            return true;
        }
        int c = 0;
        while (c < 4)
        {
            if (a + 512L > Heap.arenaBase(c).toLong() && a < Address.fromLong(Heap.PTR_CELL + c * 8L).loadLong())
            {
                return true;
            }
            c += 1;
        }
        return a + 512L > Heap.LARGE_BASE && a < Address.fromLong(Heap.LARGE_PTR_CELL).loadLong();
    }

    /** The index of the lowest set bit of {@code x} (nonzero). */
    static int lowBit(long x)
    {
        int i = 0;
        long v = x;
        if ((v & 0xFFFF_FFFFL) == 0L)
        {
            v = v >>> 32;
            i += 32;
        }
        if ((v & 0xFFFFL) == 0L)
        {
            v = v >>> 16;
            i += 16;
        }
        if ((v & 0xFFL) == 0L)
        {
            v = v >>> 8;
            i += 8;
        }
        while ((v & 1L) == 0L)
        {
            v = v >>> 1;
            i += 1;
        }
        return i;
    }

    /** Forward the object-reference slots of the object or statics block at {@code o} (heap or image). */
    static void scanSlots(long o, long cx)
    {
        Address b = Address.fromLong(o);
        long tibw = b.loadLong();
        if (tibw == 0L || tibw <= (long) ObjectModel.MAX_RAW_ARRAY_TIB)
        {
            return;                                    // bytes, or a raw array: no references
        }
        if (PreciseTrace.isLayout(tibw))
        {
            if (PreciseTrace.layoutKind(tibw) == ObjectModel.LAYOUT_STATICS)
            {
                staticsBlock(b, tibw, cx);
            }
            return;                                    // other layouts hold data and code references only
        }
        if (tibw < VMGc.META_LOW || tibw >= VMGc.META_HIGH || (tibw & 7L) != 0L)
        {
            unknown(b);
            return;
        }
        long type = Address.fromLong(tibw).plus(ObjectModel.TIB_TYPE_SLOT * ObjectModel.WORD).loadLong();
        if (type < VMGc.META_LOW || type >= VMGc.META_HIGH || (type & 7L) != 0L)
        {
            unknown(b);
            return;
        }
        Address t = Address.fromLong(type);
        long isz = t.plus(ObjectModel.TYPE_INSTANCE_SIZE_OFFSET).loadLong();
        if ((isz & ObjectModel.ARRAY_TYPE_TAG_MASK) == ObjectModel.ARRAY_TYPE_TAG)
        {
            boolean refs = t.plus(ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET).loadLong() != 0L
                           || (isz & ObjectModel.ARRAY_REF_ELEMS) != 0L;
            if ((isz & 0xFFFFL) != (long) ObjectModel.WORD || !refs
                || (isz & (ObjectModel.ARRAY_DATA_ELEMS | ObjectModel.ARRAY_CODE_ELEMS)) != 0L)
            {
                return;
            }
            long len = b.plus(ObjectModel.ARRAY_LENGTH_OFFSET).loadLong();
            long a = o + (long) ObjectModel.ARRAY_BASE_OFFSET;
            long e = a + len * 8L;
            Address sl = Address.fromLong(cx + C_SLOTS);
            sl.store(sl.loadLong() + len);
            Address.fromLong(cx + C_ARRAY).store(1L);
            if (parOn && len >= 2L * CHUNK)
            {
                chunks(a, e);                          // whole chunks, counted back from the end, to the pool
                chunkTail(a, a + ((e - a) % (CHUNK * 8L)), cx);   // ... and the short rest at the front, here
                return;
            }
            // Prefetch the young block named AHEAD elements on: forwarding it reads its status word, in a nursery
            // far bigger than L2, and the loads between here and there overlap that miss instead of waiting on it.
            long pe = e - AHEAD * 8L;
            while (a < e)
            {
                if (a < pe)
                {
                    long p = Address.fromLong(a + AHEAD * 8L).loadLong();
                    if (p >= BASE && p < END)
                    {
                        Magic.prefetch(p);
                    }
                }
                long w = Address.fromLong(a).loadLong();
                if (w >= BASE && w < END)              // only a young slot is a call (fwdYoung)
                {
                    fwdYoung(a, w, cx);
                }
                a += 8L;
            }
            return;
        }
        long r0 = t.plus(ObjectModel.TYPE_REFKIND_OFFSET).loadLong();
        if ((r0 & 1L) == 0L)
        {
            unknown(b);
            return;
        }
        long r1 = t.plus(ObjectModel.TYPE_REFKIND_OFFSET + 8).loadLong();
        long d0 = t.plus(ObjectModel.TYPE_DATAKIND_OFFSET).loadLong();
        long d1 = t.plus(ObjectModel.TYPE_DATAKIND_OFFSET + 8).loadLong();
        long size = b.plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;
        if (size == 0L)
        {
            size = isz & 0xFFFF_FFFFL;                 // an image object: no size in its status word
        }
        long slots = (size - (long) ObjectModel.HEADER_SIZE) >> 3;
        // Only the reference slots, by their set bits (S7-4d''''), not every slot tested in turn. Slot i is bit
        // i+1 of r0 (bit 0 marks a valid map) for i < 63, and bit i-63 of r1 up to TYPE_REFMAP_MAX_SLOT (126).
        long first = o + (long) ObjectModel.HEADER_SIZE;
        long m0 = (r0 & ~d0) >>> 1;
        if (slots < 63L)
        {
            m0 = m0 & ((1L << (int) slots) - 1L);
        }
        while (m0 != 0L)
        {
            int bit = lowBit(m0);
            m0 = m0 & (m0 - 1L);
            fwdSlot(first + ((long) bit << 3), cx);
        }
        if (slots > 63L)
        {
            long m1 = r1 & ~d1;
            if (slots - 63L < 64L)
            {
                m1 = m1 & ((1L << (int) (slots - 63L)) - 1L);
            }
            while (m1 != 0L)
            {
                int bit = lowBit(m1);
                m1 = m1 & (m1 - 1L);
                fwdSlot(first + ((long) (63 + bit) << 3), cx);
            }
        }
    }

    /** A statics block's reference slots (kind bitmaps after the slots, as Heap.allocStatics lays them out). */
    private static void staticsBlock(Address b, long layout, long cx)
    {
        Address p = b.plus(ObjectModel.HEADER_SIZE);
        int n = (int) (layout >>> 8);
        int words = ObjectModel.staticsMapWords(n);
        Address refs = p.plus((n + 1) * 8L);
        Address datas = refs.plus(words * 8L);
        int s = 0;
        while (s < n)
        {
            long bit = 1L << (s & 63);
            boolean r = (refs.plus((s >> 6) * 8L).loadLong() & bit) != 0L;
            boolean d = (datas.plus((s >> 6) * 8L).loadLong() & bit) != 0L;
            if (r && !d)
            {
                fwdSlot(p.toLong() + (long) s * 8L, cx);
            }
            s += 1;
        }
    }

    /** A logged object with no precise layout: none has been seen (S6c's fallbacks are 0); say so if one is. */
    private static void unknown(Address b)
    {
        unknownBlocks = unknownBlocks + 1L;
        if (unknownBlocks <= 4L)
        {
            Uart.write(Magic.bytes("nursery: a logged block with no precise layout @"));
            VM.printHex(b.toLong());
            Uart.write(Magic.bytes(" header "));
            VM.printHex(b.loadLong());
            Uart.putc((byte) 0x0A);
        }
    }

    /**
     * After the copy: each core's free runs are what is not resident; residents become ordinary young blocks. The
     * residents are exactly the pin list ({@link #pinWord}, and {@link #forward}'s promotion failures), so the gaps
     * come from sorting it -- S7-4d'' -- not from walking every block of every nursery by size (22 of 67 ms of minor
     * phases on virt). VERIFY still walks, to check what this built.
     */
    private static void rebuild()
    {
        sortPins();
        int i = 0;
        int c = 0;
        while (c < 4)
        {
            long base = BASE + (long) c * SLOT_MAX;
            long top = base + slot;
            int n = 0;
            long run = base;
            while (i < pinN)
            {
                long b = Address.fromLong(PINS + (long) i * 8L).loadLong();
                if (b >= top)
                {
                    break;                             // the next core's
                }
                Address st = Address.fromLong(b).plus(ObjectModel.STATUS_OFFSET);
                long size = st.loadLong() & ObjectModel.STATUS_SIZE_MASK;
                if (size < (long) ObjectModel.HEADER_SIZE || b + size > top || b < run)
                {
                    corrupt(b, size);
                }
                st.store(size | (st.loadLong() & ObjectModel.STATUS_LOCK_MASK));   // no longer RESIDENT; still locked
                if (b > run)
                {
                    n = gap(c, n, run, b);
                }
                run = b + size;
                i += 1;
            }
            if (run < top)
            {
                n = gap(c, n, run, top);
            }
            gapN[c] = n;
            gapIdx[c] = 0;
            if (n > 0)
            {
                setCur(c, gapLo[c * GAPS]);
                setLim(c, gapHi[c * GAPS]);
            }
            else
            {
                setCur(c, top);
                setLim(c, top);
            }
            mark[c] = cur(c);
            c += 1;
        }
        if (on == 2)
        {
            checkRebuild();
        }
    }

    /** The pin list in address order: an insertion sort (a few dozen entries, a few thousand at most). */
    private static void sortPins()
    {
        int i = 1;
        while (i < pinN)
        {
            long v = Address.fromLong(PINS + (long) i * 8L).loadLong();
            int j = i - 1;
            while (j >= 0 && Address.fromLong(PINS + (long) j * 8L).loadLong() > v)
            {
                Address.fromLong(PINS + (long) (j + 1) * 8L).store(Address.fromLong(PINS + (long) j * 8L).loadLong());
                j -= 1;
            }
            Address.fromLong(PINS + (long) (j + 1) * 8L).store(v);
            i += 1;
        }
    }

    /**
     * VERIFY: walk every nursery by size, as the rebuild used to. Every block must be well formed and none still
     * RESIDENT, and each recorded gap must be a FILLER of exactly its size -- what the sorted pin list missed would
     * show here as a resident left marked, or a gap over a live block.
     */
    private static void checkRebuild()
    {
        int c = 0;
        while (c < 4)
        {
            long o = BASE + (long) c * SLOT_MAX;
            long top = o + slot;
            while (o < top)
            {
                long s = Address.fromLong(o).plus(ObjectModel.STATUS_OFFSET).loadLong();
                long size = s & ObjectModel.STATUS_SIZE_MASK;
                if (size < (long) ObjectModel.HEADER_SIZE || o + size > top || (s & RESIDENT) != 0L)
                {
                    corrupt(o, s);
                    break;
                }
                o = o + size;
            }
            int g = 0;
            while (g < gapN[c])
            {
                long lo = gapLo[c * GAPS + g];
                long s = Address.fromLong(lo).plus(ObjectModel.STATUS_OFFSET).loadLong();
                if ((s & FILLER) == 0L || (s & ObjectModel.STATUS_SIZE_MASK) != gapHi[c * GAPS + g] - lo)
                {
                    corrupt(lo, s);
                }
                g += 1;
            }
            c += 1;
        }
    }

    /** Record the free run [lo, hi) of core {@code c}'s nursery as gap {@code n}; returns the next index. */
    private static int gap(int c, int n, long lo, long hi)
    {
        filler(lo, hi - lo);
        if (on == 2)
        {
            Address p = Address.fromLong(lo + (long) ObjectModel.HEADER_SIZE);
            Address e = Address.fromLong(hi);
            while (p.LT(e))
            {
                p.store(POISON);
                p = p.plus(8);
            }
        }
        if (n >= GAPS)
        {
            return n;                                  // too fragmented: this run waits for the next collection
        }
        gapLo[c * GAPS + n] = lo;
        gapHi[c * GAPS + n] = hi;
        return n + 1;
    }

    // ---- addresses nothing rewrites -----------------------------------------------------------------------------

    /**
     * An OLD copy of the young object {@code o}, header and all, or {@code o} itself when it is not young. For an
     * object whose address is about to be BAKED where no collection can rewrite it -- a proxy thunk's Method
     * literal. Only for objects whose identity no caller relies on (a reflective Method is a fresh copy anyway).
     * The copy may name young objects, so it is logged for the remembered set.
     */
    static long tenure(long o)
    {
        if (!contains(o))
        {
            return o;
        }
        long size = Address.fromLong(o).plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;
        long c = Heap.allocOld((int) size).toLong();
        Address.fromLong(c).store(Address.fromLong(o).loadLong());     // the TIB; the status word is the copy's own
        long i = 16L;
        while (i < size)
        {
            Address.fromLong(c).plus(i).store(Address.fromLong(o).plus(i).loadLong());
            i += 8L;
        }
        WriteBarrier.log(c);
        return c;
    }

    // ---- the full collection after a minor phase ---------------------------------------------------------------

    /** Full trace: the residents are roots (their referents marked; their nursery referents re-logged). */
    static void markResidents()
    {
        int i = 0;
        while (i < pinN)
        {
            long b = Address.fromLong(PINS + (long) i * 8L).loadLong();
            long size = Address.fromLong(b).plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;
            VMGc.scanSrc = b;
            PreciseTrace.scanBlock(Address.fromLong(b), size);
            VMGc.scanSrc = 0L;
            i += 1;
        }
    }

    /**
     * Full trace: an exact word names the nursery. After the minor phase only residents live there, so the block
     * holding it ({@link VMGc#scanSrc}, a heap block) is remembered; with {@code gcnursery=2}, a word naming anything
     * but a block that is still there is a STALE reference -- the evacuated copy is elsewhere and this word was not
     * updated.
     */
    static void fullEdge(long w)
    {
        long src = VMGc.scanSrc;
        if (src > 0L)
        {
            WriteBarrier.log(src);
            logFullEdge = logFullEdge + 1L;
        }
        if (on != 2)
        {
            return;
        }
        long s = Address.fromLong(w).plus(ObjectModel.STATUS_OFFSET).loadLong();
        long tibw = Address.fromLong(w).loadLong();
        if ((s & FWD) == 0L && tibw != POISON && s != POISON)
        {
            return;
        }
        staleRefs = staleRefs + 1L;
        if (stalePrinted < 12)
        {
            stalePrinted += 1;
            Uart.write(Magic.bytes("NURSERY STALE: a reference into evacuated space w="));
            VM.printHex(w);
            if (src > 0L)
            {
                Uart.write(Magic.bytes(" from block "));
                VM.printHex(src);
                Uart.write(Magic.bytes(" type "));
                HeapShadow.printTypeOf(Address.fromLong(src).loadLong());
                Uart.write(Magic.bytes(" tib "));
                VM.printHex(Address.fromLong(src).loadLong());
                Uart.write(Magic.bytes(" status "));
                VM.printHex(Address.fromLong(src).plus(ObjectModel.STATUS_OFFSET).loadLong());
                long ssz = Address.fromLong(src).plus(ObjectModel.STATUS_OFFSET).loadLong() & ObjectModel.STATUS_SIZE_MASK;
                long off = 16L;
                while (off < ssz && off < 4096L)
                {
                    if (Address.fromLong(src).plus(off).loadLong() == w)
                    {
                        Uart.write(Magic.bytes(" at +"));
                        VM.printHex(off);
                    }
                    off += 8L;
                }
                Address st0 = Address.fromLong(Address.fromLong(src).loadLong()).plus(ObjectModel.TIB_TYPE_SLOT * ObjectModel.WORD).loadAddress();
                int up = 0;
                while (!st0.isZero() && up < 6)
                {
                    Uart.write(Magic.bytes(" < "));
                    Loader.printTypeName(st0);
                    st0 = st0.plus(ObjectModel.TYPE_SUPER_OFFSET).loadAddress();
                    up += 1;
                }

            }
            else
            {
                Uart.write(Magic.bytes(" from a root"));
            }
            Uart.putc((byte) 0x0A);
        }
    }

    private static void corrupt(long o, long size)
    {
        Uart.write(Magic.bytes("nursery: a block with a bad size @"));
        VM.printHex(o);
        Uart.write(Magic.bytes(" size "));
        VM.printHex(size);
        Uart.putc((byte) 0x0A);
        halt(Magic.bytes("nursery: corrupt"));
    }

    private static void halt(byte[] why)
    {
        Uart.write(why);
        Uart.putc((byte) 0x0A);
        while (true)
        {
            Magic.wfe();
        }
    }
}
