/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-04
 */
package vm;

import board.Uart;
import magic.Magic;

/**
 * Stack overflow as an exception, not as heap corruption. A spawned task's stack is a heap block that grows down
 * toward its own header; before this, nothing checked the limit, and AWFY Havlak's recursion through {@code /run}
 * wrote through the header into the heap below (STATUS.md "HAVLAK").
 *
 * <p>The limit lives in each core's {@code TPIDR_EL1}: every framed, interruptible method the on-metal JIT compiles
 * compares {@code sp} with it after building its frame, and below it leaves through a cold exit that pops the
 * frame and branches to {@link VM#stackOverflowEntry}, which throws from the caller's call site. Two values per task:
 * <ul>
 *   <li>ARMED, {@code base + }{@link #RED}: the normal limit. The {@code RED} bytes below it are the red zone the
 *       throw runs in -- allocating the error, its constructors, the handler search and the unwind.
 *   <li>FLOOR, {@code base + }{@link #FLOOR}: what {@link #overflow} lowers the register to before it throws, so
 *       that path's own prologues pass. Reaching the floor too is not survivable as an exception, and halts with a
 *       report instead of corrupting.
 * </ul>
 * The register is saved and restored per task at every switch ({@link VMScheduler#pickNext}), and put back to
 * ARMED once the stack has unwound clear of the red zone ({@link #rearm}: at a handler, and at a switch-in).
 * Tasks on fixed stacks (the boot flow, the per-core idle tasks) carry 0: never checked.
 *
 * <p>Jikes RVM's shape -- an explicit limit compare in the prologue of every interruptible method, with a
 * yellow zone for the throw -- since stacks here are GC heap blocks under a flat map, which HotSpot's
 * guard-page approach would need page-granular mappings for.
 */
final class StackGuard implements magic.Uninterruptible
{
    private StackGuard()
    {
    }

    /** Bytes between the armed limit and the stack's base: the red zone the throw path runs in. */
    static final long RED = 0x10000L;
    /** Bytes above the base the floor keeps clear: the header and the deepest frame built before its check. */
    static final long FLOOR = 0x2000L;
    /** How far above the armed limit sp must be before {@link #rearm} restores it (no re-throw on the way out). */
    static final long REARM_MARGIN = 0x4000L;

    /** Overflows thrown as StackOverflowError, over the boot (/threads). */
    static long overflows;

    /** The armed limit for a task whose stack block is at {@code base}; 0 for a fixed stack (unchecked). */
    static long armedFor(long base)
    {
        return base == 0L ? 0L : base + RED;
    }

    /**
     * The overflow path, entered from {@link VM#newSoe} with this task's sp below its limit: lower the limit to the
     * floor so the throw's own code can run, or halt if it already is (an overflow inside the red zone).
     */
    static void overflow()
    {
        int t = VM.curTask();
        long base = VM.taskStackBase != null ? VM.taskStackBase[t] : 0L;
        long now = Magic.readTPIDR_EL1();
        if (base == 0L || now != base + RED)
        {
            Uart.write(Magic.bytes("\nSTACK OVERFLOW INSIDE THE RED ZONE: task "));
            VM.printDec(t);
            Uart.write(Magic.bytes(" sp="));
            VM.printHex(Magic.readSP());
            Uart.write(Magic.bytes(" limit="));
            VM.printHex(now);
            Uart.write(Magic.bytes(" stack base="));
            VM.printHex(base);
            Uart.write(Magic.bytes(" -- the StackOverflowError's own throw ran out of stack; halting\n"));
            while (true)
            {
                Magic.wfe();
            }
        }
        Magic.writeTPIDR_EL1(base + FLOOR);
        overflows = overflows + 1L;
    }

    /** Restore the armed limit when this task's stack, now at {@code sp}, has unwound clear of the red zone. */
    static void rearm(long sp)
    {
        if (VM.taskStackBase == null)
        {
            return;
        }
        long base = VM.taskStackBase[VM.curTask()];
        if (base != 0L && Magic.readTPIDR_EL1() != base + RED && sp > base + RED + REARM_MARGIN)
        {
            Magic.writeTPIDR_EL1(base + RED);
        }
    }

    /**
     * The limit to install for task {@code t} on a switch-in: the one it left with, or ARMED again once its saved sp
     * is clear of the red zone.
     */
    static long switchIn(int t)
    {
        long base = VM.taskStackBase[t];
        long lim = VM.taskStackLimit[t];
        if (base != 0L && lim != base + RED && VM.taskSp[t] > base + RED + REARM_MARGIN)
        {
            lim = base + RED;
            VM.taskStackLimit[t] = lim;
        }
        return lim;
    }
}
