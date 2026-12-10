/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-06
 */
package vm;

import asm.A64Enc;
import magic.Address;
import magic.Magic;
import magic.Uninterruptible;

/**
 * The cores' performance monitors (ARM ARM D13; Cortex-A72 TRM ch. 11), counted while the board profiler runs
 * ({@link Prof}): each core's timer tick reads its own cycle counter and four event counters and adds what they moved
 * since its last tick to that core's totals -- when the interval belonged to a task, not the core's idle loop. Read
 * by {@code /prof?status}.
 *
 * <p>Why: a profile says WHERE time goes, not why. Whether a slower body executes more instructions, misses the
 * instruction cache more or mispredicts more is the question the opt tier's inlining posed (inline cap 64 makes Json
 * 28% slower at steady state, 2026-12-06), and these counters answer it.
 *
 * <p>Events: 0x08 INST_RETIRED, 0x01 L1I_CACHE_REFILL, 0x10 BR_MIS_PRED, 0x02 L1I_TLB_REFILL; the cycle counter is
 * 64-bit ({@code PMCR_EL0.LC}), the event counters 32-bit -- a tick's delta is taken modulo 2^32. EL1 is counted (the
 * filters' P bit clear). {@code MDCR_EL2.HPMN} gives EL1 every counter (Bcm2711Prelude, SpinTable).
 */
final class Pmu implements Uninterruptible
{
    private Pmu()
    {
    }

    /** Counters per core: cycles, instructions, L1I refills, branch mispredicts, L1I TLB refills. */
    static final int N = 5;

    /** Nonzero once the stubs exist (the first {@link #start}); 0 on a board without the counters (virt: QEMU). */
    static long initStub;
    private static long readStub;

    /** Per core: nonzero once {@link #tick} has programmed its counters this run. */
    private static long[] armed;
    private static long[] last;
    static long[] sum;

    private static final int[] EVENTS = { 0x08, 0x01, 0x10, 0x02 };

    /** Discard the totals and have every core program its counters at its next tick. Not from an interrupt. */
    static void start()
    {
        if (initStub == 0L)
        {
            build();
        }
        if (armed == null)
        {
            armed = new long[4];
            last = new long[4 * N];
            sum = new long[4 * N];
        }
        int k = 0;
        while (k < 4 * N)
        {
            sum[k] = 0L;
            last[k] = 0L;
            k += 1;
        }
        k = 0;
        while (k < 4)
        {
            armed[k] = 0L;
            k += 1;
        }
    }

    // ---- gcpmu=1 (2026-12-08): the full trace's drain, counted ------------------------------------------------------
    // Is the trace bound by instructions or by memory? The collecting core runs with IRQs masked, so the sampling
    // profiler only sees its skid; these counters are programmed and read around the drain itself, on that core.
    /** Events: 0x08 INST_RETIRED, 0x03 L1D_CACHE_REFILL, 0x17 L2D_CACHE_REFILL, 0x05 L1D_TLB_REFILL. */
    private static final int[] GC_EVENTS = { 0x08, 0x03, 0x17, 0x05 };
    /** Nonzero when gcpmu=1 built its stubs (at boot: never allocate code inside a collection). */
    static long gcInitStub;
    private static long gcReadStub;
    private static final long[] gcLast = new long[N];
    /** Cycles, instructions, L1D refills, L2D refills, L1D TLB refills, over every counted drain. */
    static final long[] gcSum = new long[N];

    /** gcpmu=1: build the drain's counter stubs. */
    static void armGc()
    {
        gcInitStub = stubs(GC_EVENTS);
        gcReadStub = stubRead;
    }

    /** Program this core's counters for the drain and note where they start. */
    static void gcBegin()
    {
        Magic.call0(gcInitStub);
        int k = 0;
        while (k < N)
        {
            gcLast[k] = Magic.call0(gcReadStub + (long) k * 8L);
            k += 1;
        }
    }

    /** The same five counts over every arena sweep (cores 1-3), gcpmu=1 (2026-12-08). */
    static final long[] gcSweepSum = new long[N];

