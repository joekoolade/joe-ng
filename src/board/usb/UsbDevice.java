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
import vm.VM;

/**
 * Enumeration as far as a memory stick needs: address the device {@link Xhci} found on a root port, read its device
 * and configuration descriptors, find the mass-storage interface that speaks SCSI over bulk-only transport, open
 * its two bulk endpoints and select the configuration. When the device is a hub instead, {@link UsbHub} looks behind
 * it, and each device there comes back through {@link #open}.
 *
 * <p>Source: USB 2.0 chapter 9 (standard requests 9.4, descriptors 9.6), USB 3.2 section 9.6.7 (the SuperSpeed
 * endpoint companion descriptor), USB Mass Storage Class Bulk-Only Transport 1.0 section 4 (interface class 08h,
 * protocol 50h) and Mass Storage Class Specification Overview 1.4 (subclass 06h = SCSI transparent command set).
 */
public final class UsbDevice
{
    private UsbDevice()
    {
    }

    static final int GET_DESCRIPTOR = 6;
    static final int SET_CONFIGURATION = 9;
    private static final int DESC_DEVICE = 1;
    private static final int DESC_CONFIGURATION = 2;
    private static final int DESC_INTERFACE = 4;
    static final int DESC_ENDPOINT = 5;
    private static final int DESC_SS_COMPANION = 0x30;

    private static final int CLASS_STORAGE = 8;
    static final int CLASS_HUB = 9;
    private static final int SUBCLASS_SCSI = 6;
    private static final int PROTOCOL_BULK_ONLY = 0x50;

    private static final int MAX_CONFIG = 1024;

    /** The mass-storage interface's number (for the class requests), set by {@link #openStorage}. */
    public static int storageInterface;

    static int u8(int at)
    {
        return Address.fromLong(Xhci.controlBuffer() + at).loadUnsignedByte() & 0xFF;
    }

    static int u16(int at)
    {
        return u8(at) | (u8(at + 1) << 8);
    }

    static void fail(byte[] what)
    {
        Uart.write(Magic.bytes("usb: "));
        Uart.write(what);
        Uart.write(Magic.bytes(" failed\n"));
    }

    /**
     * Find a memory stick within {@code ms} and open it: on a root port, or behind the hub on one (on the Pi 4 the
     * board's own USB 2 hub is always on port 1, and every USB 2 device is behind it). A root port with no stick
     * on or behind it is let go and the next tried. False when none has one.
     */
    public static boolean findStorage(int ms)
    {
        int skip = 0;
        while (Xhci.attach(ms, skip))
        {
            if (open())
            {
                return true;
            }
            Xhci.release();
            skip = skip | (1 << Xhci.port);
        }
        return false;
    }

