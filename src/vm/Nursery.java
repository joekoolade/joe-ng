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
    static final long END = BASE + 4L * SLOT_MAX;               // 0x2080_0000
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

    /** Bytes per core's nursery ({@code nursery=<KB>}, default 8 MiB = {@link #SLOT_MAX}, the whole reserved
     *  slot). S7-5 measured 2/4/8 MiB on the Pi: 8 had one full collection fewer, the shortest minor pauses (longest
     *  12 ms vs 34 at 4 MiB) and the same FrameBench. */
    static long slot = SLOT_MAX;

    static final long FWD = 1L;                                  // status bit 0: forwarded, the copy in the TIB word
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

    private static long workSp;
    private static int pinN;
    private static boolean stillYoung;                           // the last slot forwarded still names the nursery

    // Statistics (/gc): over the boot unless noted.
    static long minors;
    static long fulls;                                           // collections that continued as full ones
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
    private static boolean lastWasArray;                         // scanSlots: the block just scanned was a reference array
    private static long slotsSeen;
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
        workSp = WORK;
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
            push(Address.fromLong(PINS + (long) i * 8L).loadLong());   // residents: scanned in place
            i += 1;
        }
        remset();
        long t4 = Magic.readCNTPCT_EL0();
        tRemset = tRemset + (t4 - t3);
        drain();
        Heap.retirePlab();                             // the promotion buffer's rest back to the free list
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
                long fs = f.plus(ObjectModel.STATUS_OFFSET).loadLong() & -8L;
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
            long size = Address.fromLong(a).plus(ObjectModel.STATUS_OFFSET).loadLong() & -8L;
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
        slotsSeen = slotsSeen + 1L;
        long w = Address.fromLong(a).loadLong();
        if (w < BASE || w >= END)                      // contains(w), inline: this runs for every slot scanned
        {
            return;
        }
        fwdYoung(a, w);
    }

    /**
     * {@link #fwdSlot} for a slot already read and found to name the nursery ({@code w} in [BASE, END)). The array
     * scan tests the range inline and calls this only for a young slot: MEASURED (Pi, AWFY Havlak, 2026-12-06), the
     * remembered set's logged arrays were 52.9 M slots over 409 minor phases, nearly all mature or null, each a call.
     */
    private static void fwdYoung(long a, long w)
    {
        remYoungSlots = remYoungSlots + 1L;
        if (staticCheck)
        {
            checkStatic(a, w);
            return;
        }
        long n = forward(w);
        if (n != w)
        {
            Address.fromLong(a).store(n);
        }
        if (contains(n))
        {
            stillYoung = true;
        }
    }

    /** The address young block {@code w} lives at after this collection: its copy, or itself if resident. */
    private static long forward(long w)
    {
        Address o = Address.fromLong(w);
        Address st = o.plus(ObjectModel.STATUS_OFFSET);
        long s = st.loadLong();
        if ((s & FWD) != 0L)
        {
            return o.loadLong();
        }
        if ((s & RESIDENT) != 0L)
        {
            return w;
        }
        long size = s & -8L;
        if (size < (long) ObjectModel.HEADER_SIZE || size > slot || (w & 7L) != 0L)
        {
            corrupt(w, size);
            return w;
        }
        // The promotion buffer's bump inline (Heap.allocInGc's first case, without the call); anything else -- the
        // buffer spent, a block too big for one -- is the call, timed. MEASURED why (Pi, AWFY Havlak, 2026-12-06): 29.8 M
        // copies in one run, each paying a call and two counter reads that were the timer for the call.
        Address n;
        long pc = Heap.plabCur;
        long rest = Heap.plabEnd - pc - size;
        if (rest >= 0L && size <= (long) Heap.PLAB_MAX_OBJ)
        {
            long want = rest == 8L ? size + 8L : size; // never leave an 8-byte rest
            Heap.plabCur = pc + want;
            Address.fromLong(pc + ObjectModel.STATUS_OFFSET).store(want);
            if (Heap.plabCur < Heap.plabEnd)
            {
                Address.fromLong(Heap.plabCur).store(0L);   // the rest: one unnamed block, so a walk crosses it
                Address.fromLong(Heap.plabCur + ObjectModel.STATUS_OFFSET).store(Heap.plabEnd - Heap.plabCur);
            }
            Heap.promoPlab = Heap.promoPlab + 1L;
            n = Address.fromLong(pc);
        }
        else
        {
            long ta = Magic.readCNTPCT_EL0();
            n = Heap.allocInGc((int) size);
            tPromoteAlloc = tPromoteAlloc + (Magic.readCNTPCT_EL0() - ta);
        }
        if (n.isZero())
        {
            st.store(s | RESIDENT);                    // promotion failed: it stays, scanned in place
            addPin(w);                                 // ... so rebuild() keeps it (and a full trace roots it)
            promotionFailures = promotionFailures + 1L;
            push(w);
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
        long got = n.plus(ObjectModel.STATUS_OFFSET).loadLong() & -8L;
        while (k < got)
        {
            n.plus(k).store(0L);                       // past the copy: allocInGc did not zero the block
            k += 8L;
        }
        o.store(n);                                    // the forwarding address, in the TIB word
        st.store(s | FWD);
        copiedBytes = copiedBytes + size;
        copiedObjects = copiedObjects + 1L;
        if (workSp >= WORK_END)
        {
            halt(Magic.bytes("nursery: copy worklist full"));
        }
        Address.fromLong(workSp).store(n.toLong());    // push, inline
        workSp = workSp + 8L;
        return n.toLong();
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
                long size = st & -8L;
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

    private static void push(long b)
    {
        if (workSp >= WORK_END)
        {
            halt(Magic.bytes("nursery: copy worklist full"));
        }
        Address.fromLong(workSp).store(b);
        workSp = workSp + 8L;
    }

    /** Scan each queued block's slots; a copy that still names a resident is remembered (logged). */
    private static void drain()
    {
        while (workSp > WORK)
        {
            workSp = workSp - 8L;
            long b = Address.fromLong(workSp).loadLong();
            stillYoung = false;
            scanSlots(b);
            if (stillYoung)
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
                    scanSlots(p);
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
                long n = forward(m - (long) ObjectModel.ARRAY_BASE_OFFSET);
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
        long slots0 = slotsSeen;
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
        remSlots = remSlots + (slotsSeen - slots0);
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
                    if (Address.fromLong(w).loadLong() != 0L && remsetWord(w))
                    {
                        kept = true;
                    }
                    if (Address.fromLong(w + slotDelta).loadLong() != 0L && remsetSlots(w + slotDelta))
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
    private static boolean remsetWord(long w)
    {
        Address wa = Address.fromLong(w);
        long bits = wa.loadLong();
        if (bits == 0L)
        {
            return false;
        }
        long base = (w - Symbols.LOG_BITMAP) << 6;     // word k (byte 8k) covers [512k, 512k+512)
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
            stillYoung = false;
            lastWasArray = false;
            long s0 = slotsSeen;
            long y0 = remYoungSlots;
            scanSlots(o);
            if (lastWasArray)
            {
                remArrYoung = remArrYoung + (remYoungSlots - y0);
                long n = slotsSeen - s0;
                remArrObjects = remArrObjects + 1L;
                remArrSlots = remArrSlots + n;
                if (n >= 256L)
                {
                    remBigObjects = remBigObjects + 1L;
                    remBigSlots = remBigSlots + n;
                }
            }
            if (stillYoung)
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
    private static boolean remsetSlots(long w)
    {
        Address wa = Address.fromLong(w);
        long bits = wa.loadLong();
        if (bits == 0L)
        {
            return false;
        }
        long base = (w - Symbols.SLOT_BITMAP) << 6;
        long keep = 0L;
        while (bits != 0L)
        {
            int b = lowBit(bits);
            bits = bits & (bits - 1L);
            remSlotBits = remSlotBits + 1L;
            stillYoung = false;
            fwdSlot(base + ((long) b << 3));
            if (stillYoung)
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
    static void scanSlots(long o)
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
                staticsBlock(b, tibw);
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
            slotsSeen = slotsSeen + len;
            lastWasArray = true;
            while (a < e)
            {
                long w = Address.fromLong(a).loadLong();
                if (w >= BASE && w < END)              // only a young slot is a call (fwdYoung)
                {
                    fwdYoung(a, w);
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
        long size = b.plus(ObjectModel.STATUS_OFFSET).loadLong() & -8L;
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
            fwdSlot(first + ((long) bit << 3));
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
                fwdSlot(first + ((long) (63 + bit) << 3));
            }
        }
    }

    /** A statics block's reference slots (kind bitmaps after the slots, as Heap.allocStatics lays them out). */
    private static void staticsBlock(Address b, long layout)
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
                fwdSlot(p.toLong() + (long) s * 8L);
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
                long size = st.loadLong() & -8L;
                if (size < (long) ObjectModel.HEADER_SIZE || b + size > top || b < run)
                {
                    corrupt(b, size);
                }
                st.store(size);                        // no longer RESIDENT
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
                long size = s & -8L;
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
                if ((s & FILLER) == 0L || (s & -8L) != gapHi[c * GAPS + g] - lo)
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
        long size = Address.fromLong(o).plus(ObjectModel.STATUS_OFFSET).loadLong() & -8L;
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
            long size = Address.fromLong(b).plus(ObjectModel.STATUS_OFFSET).loadLong() & -8L;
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
                long ssz = Address.fromLong(src).plus(ObjectModel.STATUS_OFFSET).loadLong() & -8L;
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
