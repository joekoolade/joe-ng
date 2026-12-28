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
package board.bcm2711;

import board.Board;
import board.Platform;
import board.Uart;
import board.pci.Pci;
import board.usb.UsbDevice;
import board.usb.UsbStorage;
import board.usb.Xhci;
import magic.Magic;
import vm.VM;

/**
 * The USB memory stick on the Pi 4: the VL805 xHCI controller behind the PCIe bridge ({@link BrcmPcie}).
 *
 * <p>Only a stick on a root port is seen. The VL805's four USB 3 ports are root ports; its USB 2 side reaches the
 * connectors through a hub on the board, which this driver does not speak to. So: a USB 3 stick in a blue socket.
 *
 * <p>The VL805 on later boards has no flash of its own and gets its code from the firmware: after a PCIe reset
 * the OS tells the firmware where the controller is (property tag {@link #TAG_NOTIFY_XHCI_RESET}) and the firmware
 * loads it. On boards whose VL805 has its own flash the call does nothing. Source: Linux v6.6
 * {@code drivers/reset/reset-raspberrypi.c} ({@code rpi_reset_reset}: the tag, the address encoding
 * {@code bus << 20 | device << 15 | function << 12}).
 */
public final class PiUsb
{
    private PiUsb()
    {
    }

    private static final int TAG_NOTIFY_XHCI_RESET = 0x0003_0058;
    private static final int VL805_ADDRESS = 1 << 20;           // bus 1, device 0, function 0
    private static final int CLASS_XHCI = 0x0C_03_30;

    private static int state;                                   // 0 = not tried, 1 = ready, otherwise the result

    /** Bring the stick up once: 0 when it is ready, {@link Platform#BLOCK_NO_DEVICE} or a negative step. */
    public static long init()
    {
        if (state == 0)
        {
            state = bringUp();
        }
        return state == 1 ? 0L : state;
    }

    private static int bringUp()
    {
        if (!BrcmPcie.init())
        {
            return -2;
        }
        long cfg = BrcmPcie.deviceConfig();
        int id = Pci.read(cfg, Pci.REG_ID);
        Uart.write(Magic.bytes("usb: PCIe device "));
        VM.printHex(id & 0xFFFF_FFFFL);
        Uart.write(Magic.bytes(" class "));
        VM.printHex((Pci.read(cfg, Pci.REG_CLASS) >>> 8) & 0xFF_FFFFL);
        Uart.write(Magic.bytes("\n"));
        if ((Pci.read(cfg, Pci.REG_CLASS) >>> 8) != CLASS_XHCI)
        {
            Uart.write(Magic.bytes("usb: that is not an xHCI controller\n"));
            return -3;
        }
        long size = Pci.placeBar0(cfg, BrcmPcie.MEM_BUS);
        if (size == 0L || size > 0x10_0000L)
        {
            Uart.write(Magic.bytes("usb: the controller's BAR 0 does not fit the window\n"));
            return -4;
        }
        Pci.enable(cfg);
        int[] where = new int[1];
        where[0] = VL805_ADDRESS;
        boolean told = Mailbox.tag(TAG_NOTIFY_XHCI_RESET, where);
        Uart.write(told ? Magic.bytes("usb: firmware told of the xHCI reset, answered ")
            : Magic.bytes("usb: firmware did not answer the xHCI reset notice "));
        VM.printHex(where[0] & 0xFFFF_FFFFL);
        Uart.write(Magic.bytes("\n"));
        Xhci.delay(10);
        Xhci.cached = true;                                     // RAM is cached and the VL805 reads it behind the cache
        Xhci.dmaOffset = 0L;                                    // BrcmPcie's inbound window: bus address = RAM address
        if (!Xhci.init(Board.PI_PCI_MEM))
        {
            return -5;
        }
        int pin = Pci.interruptPin(cfg);
        if (pin == 1)
        {
            Xhci.interrupts(32 + BrcmPcie.INTA_SPI);
        }
        else
        {
            Uart.write(Magic.bytes("usb: the controller's interrupt pin is not INTA; polling\n"));
        }
        if (!UsbDevice.findStorage(5000))
        {
            return (int) Platform.BLOCK_NO_DEVICE;
        }
        if (UsbStorage.init() != 0)
        {
            return -7;
        }
        Xhci.report();
        return 1;
    }
}