    /**
     * Take the selected device from attached to configured with its bulk endpoints open, or, a hub, find and open
     * a memory stick behind it. On true the stick is the selected device. False, with a line saying why, when the
     * device is neither, nothing behind the hub is a stick, or a step fails; the device still holds its slot then.
     */
    static boolean open()
    {
        int speed = Xhci.speed;
        int maxPacket0 = speed == 4 ? 512 : speed == 3 ? 64 : 8;
        if (!Xhci.address(maxPacket0))
        {
            return false;
        }
        if (speed != 4 && speed != 3)
        {
            // Full speed: endpoint 0's packet size is 8, 16, 32 or 64, known only from the descriptor's first 8 bytes.
            if (!Xhci.control(0x80, GET_DESCRIPTOR, DESC_DEVICE << 8, 0, 8))
            {
                fail(Magic.bytes("the first device descriptor read"));
                return false;
            }
            if (u8(7) != 8 && !Xhci.maxPacket0(u8(7)))
            {
                fail(Magic.bytes("setting endpoint 0's packet size"));
                return false;
            }
        }
        if (!Xhci.control(0x80, GET_DESCRIPTOR, DESC_DEVICE << 8, 0, 18))
        {
            fail(Magic.bytes("the device descriptor read"));
            return false;
        }
        Uart.write(Magic.bytes("usb: device on port "));
        VM.printDec(Xhci.port);
        if (Xhci.route != 0)
        {
            Uart.write(Magic.bytes(" route "));
            VM.printHex(Xhci.route);
        }
        Uart.write(Magic.bytes(" speed "));
        VM.printDec(speed);
        Uart.write(Magic.bytes(" vendor "));
        VM.printHex(u16(8));
        Uart.write(Magic.bytes(" product "));
        VM.printHex(u16(10));
        Uart.write(Magic.bytes(" class "));
        VM.printDec(u8(4));
        Uart.write(Magic.bytes("\n"));
        boolean hub = u8(4) == CLASS_HUB;

        if (!Xhci.control(0x80, GET_DESCRIPTOR, DESC_CONFIGURATION << 8, 0, 9))
        {
            fail(Magic.bytes("the configuration descriptor read"));
            return false;
        }
        int total = u16(2);
        if (total > MAX_CONFIG)
        {
            total = MAX_CONFIG;
        }
        if (!Xhci.control(0x80, GET_DESCRIPTOR, DESC_CONFIGURATION << 8, 0, total))
        {
            fail(Magic.bytes("the full configuration descriptor read"));
            return false;
        }
        int configuration = u8(5);
        if (hub)
        {
            return UsbHub.open(total, configuration);
        }
        boolean storage = false;
        int out = 0;
        int in = 0;
        int maxOut = 0;
        int maxIn = 0;
        int burstOut = 0;
        int burstIn = 0;
        int last = 0;                                   // the endpoint address a companion descriptor belongs to
        int at = 0;
        while (at + 2 <= total && u8(at) >= 2)
        {
            int type = u8(at + 1);
            if (type == DESC_INTERFACE)
            {
                storage = out == 0 && in == 0 && u8(at + 5) == CLASS_STORAGE && u8(at + 6) == SUBCLASS_SCSI
                    && u8(at + 7) == PROTOCOL_BULK_ONLY;
                if (storage)
                {
                    storageInterface = u8(at + 2);
                }
                last = 0;
            }
            else if (type == DESC_ENDPOINT && storage && (u8(at + 3) & 3) == 2)
            {
                last = u8(at + 2);
                if ((last & 0x80) != 0 && in == 0)
                {
                    in = last & 15;
                    maxIn = u16(at + 4) & 0x7FF;
                }
                else if ((last & 0x80) == 0 && out == 0)
                {
                    out = last & 15;
                    maxOut = u16(at + 4) & 0x7FF;
                }
            }
            else if (type == DESC_SS_COMPANION && last != 0)
            {
                if ((last & 0x80) != 0)
                {
                    burstIn = u8(at + 2);
                }
                else
                {
                    burstOut = u8(at + 2);
                }
                last = 0;
            }
            at += u8(at);
        }
        if (out == 0 || in == 0)
        {
            Uart.write(Magic.bytes("usb: the device has no bulk-only SCSI storage interface\n"));
            return false;
        }
        Uart.write(Magic.bytes("usb: storage interface "));
        VM.printDec(storageInterface);
        Uart.write(Magic.bytes(" bulk out "));
        VM.printDec(out);
        Uart.write(Magic.bytes(" ("));
        VM.printDec(maxOut);
        Uart.write(Magic.bytes(") bulk in "));
        VM.printDec(in);
        Uart.write(Magic.bytes(" ("));
        VM.printDec(maxIn);
        Uart.write(Magic.bytes(")\n"));
        if (!Xhci.bulkEndpoints(out, maxOut, burstOut, in, maxIn, burstIn))
        {
            return false;
        }
        if (!Xhci.control(0x00, SET_CONFIGURATION, configuration, 0, 0))
        {
            fail(Magic.bytes("set configuration"));
            return false;
        }
        return true;
    }
}
