/*
 * Copyright (c) 2026 Joseph Kulig
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package board;

import magic.Address;

/**
 * The flight record: one page of fixed scratch RAM the running VM keeps writing and the NEXT boot prints, for a
 * hang that leaves no core able to report. Every tick copies the scheduler's per-core state here; each core also
 * marks, in its own bytes, the few places it can stop for good (inside an interrupt, waiting for a lock, parked
 * for a collection). A watchdog reset keeps RAM, so the boot after it finds the record as the hang left it.
 *
 * <p>Nothing here is heap: the page is raw scratch, written with plain stores, and read by the boot before the
 * heap exists. A power cycle loses it; {@link #valid} is how the boot tells.
 */
public final class Flight implements magic.Uninterruptible
{
    private Flight()
    {
    }

    public static final long BASE = 0x0302_3000L;
    private static final long MAGIC = 0x464C_4947_4854_0002L;

    // Global words (offset from BASE).
    public static final long G_MAGIC = 0L;
    public static final long G_ENDED = 8L;        // 0 = was running, 1 = the VM asked for the reset itself
    public static final long G_KICKS = 16L;       // watchdog kicks this boot
    public static final long G_KICK_AT = 24L;     // counter at the last kick
    public static final long G_SNAP_AT = 32L;     // counter at the last tick's copy
    public static final long G_SNAP_CORE = 40L;   // the core that made it
    public static final long G_GCGEN = 48L;
    public static final long G_GCSTOP = 56L;      // gcStop << 8 | gcCore
    public static final long G_TICKS = 64L;
    public static final long G_SCHED_LOCK = 72L;
    public static final long G_GC_LOCK = 80L;
    public static final long G_UART_LOCKS = 88L;
    public static final long G_FREQ = 96L;        // counter ticks a second
    public static final long G_BOOTS = 104L;      // boots since the record was last invalid (a power cycle)
    public static final long G_WDOG = 112L;       // the watchdog timeout armed, seconds (0 = off)

    // Per-core words (offset from core(c)).
    public static final long C_IRQ_AT = 0L;
    public static final long C_IRQ_ID = 8L;
    public static final long C_SWITCH_AT = 16L;
    public static final long C_TASK = 24L;
    public static final long C_PARKED = 32L;
    public static final long C_MARKS = 40L;       // eight bytes the core writes itself: the M_ indices below
    public static final long C_YIELD = 48L;

    /** Mark bytes: non-zero while the core is at that place. */
    public static final int M_ISR = 0;            // inside the interrupt path: interrupt number + 1
    public static final int M_SCHED_LOCK = 1;     // 1 = waiting for the scheduler lock, 2 = holding it
    public static final int M_PARK = 2;           // 1 = parked for a collection
    public static final int M_RING_LOCK = 3;      // 1 = waiting for the console ring lock, 2 = holding it
    public static final int M_COLLECT = 4;        // 1 = stopping the world, 2 = collecting

    public static Address global(long off)
    {
        return Address.fromLong(BASE + off);
    }

    public static Address core(int c, long off)
    {
        return Address.fromLong(BASE + 0x100L + (long) c * 0x40L + off);
    }

    /** Set mark {@code which} for core {@code c}; one byte store, safe anywhere. */
    public static void mark(int c, int which, int v)
    {
        Address.fromLong(BASE + 0x100L + (long) c * 0x40L + C_MARKS + (long) which).store((byte) v);
    }

    /** True if the page holds a record a previous boot of this layout wrote. */
    public static boolean valid()
    {
        return global(G_MAGIC).loadLong() == MAGIC;
    }

    /** Start this boot's record: clear the page, keeping the boot count ({@code boots} = the count to store). */
    public static void begin(long boots)
    {
        long o = 0L;
        while (o < 0x200L)
        {
            Address.fromLong(BASE + o).store(0L);
            o = o + 8L;
        }
        global(G_BOOTS).store(boots);
        global(G_MAGIC).store(MAGIC);
    }
}
