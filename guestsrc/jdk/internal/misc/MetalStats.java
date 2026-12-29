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
package jdk.internal.misc;

/**
 * The VM's run-time counters (heap, collector, locks, scheduler, network), as named columns. Each group is read
 * in one native call ({@code vm.VMStats.fill}), which writes the group's counters in a fixed order; the
 * {@code *_NAMES} arrays here name those positions in the SAME order and must change together with VMStats.
 * A group only ever grows at its end.
 */
public final class MetalStats
{
    private MetalStats()
    {
    }

    public static final int MEMORY = 0;
    public static final int GC = 1;
    public static final int LOCKS = 2;
    public static final int THREADS = 3;
    public static final int NET = 4;

    public static final String[] MEMORY_NAMES = {
        "heap reservation (bytes)",
        "heap free (bytes, upper bound on use)",
        "live at last collection (bytes)",
        "allocated since last collection (bytes)",
        "core 0 collected arena (bytes)",
        "live in the large-object region (bytes)",
        "code arena size (bytes)",
        "code arena in use now, to the bump pointer (bytes)",
        "compiled code in use at last collection (bytes)",
        "code arena peak, to the bump pointer (bytes)",
        "uptime (ms)",
    };

    public static final String[] GC_NAMES = {
        "collections",
        "... triggered by allocation",
        "freed by the last collection (bytes)",
        "total pause (us)",
        "last pause (us)",
        "longest pause (us)",
        "compiled code swept, total (bytes)",
        "code sweeps",
        "mark-stack overflows",
        "words examined by the last collection",
        "skipped: the world would not stop",
        "live after the last collection (bytes)",
        "last collection: stopping the world (us)",
        "last collection: root scan (us)",
        "last collection: trace (us)",
        "last collection: sweep (us)",
        "last collection: root words examined",
        "core 1 arena in use (bytes)",
        "core 2 arena in use (bytes)",
        "core 3 arena in use (bytes)",
        "collections run by core 0",
        "collections run by core 1",
        "collections run by core 2",
        "collections run by core 3",
        "... asked for while another core was collecting",
        "cores 1-3 arenas: live after the last collection (bytes)",
        "... freed by the last collection (bytes)",
        "... handed back by lowering their bump pointers (bytes)",
        "reference-map shadow checks (gcmaps=1/2)",
        "... frames walked",
        "... frames with a map site",
        "... MAP ERRORS (a reference slot holding no object, a data reference no payload)",
        "conservative hits: map reference or data reference (explained)",
        "... local typed raw / Address (hidden)",
        "... (unused since S4: an ObjectReference is a reference)",
        "... dead local (stale)",
        "... operand typed raw (hidden)",
        "... (unused since S4)",
        "... dead operand (stale)",
        "... operand transient of the lowering (hidden)",
        "... out-args area (for a trampoline's callee)",
        "... frame with no site",
        "... frame with no map (stubs)",
        "... stack the walk did not reach",
        "... a suspended task's saved registers",
        "... spill slot not written for the call (stale)",
        "... frame alignment word, never written (stale)",
        "... raw copy of a block a typed slot on the same stack holds (borrowed)",
        "... stub frame word its descriptor does not type",
        "... MISSES: kept by no precise root (would have been freed)",
        "precise stack roots (S5; gcroots=0 turns them off)",
        "... stacks walked",
        "... frames walked",
        "... frames typed by a map site",
        "... stub frames typed by a descriptor",
        "... reference words marked",
        "... frames scanned conservatively (no map or no site)",
        "... stack tails scanned conservatively (an unknown frame)",
        "... tasks stopped outside a safepoint, scanned whole",
        "... idle tasks stopped mid-loop, scanned whole",
        "... words scanned conservatively",
        "heap shadow checks (S6; gcheap=2)",
        "... blocks only a conservative word kept: from a raw slot (long, Address)",
        "... from a scalar with no map or kinds",
        "... from a word array with no element Type (long[], AddressArray)",
        "... from a raw array",
        "... from an allocData struct",
        "... from an unrecognised header",
        "... from a reference read as a data reference (w-16: conservative false positives)",
        "... reached only through those (secondary)",
        "... compiled-code words only a conservative word kept (raw longs, long[] tables)",
        "... data payloads held in a reference slot (lost by a precise trace)",
        "... blocks only a conservative read of an image statics slot kept (S6d)",
        "... blocks only a conservative read of a code-root entry kept (S6d)",
        "precise heap trace on (S6c; gcprecise=0 = conservative)",
        "... blocks it scanned conservatively (no kinds, unrecognised header)",
        "collections that built the block-start bitmap (S6d-3: only conservative probes need it)",
        "... exact marks made without it",
        "... checked against it every collection (gcverify=1)",
        "... EXACT WORDS REFUSED: a FREE block, or with gcverify=1 not a block base",
        "... first refused: the word",
        "... first refused: its status word",
        "... first refused: its header word",
        "... first refused: block being traced",
        "... first refused: that block's header",
        "... first refused: that block's status",
        "... first refused: allocData struct or minus statics slot",
        "... first refused: asked from (-1 = precise trace)",
        "... first refused: major collections then",
        "... first refused: minor collections then",
        "... first refused: named by (1 = a JIT reference map, 2 = a code root)",
        "... first refused: that method's code start, or the root's owning buffer",
        "FALSE BLOCK BASES refused by the mark (status word fits no block)",
        "generational census on (S7-0; gcgen=1)",
        "... collections classified",
        "... young bytes (allocated since the previous collection), summed",
        "... of which survived their first collection",
        "... last collection: young bytes that survived",
        "... last collection: young bytes",
        "... last collection: old bytes live",
        "... most old->young references at one collection",
        "... most old blocks holding one (remembered set)",
        "... code-root entries naming a young block, summed (could not move)",
        "... young survivors whose identity hash was taken, summed",
        "identity hashes taken (System.identityHashCode, Object.hashCode)",
        "identity-hash table entries now (S7-1: hashed heap objects)",
        "... most at once",
        "... entries made (first hashes)",
        "... dropped by a collection (object died)",
        "... re-keyed by a move (hash kept)",
        "write barrier compiled in (S7-2)",
        "... log bitmap cleared and counted every collection (gcbarrier=1)",
        "... heap objects logged, last cycle",
        "... most in one cycle",
        "... image objects logged, last cycle",
        "... old->young references checked against it (gcgen=1)",
        "... WHOSE SOURCE WAS NOT LOGGED (a store the barrier missed)",
        "... of which into allocData blocks (pretenured since S7-3: none expected)",
        "... out of statics blocks (roots of a minor collection: putstatic has no barrier)",
        "pretenured allocData blocks (S7-3: Types, TIBs, statics, buffers)",
        "... their bytes",
        "pretenured by site (Class mirrors, string literals: code immediates)",
        "... their bytes",
        "young large-object bytes, summed (16 KiB or more: not pretenured, never copied; gcgen=1)",
        "... dead at their first collection",
        "nursery (S7-4a; gcnursery=1, 2 = verify)",
        "... KB per core",
        "... minor collections",
        "... of which went on as full collections",
        "... bytes allocated young",
        "... bytes copied out (promoted)",
        "... objects copied out",
        "... bytes copied by the last one",
        "... blocks pinned (named by a conservative word)",
        "... copies that found no mature space (stayed)",
        "... remembered objects scanned by the last one",
        "... most in one",
        "... minor-only pauses, summed (us)",
        "... longest minor-only pause (us)",
        "... REFERENCES INTO EVACUATED SPACE (gcnursery=2)",
        "... logged blocks with no precise layout",
        "... minor phases, summed (us)",
        "... ... pin pass (us)",
        "... ... forward pass: stacks (us)",
        "... ... statics and JIT maps (us)",
        "... ... remembered set (us)",
        "... ... drain (us)",
        "... ... identity re-key and gap rebuild (us)",
        "... ... of the pin pass: block-start lookups (us)",
        "... ... ... blocks they walked",
        "... ... remembered set: dirty 32 KiB windows scanned",
        "... ... ... logged objects scanned",
        "... ... ... their reference slots",
        "... ... ... aastore elements forwarded from the slot log",
        "... ... re-key and rebuild: of which the identity re-key (us)",
        "... the slowest pin pass (us)",
        "... the slowest minor phase (us)",
        "... ... its pin pass (us)",
        "... ... its forward pass (us)",
        "... ... its statics and JIT maps (us)",
        "... ... its remembered set (us)",
        "... ... its drain (us)",
        "... ... its re-key and rebuild (us)",
        "... ... bytes it copied",
        "... mature allocations for the copies, summed (us)",
        "... ... copies served from an exact-size list",
        "... ... copies served from the general list",
        "... ... copies served by bumping the arena",
        "... ... copies carved from a promotion buffer",
        "... ... promotion buffers taken (a free block whole, or 64 KiB bumped)",
        "... ... general-list blocks walked for copies",
        "... ... size classes probed for copies",
        "frame lookups by stack walks, all collections",
        "... cache misses (each a frame-table search)",
        "... time resolving misses (us)",
        "tenured buffers taken (pretenured news: a free block whole, or 32 KiB bumped)",
        "... pretenured news the buffer could not serve (the mature free list)",
        "full collections (past the minor phase), summed below",
        "... root phase (us)",
        "... ... code-bitmap clear (us)",
        "... ... minor phase (us)",
        "... ... stacks (us)",
        "... ... statics (us)",
        "... ... nursery residents (us)",
        "... trace (us)",
        "... sweep (us)",
        "... ... free-list reset (us)",
        "... ... core 0 walk by size (us)",
        "... ... ... blocks walked",
        "... ... ... blocks freed",
        "... ... ... free runs added",
        "... ... large region (us)",
        "... ... cores 1-3 arenas (us)",
        "block-start bitmap builds, all collections (us)",
        "full stack walks: the collecting task's code ranges (us)",
        "... its frames (us)",
        "... the unwind register copies (us)",
        "... the suspended tasks (us)",
        "... words scanned conservatively",
        "bitmap builds asked by outside the stack walk",
        "bitmap builds asked by code ranges",
        "bitmap builds asked by own frames",
        "bitmap builds asked by unwind copies",
        "bitmap builds asked by suspended tasks",
        "bitmap builds asked by 5",
        "bitmap builds asked by 6",
        "bitmap builds asked by 7",
        "bitmap builds asked by outside the stack walk (word in a core 1-3 arena)",
        "bitmap builds asked by code ranges (word in a core 1-3 arena)",
        "bitmap builds asked by own frames (word in a core 1-3 arena)",
        "bitmap builds asked by unwind copies (word in a core 1-3 arena)",
        "bitmap builds asked by suspended tasks (word in a core 1-3 arena)",
        "bitmap builds asked by 5 (word in a core 1-3 arena)",
        "bitmap builds asked by 6 (word in a core 1-3 arena)",
        "bitmap builds asked by 7 (word in a core 1-3 arena)",
        "crossing map: 4 KiB windows of block starts filled, all collections",
        "crossing map: blocks the fills walked",
        "crossing map: fill time (us)",
        "crossing map: fills that met a bad block (whole-heap build instead)",
        "crossing map: windows gcverify=2 found wrong",
        "crossing map wrong #0: word address",
        "crossing map wrong #0: filled bits",
        "crossing map wrong #0: whole-build bits",
        "crossing map wrong #0: fill start",
        "crossing map wrong #1: word address",
        "crossing map wrong #1: filled bits",
        "crossing map wrong #1: whole-build bits",
        "crossing map wrong #1: fill start",
        "crossing map wrong #2: word address",
        "crossing map wrong #2: filled bits",
        "crossing map wrong #2: whole-build bits",
        "crossing map wrong #2: fill start",
        "crossing map wrong #3: word address",
        "crossing map wrong #3: filled bits",
        "crossing map wrong #3: whole-build bits",
        "crossing map wrong #3: fill start",
        "full trace: first drain, from the roots (us)",
        "... JIT reference maps (us)",
        "... code roots (us)",
        "... second drain (+ overflow fixpoint) (us)",
        "... identity-hash purge (us)",
        "... code liveness pass (us)",
        "... blocks marked",
        "... exact marks tried (a word in a heap region)",
        "... references into a nursery",
        "... blocks scanned conservatively",
        "... first drain, gcpmu=1: cycles",
        "... ... instructions",
        "... ... L1D refills",
        "... ... L2 refills",
        "... ... L1D TLB refills",
        "... scanned: roots, blocks",
        "... scanned: roots, bytes",
        "... scanned: scalars with a reference map, blocks",
        "... scanned: scalars with a reference map, bytes",
        "... scanned: reference arrays, blocks",
        "... scanned: reference arrays, bytes",
        "... scanned: word arrays (long[], double[]), blocks",
        "... scanned: word arrays (long[], double[]), bytes",
        "... scanned: narrow arrays (byte[], char[] ...), blocks",
        "... scanned: narrow arrays (byte[], char[] ...), bytes",
        "... scanned: raw arrays, blocks",
        "... scanned: raw arrays, bytes",
        "... scanned: allocData structs, blocks",
        "... scanned: allocData structs, bytes",
        "... scanned: scalars with no map (conservative), blocks",
        "... scanned: scalars with no map (conservative), bytes",
        "... scanned: other headers (conservative), blocks",
        "... scanned: other headers (conservative), bytes",
        "arena sweep, core 1: clearing its free lists (us)",
        "... core 1: the sweep walk (us)",
        "... core 1: bytes spanned (base to old top)",
        "... core 1: free runs added",
        "... core 1: survivors crossing a 4 KiB window",
        "arena sweep, core 2: clearing its free lists (us)",
        "... core 2: the sweep walk (us)",
        "... core 2: bytes spanned (base to old top)",
        "... core 2: free runs added",
        "... core 2: survivors crossing a 4 KiB window",
        "arena sweep, core 3: clearing its free lists (us)",
        "... core 3: the sweep walk (us)",
        "... core 3: bytes spanned (base to old top)",
        "... core 3: free runs added",
        "... core 3: survivors crossing a 4 KiB window",
        "arena sweep, gcpmu=1: cycles",
        "... instructions",
        "... L1D refills",
        "... L2 refills",
        "... L1D TLB refills",
        "remembered set: reference arrays scanned whole",
        "... their slots",
        "... of them 256 slots or more",
        "... their slots",
        "... slots of whole-scanned objects that named a nursery (all minor scans)",
        "... logged objects kept (still name a resident)",
        "whole-object logs: mature blocks logged at birth",
        "... their bytes",
        "... reference arraycopies (destination logged whole)",
        "... the slots they copied",
        "... promoted copies naming a resident (drain)",
        "... full-trace edges into a nursery",
        "remembered set: young slots the whole-array scans found",
        "parallel drains (gcpar=1)",
        "... workers in them, summed",
        "... chunks taken from the pool",
        "... chunks given to the pool",
        "... copies given up to another worker's",
        "... large-array chunks queued (256 slots each)",
        "... wall time of the parallel drains (us)",
        "... workers' time draining, summed over workers (us)",
        "... workers' time idle, summed (us)",
        "... time waiting for the pool lock, summed (us)",
        "... promotion buffers taken (again, beside the lock time)",
        "minor phases' copying on the collecting core, gcpmu=1: cycles",
        "... instructions",
        "... L1D refills",
        "... L2 refills",
        "... L1D TLB refills",
        "promotion guarantee: minors that went on as full because the mature heap could not take every nursery",
        "... mature free bytes at the last check (counted only up to the need)",
        "... the need: every nursery whole (bytes)",
        "why full collections started: no reason stored (System.gc, the loader's reset, a probe)",
        "... the volume trigger, at a small allocation on core 0",
        "... the volume trigger, at a large-region allocation on core 0",
        "... the large region could not serve a request",
        "... core 0's arena could not serve a request",
        "... core 1's arena could not serve a request",
        "... core 2's arena could not serve a request",
        "... core 3's arena could not serve a request",
        "... a minor collection's promotions passed the volume trigger",
        "... a minor collection's copies found no mature space",
        "... the promotion guarantee, after a minor collection",
        "... bytes asked for by the last request an arena or the large region could not serve",
    };

