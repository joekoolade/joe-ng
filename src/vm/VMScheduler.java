/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-08-17
 */
package vm;

import asm.A64Enc;
import board.Board;
import board.Flight;
import board.Irq;
import board.Uart;
import magic.Address;
import magic.Magic;
import magic.ObjectReference;
import magic.Uninterruptible;
import objectmodel.ObjectModel;
import static vm.VM.*;   // shared state stays in VM: the *Addr helper statics, the task/monitor/semaphore tables,
                         // TASK_* constants, MAX_TASKS/NUM_SEM/MAX_MON, WIFI_SEM, SCHED_FRAME, the SMP/pc fields,
                         // vbarBase/ticks/timerReload/runTramp, and the staying helpers (installSchedVectors,
                         // buildSwitchStub, printDec, ...) -- reached unqualified via this import.

/**
 * The concurrency subsystem extracted from VM.java (SMP secondary-core bring-up + MMU/page-tables, the hardware
 * spinlock's SMP work loop, M7 preemptive scheduling on the timer tick, and java.lang.Object monitors +
 * java.lang.Thread / LockSupport / Semaphore support). Reached from JIT'd guest code and the IRQ/SVC vectors ONLY
 * via the VM.*Addr statics (the writer's stashHelper fills them; installSchedVectors/buildSwitchStub, which stay
 * in VM, bake those addresses into the vector stubs), so nothing binds these methods by the class name except the
 * writer table (updated to vm/VMScheduler) and VM's force-compile roots. All shared state stays in VM.
 */
public final class VMScheduler implements Uninterruptible
{
    /**
     * A secondary core's per-core preemptive context switch, run in the shared switch stub on whichever
     * core the timer fired on. {@code curSp} is the interrupted task's saved-context frame; we read MPIDR
     * to find the core (each touches only ITS own slots -- no lock needed), ack + re-arm ITS timer, then
     * round-robin between that core's two tasks. Returns the next task's frame for the stub to ERET into.
     */
    static long pcSchedule(long curSp)
    {
        int core = (int) (Magic.readMPIDR() & 3L);
        int id = Irq.acknowledge();
        if (id == Irq.timer)
        {
            pcTicks[core] = pcTicks[core] + 1L;
            Magic.writeCNTP_TVAL_EL0(pcReload);           // re-arm this core's timer
        }
        Irq.end(id);
        if (pcStop != 0)
        {
            // Demo over: stop this core's timer and resume TASK 0 -- always, whichever task we interrupted.
            // Resuming the current task (what this used to do) strands the core whenever the stop lands while
            // task 1 is running: task 1's exit path is an unconditional WFE park, and the tick that was
            // supposed to "switch to task 0 later" is the very tick we just disabled. A stranded core never
            // returns from pcCoreMain, so it never joins the shared run queue afterwards. Invisible on QEMU,
            // which delivers no timer PPI to a secondary at all, so its cores never leave task 0.
            Magic.writeCNTP_CTL_EL0(0);
            pcTaskSp[core * 2 + pcCur[core]] = curSp;      // save whoever we interrupted ...
            pcCur[core] = 0;
            return pcTaskSp[core * 2];                     // ... and hand the core back to task 0, which exits
        }
        int slot = pcCur[core];
        pcTaskSp[core * 2 + slot] = curSp;                 // save the task we interrupted
        slot = 1 - slot;                                   // round-robin to this core's other task
        pcCur[core] = slot;
        return pcTaskSp[core * 2 + slot];
    }

    /** Each core's second task: print its char ('A'+id) at a visible rate; parks when the demo stops. */
    static void pcTask1(int id)
    {
        while (pcStop == 0)
        {
            Uart.putc((byte) (0x41 + id));                 // preempted back to task 0 by the timer
            schedPause();
        }
        while (true)
        {
            Magic.wfe();                                   // the stop tick hands this core back to task 0, which
        }                                                  //   exits pcCoreMain; this task is simply never run again
    }

    /**
     * A secondary core's first task: bring up ITS (banked) GIC PPI 30 + CPU interface, point VBAR at the
     * shared switch stub's vector table, arm ITS CNTP timer, and run as task 0 (printing 'A'+core*2). Its
     * own timer IRQ preempts it every ~10 ms into {@link #pcSchedule}, round-robining with task 1
     * ({@link #pcTask1}, char 'A'+core*2+1) -- so this core alternates between two tasks under its own timer.
     */
    static void pcCoreMain(int core)
    {
        Irq.initTimer();                                   // this core's banked timer PPI + its GICC/PMR
        Magic.writeVBAR_EL1(PC_VBAR);
        Magic.isb();
        pcCur[core] = 0;                                   // this running flow is the core's task 0
        Magic.writeCNTP_TVAL_EL0(pcReload);
        Magic.writeCNTP_CTL_EL0(1);
        Magic.enableIrq();
        while (pcStop == 0)                                // task 0: our own timer preempts us into task 1
        {
            Uart.putc((byte) (0x41 + core * 2));
            schedPause();
        }
        Magic.writeCNTP_CTL_EL0(0);
        Magic.disableIrq();
    }

    /** Build a task-1 initial context frame on a fresh stack, entering {@link #pcTask1}(id). Primary-only. */
    static long pcMakeTask(int id)
    {
        ObjectReference stkRef = Heap.alloc((int) TASK_STACK).toObjectReference();
        long stk = stkRef.toLong();                  // a raw copy; stkRef keeps the block alive
        long top = (stk + TASK_STACK) & ~0xFL;             // 16-byte aligned; grows down
        Address frame = Address.fromLong(top - SCHED_FRAME);
        int r = 0;
        while (r <= 30)
        {
            frame.plus(r * 8L).store(0L);
            r += 1;
        }
        frame.store((long) id);                            // x0 = id (this task's char index)
        frame.plus(248L).store(pcTask1Addr);               // ELR_EL1 = pcTask1 entry
        frame.plus(256L).store(0x5L);                      // SPSR_EL1 = EL1h, IRQs on
        return frame.toLong();
    }

    /** Build the secondaries' shared per-core context-switch stub + vector + task-1 frames (primary, once). */
    static void pcSetup()
    {
        if (pcScheduleAddr == 0L) { pcScheduleAddr = pcSchedule(0L); }  // dead calls: compile + stash
        if (pcTask1Addr == 0L) { pcTask1(0); }
        pcTicks = new long[4];
        pcTaskSp = new long[8];
        pcCur = new int[4];
        pcReload = Magic.readCNTFRQ_EL0() / 100L;          // ~10 ms

        long stub = buildSwitchStub(Address.fromLong(pcScheduleAddr), false).toLong();   // shared context-switch stub (reused from M7)
        int i = 0;                                          // vector table: entry 5 (IRQ) -> switch stub, else -> fault
        while (i < 16)
        {
            Address entry = Address.fromLong(PC_VBAR + i * 0x80L);
            long target = (i == 5) ? stub : reportFaultAddr;
            entry.store(A64Enc.b((int) ((target - entry.toLong()) / 4L)));   // a 32-bit instruction word
            i += 1;
        }
        Heap.publishCode(Address.fromLong(PC_VBAR), Address.fromLong(PC_VBAR + 0x800L));

        int core = 1;                                       // pre-build each secondary's task-1 frame (no alloc race)
        while (core <= 3)
        {
            pcTaskSp[core * 2 + 1] = pcMakeTask(core * 2 + 1);
            core += 1;
        }
    }

    /**
     * Build the 4 KiB-granule map of the low 4 GiB of virtual addresses into the page tables at {@link #PT_BASE}:
     * one L1 table of 4 entries, each pointing to an L2 table of 512 * 2 MiB block descriptors. Each block's
     * descriptor is the board's ({@code pageBlock} in {@code board.Platform.OPS}): on the Pi an identity map, RAM
     * Normal Write-Back and the peripheral window Device-nGnRnE; on QEMU virt RAM moved up by {@code RAM_PHYS} and
     * its device window. Built once by the primary before any core enables its MMU.
     */
    static void buildPageTables()
    {
        int i = 0;
        while (i < 4)
        {
            Address l2 = Address.fromLong(PT_BASE + (i + 1) * 0x1000L);
            Address.fromLong(PT_BASE).plus(i * 8L).store(Board.phys(l2.toLong()) | 3L);   // L1 -> L2 (a PHYSICAL address)
            int j = 0;
            while (j < 512)
            {
                long a = ((long) i << 30) + ((long) j << 21);   // i*1GiB + j*2MiB (block base, 2MiB aligned)
                long d = Magic.call2(pageBlockAddr, a, 0L);     // the board's map for this block
                if (a == 0L && (d & 3L) == 1L)
                {
                    d = nullBlockPages(d);                      // O5-1: the block null points into, in 4 KiB pages
                }
                l2.plus(j * 8L).store(d);
                j = j + 1;
            }
            i = i + 1;
        }
        Magic.dsb();                                       // tables visible to every core's table walk
    }

    /**
     * O5-1: the 2 MiB block at virtual 0 (descriptor {@code block}) as an L3 table of 512 pages with the same output
     * and attributes, at {@link VM#PT_NULL_L3}; answers the table descriptor. Built before any core's MMU is on (on
     * QEMU virt, {@code writer.VirtPrelude} built the same one), because turning a live block into a table needs
     * break-before-make, and the image's first 1.5 MiB is in this block. Page 0 starts mapped -- the Pi's spin table
     * is in it -- and {@link #unmapNullPage} takes it away later: a valid page made invalid needs no break. Pages
     * 16..511 carry the contiguous hint, so the image's pages cost a TLB entry per 64 KiB, not per page.
     */
    static long nullBlockPages(long block)
    {
        Address l3 = Address.fromLong(PT_NULL_L3);
        long out = block & 0x0000_FFFF_FFE0_0000L;
        long attrs = (block & 0xFFF0_0000_0000_0FFCL) | 3L;
        int k = 0;
        while (k < 512)
        {
            long page = (out + ((long) k << 12)) | attrs;
            if (k >= 16)
            {
                page = page | CONTIGUOUS;
            }
            l3.plus(k * 8L).store(page);
            k = k + 1;
        }
        return Board.phys(PT_NULL_L3) | 3L;
    }

    /** The descriptor's contiguous hint (bit 52): 16 adjacent, aligned, alike entries may share one TLB entry. */
    static final long CONTIGUOUS = 1L << 52;

    /**
     * O5-1: unmap page 0, so a load or store through null at an offset below 4 KiB faults on every core and the
     * optimizing tier can leave its null checks to the access ({@code A64Select.nullPage}). False when the block at 0
     * is not the L3 table {@link #nullBlockPages} built. Run after the secondaries are released (the Pi's spin
     * table is in page 0) and before any compile relies on it; a valid entry made invalid needs only the TLBI.
     */
    static boolean unmapNullPage()
    {
        long l2e = Address.fromLong(PT_BASE + 0x1000L).loadLong();
        if (l2e != (Board.phys(PT_NULL_L3) | 3L))
        {
            return false;
        }
        Address.fromLong(PT_NULL_L3).store(0L);
        Magic.dsb();                                       // the table write is visible to every walker ...
        long raw = Heap.allocCode(64).toLong();
        Heap.pinCodeAt(Address.fromLong(raw));
        long stub = (raw + (long) ObjectModel.HEADER_SIZE + 0xFL) & ~0xFL;
        Address at = Address.fromLong(stub);
        at.store(A64Enc.tlbiVmalle1is());                  // ... before every core forgets page 0's translation
        at.plus(4L).store(A64Enc.dsb());
        at.plus(8L).store(A64Enc.isb());
        at.plus(12L).store(A64Enc.ret());
        Heap.publishCode(at, at.plus(16L));
        Magic.call2(stub, 0L, 0L);
        return true;
    }

    /**
     * Enable the identity-mapped MMU + caches on the current core (each core calls this): set the memory
     * attributes and translation control, point TTBR0 at the shared tables, flush the TLB, then turn on
     * SCTLR.M/C/I. After this, RAM is cacheable and coherent so HW atomics (LDXR/STXR) work.
     */
    static void enableMmuThisCore()
    {
        Magic.writeMAIR_EL1(0xFFL);                        // idx0 = Normal WB RW-alloc (0xFF); idx1 = Device (0x00)
        Magic.writeTCR_EL1(0x2_0080_3520L);               // T0SZ=32, 4KiB, IRGN/ORGN=WB, SH0=inner, EPD1, IPS=40-bit
        Magic.writeTTBR0_EL1(Board.phys(PT_BASE));        // TTBR0 holds a PHYSICAL address (differs on virt)
        Magic.dsb();
        Magic.tlbiAll();
        Magic.dsb();
        Magic.isb();
        Magic.writeSCTLR_EL1(0x30D0_1805L);               // EmitBoot base 0x30D00800 | M(1) | C(4) | I(0x1000)
        Magic.isb();
    }

    /** Clean the D-cache lines spanning [start,end) to the point of coherence, then barrier -- so an
     *  uncached agent (a secondary core with its MMU still off) sees what the primary just wrote. */
    public static void cleanToPoC(long start, long end)
    {
        long a = start & ~63L;                             // Cortex-A72 cache line = 64 bytes
        while (a < end)
        {
            Magic.dcCVAC(a);
            a = a + 64L;
        }
        Magic.dsb();
    }

    /**
     * Secondary-core entry (reached by the boot stub at EL1, on a per-core stack, with its MMU still off).
     * Enable the identity-mapped MMU first -- so this core is cache-coherent with the others before it
     * touches any shared memory -- then report in, wait for GO, and join the shared work queue. Then park.
     */
    static void secondaryMain(int core)
    {
        enableMmuThisCore();                               // caches on: coherent with the primary + the lock
        Address.fromLong(CORE_FLAGS).plus(core * 8L).store((long) core);   // report in (the primary counts these)
        Magic.dsb();
        if (smpDemo != 0)                                  // the demo-suite boot runs the two SMP set pieces first
        {
            while (Address.fromLong(CORE_FLAGS).loadLong() == 0L)   // wait for the primary's GO (slot 0)
            {
            }
            smpWork(core);                                 // pull jobs from the shared queue under the lock
            while (pcGo2 == 0)                             // wait for the per-core-timer demo to start
            {
            }
            pcCoreMain(core);                              // this core runs its own preemptive timer
        }
        while (true)                                       // then serve the REAL scheduler, round after round
        {
            while (schedGo == 0)                           // core 0 opens the shared run queue ...
            {
                Magic.wfe();                               // (WFE, not a hot spin: core 0 has real work to do)
            }
            smpSchedulerMain(core);                        // ... this core schedules from it until the drain
            while (schedGo != 0)                           // ... and waits for the next round to open
            {
                Magic.wfe();
            }
        }
    }

    /**
     * A secondary core joining the SHARED run queue -- the real scheduler, not the fixed two-task set piece
     * above. It brings up ITS banked GIC PPI 30 + CPU interface, points VBAR at core 0's context-switch
     * vectors (one table, one switch stub: the scheduler is the same code on every core), and claims a task
     * slot for the flow it is already running. That slot becomes this core's IDLE task: pinned here (its
     * stack is this core's fixed SEC stack, not a heap block) and never handed out as work. Then it yields
     * forever, and every yield is a trip through {@link #pickNext} -- so the core picks up whatever is READY
     * in the shared table, and its own timer preempts whatever it picked. Returns on the drain.
     */
    static void smpSchedulerMain(int core)
    {
        Irq.initTimer();                                   // this core's banked timer PPI + its GICC/PMR
        Magic.writeVBAR_EL1(vbarBase);                     // core 0's vectors: the shared context-switch stub
        Magic.isb();
        long daif = schedLock();
        int id = taskCount;
        taskCount = id + 1;
        taskSp[id] = 0L;                                   // filled by the first switch out of this flow
        taskStackBase[id] = 0L;                            // a fixed per-core stack, not a heap object
        taskStackLimit[id] = 0L;                           // ... and never checked (StackGuard)
        Magic.writeTPIDR_EL1(0L);                          // this core's register: its reset value is UNKNOWN
        Magic.writeTPIDR_EL0((long) (id + 1));             // ... and the task this core runs (thin locks)
        taskState[id] = TASK_RUNNING;                      // this flow IS the task, and it is running now
        taskCore[id] = core;                               // pinned: only this core may resume this stack
        taskIdle[id] = 1;                                  // never picked as work -- only as this core's fallback
        taskPrio[id] = PRIO_MIN;                           // ... and at the floor, so it can never outrank work
        taskBasePrio[id] = PRIO_MIN;
        taskDone[id] = 0;
        taskWake[id] = 0L;
        taskWaitOn[id] = 0;
        taskWaitObj.set(id, ObjectReference.nullReference());
        taskThreadObj.set(id, ObjectReference.nullReference());
        taskInterrupted[id] = 0;
        taskPermit[id] = 0;
        taskMonWait.set(id, ObjectReference.nullReference());
        coreIdle[core] = id;
        coreTask[core] = id;
        coreSched[core] = 1;                               // core 0 counts these to know everyone joined
        schedUnlock(daif);
        Magic.writeCNTP_TVAL_EL0(timerReload);             // this core's own preemption tick
        Magic.writeCNTP_CTL_EL0(1);
        Magic.enableIrq();
        while (smpStop == 0)
        {
            taskYield();                                   // offer this core to the run queue FIRST -- a core
            idlePause();                                   //   that pauses before its first ask can miss a
        }                                                  //   short burst of work entirely; then back off
        Magic.writeCNTP_CTL_EL0(0);                        // drained: stop this core's timer and leave the table
        Magic.disableIrq();
        daif = schedLock();
        coreSched[core] = 0;
        coreIdle[core] = -1;
        taskState[id] = TASK_EMPTY;
        taskIdle[id] = 0;
        taskDone[id] = 1;                                  // the slot is recyclable if SMP starts another round
        schedUnlock(daif);
    }

