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
package board.virt;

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
 * The USB memory stick on QEMU {@code virt}: {@code -M virt,highmem-ecam=off -device qemu-xhci -device
 * usb-storage,drive=...}. QEMU started with {@code -kernel} runs no firmware, so nothing has given the controller's
 * BAR an address: this finds the controller on PCI bus 0, places its registers at the start of the machine's 32-bit
 * PCI memory window, and hands it to {@link Xhci}.
 *
 * <p>Source: QEMU {@code hw/arm/virt.c} (the memory map: {@code VIRT_PCIE_MMIO} at 0x1000_0000,
 * {@code VIRT_PCIE_ECAM} at 0x3F00_0000) and {@code docs/system/arm/virt.rst} ({@code highmem-ecam}).
 */
public final class VirtUsb
{
    private VirtUsb()
    {
    }

    private static final int CLASS_XHCI = 0x0C_03_30;   // serial bus, USB, xHCI

    private static int state;                           // 0 = not tried, 1 = ready, otherwise the failed result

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
        Pci.useEcam(Board.VIRT_PCI_ECAM);
        long cfg = Pci.findClass(0, CLASS_XHCI);
        if (cfg == 0L)
        {
            Uart.write(Magic.bytes("usb: no xHCI controller on PCI bus 0 (-device qemu-xhci)\n"));
            return (int) Platform.BLOCK_NO_DEVICE;
        }
        long size = Pci.placeBar0(cfg, Board.VIRT_PCI_MEM_PHYS);
        if (size == 0L || size > 0x20_0000L)
        {
            Uart.write(Magic.bytes("usb: the controller's BAR 0 does not fit the mapped block\n"));
            return -2;
        }
        Pci.enable(cfg);
        Uart.write(Magic.bytes("usb: xhci "));
        VM.printHex(Pci.read(cfg, Pci.REG_ID) & 0xFFFF_FFFFL);
        Uart.write(Magic.bytes(" registers "));
        VM.printDec((int) (size >>> 10));
        Uart.write(Magic.bytes(" KiB at "));
        VM.printHex(Board.VIRT_PCI_MEM_PHYS);
        Uart.write(Magic.bytes("\n"));
        if (!Xhci.init(Board.VIRT_PCI_MEM))
        {
            return -3;
        }
        int pin = Pci.interruptPin(cfg);
        if (pin != 0)
        {
            // QEMU's generic PCIe host wires INTA..INTD to SPI 3..6, rotated by the device number (hw/arm/virt.c
            // VIRT_PCIE, hw/pci-host/gpex.c).
            int device = (int) ((cfg - Board.VIRT_PCI_ECAM) >>> 15) & 31;
            Xhci.interrupts(32 + Board.VIRT_PCI_SPI + ((device + pin - 1) & 3));
        }
        if (!UsbDevice.findStorage(2000))
        {
            return (int) Platform.BLOCK_NO_DEVICE;
        }
        if (UsbStorage.init() != 0)
        {
            return -5;
        }
        Xhci.report();
        return 1;
    }
}
