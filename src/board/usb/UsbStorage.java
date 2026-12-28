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
package board.usb;

import board.Uart;
import magic.Address;
import magic.Magic;
import magic.ObjectReference;
import vm.VM;

/**
 * A USB memory stick as a block device: SCSI commands carried by bulk-only transport over {@link Xhci}'s two bulk
 * endpoints. The same contract as the SD driver ({@code board.bcm2711.Emmc}): 512-byte sectors, absolute LBAs,
 * synchronous, callers serialize.
 *
 * <p>A command is three bulk transfers: the 31-byte command wrapper out, the data (if any) in one direction, and the
 * 13-byte status wrapper in. Data moves through the driver's own 64 KiB buffer ({@link Xhci#buffer}), never
 * straight to or from a Java array.
 *
 * <p>Source: USB Mass Storage Class Bulk-Only Transport 1.0 (wrappers section 5, reset recovery 5.3.4, error
 * handling 6.6); SCSI Primary Commands (INQUIRY, TEST UNIT READY, REQUEST SENSE) and SCSI Block Commands (READ
 * CAPACITY (10), READ (10), WRITE (10)) for the command blocks.
 */
public final class UsbStorage
{
    private UsbStorage()
    {
    }

    public static final int SECTOR = 512;

    /** Sectors per command: what the 64 KiB buffer holds. */
    private static final int RUN = Xhci.BUF_BYTES / SECTOR;

    private static final int CBW_BYTES = 31;
    private static final int CSW_BYTES = 13;
    private static final int CBW_SIGNATURE = 0x4342_5355;       // "USBC"
    private static final int CSW_SIGNATURE = 0x5342_5355;       // "USBS"
    private static final long CSW_AT = 64L;                     // the status wrapper's place in the control page

    private static final int SCSI_TEST_UNIT_READY = 0x00;
    private static final int SCSI_REQUEST_SENSE = 0x03;
    private static final int SCSI_INQUIRY = 0x12;
    private static final int SCSI_READ_CAPACITY_10 = 0x25;
    private static final int SCSI_READ_10 = 0x28;
    private static final int SCSI_WRITE_10 = 0x2A;

    private static final int CLEAR_FEATURE = 1;
    private static final int BULK_ONLY_RESET = 0xFF;

    private static boolean ready;
    private static int tag;

    /** Sectors on the medium, once {@link #init} has read the capacity. */
    public static long sectors;

    /** Commands that ended in a transport error and went through reset recovery. */
    public static int resets;

    private static Address cbw()
    {
        return Address.fromLong(Xhci.controlBuffer());
    }

    /** Start a command wrapper: {@code dataBytes} of data in direction {@code in}, a command block of {@code n}. */
    private static void begin(int dataBytes, boolean in, int n)
    {
        Address c = cbw();
        c.store(0L);
        c.plus(8L).store(0L);
        c.plus(16L).store(0L);
        c.plus(24L).store(0L);
        tag += 1;
        c.store(CBW_SIGNATURE);
        c.plus(4L).store(tag);
        c.plus(8L).store(dataBytes);
        c.plus(12L).store((byte) (in ? 0x80 : 0));
        c.plus(14L).store((byte) n);
    }

    /** Byte {@code i} of the command block. */
    private static void block(int i, int v)
    {
        cbw().plus(15L + i).store((byte) v);
    }

    private static void clearHalt(boolean in)
    {
        Xhci.control(0x02, CLEAR_FEATURE, 0, Xhci.endpointAddress(in), 0);
    }

    /** Bulk-only reset recovery: the class reset, then both endpoints' halts cleared. */
    private static void recover()
    {
        resets += 1;
        Xhci.control(0x21, BULK_ONLY_RESET, 0, UsbDevice.storageInterface, 0);
        clearHalt(true);
        clearHalt(false);
    }

    /**
     * Run the command {@link #begin} and {@link #block} built. Returns 0 when the device reports it passed, 1 when
     * it reports it failed (sense data says why), -1 on a transport error (reset recovery has been done).
     */
    private static int run(int dataBytes, boolean in)
    {
        if (Xhci.bulk(false, Xhci.controlBuffer(), CBW_BYTES) != CBW_BYTES)
        {
            recover();
            return -1;
        }
        if (dataBytes != 0)
        {
            int moved = Xhci.bulk(in, Xhci.buffer(), dataBytes);
            if (moved == -2)
            {
                clearHalt(in);                          // the device refused the data: its status says why
            }
            else if (moved < 0)
            {
                recover();
                return -1;
            }
        }
        long csw = Xhci.controlBuffer() + CSW_AT;
        int got = Xhci.bulk(true, csw, CSW_BYTES);
        if (got == -2)
        {
            clearHalt(true);
            got = Xhci.bulk(true, csw, CSW_BYTES);
        }
        Address s = Address.fromLong(csw);
        if (got != CSW_BYTES || s.loadInt() != CSW_SIGNATURE || s.plus(4L).loadInt() != tag)
        {
            recover();
            return -1;
        }
        int status = s.plus(12L).loadUnsignedByte() & 0xFF;
        if (status == 2)
        {
            recover();
            return -1;
        }
        return status;
    }