    /**
     * Give core 0 an idle task, as {@link #smpSchedulerMain} gives each secondary one. Core 0's own flow is the boot
     * task, which is work, so its idle task is a spawned one: an ordinary heap stack, pinned to core 0, never picked
     * as work. Without it {@link #pickNext} RESUMED a task that had blocked on core 0 with nothing else ready, so
     * every wait loop there busy-polled, and a wait that yielded once returned at once (WaitEarlyProbe).
     *
     * <p>Called before the secondaries join the run queue: between {@code spawn} making the task READY and the lock
     * below, only core 0's own tick could pick it, and it would then only yield.
     */
    static void startIdle0()
    {
        if (coreTask == null || idle0Addr == 0L || coreIdle[0] >= 0)
        {
            return;
        }
        int id = spawn(idle0Addr);
        long daif = schedLock();
        taskCore[id] = 0;                                  // pinned: core 0's fallback and nobody else's
        taskIdle[id] = 1;                                  // never picked as work
        taskPrio[id] = PRIO_MIN;
        taskBasePrio[id] = PRIO_MIN;
        coreIdle[0] = id;
        schedUnlock(daif);
    }

    /** Core 0's idle task: ask the run queue for work, back off a millisecond, for ever. */
    static void idle0()
    {
        while (true)
        {
            taskYield();
            idlePause();
        }
    }

    /** ~1 ms of wall clock. How long an idle core backs off between asks, and how long one demo step takes. */
    static void pauseMs1()
    {
        long end = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() / 1000L;
        while (Magic.readCNTPCT_EL0() < end)
        {
        }
    }

    /**
     * An idle core's back-off: {@link #pauseMs1}, cut short when this core is asked to reach a yieldpoint. Scheduler
     * code has no polls, so without the check a collection's request (S3) waits out the rest of the millisecond.
     */
    private static void idlePause()
    {
        long end = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() / 1000L;
        Address req = Address.fromLong(Heap.YIELD_CELL).plus(Magic.readMPIDR() & 3L);
        while (Magic.readCNTPCT_EL0() < end)
        {
            if (req.loadByte() != 0)
            {
                return;
            }
        }
    }

    /**
     * Open the shared run queue to the secondary cores: from here the task table is cross-core state (so
     * {@link #schedLock} really locks), and cores 1-3 leave their park and start pulling READY tasks out of
     * it. Prints how many cores actually joined. Core 0 must already have the scheduler up (task table,
     * switch vectors, timer) -- the secondaries adopt ITS vectors and tick length.
     */
    static void startSmpScheduling()
    {
        if (!VM.smpEnabled() || coreTask == null)
        {
            return;
        }
        smpStop = 0;
        Address.fromLong(SCHED_LOCK).store(0);             // free before anyone can take it (raw scratch RAM)
        IdentityHash.init();                               // ... and the identity-hash table's lock word
        Uart.armLock(1);                                   // more than one core can print now: lock reports
        Magic.dsb();
        smpSched = 1;                                      // the table is shared now: take the lock around it
        Magic.dsb();
        schedGo = 1;                                       // release cores 1-3 into smpSchedulerMain
        Magic.dsb();
        Magic.sev();
        int up = 0;
        long deadline = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() / 2L;
        while (up < 3 && Magic.readCNTPCT_EL0() < deadline)
        {
            up = coreSched[1] + coreSched[2] + coreSched[3];
        }
        Uart.write(Magic.bytes("smp sched: "));
        printDec(up + 1);                                  // + the primary
        Uart.write(Magic.bytes(" of 4 cores on the run queue\n"));
    }

    /**
     * Close the shared run queue: the secondaries take no more work (so each falls back to its idle task
     * within a quantum), leave the table, and park. Only then is the table single-core state again -- which
     * is what makes {@link VM#resetTaskTable} safe to call afterwards.
     */
    static void stopSmpScheduling()
    {
        if (smpSched == 0)
        {
            return;
        }
        smpStop = 1;
        Magic.dsb();
        long deadline = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0();
        while (Magic.readCNTPCT_EL0() < deadline
               && coreSched[1] + coreSched[2] + coreSched[3] != 0)
        {
        }
        smpSched = 0;                                      // back to one core in the table: no lock needed
        Uart.armLock(0);
        schedGo = 0;                                       // secondaries loop back to waiting for the next round
        smpStop = 0;
        Magic.dsb();
        Magic.sev();                                       // wake them out of their WFE wait
    }

    /**
     * The priority demo's task: do a fixed amount of work, then record the order in which it FINISHED.
     * Three of these run at different priorities; under strict priority the highest must finish first, the
     * lowest last, whatever order they were spawned in. It never yields voluntarily -- the timer preempts it
     * -- so nothing but the priority rule decides who makes progress.
     */
    static void prioTask(int id)
    {
        int n = 0;
        while (n < 20)
        {
            prioSteps[id] += 1;
            n = n + 1;
            pauseMs1();
        }
        prioOrder[prioDone] = id;                          // single-core demo: no race on prioDone
        prioDone = prioDone + 1;
        taskExit();
    }



    /**
     * The SMP threading demo's task: step, note WHICH CORE the step ran on, work briefly, yield, repeat.
     * The tasks are unpinned, so each step can land on a different core -- the per-core tally core 0 prints
     * afterwards is the evidence that one shared run queue is feeding all four A72s.
     *
     * <p>Each step spends ~1 ms, and that is load-bearing rather than decorative. With a bare
     * bump-and-yield the whole run is 240 context switches, which core 0 finishes in well under a
     * millisecond -- before a secondary, backing off between asks, has offered itself even once. The tally
     * then reads c0=240 and zeroes, which looks exactly like "the secondaries never joined" and is not.
     * Giving each step real duration spreads the run across the demo's window, where sharing can show.
     */
    static void smpTask()
    {
        int n = 0;
        while (n < 40)
        {
            smpRan[(int) (Magic.readMPIDR() & 3L)] += 1;   // each core touches only its OWN counter
            n = n + 1;
            pauseMs1();                                    // ... and hold the core long enough to be shared
            taskYield();
        }
        taskExit();
    }

    /**
     * The SMP work loop each core runs: take the next job from the shared counter under the spinlock (so
     * no two cores get the same one), and print which core ran which job. The whole "grab + print" is the
     * critical section, so the output lines are clean and the jobs are distributed across the cores.
     */
    static void smpWork(int core)
    {
        while (true)
        {
            Magic.spinLock(LOCK_ADDR);                     // short critical section: just grab a job number
            int n = smpJob;
            if (n >= SMP_NJOBS)
            {
                Magic.spinUnlock(LOCK_ADDR);
                return;
            }
            smpJob = n + 1;
            Magic.spinUnlock(LOCK_ADDR);                   // release BEFORE the slow UART write, so the lock's
                                                           // cache line is free and other cores get a turn
            // this core's own job count (no contention)
            Address cnt = Address.fromLong(CORE_FLAGS + 0x40L + core * 8L);
            cnt.store(cnt.loadLong() + 1L);
            Uart.putc((byte) (0x30 + core));               // core id: interleaves like the concurrent demo
        }
    }

    static void bringUpSecondaries()
    {
        if (secondaryMainAddr == 0L) { secondaryMain(0); } // dead call: compile + stash secondaryMain
        Address.fromLong(LOCK_ADDR).store(0);              // HW spinlock word = free (cacheable RAM, MMU on)
        smpJob = 0;
        Address flags = Address.fromLong(CORE_FLAGS);
        flags.store(0L);                                   // GO = 0 (released after we report cores up)
        flags.plus(8L).store(0L);                          // clear the report flags for cores 1..3
        flags.plus(16L).store(0L);
        flags.plus(24L).store(0L);
        flags.plus(0x40L).store(0L);                       // clear per-core job counts (0x40 + core*8)
        flags.plus(0x48L).store(0L);
        flags.plus(0x50L).store(0L);
        flags.plus(0x58L).store(0L);

        if (!VM.smpEnabled())                              // leave cores 1-3 parked: single-core heap for reclaim
        {
            Uart.write(Magic.bytes("SMP: 1 of 4 cores up (SMP disabled)\n"));
            return;
        }

        long u = Magic.call2(startSecondariesAddr, secondaryMainAddr, 0L);   // the board's way: spin table, PSCI, ...

        int up = 0;                                        // wait (<=0.5 s) for them to report in
        long deadline = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() / 2L;
        while (up < 3 && Magic.readCNTPCT_EL0() < deadline)
        {
            up = 0;
            if (flags.plus(8L).loadLong() != 0L)  { up = up + 1; }
            if (flags.plus(16L).loadLong() != 0L) { up = up + 1; }
            if (flags.plus(24L).loadLong() != 0L) { up = up + 1; }
        }
        Uart.write(Magic.bytes("SMP: "));
        printDec(up + 1);                                  // + the primary
        Uart.write(Magic.bytes(" of 4 cores up\n"));
    }

    /**
     * Enter the scheduler's critical section: mask IRQs on this core (so this core cannot be preempted while
     * holding the lock) and take the cross-core lock. Returns the previous DAIF so {@link #schedUnlock} can
     * restore it -- a caller that was already masked (the IRQ/SVC stubs, the collector) stays masked on the
     * way out. The lock itself is only taken once the secondaries are actually scheduling: before that this
     * is the only core in the table, and LDAXR/STLXR needs the cacheable MMU map to work at all.
     */
    static long schedLock()
    {
        long daif = Magic.readDaif();
        Magic.disableIrq();
        if (smpSched != 0)
        {
            int c = (int) (Magic.readMPIDR() & 3L);
            Flight.mark(c, Flight.M_SCHED_LOCK, 1);        // flight record: waiting for the scheduler lock ...
            Magic.spinLock(SCHED_LOCK);
            Flight.mark(c, Flight.M_SCHED_LOCK, 2);        // ... holding it
        }
        return daif;
    }

    /** Leave the scheduler's critical section, restoring the IRQ mask {@link #schedLock} found. */
    static void schedUnlock(long daif)
    {
        if (smpSched != 0)
        {
            Magic.spinUnlock(SCHED_LOCK);
            Flight.mark((int) (Magic.readMPIDR() & 3L), Flight.M_SCHED_LOCK, 0);
        }
        if ((daif & 0x80L) == 0L)                          // the caller had IRQs on: give them back
        {
            Magic.enableIrq();
        }
    }

    /**
     * A task just became READY. If it outranks the task running here, hand the core over NOW instead of
     * letting it wait for the next tick -- up to a full 10 ms quantum of priority inversion, which is the
     * difference between a priority scheduler and one that eventually notices. O(1): the waker already
     * knows which task it woke, so this is a single compare.
     *
     * <p>TASK CONTEXT ONLY. Never call it from an ISR (which is why {@link #semPostRaw} merely RETURNS the
     * woken task and leaves the decision to its caller), and never while holding {@link VM#SCHED_LOCK} --
     * every call site does its wake under the lock and preempts after releasing it.
     */
    static void preemptFor(int woken)
    {
        if (woken >= 0 && taskPrio[woken] > taskPrio[curTask()])
        {
            taskYield();
        }
    }

    /**
     * Priority inheritance: lend {@code prio} to the task holding a monitor we are about to block on, and on
     * down the chain if that holder is itself blocked on a monitor someone else holds. Without this, a low
     * task holding the monitor can be preempted by an unrelated MIDDLE task and never run to release it, so
     * the high waiter is stuck behind work it outranks -- and for as long as that middle task cares to run,
     * which is what makes classic inversion UNBOUNDED rather than merely unfair.
     *
     * <p>Walking the chain is what makes nested monitors work: H waits on L, L waits on K, so K must be
     * raised too or the chain stalls one link further down. The hop cap terminates the walk if the ownership
     * graph has a cycle -- that is a deadlock, and diagnosing it is not this function's job.
     *
     * <p>Called with {@link VM#SCHED_LOCK} held.
     */
    static void inherit(int owner, int prio)
    {
        int t = owner;
        int hops = 0;
        while (t >= 0 && hops < MAX_TASKS)
        {
            if (taskPrio[t] >= prio)
            {
                return;                                    // already at least this urgent: so is everyone below
            }
            taskPrio[t] = prio;
            if (taskState[t] != TASK_BLOCKED || taskMonWait.get(t).isNull())
            {
                return;                                    // not itself waiting on a monitor: chain ends here
            }
            int s = monSlotOf(taskMonWait.get(t));
            if (s < 0)
            {
                return;
            }
            t = monOwner[s];
            hops += 1;
        }
    }

    /**
     * Recompute task {@code t}'s effective priority: its base, raised again by any monitor it STILL holds
     * that an urgent task is still waiting on. Called when a monitor is released -- giving the boost back
     * wholesale would be wrong, because one task can hold several contended monitors at once.
     *
     * <p>Called with {@link VM#SCHED_LOCK} held.
     */
    static void recomputePrio(int t)
    {
        int p = taskBasePrio[t];
        int w = 0;
        while (w < taskCount)
        {
            if (taskState[w] == TASK_BLOCKED && !taskMonWait.get(w).isNull() && taskPrio[w] > p)
            {
                int s = monSlotOf(taskMonWait.get(w));
                if (s >= 0 && monOwner[s] == t)
                {
                    p = taskPrio[w];                       // still lending, for a different monitor
                }
            }
            w += 1;
        }
        taskPrio[t] = p;
    }

    /**
     * Set task {@code t}'s scheduling priority, clamped to PRIO_MIN..PRIO_MAX. It takes effect at the next
     * scheduling point; a task that just LOWERED its own priority yields immediately, since it may have put
     * itself below someone already waiting. (Raising it needs no reschedule -- we are already running.)
     */
    static void setTaskPriority(int t, int prio)
    {
        if (taskPrio == null || t < 0 || t >= taskCount)
        {
            return;
        }
        int p = clampPrio(prio);
        long daif = schedLock();
        int old = taskPrio[t];
        taskBasePrio[t] = p;
        recomputePrio(t);                                  // a live boost outranks a lowered base, and must
        p = taskPrio[t];                                   //   survive it -- so re-derive rather than assign
        schedUnlock(daif);
        if (t == curTask() && p < old)
        {
            taskYield();                                   // we may have just demoted ourselves below someone
        }
    }

    /** {@code Thread.setPriority} on the VM's 0..1024 scale: retarget the task behind {@code threadObj}.
     *  A thread that has not been started yet has no task; the guest side holds the value until start(). */
    static void setPriority(long threadObj, int prio)
    {
        setTaskPriority(threadTaskOf(threadObj), prio);
    }

    /** {@code Thread.getPriority} on the VM's 0..1024 scale. An unstarted thread reports the default, which
     *  is what it will actually get unless the guest sets otherwise. */
    static int getPriority(long threadObj)
    {
        int t = threadTaskOf(threadObj);
        if (taskBasePrio == null || t < 0)
        {
            return PRIO_NORM;
        }
        return taskBasePrio[t];                            // the base: a transient inherited boost is not
    }                                                      //   something the thread asked for, so not reported

