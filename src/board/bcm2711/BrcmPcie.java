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

import board.Uart;
import magic.Address;
import magic.Magic;
import vm.VM;

/**
 * The BCM2711's PCIe host bridge, as far as the Pi 4's one device behind it needs: the VL805 USB controller,
 * soldered to the board at bus 1, device 0, function 0. Reset the bridge, open one window each way, bring the link
 * up and give the bridge its bus numbers. After {@link #init} the VL805's configuration space is at
 * {@link #deviceConfig} and its memory BAR can be placed at bus address {@link #MEM_BUS}, which the CPU reaches at
 * physical {@link #MEM_PHYS}.
 *
 * <p>The windows:
 * <ul>
 * <li>outbound (CPU to device): CPU physical 0x6_0000_0000, 64 MiB, is PCI address 0xF800_0000 -- the SoC decodes
 * that CPU range for PCIe and nothing else, so the address is not a choice;</li>
 * <li>inbound (device to RAM, for DMA): PCI address 0 is RAM address 0, for 1 GiB. Every buffer the USB driver
 * hands the controller comes from the VM's heap, all of it below 0x2A00_0000, so a bus address is the RAM
 * address. 1 GiB and not more keeps the inbound window clear of the outbound one at 0xF800_0000.</li>
 * </ul>
 *
 * <p>Source: Linux v6.6 {@code drivers/pci/controller/pcie-brcmstb.c} ({@code brcm_pcie_setup},
 * {@code brcm_pcie_start_link}, {@code brcm_pcie_set_outbound_win}, {@code brcm_pcie_map_bus}: the register
 * offsets, the order and the delays below are that driver's BCM2711 path) and {@code
 * arch/arm/boot/dts/broadcom/bcm2711.dtsi} (node {@code pcie@7d500000}: the registers at CPU 0xFD50_0000 and the
 * outbound range). Not taken from it: MSI (this driver polls), spread-spectrum clocking, link-speed limits.
 */
public final class BrcmPcie
{
    private BrcmPcie()
    {
    }

    /** The bridge's registers (inside the peripheral window, which the page map covers). */
    private static final long BASE = 0xFD50_0000L;

    /** The outbound window: where the CPU finds PCI memory, and the PCI address its first byte has. */
    /** The bridge raises a device's legacy INTA as SPI 143, level high (Linux v6.6 bcm2711.dtsi, pcie0's
     *  interrupt-map; the only pin it maps). SPI 148 is the bridge's own and its MSI controller's, unused here. */
    public static final int INTA_SPI = 143;

    public static final long MEM_PHYS = 0x6_0000_0000L;
    public static final long MEM_BUS = 0xF800_0000L;
    private static final long MEM_BYTES = 0x0400_0000L;

    private static final long RC_CFG_COMMAND = 0x0004L;
    private static final long RC_CFG_BUSES = 0x0018L;           // primary, secondary, subordinate bus numbers
    private static final long RC_CFG_MEMORY = 0x0020L;          // memory base (low 16) and limit (high 16)
    private static final long RC_CFG_VENDOR_REG1 = 0x0188L;
    private static final long RC_CFG_PRIV1_ID_VAL3 = 0x043CL;
    private static final long MISC_CTRL = 0x4008L;
    private static final long MISC_MEM_WIN0_LO = 0x400CL;
    private static final long MISC_MEM_WIN0_HI = 0x4010L;
    private static final long MISC_RC_BAR1_LO = 0x402CL;
    private static final long MISC_RC_BAR2_LO = 0x4034L;
    private static final long MISC_RC_BAR2_HI = 0x4038L;
    private static final long MISC_RC_BAR3_LO = 0x403CL;
    private static final long MISC_STATUS = 0x4068L;
    private static final long MISC_REVISION = 0x406CL;
    private static final long MISC_MEM_WIN0_BASE_LIMIT = 0x4070L;
    private static final long MISC_MEM_WIN0_BASE_HI = 0x4080L;
    private static final long MISC_MEM_WIN0_LIMIT_HI = 0x4084L;
    private static final long MISC_HARD_DEBUG = 0x4204L;
    private static final long EXT_CFG_DATA = 0x8000L;
    private static final long EXT_CFG_INDEX = 0x9000L;
    private static final long RGR1_SW_INIT_1 = 0x9210L;

    private static final int INIT_PERST = 1;                    // 1 = the device is held in reset
    private static final int INIT_BRIDGE = 1 << 1;              // 1 = the bridge is held in reset
    private static final int HARD_DEBUG_SERDES_IDDQ = 0x0800_0000;
    private static final int CTRL_RCB_64B = 0x80;
    private static final int CTRL_RCB_MPS = 0x400;
    private static final int CTRL_SCB_ACCESS = 0x1000;
    private static final int CTRL_CFG_READ_UR = 0x2000;
    private static final int CTRL_BURST_MASK = 0x0030_0000;     // 0 = 128 bytes, the BCM2711's value
    private static final int CTRL_SCB0_SIZE_MASK = 0xF800_0000;
    private static final int STATUS_PHY_UP = 0x10;
    private static final int STATUS_DL_ACTIVE = 0x20;
    private static final int STATUS_RC_MODE = 0x80;
    private static final int SIZE_1GIB = 30 - 15;               // a window size is encoded as log2(bytes) - 15
    private static final int CLASS_BRIDGE = 0x06_04_00;