    private static int simple(int opcode, int dataBytes, int n)
    {
        begin(dataBytes, true, n);
        block(0, opcode);
        if (opcode == SCSI_INQUIRY || opcode == SCSI_REQUEST_SENSE)
        {
            block(4, dataBytes);
        }
        return run(dataBytes, true);
    }

    private static int be32(long at)
    {
        Address a = Address.fromLong(at);
        return ((a.loadUnsignedByte() & 0xFF) << 24) | ((a.plus(1L).loadUnsignedByte() & 0xFF) << 16)
            | ((a.plus(2L).loadUnsignedByte() & 0xFF) << 8) | (a.plus(3L).loadUnsignedByte() & 0xFF);
    }

    /**
     * Make the stick ready: wait for the unit (a stick answers "not ready" or "unit attention" for a while after
     * power-on; each is cleared by reading its sense data) and read its capacity. 0, or a negative step.
     */
    public static int init()
    {
        ready = false;
        if (simple(SCSI_INQUIRY, 36, 6) < 0)
        {
            Uart.write(Magic.bytes("usb: storage did not answer INQUIRY\n"));
            return -1;
        }
        int tries = 0;
        while (simple(SCSI_TEST_UNIT_READY, 0, 6) != 0)
        {
            tries += 1;
            if (tries == 50)
            {
                Uart.write(Magic.bytes("usb: storage unit never became ready\n"));
                return -2;
            }
            simple(SCSI_REQUEST_SENSE, 18, 6);
            Xhci.delay(100);
        }
        if (simple(SCSI_READ_CAPACITY_10, 8, 10) != 0)
        {
            Uart.write(Magic.bytes("usb: storage READ CAPACITY failed\n"));
            return -3;
        }
        long lastLba = be32(Xhci.buffer()) & 0xFFFF_FFFFL;
        int blockBytes = be32(Xhci.buffer() + 4L);
        Uart.write(Magic.bytes("usb: storage "));
        VM.printDec((int) ((lastLba + 1L) >>> 11));
        Uart.write(Magic.bytes(" MB, block size "));
        VM.printDec(blockBytes);
        Uart.write(Magic.bytes("\n"));
        if (blockBytes != SECTOR)
        {
            Uart.write(Magic.bytes("usb: only 512-byte blocks are supported\n"));
            return -4;
        }
        sectors = lastLba + 1L;
        ready = true;
        return 0;
    }

    /** One READ (10) or WRITE (10) of {@code n} sectors (at most {@link #RUN}) through the driver's buffer. */
    private static boolean transfer(boolean read, long lba, int n)
    {
        if (!ready || lba < 0L || lba + n > sectors)
        {
            return false;
        }
        int attempt = 0;
        while (attempt < 3)
        {
            begin(n * SECTOR, read, 10);
            block(0, read ? SCSI_READ_10 : SCSI_WRITE_10);
            block(2, (int) (lba >>> 24));
            block(3, (int) (lba >>> 16));
            block(4, (int) (lba >>> 8));
            block(5, (int) lba);
            block(7, n >>> 8);
            block(8, n);
            int r = run(n * SECTOR, read);
            if (r == 0)
            {
                return true;
            }
            if (r == 1)
            {
                simple(SCSI_REQUEST_SENSE, 18, 6);
            }
            attempt += 1;
        }
        return false;
    }

    /** {@code n} sectors from {@code lba} into memory at {@code dst} (a fixed address, not a Java array). */
    public static boolean readBlocks(long lba, long dst, int n)
    {
        int done = 0;
        while (done < n)
        {
            int run = n - done < RUN ? n - done : RUN;
            if (!transfer(true, lba + done, run))
            {
                return false;
            }
            UsbCopy.raw(Xhci.buffer(), dst + (long) done * SECTOR, run * SECTOR);
            done += run;
        }
        return true;
    }

    /** {@code n} sectors to {@code lba} from memory at {@code src} (a fixed address, not a Java array). */
    public static boolean writeBlocks(long lba, long src, int n)
    {
        int done = 0;
        while (done < n)
        {
            int run = n - done < RUN ? n - done : RUN;
            UsbCopy.raw(src + (long) done * SECTOR, Xhci.buffer(), run * SECTOR);
            if (!transfer(false, lba + done, run))
            {
                return false;
            }
            done += run;
        }
        return true;
    }

    /** {@code n} sectors from {@code lba} into the byte array {@code arr} from index {@code off}. */
    public static boolean readArray(long lba, ObjectReference arr, long off, int n)
    {
        int done = 0;
        while (done < n)
        {
            int run = n - done < RUN ? n - done : RUN;
            if (!transfer(true, lba + done, run))
            {
                return false;
            }
            UsbCopy.toArray(Xhci.buffer(), arr, off + (long) done * SECTOR, run * SECTOR);
            done += run;
        }
        return true;
    }

    /** {@code n} sectors to {@code lba} from the byte array {@code arr} from index {@code off}. */
    public static boolean writeArray(long lba, ObjectReference arr, long off, int n)
    {
        int done = 0;
        while (done < n)
        {
            int run = n - done < RUN ? n - done : RUN;
            UsbCopy.fromArray(arr, off + (long) done * SECTOR, Xhci.buffer(), run * SECTOR);
            if (!transfer(false, lba + done, run))
            {
                return false;
            }
            done += run;
        }
        return true;
    }
}