    /** The EFFECTIVE priority task {@code t} is scheduled at -- its base, or an inherited boost above it. */
    static int effectivePrio(int t)
    {
        return taskPrio[t];
    }
    /**
     * True if {@code core} may claim task {@code t}. Two things disqualify it. It may be PINNED elsewhere --
     * a core's idle task runs on that core's fixed stack, and task 0 owns the boot flow's. And it may still
     * be IN TRANSIT: a task that blocks publishes TASK_BLOCKED (and a waker publishes TASK_READY) before the
     * switch stub has saved its context, so in that window its saved frame is stale and it is still some
     * core's {@code coreTask}. Resuming that frame on a second core would run one task on two cores at once
     * -- the sharpest edge in the whole SMP switch, and invisible until it corrupts something far away.
     */
    private static boolean claimable(int t, int core)
    {
        if (taskCore[t] >= 0 && taskCore[t] != core)
        {
            return false;                                  // pinned to another core
        }
        int c = 0;
        while (c < 4)
        {
            if (c != core && coreSched[c] != 0 && coreTask[c] == t)
            {
                return false;                              // another core has not switched off it yet
            }
            if (c != core && coreLeavingAddr != 0L
                && Address.fromLong(coreLeavingAddr).plus(c * 8L).loadLong() == (long) (t + 1))
            {
                return false;                              // ... or has, but is still ON its stack (see markLeaving)
            }
            c += 1;
        }
        return true;
    }

    /**
     * Record that {@code core} is switching from task {@code from} to {@code to}: until the switch stub has moved
     * SP off {@code from}'s stack and cleared the mark, {@link #claimable} refuses {@code from}. Without it a task
     * became claimable the moment {@code coreTask} moved on -- while this core was still pushing and popping
     * frames below the task's saved SP -- so two cores could run on one stack for a few instructions (see the
     * clear in {@code VM.buildSwitchStub}). Called under SCHED_LOCK.
     */
    private static void markLeaving(int core, int from, int to)
    {
        if (coreLeavingAddr != 0L && from != to)
        {
            Address.fromLong(coreLeavingAddr).plus(core * 8L).store((long) (from + 1));
        }
    }

    /**
     * Park this core for a stop-the-world collection: publish the interrupted task's context (the collector
     * traces task stacks, so the SP must be saved before we stop), report parked, and spin until core 0
     * clears {@link VM#gcStop}. Reached only from {@link #pickNext} -- the timer tick and the idle yield are
     * the two points every core passes through -- so a collection waits at most one quantum for a core.
     */
    private static long gcPark(int core, long curSp)
    {
        taskSp[coreTask[core]] = curSp;
        long parSeen = Address.fromLong(Nursery.PAR_SEQ).loadLong();   // BEFORE publishing parked: a parallel drain starts only
        Magic.dsb();                                       //   after every core has, so none is missed                                       // we got here by observing gcStop; order the gcGen
        long gen = gcGen;                                  //   read after it, then publish the generation we
        Flight.mark(core, Flight.M_PARK, 1);               // flight record: parked for a collection
        gcParked[core] = gen;                              //   parked for -- never cleared, so the NEXT
        Magic.dsb();                                       //   collection cannot mistake it for parked
        long stuck = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * 10L;
        int said = 0;
        while (gcStop != 0)
        {
            // A NEW collection can start while this core is still here: core 0 clears gcStop and raises it again
            // for the next one, and a core that did not run in that gap never saw the 0. It is still stopped --
            // it has not run since it saved its context -- so it parks for the new generation in place. Waiting
            // for the old one instead was the intermittent `GC: STW TIMEOUT` (MEASURED 2026-10-29, RuntimeProbe's
            // back-to-back collections in a -j 4 batch: the "unparked" core was in this loop, published gen 10,
            // while the collector waited for 11 -- and the collection was skipped with every core stopped).
            long ps = Address.fromLong(Nursery.PAR_SEQ).loadLong();
            if (ps != parSeen)
            {
                parSeen = ps;
                Nursery.worker(core);                      // gcpar=1: drain the copy worklist with the collector
            }
            long now = gcGen;
            if (now != gen)
            {
                Magic.dsb();
                gen = now;
                gcParked[core] = gen;
                Magic.dsb();
                stuck = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * 10L;
            }
            // A park is meant to last a collection. If gcStop is never cleared this spins for ever and the
            // whole boot goes silent -- which is exactly what a stop-the-world bug looks like from outside.
            // Say so once, then keep spinning: leaving the park would let this core mutate a half-swept heap.
            if (said == 0 && Magic.readCNTPCT_EL0() > stuck)
            {
                said = 1;
                Uart.write(Magic.bytes("\nGC: core stuck parked >10s, core "));
                printDec(core);
                Uart.write(Magic.bytes(" gen "));
                printDec((int) gcGen);
                Uart.putc(0x0A);
            }
        }
        Magic.dsb();
        Flight.mark(core, Flight.M_PARK, 0);
        return curSp;                                      // the world restarts exactly where it stopped
    }

    /**
     * The heart of the switcher, shared by the timer path ({@link #schedule}) and the yield path
     * ({@link #yieldPick}) on EVERY core: save the interrupted task's frame pointer, wake any sleeper whose
     * deadline has passed, then take the next READY task off the SHARED run queue and return its saved frame
     * (the stub loads it as SP before restoring). Runs with IRQs masked and, once the secondaries have
     * joined, under {@link VM#SCHED_LOCK} -- a task is marked TASK_RUNNING the moment a core claims it, so
     * no two cores can ever resume the same stack.
     */
    static long pickNext(long curSp)
    {
        int core = (int) (Magic.readMPIDR() & 3L);
        clearYield(core);                                  // any switch answers this core's yieldpoint request
        if (irqSpur != null && irqAt[core] != 0L
            && Magic.readCNTPCT_EL0() - irqAt[core] >= Magic.readCNTFRQ_EL0() / 20L)
        {
            irqOrphanCheck(core, 2, curSp);                // no interrupt here for 50 ms: is one stuck active?
        }
        if (taskSafe != null)
        {
            // Whether the context being saved below (here or by gcPark) was taken at a safepoint: the svc in
            // taskYield, whose caller is a mapped call site and whose registers hold nothing live. An interrupt
            // that switches at once (a forced preemption, a core's idle task) stops a task anywhere, and the
            // precise stack walk then scans that task conservatively (StackRoots).
            taskSafe[coreTask[core]] = coreYielding[core];
            coreYielding[core] = 0;
        }
        // The hang dump hangs off EVERY switch, not only the timer: on QEMU the tick never reaches schedule()
        // (MEASURED, ticks=0 at main's return), so a launched program switches only when a task yields or
        // blocks -- and a hung program still has a yielder (main polls in Thread.join).
        if (hangDumpAt != 0L && Magic.readCNTPCT_EL0() > hangDumpAt)
        {
            hangDump(curSp);                               // VM.HANG_LOCK: what every task is doing, once per core
        }
        if (stwLate != null && core != 0 && stwLate[core] != 0L)
        {
            stwLateReport(core, curSp);                    // a stop-the-world gave up waiting for this core
        }
        if (switchAt != null)
        {
            long swNow = Magic.readCNTPCT_EL0();
            long swLast = switchAt[core];
            switchAt[core] = swNow;
            if (swLast != 0L && switchGaps < 16L && swNow - swLast > Magic.readCNTFRQ_EL0() * switchGapMs / 1000L)
            {
                switchGapReport(core, curSp, swNow - swLast);  // this core passed no switch point for seconds
            }
        }
        if (gcStop != 0 && core != gcCore)
        {
            return gcPark(core, curSp);                    // another core is collecting: nobody else touches the heap
        }
        long daif = schedLock();
        int cur = coreTask[core];
        taskSp[cur] = curSp;                                // save the interrupted/yielding task
        taskStackLimit[cur] = Magic.readTPIDR_EL1();        // ... and its stack limit (StackGuard)
        if (taskState[cur] == TASK_RUNNING)
        {
            taskState[cur] = TASK_READY;                   // release our claim: any core may take it next
        }
        long now = Magic.readCNTPCT_EL0();
        int i = 0;
        while (i < taskCount)                              // wake expired sleepers + timed-out blocked waiters
        {
            if (taskState[i] == TASK_SLEEPING && now >= taskWake[i])
            {
                taskState[i] = TASK_READY;
                taskWake[i] = 0L;                          // clear so a later BLOCKED wait isn't deadline-woken
            }
            else if (taskState[i] == TASK_BLOCKED && taskWake[i] != 0L && now >= taskWake[i])
            {
                taskState[i] = TASK_READY;                 // semWaitTimeout deadline passed: wake to return false
                taskWake[i] = 0L;
            }
            i = i + 1;
        }
        if (smpStop == 0 || core == 0)                     // draining the secondaries: they take idle only
        {
            // STRICT PRIORITY, round-robin among equals. The scan starts at cur+1 and visits cur LAST, and
            // a candidate must beat the incumbent STRICTLY -- so the highest priority always wins, and among
            // several tasks at that priority the one furthest from its last turn does. The current task is
            // visited last for the same reason: it keeps the core only if nothing ties or beats it.
            // The scan can no longer stop at the first hit, so it is O(taskCount) every switch rather than
            // O(distance to the next runnable). At MAX_TASKS = 40 that is a handful of compares.
            int best = -1;
            int bestPrio = -1;
            int n = cur;
            int k = 0;
            while (k < taskCount)
            {
                n = n + 1;
                if (n >= taskCount) { n = 0; }
                if (taskState[n] == TASK_READY && taskIdle[n] == 0 && taskPrio[n] > bestPrio
                    && claimable(n, core))
                {
                    best = n;
                    bestPrio = taskPrio[n];
                }
                k = k + 1;
            }
            if (best >= 0)
            {
                if (best != cur)
                {
                    VMStats.ctxSwitches = VMStats.ctxSwitches + 1L;
                }
                taskState[best] = TASK_RUNNING;            // claimed by THIS core until it yields back
                markLeaving(core, cur, best);
                coreTask[core] = best;
                Magic.writeTPIDR_EL1(StackGuard.switchIn(best));
                Magic.writeTPIDR_EL0((long) (best + 1));
                schedUnlock(daif);
                return taskSp[best];
            }
        }
        int fall = cur;                                    // no other work: stay on the current task ...
        if (taskState[cur] != TASK_READY && coreIdle[core] >= 0)
        {
            fall = coreIdle[core];                         // ... unless it can't continue -- then idle this core
        }
        if (taskState[fall] == TASK_READY)
        {
            taskState[fall] = TASK_RUNNING;
        }
        if (fall != cur)
        {
            VMStats.ctxSwitches = VMStats.ctxSwitches + 1L;
        }
        markLeaving(core, cur, fall);
        coreTask[core] = fall;
        Magic.writeTPIDR_EL1(StackGuard.switchIn(fall));
        Magic.writeTPIDR_EL0((long) (fall + 1));
        schedUnlock(daif);
        return taskSp[fall];                               // (fall == cur => taskSp[cur] == curSp: resume it)
    }

    /**
     * IRQ path (called by the IRQ context-switch stub): acknowledge the interrupt and act on it, then
     * pick the next task. Handles the periodic timer ({@link Irq#timer}) and the console UART ({@link Uart#spi}):
     * the UART ISR moves received bytes into the RX ring (posting {@link Console#RX_SEM} to wake a blocked reader)
     * and queued bytes into the TX FIFO. Any other interrupt is the board's ({@link Irq#device}): its driver's
     * ISR runs there, and a received network frame posts {@code WIFI_SEM} for the net RX task.
     */
    static long schedule(long curSp)
    {
        int id = Irq.acknowledge();
        if (irqOpen != null)
        {
            int oc = (int) (Magic.readMPIDR() & 3L);
            int open = irqOpen[oc];
            if (open != 0 && irqOpenSaid < 3)
            {
                irqOpenReport(oc, open - 1, id, curSp);    // the previous interrupt on this core was never ended
            }
            if (id != Irq.NONE)
            {
                irqOpen[oc] = id + 1;                      // open until its Irq.end below
            }
        }
        if (irqAt != null)
        {
            irqSeen(id);                                   // IRQ SILENT: has another core stopped taking interrupts?
        }
        if (id == Irq.timer && Prof.on != 0)
        {
            Prof.sample(curSp);                            // /prof: what this core was running, before the restart
        }
        AllocStub.restart(curSp);                          // an allocation caught before its commit starts over
        if (id == Irq.timer)                               // periodic timer
        {
            ticks = ticks + 1L;
            Magic.writeCNTP_TVAL_EL0(timerReload);         // re-arm the next tick
            if (irqSilentMs < 3000L && irqOrphanTest == 0 && ticks > 20000L)
            {
                irqOrphanTest = 1;                         // irqtest=1: leave ONE tick un-ended, to prove IRQ ORPHAN
            }
            else
            {
                Irq.end(id);
            }
            irqClosed();
            return switchOrRequest(curSp);
        }
        if (id == Uart.spi())                              // console UART (shared RX/TX) -> the driver's rings
        {
            if (Uart.onIrq())                              // drains RX+TX; true if RX bytes arrived
            {
                semPostRaw(Console.RX_SEM);                // wake a blocked reader (ISR-safe post)
            }
            Irq.end(id);
            irqClosed();
            return switchOrRequest(curSp);
        }
        if (id == Irq.NONE)                                // spurious: nothing to end, don't switch
        {
            if (irqSpur != null)
            {
                int sc = (int) (Magic.readMPIDR() & 3L);
                irqSpur[sc] = irqSpur[sc] + 1L;
                irqOrphanCheck(sc, 0, 0L);                 // did the acknowledge that answered "none" leave one active?
            }
            return curSp;
        }
        long dev = Irq.device(id);                         // the board's drivers (virtio-net, the WiFi chip, ...)
        Irq.end(id);
        irqClosed();
        if (dev == Irq.DEV_UNKNOWN)                        // no driver claims it: EOI, don't switch
        {
            return curSp;
        }
        if (dev == Irq.DEV_WAKE_NET)                       // a received frame for the net RX task
        {
            semPostRaw(WIFI_SEM);
        }
        else if (dev >= Irq.DEV_POST)                      // a driver's own semaphore (the USB controller's events)
        {
            semPostRaw((int) (dev - Irq.DEV_POST));
        }
        return switchOrRequest(curSp);
    }

    // ----- safepoints (frames/GC arc S3) ------------------------------------------------------------------------
    static long yieldTaken;          // yieldpoints that took this core's request (a switch through pickNext)
    static long yieldOther;          // slow-path entries for ANOTHER core's request (the word is shared)
    static long yieldMasked;         // ... with IRQs masked: left pending, as the timer could not switch there
    static long ttsTicks;            // time-to-safepoint, request to yieldpoint, summed (CNTPCT ticks)
    static long ttsMaxTicks;         // ... the longest
    static long forcedPreempts;      // requests a task left unanswered for a whole quantum: preempted where it was
    static long idleSwitches;        // interrupts that found a core's idle task (asked to yield since S6d-2)