    public static final String[] LOCKS_NAMES = {
        "monitor acquisitions off the thin-lock fast path",
        "... contended (waited for another thread)",
        "thin locks moved to the monitor table",
        "table monitors held now",
        "monitor table size",
        "class-loader lock holds",
        "... that found it held",
        "... yields spent waiting",
        "semaphores allocated",
        "semaphore table size",
    };

    public static final String[] THREADS_NAMES = {
        "task slots used",
        "task table size",
        "timer ticks",
        "context switches",
        "this request's task",
        "safepoints on (timer requests a switch, taken at a yieldpoint)",
        "yieldpoints that switched",
        "time to safepoint, average (us)",
        "time to safepoint, longest (us)",
        "preempted outside a safepoint (no poll for a quantum)",
        "idle core asked to yield at the interrupt",
        "polls left pending with IRQs masked",
        "poll slow paths for another core's request",
        "yieldpoints JIT-compiled this boot",
        "stop-the-world waits",
        "stop-the-world wait, average (us)",
        "stop-the-world wait, longest (us)",
        "CPU clock, measured by the firmware (MHz; 0 = none)",
        "SoC temperature (C)",
        "firmware throttle flags (0x1 under-voltage, 0x2 capped, 0x4 throttled, 0x8 soft temp limit; <<16 since boot)",
        "VPU core clock now (MHz; the mini-UART baud follows it)",
        "... when the boot computed the baud divisor (MHz)",
        "interrupts found stuck active in the controller and ended (IRQ ORPHAN)",
        "acknowledges that answered no interrupt (spurious), all cores",
        "optimizing tier on the board (optjit=1: every compile tries it first)",
        "... bodies it compiled",
        "... it declined (Baseline compiled them)",
        "... it failed inside (Baseline again)",
        "... code words it produced",
        "... time spent in it (ms)",
        "hotness threshold (opthot=; 0 = no counters)",
        "... Baseline bodies given a counter",
        "... counters that reached zero",
        "... recompiled by the optimizing tier, entry patched",
        "... reusing another body's recompile",
        "... kept on Baseline (the tier declined)",
        "... time recompiling (ms)",
        "callees the optimizing tier inlined",
        "... of them, from another class",
        "... other-class callees declined (they resolve their pool when emitted)",
        "... other-class callees emitted through their own class's pool",
        "... class-context changes made emitting them",
        "call sites profiling their receiver type (Baseline, counted bodies)",
        "... left unprofiled (the profile table was full)",
        "... profiles read by recompiles",
        "... of them, the site never ran",
        "... one receiver type only",
        "... another type now and then (under the cap)",
        "... other types to the cap",
        "dispatches inlined behind a receiver-type guard (one profiled type)",
        "... declined: no initialized class has the profiled type",
        "... declined: the selected method cannot be inlined",
        "dispatches inlined by class hierarchy analysis (no loaded subclass overrides; behind a patch point)",
        "... of them, inside an inlined callee (optchanest=0 turns these off)",
        "... declined: a loaded subclass overrides the method",
        "... declined: the method cannot be inlined",
        "... patch points installed",
        "... patch points broken by a class that overrides (now a dispatch)",
        "... time in hierarchy checks: compile-time queries and class registrations (us)",
        "recompiles run by the background compiler task",
        "... hot bodies the caller compiled instead (the queue was full)",
        "... time from queued to installed, summed (ms)",
        "... the longest wait (ms)",
        "null checks left to the access (page 0 unmapped; a fault there throws)",
        "... faults resumed as a NullPointerException",
        "deoptimization traps installed in optimized code",
        "... traps taken (each resumed in a Baseline body)",
        "... resume bodies compiled (one per trap site)",
        "speculative inlines whose failing arm deoptimizes",
        "... traps taken at a profile guard (another receiver type)",
        "... traps taken at a broken CHA patch point",
        "... optimized bodies made not entrant (recompiled when hot again)",
        "OSR bodies compiled (a running Baseline loop's optimized continuation)",
        "... Baseline activations moved into one at a loop header",
        "... loop headers the optimizing tier declined",
    };