    private static int r(long reg)
    {
        return Address.fromLong(BASE + reg).loadInt();
    }

    private static void w(long reg, int v)
    {
        Address.fromLong(BASE + reg).store(v);
    }

    private static void delay(int ms)
    {
        long d = Magic.readCNTPCT_EL0() + Magic.readCNTFRQ_EL0() * ms / 1000L;
        while (Magic.readCNTPCT_EL0() - d < 0L)
        {
        }
    }

    private static boolean linkUp()
    {
        int s = r(MISC_STATUS);
        return (s & STATUS_PHY_UP) != 0 && (s & STATUS_DL_ACTIVE) != 0;
    }

    /**
     * The configuration space of the device at the far end of the link (bus 1, device 0, function 0). Only after
     * {@link #init} returned true: with the link down an access here is a CPU abort.
     */
    public static long deviceConfig()
    {
        return BASE + EXT_CFG_DATA;
    }

    /** Bring the bridge and the link up. False, with a line saying which step, when it does not come up. */
    public static boolean init()
    {
        w(RGR1_SW_INIT_1, r(RGR1_SW_INIT_1) | INIT_BRIDGE | INIT_PERST);
        delay(1);
        w(RGR1_SW_INIT_1, r(RGR1_SW_INIT_1) & ~INIT_BRIDGE);
        w(MISC_HARD_DEBUG, r(MISC_HARD_DEBUG) & ~HARD_DEBUG_SERDES_IDDQ);
        delay(1);                                               // the SerDes settles

        int ctrl = r(MISC_CTRL) & ~CTRL_BURST_MASK;
        w(MISC_CTRL, ctrl | CTRL_SCB_ACCESS | CTRL_CFG_READ_UR | CTRL_RCB_MPS | CTRL_RCB_64B);

        // Inbound: PCI address 0 is RAM address 0, for 1 GiB.
        w(MISC_RC_BAR2_LO, SIZE_1GIB);
        w(MISC_RC_BAR2_HI, 0);
        w(MISC_CTRL, (r(MISC_CTRL) & ~CTRL_SCB0_SIZE_MASK) | (SIZE_1GIB << 27));

        if ((r(MISC_STATUS) & STATUS_RC_MODE) == 0)
        {
            Uart.write(Magic.bytes("usb: the PCIe bridge is not in root-complex mode\n"));
            return false;
        }
        w(MISC_RC_BAR1_LO, r(MISC_RC_BAR1_LO) & ~0x1F);         // the two other inbound windows: off
        w(MISC_RC_BAR3_LO, r(MISC_RC_BAR3_LO) & ~0x1F);
        w(RC_CFG_PRIV1_ID_VAL3, (r(RC_CFG_PRIV1_ID_VAL3) & 0xFF00_0000) | CLASS_BRIDGE);

        // Outbound: base and limit are in megabytes, 12 low bits in one register and the rest in two more.
        long baseMb = MEM_PHYS >>> 20;
        long limitMb = (MEM_PHYS + MEM_BYTES - 1L) >>> 20;
        w(MISC_MEM_WIN0_LO, (int) MEM_BUS);
        w(MISC_MEM_WIN0_HI, (int) (MEM_BUS >>> 32));
        w(MISC_MEM_WIN0_BASE_LIMIT, (int) (((limitMb & 0xFFFL) << 20) | ((baseMb & 0xFFFL) << 4)));
        w(MISC_MEM_WIN0_BASE_HI, (int) (baseMb >>> 12));
        w(MISC_MEM_WIN0_LIMIT_HI, (int) (limitMb >>> 12));
        w(RC_CFG_VENDOR_REG1, r(RC_CFG_VENDOR_REG1) & ~0xC);    // the inbound window is little-endian

        w(RGR1_SW_INIT_1, r(RGR1_SW_INIT_1) & ~INIT_PERST);
        delay(100);                                             // PCIe: 100 ms from reset release to first access
        int waited = 0;
        while (!linkUp() && waited < 500)
        {
            delay(5);
            waited += 5;
        }
        if (!linkUp())
        {
            Uart.write(Magic.bytes("usb: PCIe link down, status "));
            VM.printHex(r(MISC_STATUS) & 0xFFFF_FFFFL);
            Uart.write(Magic.bytes("\n"));
            return false;
        }
        Uart.write(Magic.bytes("usb: PCIe link up after "));
        VM.printDec(100 + waited);
        Uart.write(Magic.bytes(" ms, bridge revision "));
        VM.printHex(r(MISC_REVISION) & 0xFFFFL);
        Uart.write(Magic.bytes("\n"));

        // The bridge's own header: bus 1 is behind it, and it forwards the first megabyte of the outbound window.
        w(RC_CFG_BUSES, 0x0001_0100);
        int mb = (int) ((MEM_BUS >>> 16) & 0xFFF0L);
        w(RC_CFG_MEMORY, (mb << 16) | mb);
        w(RC_CFG_COMMAND, (r(RC_CFG_COMMAND) & 0xFFFF) | 6);    // decode memory, master the bus
        w(EXT_CFG_INDEX, 1 << 20);                              // the data window shows bus 1, device 0, function 0
        return true;
    }
}