    /**
     * An interrupt wants the scheduler: switch now, or ask the running task to switch at its next yieldpoint.
     *
     * <p>With safepoints on (the default), the running task is asked: its byte in {@link Heap#YIELD_CELL} is set,
     * the interrupt returns to it, and its next poll -- a prologue or loop header, microseconds away in code
     * that polls -- calls {@link #yieldpoint}, which switches through {@link #pickNext}. Its top frame is then a
     * mapped call site instead of an arbitrary instruction.
     *
     * <p>A core's IDLE task is asked too (frames/GC arc S6d-2; it used to switch here at once): its back-off,
     * {@code idlePause}, reads the byte on every spin and returns, and the loop's next {@code taskYield} switches at
     * a safepoint -- so work woken by this interrupt still does not wait out the 1 ms, and the idle stack is walked
     * by its maps instead of scanned whole; it is never forced. One case switches here, as before: a request still
     * pending a whole quantum after it was raised: the task is in code without polls (or with IRQs masked at every poll), and it is
     * preempted where it is, as every task was before S3. {@link #forcedPreempts} counts those -- each is a task stopped outside a
     * safepoint, which S5's precise roots cannot walk.
     */
    static long switchOrRequest(long curSp)
    {
        int core = (int) (Magic.readMPIDR() & 3L);
        if (noSafepoints != 0 || coreTask == null || yieldReqAt == null)
        {
            return pickNext(curSp);
        }
        Address cell = Address.fromLong(Heap.YIELD_CELL).plus((long) core);
        if (taskIdle[coreTask[core]] != 0)
        {
            // Asked like any task (S6d-2), and never forced: idlePause spins on the byte, so the idle loop always
            // answers. A request older than a quantum here means the core itself did not run (a QEMU vCPU the host
            // descheduled), not code without polls; forcing it would only stop the idle task outside a safepoint.
            idleSwitches += 1L;
            if (cell.loadByte() == 0)
            {
                requestYield(core);
            }
            return curSp;
        }
        if (cell.loadByte() == 0)
        {
            requestYield(core);
            return curSp;
        }
        if (Magic.readCNTPCT_EL0() - yieldReqAt[core] >= timerReload)
        {
            forcedPreempts += 1L;
            return pickNext(curSp);                        // pickNext clears the request
        }
        return curSp;                                      // already asked, less than a quantum ago
    }

    /**
     * Ask {@code core} to reach a yieldpoint: set its byte in the request word, stamping when the request was
     * raised unless one is already pending. Raised by that core's own interrupts and by a collection for cores
     * 1-3; a racing clear by the core's own yieldpoint at worst loses one request, which the next tick re-raises.
     */
    static void requestYield(int core)
    {
        Address cell = Address.fromLong(Heap.YIELD_CELL).plus((long) core);
        if (cell.loadByte() == 0)
        {
            yieldReqAt[core] = Magic.readCNTPCT_EL0();
            Magic.dsb();                                   // the stamp is visible before the request is
            cell.store((byte) 1);
            Magic.dsb();
        }
    }

    /** Drop this core's pending request: any switch through {@link #pickNext} answers it. */
    private static void clearYield(int core)
    {
        if (yieldReqAt != null)
        {
            Address.fromLong(Heap.YIELD_CELL).plus((long) core).store((byte) 0);
        }
    }

    /**
     * A yieldpoint's slow path ({@link compiler.Symbols#YIELDPOINT}): some core's byte in the request word is set.
     * If it is this core's, and IRQs are on, switch through the ordinary yield ({@link #taskYield}), which also
     * parks this core when a collection is waiting. With IRQs masked the request stays pending: the timer could
     * not have preempted here either, and the next poll with IRQs on takes it.
     *
     * <p>No polls of its own (this class is {@link magic.Uninterruptible}), so it cannot re-enter itself.
     */
    static void yieldpoint()
    {
        int core = (int) (Magic.readMPIDR() & 3L);
        if (Address.fromLong(Heap.YIELD_CELL).plus((long) core).loadByte() == 0)
        {
            yieldOther += 1L;
            return;
        }
        if (coreTask == null || yieldReqAt == null)
        {
            clearYield(core);                              // a stale byte before the scheduler exists
            return;
        }
        if ((Magic.readDaif() & 0x80L) != 0L)
        {
            yieldMasked += 1L;
            return;
        }
        long tts = Magic.readCNTPCT_EL0() - yieldReqAt[core];
        ttsTicks += tts;
        if (tts > ttsMaxTicks)
        {
            ttsMaxTicks = tts;
        }
        yieldTaken += 1L;
        taskYield();                                       // -> pickNext, which clears the request
    }

    /**
     * The hang dump's per-core report (see {@link VM#HANG_LOCK}). Runs from {@code pickNext} -- a timer tick or a
     * yield/block -- with the switching task's saved frame: x0..x30 at 0..240, ELR (its pc) at 248, its SP at {@code frame + SCHED_FRAME}. The
     * first core to arrive also prints the task table, and the saved stack of every task that is not running.
     * Reads the table WITHOUT {@code SCHED_LOCK} -- a diagnostic must not take the lock a hang may be holding --
     * so a value can be one switch stale; each line states only what it read.
     */
    static void hangDump(long curSp)
    {
        int core = (int) (Magic.readMPIDR() & 3L);
        Magic.spinLock(HANG_LOCK);
        int seen = hangDumpCores;
        if ((seen & (1 << core)) != 0)
        {
            Magic.spinUnlock(HANG_LOCK);
            return;
        }
        hangDumpCores = seen | (1 << core);
        if (seen == 0)
        {
            Uart.write(Magic.bytes("\nHANG DUMP: tasks="));
            printDec(taskCount);
            Uart.write(Magic.bytes(" (state 0=empty 1=ready 2=sleeping 3=blocked 4=running) loaderOwner="));
            printDec(loaderOwner);
            Uart.write(Magic.bytes("\n"));
            ClassInitializer.hangDumpInits();                        // the claimed-initializer table
            int t = 0;
            while (t < taskCount)
            {
                if (taskState[t] != TASK_EMPTY && taskIdle[t] == 0)
                {
                    hangDumpTask(t);
                }
                t += 1;
            }
        }
        Uart.write(Magic.bytes("HANG DUMP core "));
        printDec(core);
        Uart.write(Magic.bytes(" interrupted task "));
        printDec(coreTask[core]);
        Uart.write(Magic.bytes(taskIdle[coreTask[core]] != 0 ? " (idle)" : ""));
        hangDumpStack(curSp);
        Magic.spinUnlock(HANG_LOCK);
    }

    /**
     * This core missed a stop-the-world deadline ({@code stwLate[core]} is when the collector gave up) and has
     * now reached the scheduler: say how long after the deadline, which task, and the stack it switched from --
     * the work that ran a second without a switch point. On QEMU a launched program gets no timer ticks, so
     * only a yield or a block reaches here.
     */
    private static void stwLateReport(int core, long curSp)
    {
        long late = Magic.readCNTPCT_EL0() - stwLate[core];
        stwLate[core] = 0L;
        Magic.spinLock(HANG_LOCK);
        Uart.write(Magic.bytes("\nGC: STW-late core "));
        printDec(core);
        Uart.write(Magic.bytes(" task "));
        printDec(coreTask[core]);
        Uart.write(Magic.bytes(taskIdle[coreTask[core]] != 0 ? " (idle)" : ""));
        Uart.write(Magic.bytes(" reached the scheduler "));
        printDec((int) (late * 1000L / Magic.readCNTFRQ_EL0()));
        Uart.write(Magic.bytes("ms after the give-up, from:"));
        hangDumpStack(curSp);
        Magic.spinUnlock(HANG_LOCK);
    }

    /**
     * This core has just reached the scheduler after more than {@code switchGapMs} (three seconds) without doing so; at most 16 reports a boot -- no timer tick
     * taken, no yield, no block. Says how long, which task, and the stack it switched from. A core that ran that
     * long with interrupts masked shows the pc where they were unmasked; one parked for a collection that long
     * shows where it stopped. What it does NOT show is why: it is where the core RESUMED, not where it waited.
     */
    private static void switchGapReport(int core, long curSp, long gap)
    {
        switchGaps = switchGaps + 1L;
        Magic.spinLock(HANG_LOCK);
        Uart.write(Magic.bytes("\nSCHED GAP: core "));
        printDec(core);
        Uart.write(Magic.bytes(" task "));
        printDec(coreTask[core]);
        Uart.write(Magic.bytes(taskIdle[coreTask[core]] != 0 ? " (idle)" : ""));
        Uart.write(Magic.bytes(" reached no switch point for "));
        printDec((int) (gap * 1000L / Magic.readCNTFRQ_EL0()));
        Uart.write(Magic.bytes("ms; gcGen "));
        printDec((int) gcGen);
        Uart.write(Magic.bytes(" gcCore "));
        printDec(gcCore);
        Uart.write(Magic.bytes(" gcStop "));
        printDec(gcStop);
        Uart.write(Magic.bytes(" ticks "));
        printDec((int) ticks);
        Uart.write(Magic.bytes(", resumed from:"));
        hangDumpStack(curSp);
        Magic.spinUnlock(HANG_LOCK);
    }

    /** Acknowledges that answered "none" (spurious interrupts), summed over the cores; 0 before the scheduler starts. */
    static long irqSpurious()
    {
        if (irqSpur == null)
        {
            return 0L;
        }
        return irqSpur[0] + irqSpur[1] + irqSpur[2] + irqSpur[3];
    }

    /** A core about to collect: if it took no interrupt for 50 ms, look for one stuck active (IRQ ORPHAN). */
    static void irqOrphanAtCollect()
    {
        if (irqSpur == null)
        {
            return;
        }
        int core = (int) (Magic.readMPIDR() & 3L);
        if (irqAt[core] != 0L && Magic.readCNTPCT_EL0() - irqAt[core] >= Magic.readCNTFRQ_EL0() / 20L)
        {
            irqOrphanCheck(core, 3, 0L);
        }
    }

    /**
     * Is an interrupt ACTIVE on this core's controller interface while the scheduler has none open? The running
     * priority (GICC_RPR) reads 0xFF when nothing is active; anything else here is an interrupt the controller
     * holds as acknowledged and not ended, which blocks every other one on this core (all share priority 0).
     * MEASURED on the Pi, 2026-12-14: a core that had gone silent read rpr=0, active0 and pending0 bit 30 (the
     * tick) set, DAIF clear, timer enabled and expired, nothing open in the scheduler. Seen about once per 30 to
     * 90 AWFY runs, on every core, at 81 C and at 61 C alike, with the parallel drain on and off. The acknowledge
     * register is read at one site, once per interrupt, and no such read was recorded before these. MEASURED
     * 2026-12-15: with the peripheral window mapped execute-never ({@code Bcm2711Platform.pageBlock}) 0 in 36
     * stressed runs over 4 boots; without it 24 in 18 runs over 3 boots. That the cause is a speculative
     * instruction fetch reading the acknowledge register is INFERRED from that, not observed.
     * {@code where}: 0 = right after an acknowledge that answered "none", 1 = right after an end (only with
     * {@code endread=1} in /etc/init), 2 = at a switch point and 3 = at a
     * collection, each on a core that took no interrupt for 50 ms. Reports the first six, counts all
     * ({@link VM#irqOrphans}), and ENDS what it finds active (the tick, the console's and the last enabled device's
     * interrupt) so the core takes interrupts again. MEASURED: 300 AWFY runs with six of these ended at a switch
     * point and no silent core; before, every soak ended in one within 91 runs.
     */
    private static void irqOrphanCheck(int core, int where, long frame)
    {
        long rpr = Irq.diag(3);
        if ((rpr & 0xFFL) == 0xFFL)
        {
            return;
        }
        long act = Irq.diag(7);
        long pend = Irq.diag(6);
        irqOrphans = irqOrphans + 1;
        boolean say = irqOrphans <= 6;
        if (say)
        {
            Magic.spinLock(HANG_LOCK);
            Uart.write(Magic.bytes("\nIRQ ORPHAN #"));
            printDec(irqOrphans);
            Uart.write(Magic.bytes(where == 0 ? " (right after an acknowledge that answered none)"
                                   : where == 1 ? " (right after an end)"
                                   : where == 2 ? " (at a switch point)" : " (at a collection)"));
            Uart.write(Magic.bytes(": core "));
            printDec(core);
            Uart.write(Magic.bytes(" rpr="));
            printHex(rpr);
            Uart.write(Magic.bytes(" active0="));
            printHex(act);
            Uart.write(Magic.bytes(" pending0="));
            printHex(pend);
            Uart.write(Magic.bytes("\n  last id "));
            printDec(irqLastId[core]);
            Uart.write(Magic.bytes(" open "));
            printDec(irqOpen[core]);
            Uart.write(Magic.bytes(" ms since this core's last interrupt "));
            printDec((int) ((Magic.readCNTPCT_EL0() - irqAt[core]) * 1000L / Magic.readCNTFRQ_EL0()));
            Uart.write(Magic.bytes(" acknowledges that answered none, per core: "));
            int c = 0;
            while (c < 4)
            {
                printDec((int) irqSpur[c]);
                Uart.putc(0x20);
                c = c + 1;
            }
            Uart.write(Magic.bytes("ticks "));
            printDec((int) ticks);
            Uart.write(Magic.bytes(" task "));
            printDec(coreTask[core]);
            Uart.write(Magic.bytes(" gcGen "));
            printDec((int) gcGen);
            if (frame != 0L)
            {
                Uart.write(Magic.bytes(" switching from:"));
                hangDumpStack(frame);
            }
        }
        if ((act & (1L << Irq.timer)) != 0L)
        {
            Irq.end(Irq.timer);
        }
        if ((Irq.state(Uart.spi()) & 4L) != 0L)
        {
            Irq.end(Uart.spi());
        }
        if (Irq.lastEnabled > 31 && (Irq.state(Irq.lastEnabled) & 4L) != 0L)
        {
            Irq.end(Irq.lastEnabled);
        }
        if (say)
        {
            Uart.write(Magic.bytes("\n  after ending what was active: rpr="));
            printHex(Irq.diag(3));
            Uart.write(Magic.bytes(" active0="));
            printHex(Irq.diag(7));
            Uart.write(Magic.bytes("\n"));
            Magic.spinUnlock(HANG_LOCK);
        }
    }

    /** The interrupt this core acknowledged has been ended: nothing is open on it. */
    private static void irqClosed()
    {
        if (irqOpen != null)
        {
            int core = (int) (Magic.readMPIDR() & 3L);
            irqOpen[core] = 0;
            if (irqEndRead != 0 && irqSpur != null)
            {
                irqOrphanCheck(core, 1, 0L);               // endread=1: did the controller take the end just written?
            }
        }
    }

    /**
     * This core has entered the interrupt path while the interrupt it acknowledged LAST TIME was never ended (its
     * end was not reached on this core). Says which one, what was acknowledged now, and the stack this entry
     * interrupted: inside the interrupt path means that path was itself interrupted; anywhere else means the path
     * left this core without ending it. At most three a boot.
     */
    private static void irqOpenReport(int core, int was, int now, long curSp)
    {
        irqOpenSaid = irqOpenSaid + 1;
        Magic.spinLock(HANG_LOCK);
        Uart.write(Magic.bytes("\nIRQ OPEN: core "));
        printDec(core);
        Uart.write(Magic.bytes(" entered the interrupt path with id "));
        printDec(was);
        Uart.write(Magic.bytes(" acknowledged and not ended; acknowledged now: "));
        printDec(now);
        Uart.write(Magic.bytes(" (-1 = none); task "));
        printDec(coreTask[core]);
        Uart.write(Magic.bytes("; interrupted at:"));
        hangDumpStack(curSp);
        Magic.spinUnlock(HANG_LOCK);
    }

    /**
     * Note that this core took interrupt {@code id} now, and on its own tick look at the other cores: one that took
     * its first interrupt and then none for {@code irqSilentMs} is reported, once a boot per core. Runs in the
     * interrupt path with IRQs masked, so the report is written to the wire before it returns.
     */
    private static void irqSeen(int id)
    {
        int core = (int) (Magic.readMPIDR() & 3L);
        long now = Magic.readCNTPCT_EL0();
        irqAt[core] = now;
        irqLastId[core] = id;
        if (id != Irq.timer)
        {
            return;
        }
        long limit = Magic.readCNTFRQ_EL0() * irqSilentMs / 1000L;
        int c = 0;
        while (c < 4)
        {
            long at = irqAt[c];
            if (c != core && at != 0L && now - at > limit && (irqSilentSaid & (1 << c)) == 0)
            {
                irqSilentReport(core, c, now - at);
            }
            if (c != core && at != 0L && now - at > limit / 60L && yieldReqAt != null && coreSched[c] != 0)
            {
                requestYield(c);                           // 50 ms quiet: its next yieldpoint switches, and the
            }                                              //   switch looks for an interrupt stuck active (IRQ ORPHAN)
            c = c + 1;
        }
        if (watchdogSecs != 0)
        {
            flightTick(core, now);                         // the record and the watchdog go together: watchdog=N
        }
        if (wdTestAt != 0L && core == 1 && now > wdTestAt)
        {
            Uart.write(Magic.bytes("\nwdtest: core 1 stops here, in its tick, interrupts masked\n"));
            while (true)
            {
            }
        }
    }