    public static final String[] NET_NAMES = {
        "Ip InReceives", "Ip InHdrErrors", "Ip InAddrErrors", "Ip InUnknownProtos", "Ip InDiscards",
        "Ip InDelivers", "Ip ReasmFails", "Ip OutRequests",
        "Icmp InMsgs", "Icmp OutMsgs",
        "Tcp ActiveOpens", "Tcp PassiveOpens", "Tcp AttemptFails", "Tcp EstabResets", "Tcp InSegs", "Tcp OutSegs",
        "Tcp RetransSegs", "Tcp InErrs", "Tcp InCsumErrors", "Tcp OutRsts", "Tcp NoConn",
        "TcpExt OfoQueue", "TcpExt OfoDrop", "TcpExt OfoMerge", "TcpExt DupData", "TcpExt PartialDup",
        "TcpExt WndDrop", "TcpExt DupAcksOut", "TcpExt ChallengeAcks", "TcpExt RstIgnored", "TcpExt WinUpdates",
        "TcpExt SynAckRetrans",
        "Rx task busy (ms)", "Rx task SDIO read (ms)", "Rx task TCP input (ms)",
        "Tcp app reads", "Tcp app read wait (ms)", "Tcp app read copy (ms)",
        "Udp InDatagrams", "Udp NoPorts", "Udp InErrors", "Udp InCsumErrors", "Udp RcvbufErrors",
        "Udp OutDatagrams",
        "WiFi firmware events", "WiFi tx queued", "WiFi tx forced past window", "WiFi tx dropped",
        "WiFi tx queue wait (ms)", "WiFi tx queue wait max (us)", "WiFi tx flushes",
        "WiFi tx waits >= 100 ms",
        "WiFi tx waits >= 100 ms across a collection",
        "WiFi join (ms)", "WiFi join EAPOL msg1 received", "WiFi join EAPOL msg2 sent",
        "WiFi join EAPOL kept from the link wait", "WiFi join attempts",
        "WiFi join + DHCP rounds at boot",
    };

