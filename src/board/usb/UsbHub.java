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
import magic.Magic;
import vm.VM;

/**
 * A USB 2 hub (high or full speed), as far as finding a memory stick behind it needs: configure it, tell the
 * controller it is a hub, power its ports, and for each port with a device on it reset the port and hand the device
 * to {@link UsbDevice#open}. Ports are read by asking (GET_STATUS); the hub's status-change endpoint is never read.
 *
 * <p>What it does not do: USB 3 hubs (their descriptor, port status layout and SET_HUB_DEPTH differ; one is
 * refused by name), a device plugged in after the search, over-current, port power switching off again.
 *
 * <p>Source: USB 2.0 section 11.23.2.1 (hub descriptor), 11.24.2 (class requests; 11.24.2.7 port status bits,
 * table 11-17 feature selectors), 7.1.7.3 (connect debounce, 100 ms), 7.1.7.5 (reset recovery, 10 ms).
 */
public final class UsbHub
{
    private UsbHub()
    {
    }

    private static final int GET_STATUS = 0;
    private static final int CLEAR_FEATURE = 1;
    private static final int SET_FEATURE = 3;
    private static final int DESC_HUB = 0x29;

    private static final int PORT_RESET = 4;
    private static final int PORT_POWER = 8;
    private static final int C_PORT_CONNECTION = 16;
    private static final int C_PORT_RESET = 20;

    private static final int ST_CONNECTED = 1;
    private static final int ST_ENABLED = 1 << 1;
    private static final int ST_LOW_SPEED = 1 << 9;
    private static final int ST_HIGH_SPEED = 1 << 10;
    private static final int ST_RESET = 1 << 4;
    private static final int CH_RESET = 1 << 20;            // the change word is the status reply's upper half

    /** How long after power a port is given to show a device before the hub is called empty. */
    private static final int SETTLE_MS = 1500;

    /** How long one port reset is given to finish, and how many resets a port gets before it is given up. */
    private static final int RESET_WAIT_MS = 500;
    private static final int RESET_TRIES = 5;

    /** wPortStatus in the low half, wPortChange in the high half; -1 when the request failed. */
    private static int portStatus(int port)
    {
        if (!Xhci.control(0xA3, GET_STATUS, 0, port, 4))
        {
            return -1;
        }
        return UsbDevice.u16(0) | (UsbDevice.u16(2) << 16);
    }

    /**
     * The selected device is a hub whose configuration descriptor ({@code total} bytes) is in the control buffer.
     * Configure it and search its ports. True with the stick selected; false with the hub selected again.
     */
    static boolean open(int total, int configuration)
    {
        int hub = Xhci.device;
        if (Xhci.speed == 4)
        {
            Uart.write(Magic.bytes("usb: that is a USB 3 hub; only USB 2 hubs are supported\n"));
            return false;
        }
        int ep = 0;
        int maxPacket = 0;
        int interval = 0;
        int at = 0;
        while (at + 2 <= total && UsbDevice.u8(at) >= 2)
        {
            if (ep == 0 && UsbDevice.u8(at + 1) == UsbDevice.DESC_ENDPOINT && (UsbDevice.u8(at + 3) & 3) == 3
                && (UsbDevice.u8(at + 2) & 0x80) != 0)
            {
                ep = UsbDevice.u8(at + 2) & 15;
                maxPacket = UsbDevice.u16(at + 4) & 0x7FF;
                interval = UsbDevice.u8(at + 6);
            }
            at += UsbDevice.u8(at);
        }
        if (ep == 0)
        {
            Uart.write(Magic.bytes("usb: the hub has no status-change endpoint\n"));
            return false;
        }
        if (!Xhci.control(0x00, UsbDevice.SET_CONFIGURATION, configuration, 0, 0))
        {
            UsbDevice.fail(Magic.bytes("hub set configuration"));
            return false;
        }
        if (!Xhci.control(0xA0, UsbDevice.GET_DESCRIPTOR, DESC_HUB << 8, 0, 7))
        {
            UsbDevice.fail(Magic.bytes("the hub descriptor read"));
            return false;
        }
        int ports = UsbDevice.u8(2);
        int thinkTime = (UsbDevice.u16(3) >>> 5) & 3;
        int powerGoodMs = UsbDevice.u8(5) * 2;
        Uart.write(Magic.bytes("usb: hub with "));
        VM.printDec(ports);
        Uart.write(Magic.bytes(" ports\n"));
        if (!Xhci.hub(ports, thinkTime, ep, maxPacket, interval))
        {
            return false;
        }
        int p = 1;
        while (p <= ports)
        {
            Xhci.control(0x23, SET_FEATURE, PORT_POWER, p, 0);
            p += 1;
        }
        Xhci.delay(powerGoodMs + 100);                      // power good, then the connect debounce

        // A port is tried once (with several resets, see resetPort). The ports are read again until SETTLE_MS has passed, because a device may take
        // longer than the debounce to show.
        long tried = 0L;
        int waited = 0;
        while (true)
        {
            p = 1;
            while (p <= ports && p < 64)
            {
                if ((tried & (1L << p)) == 0L)
                {
                    int status = portStatus(p);
                    if (status != -1 && (status & ST_CONNECTED) != 0)
                    {
                        tried = tried | (1L << p);
                        if (openPort(p))
                        {
                            return true;
                        }
                        Xhci.select(hub);
                    }
                }
                p += 1;
            }
            if (waited >= SETTLE_MS)
            {
                Uart.write(Magic.bytes("usb: no memory stick behind the hub\n"));
                return false;
            }
            Xhci.delay(100);
            waited += 100;
        }
    }

