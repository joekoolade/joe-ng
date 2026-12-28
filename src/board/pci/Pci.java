/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-27
 */
package board.pci;

import magic.Address;

/**
 * PCI configuration space, as much as one device driver needs: find a function by its class code, give its first
 * memory BAR an address, and turn on memory decoding and bus mastering. There is no bus walk behind bridges and no
 * resource allocator: the board says where configuration space is ({@link #useEcam}) and which bus to look on, and
 * the driver's board code picks the one bus address its device gets.
 *
 * <p>Source: PCI Local Bus 3.0 section 6 (the configuration header, BAR sizing), PCI Express Base 4.0 section 7.2.2
 * (ECAM: a function's 4 KiB of configuration space is at {@code base + (bus << 20 | dev << 15 | fn << 12)}).
 */
public final class Pci
{
    private Pci()
    {
    }

    public static final long REG_ID = 0x00L;            // vendor (low 16), device (high 16)
    public static final long REG_COMMAND = 0x04L;       // command (low 16), status (high 16)
    public static final long REG_CLASS = 0x08L;         // revision (low 8), class code (high 24)
    public static final long REG_BAR0 = 0x10L;
    public static final long REG_INTERRUPT = 0x3CL;     // line (low 8), pin (next 8): 1 = INTA .. 4 = INTD, 0 = none

    private static final int CMD_MEMORY = 1 << 1;
    private static final int CMD_MASTER = 1 << 2;
    private static final int CMD_NO_INTX = 1 << 10;     // interrupt disable
    private static final int BAR_IO = 1;
    private static final int BAR_64 = 4;                // type field (bits 2:1) = 2: a 64-bit memory BAR

    /** Virtual address of configuration space for bus 0 under ECAM; 0 = the board has not set one. */
    private static long ecam;

    /** Configuration space is ECAM, mapped at virtual {@code va} for bus 0, device 0, function 0. */
    public static void useEcam(long va)
    {
        ecam = va;
    }

    /** Virtual address of the configuration space of {@code bus:dev.fn}. */
    public static long function(int bus, int dev, int fn)
    {
        return ecam + ((long) bus << 20) + ((long) dev << 15) + ((long) fn << 12);
    }

    public static int read(long cfg, long reg)
    {
        return Address.fromLong(cfg + reg).loadInt();
    }

    public static void write(long cfg, long reg, int v)
    {
        Address.fromLong(cfg + reg).store(v);
    }

    /**
     * The first function 0 on {@code bus} whose 24-bit class code is {@code classCode} (class, subclass, programming
     * interface): its configuration-space address, or 0 when there is none.
     */
    public static long findClass(int bus, int classCode)
    {
        int dev = 0;
        while (dev < 32)
        {
            long cfg = function(bus, dev, 0);
            int id = read(cfg, REG_ID);
            if (id != -1 && id != 0 && (read(cfg, REG_CLASS) >>> 8) == classCode)
            {
                return cfg;
            }
            dev += 1;
        }
        return 0L;
    }

    /**
     * Size BAR 0 of the function at {@code cfg} and place it at bus address {@code busAddr}. Returns the BAR's size
     * in bytes, or 0 when BAR 0 is not a memory BAR. Memory decoding is turned off while the BAR is sized, as the
     * sizing write would otherwise move the device over whatever is at 0xFFFF_F000.
     */
    public static long placeBar0(long cfg, long busAddr)
    {
        int cmd = read(cfg, REG_COMMAND);
        write(cfg, REG_COMMAND, cmd & 0xFFFF & ~CMD_MEMORY);
        int old = read(cfg, REG_BAR0);
        if ((old & BAR_IO) != 0)
        {
            return 0L;
        }
        boolean wide = (old & 6) == BAR_64;
        write(cfg, REG_BAR0, -1);
        long mask = read(cfg, REG_BAR0) & 0xFFFF_FFF0L;
        if (wide)
        {
            write(cfg, REG_BAR0 + 4L, -1);
            mask = mask | ((long) read(cfg, REG_BAR0 + 4L) << 32);
        }
        else
        {
            mask = mask | 0xFFFF_FFFF_0000_0000L;
        }
        long size = -mask;
        write(cfg, REG_BAR0, (int) busAddr | (old & 0xF));
        if (wide)
        {
            write(cfg, REG_BAR0 + 4L, (int) (busAddr >>> 32));
        }
        return size;
    }

    /** The function's interrupt pin: 1 = INTA .. 4 = INTD, 0 when it has none. */
    public static int interruptPin(long cfg)
    {
        return (read(cfg, REG_INTERRUPT) >>> 8) & 0xFF;
    }

    /** Let the function decode its memory BARs, master the bus (DMA) and raise its interrupt pin. */
    public static void enable(long cfg)
    {
        int cmd = read(cfg, REG_COMMAND) & 0xFFFF & ~CMD_NO_INTX;
        write(cfg, REG_COMMAND, cmd | CMD_MEMORY | CMD_MASTER);
    }
}