    /**
     * This core's tick: copy the scheduler's per-core state into the flight record (a frozen core's rows stop
     * changing, a live core's keep moving), and feed the watchdog -- but only while EVERY scheduling core has taken
     * an interrupt in the last two seconds. One core going quiet therefore resets the board {@code watchdogSecs}
     * later, and the next boot prints what this copy held. Plain stores, no lock: two cores ticking together write
     * the same values a few microseconds apart.
     */
    private static void flightTick(int core, long now)
    {
        long freq = Magic.readCNTFRQ_EL0();
        boolean all = true;
        int c = 0;
        while (c < 4)
        {
            Flight.core(c, Flight.C_IRQ_AT).store(irqAt[c]);
            Flight.core(c, Flight.C_IRQ_ID).store((long) irqLastId[c]);
            Flight.core(c, Flight.C_SWITCH_AT).store(switchAt != null ? switchAt[c] : 0L);
            Flight.core(c, Flight.C_TASK).store((long) coreTask[c]);
            Flight.core(c, Flight.C_PARKED).store(gcParked != null ? gcParked[c] : 0L);
            Flight.core(c, Flight.C_YIELD).store((long) Address.fromLong(Heap.YIELD_CELL).plus((long) c).loadByte());
            if (coreSched != null && coreSched[c] != 0 && c != core && now - irqAt[c] > 2L * freq)
            {
                all = false;
            }
            c = c + 1;
        }
        Flight.global(Flight.G_GCGEN).store(gcGen);
        Flight.global(Flight.G_GCSTOP).store(((long) gcStop << 8) | (long) (gcCore & 0xFF));
        Flight.global(Flight.G_TICKS).store(ticks);
        Flight.global(Flight.G_SCHED_LOCK).store((long) Address.fromLong(SCHED_LOCK).loadInt());
        Flight.global(Flight.G_GC_LOCK).store(Address.fromLong(GC_LOCK).loadLong());
        Flight.global(Flight.G_UART_LOCKS).store(Uart.diagLocks());
        Flight.global(Flight.G_FREQ).store(freq);
        Flight.global(Flight.G_SNAP_CORE).store((long) core);
        Flight.global(Flight.G_SNAP_AT).store(now);
        if (watchdogSecs != 0 && all && smpSched != 0)
        {
            Irq.watchdog(watchdogSecs);
            Flight.global(Flight.G_KICK_AT).store(now);
            Flight.global(Flight.G_KICKS).store(Flight.global(Flight.G_KICKS).loadLong() + 1L);
            Flight.global(Flight.G_WDOG).store((long) watchdogSecs);
        }
        // A reset does not write the caches back: without this the next boot reads whichever old copy of each line
        // RAM last received (MEASURED 2026-12-13: per-core times 32 s apart and negative in one record). Clean every
        // line of the record to RAM, including the mark bytes the other cores wrote.
        long line = Flight.BASE;
        while (line < Flight.BASE + 0x200L)
        {
            Magic.dcCVAC(line);
            line = line + 64L;
        }
    }

    /**
     * Boot: print the flight record the PREVIOUS boot left, if RAM still holds one, then start this boot's. Every
     * figure is what the last tick before the reset copied; times are milliseconds before that last copy. A core
     * whose "last interrupt" is far older than the others' had stopped taking them; its marks say where it was.
     */
    static void flightBoot()
    {
        // The report lock is raw scratch RAM and used to be zeroed only by hangdump=: on a cold boot it reads all ones
        // (MEASURED 2026-12-13, 0xFFFFFFFF), and a report then waits on it for ever. Free it before any core can report.
        Address.fromLong(HANG_LOCK).store(0);
        Magic.dsb();
        long boots = 0L;
        if (Flight.valid())
        {
            boots = Flight.global(Flight.G_BOOTS).loadLong();
            flightPrevUnasked = Flight.global(Flight.G_ENDED).loadLong() != 0L ? 0 : 1;
            long freq = Flight.global(Flight.G_FREQ).loadLong();
            long snap = Flight.global(Flight.G_SNAP_AT).loadLong();
            Uart.write(Magic.bytes("FLIGHT RECORD of the previous boot (boot "));
            printDec((int) boots);
            Uart.write(Magic.bytes(" since power-on): "));
            Uart.write(Magic.bytes(Flight.global(Flight.G_ENDED).loadLong() != 0L ? "it asked for the reset" : "it did NOT ask for the reset"));
            Uart.write(Magic.bytes("; watchdog "));
            printDec((int) Flight.global(Flight.G_WDOG).loadLong());
            Uart.write(Magic.bytes("s, kicks "));
            printDec((int) Flight.global(Flight.G_KICKS).loadLong());
            if (freq != 0L)
            {
                Uart.write(Magic.bytes(", last kick "));
                printDec((int) ((snap - Flight.global(Flight.G_KICK_AT).loadLong()) * 1000L / freq));
                Uart.write(Magic.bytes("ms before the last tick copy (made by core "));
                printDec((int) Flight.global(Flight.G_SNAP_CORE).loadLong());
                Uart.write(Magic.bytes(")\n  ticks "));
                printDec((int) Flight.global(Flight.G_TICKS).loadLong());
                Uart.write(Magic.bytes(" gcGen "));
                printDec((int) Flight.global(Flight.G_GCGEN).loadLong());
                Uart.write(Magic.bytes(" gcStop "));
                printDec((int) (Flight.global(Flight.G_GCSTOP).loadLong() >> 8));
                Uart.write(Magic.bytes(" gcCore "));
                printDec((int) (Flight.global(Flight.G_GCSTOP).loadLong() & 0xFFL));
                Uart.write(Magic.bytes(" schedLock="));
                printHex(Flight.global(Flight.G_SCHED_LOCK).loadLong());
                Uart.write(Magic.bytes(" gcLock="));
                printHex(Flight.global(Flight.G_GC_LOCK).loadLong());
                Uart.write(Magic.bytes(" uartLocks="));
                printHex(Flight.global(Flight.G_UART_LOCKS).loadLong());
                Uart.write(Magic.bytes("\n"));
                int c = 0;
                while (c < 4)
                {
                    Uart.write(Magic.bytes("  core "));
                    printDec(c);
                    Uart.write(Magic.bytes(": last interrupt "));
                    printDec((int) ((snap - Flight.core(c, Flight.C_IRQ_AT).loadLong()) * 1000L / freq));
                    Uart.write(Magic.bytes("ms (id "));
                    printDec((int) Flight.core(c, Flight.C_IRQ_ID).loadLong());
                    Uart.write(Magic.bytes("), last switch point "));
                    printDec((int) ((snap - Flight.core(c, Flight.C_SWITCH_AT).loadLong()) * 1000L / freq));
                    Uart.write(Magic.bytes("ms, task "));
                    printDec((int) Flight.core(c, Flight.C_TASK).loadLong());
                    Uart.write(Magic.bytes(" parkedGen "));
                    printDec((int) Flight.core(c, Flight.C_PARKED).loadLong());
                    Uart.write(Magic.bytes(" yieldReq "));
                    printDec((int) Flight.core(c, Flight.C_YIELD).loadLong());
                    Uart.write(Magic.bytes(" marks(isr schedLock park ringLock collect)="));
                    int m = 0;
                    while (m < 5)
                    {
                        Uart.write(Magic.bytes(" "));
                        printDec((int) Flight.core(c, Flight.C_MARKS).plus((long) m).loadByte() & 0xFF);
                        m = m + 1;
                    }
                    Uart.write(Magic.bytes("\n"));
                    c = c + 1;
                }
            }
            else
            {
                Uart.write(Magic.bytes(" (it never reached a tick)\n"));
            }
        }
        else
        {
            Uart.write(Magic.bytes("flight record: none in RAM (a power-on, or the first boot of this layout)\n"));
        }
        Flight.begin(boots + 1L);
    }

    /**
     * Core {@code c} has taken no interrupt for {@code gap} counter ticks, as seen from {@code core}'s tick. Every
     * value is read here, now, from this core: what {@code c} last took, what it runs, when it last reached the
     * scheduler, the lock words, and the controller's enabled/pending/active bits for the console and the last
     * device interrupt enabled. It does not say why: {@code c}'s own interrupt mask and its controller interface
     * cannot be read from another core.
     */
    private static void irqSilentReport(int core, int c, long gap)
    {
        Magic.spinLock(HANG_LOCK);
        if ((irqSilentSaid & (1 << c)) != 0)
        {
            Magic.spinUnlock(HANG_LOCK);
            return;
        }
        irqSilentSaid = irqSilentSaid | (1 << c);
        long freq = Magic.readCNTFRQ_EL0();
        Uart.write(Magic.bytes("\nIRQ SILENT: core "));
        printDec(c);
        Uart.write(Magic.bytes(" took no interrupt for "));
        printDec((int) (gap * 1000L / freq));
        Uart.write(Magic.bytes("ms (seen from core "));
        printDec(core);
        Uart.write(Magic.bytes("); its last was id "));
        printDec(irqLastId[c]);
        Uart.write(Magic.bytes(" (tick is "));
        printDec(Irq.timer);
        Uart.write(Magic.bytes(")\n  runs task "));
        printDec(coreTask[c]);
        Uart.write(Magic.bytes(taskIdle[coreTask[c]] != 0 ? " (idle)" : ""));
        Uart.write(Magic.bytes(" state="));
        printDec(taskState[coreTask[c]]);
        Uart.write(Magic.bytes(" last switch point "));
        if (switchAt != null && switchAt[c] != 0L)
        {
            printDec((int) ((Magic.readCNTPCT_EL0() - switchAt[c]) * 1000L / freq));
            Uart.write(Magic.bytes("ms ago"));
        }
        else
        {
            Uart.write(Magic.bytes("never"));
        }
        Uart.write(Magic.bytes(" yieldReq="));
        printDec((int) Address.fromLong(Heap.YIELD_CELL).plus((long) c).loadByte());
        Uart.write(Magic.bytes("\n  gcGen "));
        printDec((int) gcGen);
        Uart.write(Magic.bytes(" gcCore "));
        printDec(gcCore);
        Uart.write(Magic.bytes(" gcStop "));
        printDec(gcStop);
        Uart.write(Magic.bytes(" ticks "));
        printDec((int) ticks);
        Uart.write(Magic.bytes(" schedLock="));
        printHex((long) Address.fromLong(SCHED_LOCK).loadInt());
        Uart.write(Magic.bytes(" gcLock="));
        printHex(Address.fromLong(GC_LOCK).loadLong());
        Uart.write(Magic.bytes(" uartLocks(ring<<32|line)="));
        printHex(Uart.diagLocks());
        Uart.write(Magic.bytes("\n  console: id "));
        printDec(Uart.spi());
        Uart.write(Magic.bytes(" gic(enabled=1 pending=2 active=4)="));
        printDec((int) Irq.state(Uart.spi()));
        Uart.write(Magic.bytes(" ier="));
        printDec(Uart.diagIer());
        Uart.write(Magic.bytes(" txQueued="));
        printDec(Uart.diagQueued());
        Uart.write(Magic.bytes("; device: id "));
        printDec(Irq.lastEnabled);
        Uart.write(Magic.bytes(" gic="));
        printDec(Irq.lastEnabled != 0 ? (int) Irq.state(Irq.lastEnabled) : -1);
        Uart.write(Magic.bytes("\n  other cores, ms since an interrupt:"));
        int o = 0;
        while (o < 4)
        {
            Uart.write(Magic.bytes(" "));
            printDec(irqAt[o] != 0L ? (int) ((Magic.readCNTPCT_EL0() - irqAt[o]) * 1000L / freq) : -1);
            o = o + 1;
        }
        Uart.write(Magic.bytes("\n"));
        Magic.spinUnlock(HANG_LOCK);
    }

    /**
     * The interrupt state THIS core can read, now, on one block of lines: how long since each core took an
     * interrupt, this core's mask and timer control, the controller's registers as this core sees them, and the
     * enabled/pending/active bits of the console and device interrupts. Callable from any context; it reports
     * values only and names no cause.
     */
    static void irqStateReport()
    {
        int core = (int) (Magic.readMPIDR() & 3L);
        long freq = Magic.readCNTFRQ_EL0();
        Magic.spinLock(HANG_LOCK);
        Uart.write(Magic.bytes("IRQ STATE from core "));
        printDec(core);
        Uart.write(Magic.bytes(": ms since each core took an interrupt (-1 never):"));
        int o = 0;
        while (o < 4)
        {
            Uart.write(Magic.bytes(" "));
            printDec(irqAt != null && irqAt[o] != 0L ? (int) ((Magic.readCNTPCT_EL0() - irqAt[o]) * 1000L / freq) : -1);
            Uart.write(Magic.bytes("(id "));
            printDec(irqLastId != null ? irqLastId[o] : -1);
            Uart.write(Magic.bytes(")"));
            o = o + 1;
        }
        Uart.write(Magic.bytes(" ticks "));
        printDec((int) ticks);
        Uart.write(Magic.bytes("\n  this core: daif="));
        printHex(Magic.readDaif());
        Uart.write(Magic.bytes(" cntp_ctl(enable=1 imask=2 istatus=4)="));
        printDec((int) Magic.readCNTP_CTL_EL0());
        Uart.write(Magic.bytes(" gicd_ctlr="));
        printDec((int) Irq.diag(0));
        Uart.write(Magic.bytes(" gicc_ctlr="));
        printDec((int) Irq.diag(1));
        Uart.write(Magic.bytes(" pmr="));
        printDec((int) Irq.diag(2));
        Uart.write(Magic.bytes(" runningPrio(255=none active)="));
        printDec((int) Irq.diag(3));
        Uart.write(Magic.bytes(" highestPending(1023=none)="));
        printDec((int) Irq.diag(4));
        Uart.write(Magic.bytes("\n  ints 0..31 on this core: enabled="));
        printHex(Irq.diag(5));
        Uart.write(Magic.bytes(" pending="));
        printHex(Irq.diag(6));
        Uart.write(Magic.bytes(" active="));
        printHex(Irq.diag(7));
        Uart.write(Magic.bytes(" (tick is id "));
        printDec(Irq.timer);
        Uart.write(Magic.bytes(")\n  console id "));
        printDec(Uart.spi());
        Uart.write(Magic.bytes(" gic(enabled=1 pending=2 active=4)="));
        printDec((int) Irq.state(Uart.spi()));
        Uart.write(Magic.bytes(" ier="));
        printDec(Uart.diagIer());
        Uart.write(Magic.bytes(" txQueued="));
        printDec(Uart.diagQueued());
        Uart.write(Magic.bytes("; device id "));
        printDec(Irq.lastEnabled);
        Uart.write(Magic.bytes(" gic="));
        printDec(Irq.lastEnabled != 0 ? (int) Irq.state(Irq.lastEnabled) : -1);
        Uart.write(Magic.bytes("; schedLock="));
        printHex((long) Address.fromLong(SCHED_LOCK).loadInt());
        Uart.write(Magic.bytes(" uartLocks="));
        printHex(Uart.diagLocks());
        Uart.write(Magic.bytes("\n"));
        Magic.spinUnlock(HANG_LOCK);
    }

    /** One task-table row, and the task's saved stack when it is not running (a running task's frame is stale). */
    private static void hangDumpTask(int t)
    {
        Uart.write(Magic.bytes("  task "));
        printDec(t);
        Uart.write(Magic.bytes(" state="));
        printDec(taskState[t]);
        Uart.write(Magic.bytes(" prio="));
        printDec(taskPrio[t]);
        Uart.write(Magic.bytes(" done="));
        printDec(taskDone[t]);
        Uart.write(Magic.bytes(" waitOn="));
        printDec(taskWaitOn[t]);
        Uart.write(Magic.bytes(" waitObj="));
        printHex(taskWaitObj.get(t).toLong());
        Uart.write(Magic.bytes(" monWait="));
        printHex(taskMonWait.get(t).toLong());
        Uart.write(Magic.bytes(" permit="));
        printDec(taskPermit[t]);
        if (taskState[t] != TASK_RUNNING && taskSp[t] != 0L)
        {
            hangDumpStack(taskSp[t]);
        }
        else
        {
            Uart.write(Magic.bytes("\n"));
        }
    }

