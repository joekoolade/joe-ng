/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-07-23
 */
package board.bcm2711;

import magic.Address;
import magic.Magic;

/**
 * SoC reset via the BCM2711 power-management watchdog — the last step of the
 * self-hosting loop (PLAN.md §M5.5d): after joe-ng has written its reproduced
 * image back to {@code kernel8.img}, this resets the chip so the GPU firmware
 * reloads that (metal-written) image and boots it, which reproduces itself
 * again. "Drop the seed JVM" made literal.
 *
 * <p>The classic Raspberry Pi reset: arm the watchdog with a short timeout and
 * request a full reset, both guarded by the PM password, then spin until it
 * fires.
 */
public final class Reset
{
    private Reset() {}

    private static final long PM_BASE = 0xFE10_0000L;
    private static final long PM_RSTC = PM_BASE + 0x1C;
    private static final long PM_WDOG = PM_BASE + 0x24;
    private static final int  PM_PASSWORD = 0x5A00_0000;      // top byte of every PM write
    private static final int  PM_RSTC_WRCFG_CLR = 0xFFFF_FFCF;
    private static final int  PM_RSTC_FULL_RESET = 0x0000_0020;

    /** Reset the SoC; never returns (the firmware reloads {@code kernel8.img} and reboots). */
    /**
     * Arm (or re-arm) the watchdog for a full reset {@code secs} seconds from now; the counter runs at 65536 Hz and
     * is 20 bits wide, so 15 s is the most it holds. Calling this again before it expires is the "kick".
     */
    public static void watchdog(int secs)
    {
        int t = secs * 65536;
        if (t > 0xFFFFF)
        {
            t = 0xFFFFF;
        }
        Address.fromLong(PM_WDOG).store(PM_PASSWORD | t);
        int r = Address.fromLong(PM_RSTC).loadInt() & PM_RSTC_WRCFG_CLR;
        Address.fromLong(PM_RSTC).store(PM_PASSWORD | r | PM_RSTC_FULL_RESET);
    }

    public static void reboot()
    {
        Address.fromLong(PM_WDOG).store(PM_PASSWORD | 10);            // ~10 watchdog ticks, then bite
        int r = Address.fromLong(PM_RSTC).loadInt() & PM_RSTC_WRCFG_CLR;
        Address.fromLong(PM_RSTC).store(PM_PASSWORD | r | PM_RSTC_FULL_RESET);
        while (true)
        {
            Magic.wfe();                                     // wait for the watchdog to fire
        }
    }
}