    /** The same five counts over the collecting core's share of every minor phase's remembered set and drain
     *  (2026-12-10): serial, all of it; with gcpar=1, worker 0's quarter. */
    static final long[] gcMinorSum = new long[N];

    /** Add what the counters moved since {@link #gcBegin}. */
    static void gcEnd()
    {
        gcEndTo(gcSum);
    }

    /** {@link #gcEnd} into {@code sum}. */
    static void gcEndTo(long[] sum)
    {
        int k = 0;
        while (k < N)
        {
            long d = Magic.call0(gcReadStub + (long) k * 8L) - gcLast[k];
            if (k > 0)
            {
                d = d & 0xFFFF_FFFFL;                          // a 32-bit event counter: modulo 2^32
            }
            sum[k] = sum[k] + d;
            k += 1;
        }
    }

    private static int put(Address buf, int w, int insn)
    {
        buf.plus((long) w * 4L).store(insn);
        return w + 1;
    }

    /** The stubs in one pinned buffer: init (program and start the counters), then one read function per counter. */
    private static void build()
    {
        initStub = stubs(EVENTS);
        readStub = stubRead;
    }

    /** The read functions of the buffer {@link #stubs} built last. */
    private static long stubRead;

    /** One pinned buffer: init (program {@code events}, start the counters), then one read function per counter. */
    private static long stubs(int[] events)
    {
        Address buf = Heap.allocCode(256);
        Heap.pinCodeAt(buf);
        int w = 0;
        // init: the events, no filtering of EL1, enable cycle + counters 0..3, then E | P | C | LC (reset and go)
        int e = 0;
        while (e < 4)
        {
            w = put(buf, w, A64Enc.movz(0, events[e], 0));
            w = put(buf, w, A64Enc.msr(A64Enc.pmevtyper(e), 0));
            e += 1;
        }
        w = put(buf, w, A64Enc.msr(A64Enc.PMCCFILTR_EL0, A64Enc.XZR));
        w = put(buf, w, A64Enc.movz(0, 0xF, 0));
        w = put(buf, w, A64Enc.movk(0, 0x8000, 1));
        w = put(buf, w, A64Enc.msr(A64Enc.PMCNTENSET_EL0, 0));
        w = put(buf, w, A64Enc.movz(0, 0x47, 0));
        w = put(buf, w, A64Enc.msr(A64Enc.PMCR_EL0, 0));
        w = put(buf, w, A64Enc.isb());
        w = put(buf, w, A64Enc.ret());
        long read = buf.toLong() + (long) w * 4L;
        // read: five two-word functions, counter k at readStub + 8k: cycles, then event counters 0..3
        w = put(buf, w, A64Enc.mrs(0, A64Enc.PMCCNTR_EL0));
        w = put(buf, w, A64Enc.ret());
        e = 0;
        while (e < 4)
        {
            w = put(buf, w, A64Enc.mrs(0, A64Enc.pmevcntr(e)));
            w = put(buf, w, A64Enc.ret());
            e += 1;
        }
        Heap.publishCode(buf, buf.plus((long) w * 4L));
        stubRead = read;
        return buf.toLong();
    }

    /** This core's timer tick, while profiling: {@code busy} when the interval just ended was a task's, not idle. */
    static void tick(int core, boolean busy)
    {
        if (armed == null || initStub == 0L)
        {
            return;
        }
        int base = core * N;
        if (armed[core] == 0L)
        {
            Magic.call0(initStub);
            int k = 0;
            while (k < N)
            {
                last[base + k] = Magic.call0(readStub + (long) k * 8L);
                k += 1;
            }
            armed[core] = 1L;
            return;
        }
        int k = 0;
        while (k < N)
        {
            long now = Magic.call0(readStub + (long) k * 8L);
            long d = now - last[base + k];
            if (k > 0)
            {
                d = d & 0xFFFF_FFFFL;                          // a 32-bit event counter: modulo 2^32
            }
            if (busy)
            {
                sum[base + k] += d;
            }
            last[base + k] = now;
            k += 1;
        }
    }
}