    /**
     * Up to twelve frames of the task whose saved context is {@code frame}: its pc (ELR, +248), then the unwinder's
     * walk from its SP ({@code frame + SCHED_FRAME}), where [sp] holds the caller's return address. A FRAMELESS pc
     * -- a leaf such as taskYield, which is where every yielding task is saved -- keeps its return address in
     * x30 (+240), which the saved frame has, so the walk continues from there once.
     */
    private static void hangDumpStack(long frame)
    {
        Address f = Address.fromLong(frame);
        long cpc = f.plus(248L).loadLong();
        Address csp = f.plus(SCHED_FRAME);
        long lr = f.plus(240L).loadLong();
        int depth = 0;
        while (depth < 12 && cpc > 0x1000L)
        {
            Uart.write(Magic.bytes("\n      at "));
            StackTrace.printFrameAt(Address.fromLong(cpc));
            long fs = frameSizeAt(Address.fromLong(cpc));
            if (fs == 0L)
            {
                if (lr == 0L)
                {
                    Uart.write(Magic.bytes("  <frameless>"));
                    break;
                }
                cpc = lr - 4L;                             // a leaf: its caller is in x30, and csp is unchanged
                lr = 0L;
                depth += 1;
                continue;
            }
            cpc = csp.loadLong() - 4L;
            csp = csp.plus(fs);
            lr = 0L;                                       // x30 is only the FIRST frame's: stale past it
            depth += 1;
        }
        Uart.write(Magic.bytes("\n"));
    }

    /** SVC (yield) path: no timer to service, just pick the next task. Called by the SVC handler stub. */
    static long yieldPick(long curSp)
    {
        if (coreYielding != null)
        {
            coreYielding[(int) (Magic.readMPIDR() & 3L)] = 1;   // pickNext records the context as a safepoint's
        }
        return pickNext(curSp);
    }

    /** Voluntarily give up the CPU now: trap to the SVC handler, which switches to the next READY task. */
    static void taskYield()
    {
        Magic.svc();
    }

    /**
     * Sleep at least {@code ms}: mark this task SLEEPING with a wake deadline, then yield repeatedly.
     * The scheduler skips a SLEEPING task and only flips it back to READY once its deadline passes, so
     * this parks the task without busy-waiting (the yield saves our context; we aren't rescheduled until
     * woken). Uses yield (not WFE) so it works whether or not the timer is delivering.
     */
    static void sleep(long ms)
    {
        int me = curTask();
        long freq = Magic.readCNTFRQ_EL0();
        if (ms > 9223372036854775807L / freq)              // freq*ms would overflow: never time out, only interrupt
        {                                                  //   (Thread.sleep(Long.MAX_VALUE) waits until interrupted)
            taskWake[me] = 9223372036854775807L;
        }
        else
        {
            taskWake[me] = Magic.readCNTPCT_EL0() + freq * ms / 1000L;
        }
        long daif = schedLock();
        taskState[me] = TASK_SLEEPING;
        schedUnlock(daif);
        while (taskState[me] == TASK_SLEEPING)
        {
            if (taskInterrupted[me] != 0)                  // Thread.interrupt(): wake early (Thread.sleep then throws)
            {
                daif = schedLock();
                markRunning(me);
                schedUnlock(daif);
                return;
            }
            taskYield();
        }
        daif = schedLock();
        markRunning(me);                                   // woken READY while still on this core: we are running
        schedUnlock(daif);
    }

    /**
     * The calling task, leaving a wait, is RUNNING -- set under {@code SCHED_LOCK} by every wait loop's exit.
     *
     * <p>A wait loop can exit while its state still says BLOCKED. When the yielding task cannot continue and its
     * core has no idle task (core 0 before {@link #startIdle0}: the demo phases), {@link #pickNext} RESUMES it rather than idle the core ({@code fall = cur}),
     * so the loop re-tests its condition as a busy-wait -- and a condition that comes true there (parkNanos's
     * deadline, a semaphore token, a released monitor) exits the loop with the state never reset. The task then
     * runs on, still BLOCKED, until its next yield, where pickNext switches to any READY task and never picks the
     * BLOCKED one again: nothing is left to wake it. MEASURED: SemaphoreProbe batched after Executor/Lock/Park
     * hung with every thread done and main BLOCKED with waitOn=-3 (a parkNanos waiter) -- yield-polling in
     * Thread.join in one boot, in the loader lock in another.
     */
    private static void markRunning(int me)
    {
        taskState[me] = TASK_RUNNING;
    }

    /** {@code Thread.interrupt()}: set the interrupt flag and wake the task if it is sleeping or blocked. */
    static void interrupt(long threadObj)
    {
        int tid = threadTaskOf(threadObj);
        if (tid < 0)
        {
            return;
        }
        long daif = schedLock();
        int woken = -1;
        taskInterrupted[tid] = 1;
        if (taskState[tid] == TASK_SLEEPING || taskState[tid] == TASK_BLOCKED)
        {
            taskState[tid] = TASK_READY;                   // let it observe the interrupt (sleep returns / wait wakes)
            woken = tid;
        }
        schedUnlock(daif);
        preemptFor(woken);
    }

    /** {@code Thread.isInterrupted()}: the interrupt flag of {@code threadObj} (does NOT clear it). */
    static int isInterrupted(long threadObj)
    {
        int tid = threadTaskOf(threadObj);
        return (tid >= 0 && taskInterrupted[tid] != 0) ? 1 : 0;
    }

    /** Read + CLEAR the current task's interrupt flag — Thread.sleep uses this to throw InterruptedException once. */
    static int checkClearInterrupt()
    {
        int me = curTask();
        int r = taskInterrupted[me];
        taskInterrupted[me] = 0;
        return r;
    }

    /** {@code Thread.isAlive()}: 1 if {@code threadObj} has been started and its run() has not yet returned. */
    static int isAlive(long threadObj)
    {
        int tid = threadTaskOf(threadObj);
        return (tid >= 0 && taskDone[tid] == 0) ? 1 : 0;
    }

    /**
     * {@code Thread.join(Duration)} core: wait up to {@code millis} for {@code threadObj} to terminate. Returns
     * 3 = not started (NEW -> IllegalThreadStateException), 1 = terminated (true), 2 = interrupted (clears the
     * flag -> InterruptedException), 0 = timed out (false). {@code millis<=0} does not wait.
     */
    static int joinTimed(long threadObj, long millis)
    {
        int tid = threadTaskOf(threadObj);
        if (tid < 0)
        {
            return 3;                                      // NEW / never started
        }
        if (taskDone[tid] != 0)
        {
            return 1;                                      // already TERMINATED
        }
        if (millis <= 0L)
        {
            return 0;                                      // no wait, not done
        }
        long deadline = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * millis / 1000L;
        while (Magic.readCNTPCT_EL0() < deadline)
        {
            if (taskInterrupted[curTask()] != 0)
            {
                taskInterrupted[curTask()] = 0;            // join clears the interrupt status when it throws
                return 2;
            }
            if (taskDone[tid] != 0)
            {
                return 1;
            }
            taskYield();
        }
        return (taskDone[tid] != 0) ? 1 : 0;               // final check at the deadline
    }

    /**
     * {@code Unsafe.park(false, 0)}: block the current task until a permit is available (an {@link #unpark}) OR
     * the task is interrupted. The interrupt half is stock's contract and was missing: {@link #interrupt} flips a
     * parked task READY, and this loop used to block it again for want of a permit -- so
     * {@code lockInterruptibly}, {@code Condition.await} and every interruptible AQS wait never saw the
     * interrupt. A set interrupt status makes park return at once and is NOT cleared, as on stock.
     */
    static void park()
    {
        long daif = schedLock();
        int me = curTask();
        while (taskPermit[me] == 0 && taskInterrupted[me] == 0)
        {
            taskWaitOn[me] = -3;                           // a park waiter
            taskState[me] = TASK_BLOCKED;
            schedUnlock(daif);
            taskYield();
            daif = schedLock();
        }
        taskPermit[me] = 0;                                // consume the permit
        markRunning(me);
        schedUnlock(daif);
    }

    /**
     * {@code Unsafe.park(false, nanos)}: {@link #park} that ALSO returns once {@code nanos} have elapsed.
     * Non-positive returns at once, as stock does. The deadline rides {@code taskWake}, which the scheduler's
     * wake scan already honours for any BLOCKED task (the {@code Object.wait(ms)} mechanism). A timeout too
     * large for the counter is a park without one.
     */
    static void parkNanos(long nanos)
    {
        if (nanos <= 0L)
        {
            return;
        }
        long freq = Magic.readCNTFRQ_EL0();
        long secs = nanos / 1000000000L;
        long deadline = 9223372036854775807L;
        if (secs <= 9223372036854775807L / freq / 2L)
        {
            long ticks = secs * freq + (nanos % 1000000000L) * freq / 1000000000L;
            deadline = Magic.readCNTPCT_EL0() + ticks;
            if (deadline < 0L)
            {
                deadline = 9223372036854775807L;
            }
        }
        long daif = schedLock();
        int me = curTask();
        while (taskPermit[me] == 0 && taskInterrupted[me] == 0 && Magic.readCNTPCT_EL0() < deadline)
        {
            taskWaitOn[me] = -3;                           // a park waiter: unpark/interrupt wake it
            taskWake[me] = deadline;                       // ... and so does the deadline
            taskState[me] = TASK_BLOCKED;
            schedUnlock(daif);
            taskYield();
            daif = schedLock();
        }
        taskWake[me] = 0L;                                 // a later untimed BLOCKED wait must not be deadline-woken
        taskPermit[me] = 0;                                // consume the permit if that is what woke us
        markRunning(me);
        schedUnlock(daif);
    }

    /** {@code LockSupport.unpark(t)}: make a permit available for {@code threadObj} and wake it if parked. */
    static void unpark(long threadObj)
    {
        int tid = threadTaskOf(threadObj);
        if (tid < 0)
        {
            return;
        }
        long daif = schedLock();
        int woken = -1;
        taskPermit[tid] = 1;
        if (taskState[tid] == TASK_BLOCKED && taskWaitOn[tid] == -3)
        {
            taskState[tid] = TASK_READY;
            woken = tid;
        }
        schedUnlock(daif);
        preemptFor(woken);
    }

    /**
     * Whether the caller may wait on a semaphore now: a scheduler exists and this caller has IRQs on. Before the
     * scheduler, or with IRQs masked, a driver has to spin on its device instead.
     */
    public static boolean canBlock()
    {
        return VM.taskSp != null && (Magic.readDaif() & 0x80L) == 0L;
    }

    /**
     * Wait on counting semaphore {@code s}: consume a token if one is available, else block this task
     * (TASK_BLOCKED) until another task or an ISR {@link #semPost}s it, then re-check. IRQs are masked
     * across the test-and-block so a post can't slip in between (lost-wakeup race); yield/SVC still works
     * with IRQs masked, and each task resumes with its own PSTATE, so masking here is safe.
     */
    public static void semWait(int s)
    {
        long daif = schedLock();
        int me = curTask();
        taskWake[me] = 0L;                                 // no deadline: pickNext must not spuriously wake us
        while (semCount[s] <= 0)
        {
            taskState[me] = TASK_BLOCKED;
            taskWaitOn[me] = s;
            schedUnlock(daif);
            taskYield();                                   // blocked: the scheduler skips us until posted
            daif = schedLock();
        }
        semCount[s] = semCount[s] - 1;
        markRunning(me);
        schedUnlock(daif);
    }

    /**
     * Like {@link #semWait} but bounded: consume a token if one arrives within {@code ms} milliseconds and
     * return true, else wake at the CNTPCT deadline and return false. Implemented by blocking on the
     * semaphore <em>and</em> recording a deadline in {@code taskWake}; {@link #pickNext} wakes the task when
     * a post arrives (via {@link #semPostRaw}) or the deadline passes. Used by the WiFi RX loops so a lost
     * frame times out instead of hanging forever (the polling loops it replaces had per-attempt timeouts).
     */
    public static boolean semWaitTimeout(int s, long ms)
    {
        long deadline = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * ms / 1000L;
        long daif = schedLock();
        int me = curTask();
        while (semCount[s] <= 0)
        {
            if (Magic.readCNTPCT_EL0() >= deadline)
            {
                taskWake[me] = 0L;
                markRunning(me);
                schedUnlock(daif);
                return false;                              // timed out with no token
            }
            taskState[me] = TASK_BLOCKED;
            taskWaitOn[me] = s;
            taskWake[me] = deadline;                       // also become ready at the deadline
            schedUnlock(daif);
            taskYield();
            daif = schedLock();
        }
        taskWake[me] = 0L;                                 // got a token: drop the deadline marker
        semCount[s] = semCount[s] - 1;
        markRunning(me);
        schedUnlock(daif);
        return true;
    }

    /** The core of {@link #semPost}, without touching IRQ masking — safe to call from an ISR. */
    static int semPostRaw(int s)
    {
        semCount[s] = semCount[s] + 1;
        int woken = -1;                                    // returned so a task-context caller can decide
        int i = 0;                                         //   whether the wakee outranks it (preemptFor)
        while (i < taskCount)                              // wake ONE waiter -- the most urgent one. Taking
        {                                                  //   the lowest-numbered would hand the token to a
            if (taskState[i] == TASK_BLOCKED && taskWaitOn[i] == s                       // low-priority task
                && (woken < 0 || taskPrio[i] > taskPrio[woken]))                         // while an urgent
            {                                                                            // one still waits.
                woken = i;
            }
            i = i + 1;
        }
        if (woken >= 0)
        {
            taskState[woken] = TASK_READY;                 // it re-checks the count when it runs
        }
        return woken;
    }

    /** Post (signal) semaphore {@code s} from task context: add a token and wake one waiter. */
    static void semPost(int s)
    {
        long daif = schedLock();
        int woken = semPostRaw(s);
        schedUnlock(daif);
        preemptFor(woken);
    }

    /** Index of {@code obj}'s live monitor slot, or -1. */
    private static int monSlotOf(ObjectReference obj)
    {
        int i = 0;
        while (i < MAX_MON)
        {
            if (monObj.get(i).EQ(obj))
            {
                return i;
            }
            i += 1;
        }
        return -1;
    }

    /** Claim a free monitor slot for {@code obj} (halts if more than MAX_MON are held at once). */
    private static int monAlloc(ObjectReference obj)
    {
        int i = 0;
        while (i < MAX_MON)
        {
            if (monObj.get(i).isNull())
            {
                monObj.set(i, obj);
                return i;
            }
            i += 1;
        }
        Uart.write(Magic.bytes("\nMONITOR TABLE FULL\n"));
        while (true)
        {
            Magic.wfe();
        }
    }

    /** Wake ONE task blocked in monitorenter for {@code obj}. */
    private static int wakeMonWaiter(ObjectReference obj)
    {
        int woken = -1;
        int i = 0;
        while (i < taskCount)                              // just one, and it is the most urgent waiter:
        {                                                  //   a released monitor goes UP the priority order
            if (taskState[i] == TASK_BLOCKED && taskMonWait.get(i).EQ(obj)
                && (woken < 0 || taskPrio[i] > taskPrio[woken]))
            {
                woken = i;
            }
            i = i + 1;
        }
        if (woken >= 0)
        {
            taskState[woken] = TASK_READY;
        }
        return woken;
    }

    // ----- Thin locks. An object's monitor lives in the lock field of its status word (ObjectModel.STATUS_LOCK_MASK)
    // while only one task uses it: the owner's id + 1 and its recursions, taken and released with one compare-and-swap
    // of the word and no scheduler lock. The table above takes over (the field becomes LOCK_FAT) the first time
    // another task has to wait for the monitor, its owner calls wait(), or it recurses past the count; the final
    // release of a table monitor frees the slot and clears the field, so the next use is thin again.
    //
    // Every change of the field while it is thin is a compare-and-swap, the owner's own release included: that is
    // what lets a contender move a lock it does not own into the table. While it is LOCK_FAT only code holding
    // SCHED_LOCK changes it. MEASURED (SyncCostProbe, virt HVF, 2026-12-29): an uncontended synchronized call cost
    // 265 ns through the table -- the scheduler lock twice, a 64-slot scan three times, a task scan per release.

    /** This task's thin-lock owner field: its id + 1, in place. */
    private static long thinOwner(int task)
    {
        return ((long) (task + 1)) << ObjectModel.LOCK_OWNER_SHIFT;
    }