    /** Columns of a task row: see {@link #task}. */
    public static final int TASK_STATE = 0;
    public static final int TASK_PRIO = 1;
    public static final int TASK_BASE_PRIO = 2;
    public static final int TASK_ON_CORE = 3;
    public static final int TASK_IDLE = 4;
    public static final int TASK_DONE = 5;
    public static final int TASK_WAIT_ON = 6;
    public static final int TASK_AFFINITY = 7;
    private static final int TASK_COLUMNS = 8;

    /** The scheduler's state names, indexed by {@code TASK_STATE}. */
    public static final String[] STATE_NAMES = { "empty", "ready", "sleeping", "blocked", "running" };

    /** Group {@code group}'s counters, one per entry of its {@code *_NAMES}. */
    public static long[] read(int group)
    {
        long[] v = new long[names(group).length];
        fill0(group, v);
        return v;
    }

    /** The column names of {@code group}. */
    public static String[] names(int group)
    {
        if (group == MEMORY)
        {
            return MEMORY_NAMES;
        }
        if (group == GC)
        {
            return GC_NAMES;
        }
        if (group == LOCKS)
        {
            return LOCKS_NAMES;
        }
        if (group == THREADS)
        {
            return THREADS_NAMES;
        }
        if (group == NET)
        {
            return NET_NAMES;
        }
        throw new IllegalArgumentException("no stats group " + group);
    }