    /**
     * Reset the hub's port {@code p} until it comes out enabled: the port status, or -1 when it never did.
     *
     * <p>A reset is over when the port's reset bit has cleared, not when the reset-change bit shows: a Pi 4 boot
     * printed {@code did not enable, status 0x110511} -- reset-change set with the reset bit still set and the
     * port not enabled -- from the one reset this method used to send, and {@code /boot} was absent for that
     * whole boot. Why the hub answered so was not found. So the wait is for both bits, and a port that still
     * comes out disabled is reset again, as Linux does (hub_port_reset, PORT_RESET_TRIES).
     */
    private static int resetPort(int p)
    {
        int attempt = 1;
        while (true)
        {
            Xhci.control(0x23, CLEAR_FEATURE, C_PORT_RESET, p, 0);         // a change bit left from before
            if (!Xhci.control(0x23, SET_FEATURE, PORT_RESET, p, 0))
            {
                UsbDevice.fail(Magic.bytes("hub port reset"));
                return -1;
            }
            int status = 0;
            int waited = 0;
            boolean over = false;
            while (!over && waited < RESET_WAIT_MS)
            {
                Xhci.delay(10);
                waited += 10;
                status = portStatus(p);
                over = status != -1 && (status & CH_RESET) != 0 && (status & ST_RESET) == 0;
            }
            Xhci.control(0x23, CLEAR_FEATURE, C_PORT_RESET, p, 0);
            Xhci.control(0x23, CLEAR_FEATURE, C_PORT_CONNECTION, p, 0);
            if (over && (status & ST_ENABLED) != 0)
            {
                if (attempt > 1)
                {
                    Uart.write(Magic.bytes("usb: hub port "));
                    VM.printDec(p);
                    Uart.write(Magic.bytes(" enabled on reset "));
                    VM.printDec(attempt);
                    Uart.write(Magic.bytes("\n"));
                }
                return status;
            }
            Uart.write(Magic.bytes("usb: hub port "));
            VM.printDec(p);
            Uart.write(Magic.bytes(" reset "));
            VM.printDec(attempt);
            Uart.write(over ? Magic.bytes(" left it disabled, status ") : Magic.bytes(" did not finish, status "));
            VM.printHex(status & 0xFFFF_FFFFL);
            Uart.write(Magic.bytes("\n"));
            if (attempt >= RESET_TRIES)
            {
                return -1;
            }
            attempt += 1;
            Xhci.delay(200);
        }
    }

    /**
     * Reset the hub's port {@code p}, which has a device on it, and open that device. True with the stick
     * selected. On false the caller selects the hub again; the device's slot has been given back.
     */
    private static boolean openPort(int p)
    {
        int status = resetPort(p);
        if (status == -1)
        {
            return false;
        }
        Xhci.delay(20);                                     // reset recovery
        int speed = (status & ST_HIGH_SPEED) != 0 ? 3 : (status & ST_LOW_SPEED) != 0 ? 2 : 1;
        Uart.write(Magic.bytes("usb: hub port "));
        VM.printDec(p);
        Uart.write(Magic.bytes(" has a device\n"));
        if (!Xhci.child(p, speed))
        {
            Uart.write(Magic.bytes("usb: too many hubs in a row\n"));
            return false;
        }
        if (UsbDevice.open())
        {
            return true;
        }
        Xhci.release();
        return false;
    }
}