    /** The running task's owner field, off the scheduler lock: {@code TPIDR_EL0} follows the task across cores, where
     *  {@code coreTask[MPIDR]} read with interrupts on can name another task's core by the time it is indexed. */
    private static long thinSelf()
    {
        return Magic.readTPIDR_EL0() << ObjectModel.LOCK_OWNER_SHIFT;
    }

    /** monitorenter {@code obj}: acquire its monitor -- recursive for the owner, blocking while another task holds it. */
    static void monEnter(ObjectReference obj)
    {
        if (obj.isNull())
        {
            return;                                        // the JIT null-checked before the call
        }
        Address st = obj.toAddress().plus(ObjectModel.STATUS_OFFSET);
        long s = st.loadLong();
        long lock = s & ObjectModel.STATUS_LOCK_MASK;
        if (lock == 0L)
        {
            if (st.attempt(s, s | thinSelf()))                 // unlocked: ours, thin
            {
                return;
            }
        }
        else if ((lock & (ObjectModel.LOCK_FAT | ObjectModel.LOCK_OWNER_MASK)) == thinSelf()
                 && (lock & ObjectModel.LOCK_COUNT_MASK) != ObjectModel.LOCK_COUNT_MASK)
        {
            if (st.attempt(s, s + ObjectModel.LOCK_COUNT_ONE))   // ours already, thin: one more recursion
            {
                return;
            }
        }
        monEnterSlow(obj);
    }

    /** Move the thin lock read as {@code s} into the table, for its owner. False if the word changed first. Called
     *  with {@link VM#SCHED_LOCK} held. */
    private static boolean inflate(ObjectReference obj, Address st, long s)
    {
        int slot = monAlloc(obj);
        monOwner[slot] = (int) ((s & ObjectModel.LOCK_OWNER_MASK) >>> ObjectModel.LOCK_OWNER_SHIFT) - 1;
        monCount[slot] = (int) ((s & ObjectModel.LOCK_COUNT_MASK) >>> 56) + 1;
        if (st.attempt(s, (s & ~ObjectModel.STATUS_LOCK_MASK) | ObjectModel.LOCK_FAT))
        {
            VMStats.monInflated = VMStats.monInflated + 1L;
            return true;
        }
        monObj.set(slot, ObjectReference.nullReference());   // the owner released or recursed meanwhile: read again
        monOwner[slot] = -1;
        monCount[slot] = 0;
        return false;
    }

    /** The table slot of the monitor {@code me} owns on {@code obj}, moving a thin one there first; -1 if {@code me}
     *  does not own it. Called with {@link VM#SCHED_LOCK} held. */
    private static int ownedSlot(ObjectReference obj, int me)
    {
        Address st = obj.toAddress().plus(ObjectModel.STATUS_OFFSET);
        while (true)
        {
            long s = st.loadLong();
            if ((s & ObjectModel.STATUS_LOCK_MASK) == 0L)
            {
                return -1;
            }
            if ((s & ObjectModel.LOCK_FAT) != 0L)
            {
                int slot = monSlotOf(obj);
                return slot >= 0 && monOwner[slot] == me ? slot : -1;
            }
            if ((s & ObjectModel.LOCK_OWNER_MASK) != thinOwner(me))
            {
                return -1;
            }
            inflate(obj, st, s);                           // ours: only we change it, so this fails only spuriously
        }
    }

    /** Whether {@code me} owns {@code obj}'s monitor. Called with {@link VM#SCHED_LOCK} held. */
    private static boolean owns(ObjectReference obj, int me)
    {
        long s = obj.toAddress().plus(ObjectModel.STATUS_OFFSET).loadLong();
        if ((s & ObjectModel.LOCK_FAT) != 0L)
        {
            int slot = monSlotOf(obj);
            return slot >= 0 && monOwner[slot] == me;
        }
        return (s & ObjectModel.LOCK_OWNER_MASK) == thinOwner(me);
    }

    /** Whether any task is still on its way into {@code obj}'s monitor: blocked on it, or woken and not yet run. */
    private static boolean hasMonWaiter(ObjectReference obj)
    {
        int i = 0;
        while (i < taskCount)
        {
            if (taskMonWait.get(i).EQ(obj))
            {
                return true;
            }
            i = i + 1;
        }
        return false;
    }

    /**
     * The owner of table slot {@code slot}, {@code obj}'s monitor, lets it go. With nobody waiting the slot is freed
     * and the object unlocked, so its next use is thin again. With waiters it STAYS in the table, unowned, and the
     * most urgent one is made ready: unlocking the header here would let the next owner release through the fast
     * path, which wakes nobody, and the waiters left would sleep for ever (ThinLockProbe's contention case hung on
     * exactly that). Returns the waiter made ready, or -1. Called with {@link VM#SCHED_LOCK} held.
     */
    private static int releaseFat(ObjectReference obj, int slot)
    {
        monOwner[slot] = -1;                               // cleared BEFORE the recompute, so the monitor we
        monCount[slot] = 0;                                //   just released no longer counts as lent-to
        if (hasMonWaiter(obj))
        {
            return wakeMonWaiter(obj);
        }
        monObj.set(slot, ObjectReference.nullReference());
        Address st = obj.toAddress().plus(ObjectModel.STATUS_OFFSET);
        st.store(st.loadLong() & ~ObjectModel.STATUS_LOCK_MASK);   // LOCK_FAT: nothing else writes the word
        return -1;
    }

    /** monitorenter off the fast path: the monitor is in the table, or another task holds it, or the word moved. */
    private static void monEnterSlow(ObjectReference obj)
    {
        Address st = obj.toAddress().plus(ObjectModel.STATUS_OFFSET);
        long daif = schedLock();
        int me = curTask();
        boolean counted = false;
        VMStats.monEnters = VMStats.monEnters + 1L;
        while (true)
        {
            long s = st.loadLong();
            long lock = s & ObjectModel.STATUS_LOCK_MASK;
            if (lock == 0L)
            {
                if (st.attempt(s, s | thinOwner(me)))      // released since: ours, thin
                {
                    break;
                }
            }
            else if ((lock & ObjectModel.LOCK_FAT) == 0L)
            {
                if ((lock & ObjectModel.LOCK_OWNER_MASK) == thinOwner(me)
                    && (lock & ObjectModel.LOCK_COUNT_MASK) != ObjectModel.LOCK_COUNT_MASK)
                {
                    if (st.attempt(s, s + ObjectModel.LOCK_COUNT_ONE))
                    {
                        break;
                    }
                }
                else
                {
                    inflate(obj, st, s);                   // another task's, or ours at the count's limit
                }
            }
            else
            {
                int slot = monSlotOf(obj);
                if (slot < 0)                              // cannot happen: LOCK_FAT is set and cleared with the slot
                {
                    Uart.write(Magic.bytes("\nMONITOR LOST: a fat lock with no table slot\n"));
                    st.store(s & ~ObjectModel.STATUS_LOCK_MASK);
                }
                else if (monOwner[slot] == me || monOwner[slot] < 0)
                {
                    monOwner[slot] = me;                   // released to its waiters, or ours already: take, recurse
                    monCount[slot] += 1;
                    break;
                }
                else
                {
                    if (!counted)
                    {
                        counted = true;
                        VMStats.monContended = VMStats.monContended + 1L;
                    }
                    taskMonWait.set(me, obj);              // held by another task: block until it is released
                    taskWaitOn[me] = -2;                    // a monitor-acquire waiter
                    taskState[me] = TASK_BLOCKED;
                    inherit(monOwner[slot], taskPrio[me]);  // lend our urgency to the holder, and down its chain
                    schedUnlock(daif);
                    taskYield();
                    daif = schedLock();
                }
            }
        }
        taskMonWait.set(me, ObjectReference.nullReference());
        markRunning(me);
        schedUnlock(daif);
    }

    /** monitorexit {@code obj}: release one level; on the final release unlock the object and wake one acquire-waiter. */
    static void monExit(ObjectReference obj)
    {
        if (obj.isNull())
        {
            return;
        }
        Address st = obj.toAddress().plus(ObjectModel.STATUS_OFFSET);
        long s = st.loadLong();
        long lock = s & ObjectModel.STATUS_LOCK_MASK;
        if ((lock & (ObjectModel.LOCK_FAT | ObjectModel.LOCK_OWNER_MASK)) == thinSelf())
        {
            long to = (lock & ObjectModel.LOCK_COUNT_MASK) == 0L ? s & ~ObjectModel.STATUS_LOCK_MASK
                                                                : s - ObjectModel.LOCK_COUNT_ONE;
            if (st.attempt(s, to))                         // a swap, not a store: a contender may be inflating it
            {
                return;
            }
        }
        monExitSlow(obj);
    }

    /** monitorexit off the fast path: the monitor is in the table, or the word moved under the fast path. */
    private static void monExitSlow(ObjectReference obj)
    {
        Address st = obj.toAddress().plus(ObjectModel.STATUS_OFFSET);
        long daif = schedLock();
        int woken = -1;
        int me = curTask();
        while (true)
        {
            long s = st.loadLong();
            long lock = s & ObjectModel.STATUS_LOCK_MASK;
            if ((lock & ObjectModel.LOCK_FAT) != 0L)
            {
                int slot = monSlotOf(obj);
                if (slot >= 0 && monOwner[slot] == me)
                {
                    monCount[slot] -= 1;
                    if (monCount[slot] <= 0)
                    {
                        woken = releaseFat(obj, slot);
                        if (taskPrio[me] != taskBasePrio[me])      // only a boosted task can owe anything back, and
                        {                                          //   that guard keeps the common exit free
                            recomputePrio(me);
                        }
                    }
                }
                break;
            }
            if ((lock & ObjectModel.LOCK_OWNER_MASK) != thinOwner(me))
            {
                break;                                     // not ours (or unlocked): nothing to release
            }
            long to = (lock & ObjectModel.LOCK_COUNT_MASK) == 0L ? s & ~ObjectModel.STATUS_LOCK_MASK
                                                                : s - ObjectModel.LOCK_COUNT_ONE;
            if (st.attempt(s, to))
            {
                break;
            }
        }
        schedUnlock(daif);
        preemptFor(woken);
    }

    /** {@code Thread.holdsLock(obj)}: 1 if the current task owns {@code obj}'s monitor, else 0. */
    static int holdsLock(ObjectReference obj)
    {
        if (obj.isNull())
        {
            return 0;
        }
        long daif = schedLock();
        int r = owns(obj, curTask()) ? 1 : 0;
        schedUnlock(daif);
        return r;
    }

    /**
     * {@code obj.wait(ms)} (ms == 0 = wait forever): block the current task until another task notifies {@code obj}.
     * The caller must hold {@code obj}'s monitor; wait RELEASES it (remembering the recursion depth) so a notifier
     * can enter the same monitor, then REACQUIRES it before returning.
     *
     * <p>The compiler calls this DIRECTLY for {@code wait()} and {@code wait(long)}, past
     * {@code Object.wait(long)}'s own argument check, so both checks are made here and in the JDK's order: a
     * negative timeout is {@code IllegalArgumentException} first, then a caller that does not own the monitor is
     * {@code IllegalMonitorStateException} (HotSpot's {@code ObjectMonitor::check_owner} message). Before them, a
     * negative timeout waited forever and a non-owner waited without any monitor (MonitorStateProbe).
     *
     * <p>The interrupt status is read under the scheduler lock that {@link #interrupt} sets it under, so an interrupt
     * cannot fall between the check and the block. Set on entry, the wait throws {@code InterruptedException} at
     * once without releasing the monitor; set on waking (interrupt flips a blocked waiter READY), it throws after
     * the monitor and its recursion depth are restored. Both clear the status, as on the JDK. Before this an
     * interrupted wait returned normally and a pre-set status was ignored (InterruptWaitProbe).
     */
    static void objWait(ObjectReference obj, long ms) throws InterruptedException
    {
        if (ms < 0L)
        {
            IllegalArgumentException e = new IllegalArgumentException();
            RuntimeEntrypoints.setDetailMessage(ObjectReference.fromObject(e), Magic.bytes("timeout value is negative"));
            throw e;
        }
        long daif = schedLock();
        int me = curTask();
        int s = ownedSlot(obj, me);                        // release the monitor we hold: in the table from here on
        if (s < 0)
        {
            schedUnlock(daif);
            throw notOwner();
        }
        if (taskInterrupted[me] != 0)                      // interrupted before waiting: throw, monitor still held
        {
            taskInterrupted[me] = 0;
            schedUnlock(daif);
            throw new InterruptedException();
        }
        int saved = monCount[s];
        if (saved > 0)
        {
            releaseFat(obj, s);
            if (taskPrio[me] != taskBasePrio[me])
            {
                recomputePrio(me);                         // wait() releases the monitor: give the boost back
            }
        }
        taskWaitObj.set(me, obj);
        taskWaitOn[me] = -1;                               // an object monitor, not a semaphore
        if (ms > 0L)
        {
            taskWake[me] = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * ms / 1000L;   // also wake at the deadline
        }
        else
        {
            taskWake[me] = 0L;                             // no deadline: only notify wakes us
        }
        taskState[me] = TASK_BLOCKED;
        schedUnlock(daif);
        while (taskState[me] == TASK_BLOCKED)              // until objNotify, an interrupt or the deadline flips us READY.
        {                                                  //   A LOOP: on a core with no idle task yet a blocked
            taskYield();                                   //   task with nothing else to run is RESUMED, and one yield
        }                                                  //   returned from wait(1000) in 2 us (WaitEarlyProbe)
        long woke = schedLock();
        markRunning(me);                                   // a fallback resume returns here still BLOCKED
        taskWaitObj.set(me, ObjectReference.nullReference());
        taskWake[me] = 0L;
        schedUnlock(woke);
        if (saved > 0)                                     // reacquire the monitor (blocks if the notifier still holds it)
        {
            monEnter(obj);
        }
        daif = schedLock();
        if (saved > 1)
        {
            monCount[ownedSlot(obj, me)] = saved;          // restore the recursion depth
        }
        if (taskInterrupted[me] != 0)                      // woken by Thread.interrupt(): throw with the monitor held
        {
            taskInterrupted[me] = 0;
            schedUnlock(daif);
            throw new InterruptedException();
        }
        schedUnlock(daif);
    }

    /** {@code obj.notify()}: wake ONE task waiting on {@code obj}. The caller must own {@code obj}'s monitor. */
    static void objNotify(ObjectReference obj)
    {
        long daif = schedLock();
        requireOwner(obj, daif);
        int woken = -1;
        int i = 0;
        while (i < taskCount)                              // just one, and it is the most urgent waiter
        {
            if (taskState[i] == TASK_BLOCKED && taskWaitObj.get(i).EQ(obj)
                && (woken < 0 || taskPrio[i] > taskPrio[woken]))
            {
                woken = i;
            }
            i = i + 1;
        }
        if (woken >= 0)
        {
            taskState[woken] = TASK_READY;
        }
        schedUnlock(daif);
        preemptFor(woken);
    }

    /** {@code obj.notifyAll()}: wake EVERY task waiting on {@code obj}. The caller must own {@code obj}'s monitor. */
    static void objNotifyAll(ObjectReference obj)
    {
        long daif = schedLock();
        requireOwner(obj, daif);
        int woken = -1;
        int i = 0;
        while (i < taskCount)
        {
            if (taskState[i] == TASK_BLOCKED && taskWaitObj.get(i).EQ(obj))
            {
                taskState[i] = TASK_READY;
                if (woken < 0 || taskPrio[i] > taskPrio[woken])
                {
                    woken = i;                             // the most urgent of the batch decides preemption
                }
            }
            i = i + 1;
        }
        schedUnlock(daif);
        preemptFor(woken);
    }

    /**
     * Throw {@code IllegalMonitorStateException} unless the current task owns {@code obj}'s monitor, releasing the
     * scheduler lock (taken by the caller as {@code daif}) first. Called with that lock held so the answer cannot
     * change before the notify that follows it.
     */
    private static void requireOwner(ObjectReference obj, long daif)
    {
        if (obj.isNull() || !owns(obj, curTask()))
        {
            schedUnlock(daif);
            throw notOwner();
        }
    }

    /** HotSpot's {@code ObjectMonitor::check_owner} exception, message set the way VM code must (see setDetailMessage). */
    private static IllegalMonitorStateException notOwner()
    {
        IllegalMonitorStateException e = new IllegalMonitorStateException();
        RuntimeEntrypoints.setDetailMessage(ObjectReference.fromObject(e), Magic.bytes("current thread is not owner"));
        return e;
    }