    /** Task {@code t}'s row (see the {@code TASK_*} columns), or null when there is no task {@code t}. */
    public static long[] task(int t)
    {
        long[] v = new long[TASK_COLUMNS];
        if (fill0(100 + t, v) < 0)
        {
            return null;
        }
        return v;
    }

    /** Task {@code t}'s Thread, or null for a task with none (a kernel task, a core's idle loop). */
    public static Thread taskThread(int t)
    {
        return taskThread0(t);
    }

    /** The board profiler (vm.Prof): command 1 starts it with {@code perCore} samples per core (0: the default),
     *  0 stops it, 2 does neither; answers {samples, dropped, per-core capacity, on}. */
    public static long[] prof(long command, long perCore)
    {
        long[] v = new long[24];
        v[0] = command;
        v[1] = perCore;
        fill0(5, v);
        return v;
    }

    /** Profiler samples from index {@code from} on into {@code out}, {core, pc, lr, [sp]} each; the words written. */
    public static int profSamples(long from, long[] out)
    {
        out[0] = from;
        return (int) fill0(6, out);
    }

    /** The JIT code map's text (vm.CodeMap), as bytes: generated a 256 KB window at a time. */
    public static byte[] codeMap()
    {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        long[] w = new long[32768];
        long off = 0L;
        while (true)
        {
            w[0] = off;
            int n = (int) fill0(7, w);
            for (int i = 0; i < n; i++)
            {
                b.write((int) (w[i >> 3] >>> ((i & 7) * 8)) & 0xFF);
            }
            off += n;
            if (n < w.length * 8)
            {
                return b.toByteArray();
            }
        }
    }

    /** {@code n} 8-byte words of the JIT code arena from {@code lo} on (none outside it); the words written. */
    public static int code(long lo, long[] out)
    {
        out[0] = lo;
        return (int) fill0(8, out);
    }

    /** VM native ({@code VMStats.fill}): write group {@code group} into {@code out}; the count, or -1. */
    private static native long fill0(int group, long[] out);

    /** VM native ({@code VMStats.taskThread}). */
    private static native Thread taskThread0(int t);
}
