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

import magic.Address;
import magic.DataReference;
import magic.Magic;
import magic.Uninterruptible;

/**
 * A sampling profiler on the board itself: each core's timer tick ({@link VMScheduler#schedule}) records what the
 * interrupted context was running -- its pc, its link register and the word at its stack pointer (the caller's saved
 * LR under this VM's frame convention, when the interrupted method has a frame) -- unless the core was in its idle
 * task. Started, stopped and read through {@link VMStats} (the web server's {@code /prof}); named on the host by
 * scripts/piprof.sh with the image's symbol map and {@link CodeMap}.
 *
 * <p>Why on the board: the QEMU sampler (scripts/qprof.sh) runs on TCG, whose costs are not an A72's -- it put 32%
 * of Json's benchmark core in {@code Nursery.forward}, where the Pi's own {@code /gc} counters show minor collections
 * are 3.7% of the run (2026-12-05).
 *
 * <p>Each core fills its own block, {@link #WORDS} words per sample, so the tick needs no lock and no atomic; a full
 * block drops further samples (counted) rather than overwriting the ones a run began with.
 */
final class Prof implements Uninterruptible
{
    private Prof()
    {
    }

    /** Words per sample: pc, link register, the word at the interrupted stack pointer. */
    static final int WORDS = 3;

    /** Samples per core when a start names no size (768 KB a core). */
    static final long DEFAULT_CAP = 32768L;

    /** Nonzero while sampling. */
    static int on;

    /** Samples per core the buffer holds. */
    static long cap;

    /**
     * Each core's samples, one block per core -- mature, so they never move under the tick's stores. Allocated by the
     * first {@link #start} that needs them and kept: a large block asked for later, once a program has fragmented
     * the large-object region, can find no room, and that OOM halts the board.
     */
    private static DataReference buf0;
    private static DataReference buf1;
    private static DataReference buf2;
    private static DataReference buf3;

    /** Samples taken, per core (index = core). */
    private static long[] count;

    /** Samples dropped because a core's region was full. */
    static long dropped;

    /** The timer tick on this core: the interrupted context's saved frame is {@code frame} (VM.SCHED_FRAME). */
    static void sample(long frame)
    {
        int core = (int) (Magic.readMPIDR() & 3L);
        boolean idle = VM.coreTask != null && VM.taskIdle != null && VM.taskIdle[VM.coreTask[core]] != 0;
        Pmu.tick(core, !idle);                                 // the interval this tick ends: its counters
        if (idle)
        {
            return;                                            // the core's idle loop: not work
        }
        long k = count[core];
        if (k >= cap)
        {
            dropped += 1L;
            return;
        }
        Address f = Address.fromLong(frame);
        Address at = region(core).plus(k * (long) (WORDS * 8));
        at.store(f.plus(248L).loadLong());                     // ELR: the interrupted pc
        at.plus(8L).store(f.plus(240L).loadLong());            // x30
        at.plus(16L).store(f.plus(VM.SCHED_FRAME).loadLong()); // [sp]: the interrupted stack's top word
        count[core] = k + 1L;
    }

    /**
     * Start sampling into a buffer of {@code perCore} samples per core (0: {@link #DEFAULT_CAP}), discarding any
     * earlier samples. Not from an interrupt: it allocates.
     */
    static void start(long perCore)
    {
        on = 0;
        long want = perCore > 0L ? perCore : DEFAULT_CAP;
        if (buf0.isZero() || want > cap)
        {
            int bytes = (int) (want * (long) (WORDS * 8));
            buf0 = Heap.allocData(bytes);
            buf1 = Heap.allocData(bytes);
            buf2 = Heap.allocData(bytes);
            buf3 = Heap.allocData(bytes);
            cap = want;
        }
        if (count == null)
        {
            count = new long[4];
        }
        if (board.Board.ramPhys == 0L)
        {
            Pmu.start();                                       // the Pi's performance monitors (not QEMU virt's)
        }
        int c = 0;
        while (c < 4)
        {
            count[c] = 0L;
            c += 1;
        }
        dropped = 0L;
        Magic.dsb();
        on = 1;
    }

    private static Address region(int core)
    {
        if (core == 0)
        {
            return buf0.toAddress();
        }
        if (core == 1)
        {
            return buf1.toAddress();
        }
        if (core == 2)
        {
            return buf2.toAddress();
        }
        return buf3.toAddress();
    }

    static void stop()
    {
        on = 0;
    }

    /** Samples held, all cores. */
    static long total()
    {
        if (count == null)
        {
            return 0L;
        }
        return count[0] + count[1] + count[2] + count[3];
    }

    /**
     * Sample {@code i} of the concatenation core 0, core 1, ... as {core, pc, lr, [sp]} into {@code out} at word
     * {@code o}; false past the end.
     */
    static boolean read(long i, long arr, int o)
    {
        if (count == null)
        {
            return false;
        }
        int c = 0;
        while (c < 4 && i >= count[c])
        {
            i -= count[c];
            c += 1;
        }
        if (c >= 4)
        {
            return false;
        }
        Address at = region(c).plus(i * (long) (WORDS * 8));
        Address dst = Address.fromLong(arr).plus(objectmodel.ObjectModel.ARRAY_BASE_OFFSET + (long) o * 8L);
        dst.store((long) c);
        dst.plus(8L).store(at.loadLong());
        dst.plus(16L).store(at.plus(8L).loadLong());
        dst.plus(24L).store(at.plus(16L).loadLong());
        return true;
    }
}