    /** The task id whose java/lang/Thread object is {@code threadObj}, or -1 if none is live. */
    static int threadTaskOf(long threadObj)
    {
        ObjectReference ref = ObjectReference.fromLong(threadObj);
        int i = 0;
        while (i < taskCount)
        {
            if (taskThreadObj.get(i).EQ(ref))
            {
                return i;
            }
            i = i + 1;
        }
        return -1;
    }

    /** {@code thread.join()}: block until the task running {@code threadObj}'s run() has returned (taskExit). */
    static void threadJoin(long threadObj)
    {
        int tid = threadTaskOf(threadObj);
        if (tid < 0)
        {
            return;                                        // not a live spawned thread: nothing to wait for
        }
        while (taskDone[tid] == 0)
        {
            taskYield();                                   // yield-poll: each yield also drives pickNext's wakeups
        }
    }

    /**
     * {@code thread.getStackTrace()} -> a {@code StackTraceElement[]} for {@code threadObj}'s stack. If it is the
     * CALLING thread, walk from the call-site {@code pc}/{@code sp} the JIT captured (the top frame is well-formed).
     * Otherwise the thread is parked in {@link #taskYield}: its context is the saved switch frame -- start from the
     * saved ELR/SP, handing {@link StackTrace#buildTrace} the saved x30 so it can step over the leaf {@code taskYield}
     * frame. Returns 0-length if the thread isn't a live task.
     */
    static long threadStackTrace(long threadObj, long pc, long sp)
    {
        int tid = threadTaskOf(threadObj);
        if (tid == curTask() || tid < 0)                   // the calling thread (or unknown): walk from here
        {
            return StackTrace.buildTrace(pc, sp, 0L);
        }
        if (taskDone[tid] == 1)                            // a terminated thread has no stack (matches the JDK: a
        {                                                  // getStackTrace() on a finished thread returns length 0)
            return StackTrace.buildTrace(0L, 0L, 0L);
        }
        Address frame = Address.fromLong(taskSp[tid]);
        long elr = frame.plus(248L).loadLong();            // saved ELR: the yielded PC (inside taskYield)
        long ssp = taskSp[tid] + SCHED_FRAME;              // SP at the yield
        long x30 = frame.plus(240L).loadLong();            // saved x30: caller-of-taskYield (steps over the leaf)
        return StackTrace.buildTrace(elr, ssp, x30);
    }

    /** Thread.getAllStackTraces() helper: a {@code Thread[]} of every live task's java/lang/Thread object (skips
     *  tasks with no Thread object and exited tasks). The guest overlay pairs each with its getStackTrace(). */
    static long allThreads()
    {
        int count = 0;
        int i = 0;
        while (i < taskCount)
        {
            if (!taskThreadObj.get(i).isNull() && taskDone[i] == 0)
            {
                count += 1;
            }
            i += 1;
        }
        ObjectReference arr = Heap.allocArray(count, 8).toObjectReference();              // Thread[count] (null TIB: iterated by index)
        int j = 0;
        i = 0;
        while (i < taskCount)
        {
            if (!taskThreadObj.get(i).isNull() && taskDone[i] == 0)
            {
                arr.toAddress().plus(24L + j * 8L).store(taskThreadObj.get(i));
                j += 1;
            }
            i += 1;
        }
        return arr.toLong();
    }

    /** Demo task 1: print 'A', then voluntarily yield() the CPU (cooperative — works without the timer). */
    static void taskA()
    {
        while (true)
        {
            Uart.putc(0x41);
            taskYield();
        }
    }

    /** Demo task 2 (producer): print 'B', post semaphore 0 to wake the consumer, then sleep ~40 ms. */
    static void taskB()
    {
        while (true)
        {
            Uart.putc(0x42);
            semPost(0);
            sleep(40L);
        }
    }

    /** Demo task 3 (consumer): block on semaphore 0 until the producer posts, then print 'C'. */
    static void taskC()
    {
        while (true)
        {
            semWait(0);
            Uart.putc(0x43);
        }
    }

    /**
     * Demo task 4 (interactive shell over the {@link Console} device): read a line (blocking on the RX
     * interrupt, echoing as you type), then write it back with a prefix. All I/O goes through Console --
     * this task never touches the UART, blocks while idle, and its writes leave via the TX interrupt.
     */
    static void taskR()
    {
        byte[] line = new byte[64];
        while (true)
        {
            Console.write(Magic.bytes("> "));
            int n = Console.readLine(line, 64);
            Console.write(Magic.bytes("you said: "));
            Console.write(line, 0, n);
            Console.putc((byte) 0x0A);
        }
    }

    /** ~5 ms pause (counter-based, survives preemption) so the main task prints at a visible rate. */
    static void schedPause()
    {
        long end = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() / 200L;
        while (Magic.readCNTPCT_EL0() < end)
        {
        }
    }

    /** Create a READY task running {@code entry} on a fresh 32 KiB stack; returns its task id. */
    /**
     * A terminated task slot (ran taskExit -> taskDone) whose stack + slot can be recycled, or -1 if none. Called
     * under the scheduler lock.
     *
     * <p>DONE IS NOT GONE. taskExit marks the task done and then yields, so for a while the exiting task is still a
     * core's current task, or that core is still ON its stack while switching away -- the two cases claimable()
     * already refuses a task for. Recycling such a slot rewrote its frame and its done flag under the core still
     * running it: the new thread never started and a join() on it waited for ever. MEASURED with a hang dump
     * (StaleBlockedProbe's batch on QEMU, tasks=40 = MAX_TASKS): main in threadJoin, and the joined task "running"
     * on core 2 inside taskExit with done=0.
     */
    static int reuseSlot()
    {
        int s = 0;
        while (s < taskCount)
        {
            if (taskDone[s] == 1 && !stillOnACore(s))      // taskExit ran AND no core is still on it
            {
                return s;
            }
            s += 1;
        }
        return -1;
    }

    /** Whether any core has task {@code t} as its current task, or is still on its stack (see markLeaving). */
    private static boolean stillOnACore(int t)
    {
        int c = 0;
        while (c < 4)
        {
            if (coreSched[c] != 0 && coreTask[c] == t)
            {
                return true;
            }
            if (coreLeavingAddr != 0L && Address.fromLong(coreLeavingAddr).plus(c * 8L).loadLong() == (long) (t + 1))
            {
                return true;
            }
            c += 1;
        }
        return false;
    }

    static int spawn(long entry)
    {
        return spawnWith(entry, 0L, 0L);
    }

    /**
     * {@link #spawn}, with the new task's x0 and its java.lang.Thread set BEFORE it becomes runnable. Both used to
     * be written by the callers after spawn returned -- after {@code TASK_READY} -- so another core could pick the
     * task up first: the run-trampoline then entered with x0 = 0, resolveRun(0) answered 0, and the unguarded
     * {@code blr x16} branched to address 0 (MEASURED, StaleBlockedProbe's batch on QEMU: "BOOT RE-ENTERED ...
     * branched TO x16=0", the call site in the run-trampoline right after `blr` to Loader.resolveRun). The same
     * window left taskThreadObj 0, so the new task's currentThread() would have minted a Thread of its own.
     * READY is published under the scheduler lock, whose release orders every write above it.
     */
    static int spawnWith(long entry, long arg0, long threadObj)
    {
        int id;
        long daif = schedLock();
        if (taskCount < MAX_TASKS)
        {
            id = taskCount;                                // fast path: a fresh slot (unchanged for <=MAX_TASKS threads)
            taskCount = id + 1;
        }
        else
        {
            id = reuseSlot();                              // table full: recycle a terminated task's slot + stack
            while (id < 0)
            {
                schedUnlock(daif);                         // nothing done yet: let a task run to taskExit, then retry
                taskYield();
                daif = schedLock();
                id = reuseSlot();
            }
        }
        taskDone[id] = 0;                                  // claim: no longer reusable, and
        taskState[id] = TASK_BLOCKED;                      //   not runnable until fully set up below
        taskCore[id] = -1;                                 //   and free to run on ANY core once it is
        taskIdle[id] = 0;
        schedUnlock(daif);
        long stk = taskStackBase[id];
        if (stk == 0L)
        {
            stk = allocStack();
            taskStackBase[id] = stk;                       // object base: keeps the stack GC-reachable
        }
        taskStackLimit[id] = StackGuard.armedFor(stk);     // a JIT prologue below it throws StackOverflowError
        long top = (stk + TASK_STACK) & ~0xFL;             // 16-byte aligned top; stack grows down
        Address frame = Address.fromLong(top - SCHED_FRAME);   // synthetic initial context frame
        int r = 0;
        while (r <= 30)
        {
            frame.plus(r * 8L).store(0L);                  // x0..x30 = 0
            r += 1;
        }
        frame.store(arg0);                                 // x0 = the receiver (0 for a plain spawn)
        frame.plus(248L).store(entry);                     // ELR_EL1 = task entry PC
        frame.plus(256L).store(0x5L);                      // SPSR_EL1 = EL1h (M=0b0101), DAIF clear -> IRQs on
        taskSp[id] = frame.toLong();
        taskSafe[id] = 0;                                  // not saved at a safepoint: it has not run (StackRoots)
        taskWake[id] = 0L;                                 // reset per-task state (matters when recycling a slot)
        taskWaitOn[id] = 0;
        taskWaitObj.set(id, ObjectReference.nullReference());
        taskThreadObj.set(id, ObjectReference.fromLong(threadObj));   // currentThread() of the new task, before it can run
        taskStopExc.set(id, ObjectReference.nullReference());   // a recycled slot inherits no stop
        taskStopFirst[id] = 0L;
        taskInterrupted[id] = 0;
        taskPermit[id] = 0;
        taskMonWait.set(id, ObjectReference.nullReference());
        taskBasePrio[id] = taskBasePrio[curTask()];        // inherit the creator's OWN priority (Thread
        taskPrio[id] = taskBasePrio[id];                   //   semantics) -- never a boost it merely borrowed
        long ready = schedLock();
        taskState[id] = TASK_READY;                        // now runnable: every field above is visible first
        schedUnlock(ready);
        return id;
    }

    /**
     * A task stack: a 32 KiB heap block typed as a BYTE ARRAY, so the trace never scans it as data. A stack is
     * a root, not an object: the collector reads it through the frames (StackRoots, frames/GC arc S5), or
     * conservatively from the saved SP up with {@code gcroots=0} -- never the dead area below the SP, which is
     * what the old untyped block's conservative trace scanned. The stack grows down to the length word.
     */
    /**
     * Bytes of a spawned task's stack: a heap block, its top 16-byte aligned, growing down toward its own header.
     * Was 32 KB, and NOTHING checks the limit: AWFY Havlak's recursive DFS through /run grew past it and overwrote its
     * stack block's header and the heap below (task 6's stack at 0x10BD6000 on virt, found by gcverify=1's bitmap
     * walk; on the Pi every crash looked different). Every site that needs a stack's top reads this.
     */
    static final long TASK_STACK = 0x40000L;

    private static long allocStack()
    {
        long stk = Heap.alloc((int) TASK_STACK).toLong();
        Address.fromLong(stk).plus((long) ObjectModel.TIB_OFFSET).store(1L);   // element size 1: never scanned
        Address.fromLong(stk).plus((long) ObjectModel.ARRAY_LENGTH_OFFSET).store(TASK_STACK - (long) ObjectModel.ARRAY_BASE_OFFSET);
        return stk;
    }

    /** Like {@link #spawn}, but the task starts with {@code arg0} in x0 (so it can enter an instance method). */
    static int spawnArg(long entry, long arg0)
    {
        return spawnWith(entry, arg0, 0L);
    }

    /**
     * Start a task that runs the {@code java/lang/Runnable} at {@code runnable}: it enters the Loader-built
     * run-trampoline ({@link #runTrampAddr}) with the receiver in x0, which invokeinterface-dispatches
     * {@code run()} and, when it returns, calls {@link #taskExit}. Called from JIT'd guest code via
     * {@code magic.spawn} (the mini {@code java.lang.Thread.start()}).
     */
    static void startThread(long runnable)
    {
        // guest Thread.start() spawns the Thread ITSELF (M4): record it so currentThread() returns that object
        spawnWith(runTrampAddr, runnable, runnable);
    }

    /**
     * Kernel-side semaphores for board and network code (the WiFi RX task's queues and locks, net.RxQueues):
     * a counting semaphore usable from any task on any core. Allocate them once, at bring-up -- {@link #newSem}
     * takes no lock.
     */
    public static int kernelSem(int initial)
    {
        return newSem(initial);
    }

    /** Yield the CPU from kernel code (board/network tasks): the public face of {@link #taskYield}. */
    public static void kernelYield()
    {
        taskYield();
    }

    /** Sleep the calling task for {@code ms} milliseconds from kernel code. */
    public static void kernelSleep(long ms)
    {
        sleep(ms);
    }

    /** The calling task's id (as {@link #spawnKernel} returned it), for kernel code that must know who runs it. */
    public static int kernelTaskId()
    {
        return curTask();
    }

    /** Start a kernel task (a static no-arg method's writer-stashed entry) on any core. Returns its id. */
    public static int spawnKernel(long entry)
    {
        return spawn(entry);
    }

    /** Post a {@link #kernelSem} from task context (never from an ISR: that is {@link #semPostRaw}). */
    public static void kernelPost(int s)
    {
        semPost(s);
    }

    /** Allocate a fresh counting semaphore initialised to {@code initial}; returns its index (a "fork"). */
    public static int newSem(int initial)
    {
        int s = nextSem;
        nextSem = s + 1;
        semCount[s] = initial;
        return s;
    }

    /**
     * End the current task: park it BLOCKED on a never-posted semaphore so the scheduler skips it forever.
     *
     * <p>IT MUST NOT STOP HOLDING THE LOADER LOCK, which is the same argument {@link VM#loaderForceRelease}
     * already makes for a halting denylist trap: this task never runs again, so a hold it still owns is
     * never given back and every other task that needs to compile hangs behind a task that is gone. The
     * try/finally at each lock site is what should make this unreachable, and a permanent-stop path is
     * exactly where "should" is not good enough -- an exception that escapes a thread's {@code run()}
     * entirely does not necessarily run the intervening finallys.
     *
     * <p>It is also what makes the stuck-lock verdict able to tell a STRANDED lock from a held one: this
     * parks {@link VM#TASK_BLOCKED}, the same state a task waiting on a monitor carries, so without the
     * release the two are distinguishable only by {@code taskDone} and the repair for one looks like the
     * other. Releasing removes the case rather than only labelling it.
     *
     * <p>BEFORE {@code schedLock()}, not inside it: {@code loaderForceRelease} takes the scheduler lock
     * itself and {@code Magic.spinLock} is NOT recursive, so calling it from inside this critical section
     * would deadlock the core on {@code SCHED_LOCK} the moment SMP is on.
     */
    static void taskExit()
    {
        loaderForceRelease();                              // strictly better than holding: see above
        long daif = schedLock();
        int me = curTask();
        taskDone[me] = 1;                                  // Thread.join() waiters observe this
        if (!taskStopExc.get(me).isNull())
        {
            taskStopExc.set(me, ObjectReference.nullReference());                         // a stopped thread is gone: its polls are over
            recountStops();
        }
        taskState[me] = TASK_BLOCKED;
        taskWaitOn[me] = 3;                                // the dead park semaphore (never posted)
        schedUnlock(daif);
        while (true)
        {
            taskYield();                                   // never rescheduled; yields the CPU permanently
        }
    }

    /** Emit one philosopher status line: {@code P<who> <verb>} (formatting kept image-side — no concat on metal). */
    static void philReport(int who, int state)
    {
        Uart.putc((byte) 0x50);                            // 'P'
        Uart.putc((byte) (0x30 + who));                    // philosopher id (single digit)
        Uart.putc((byte) 0x20);
        if (state == 0)      { Uart.write(Magic.bytes("thinks\n")); }
        else if (state == 1) { Uart.write(Magic.bytes("hungry\n")); }
        else if (state == 2) { Uart.write(Magic.bytes("EATS\n")); }
        else                 { Uart.write(Magic.bytes("done\n")); }
    }
}
