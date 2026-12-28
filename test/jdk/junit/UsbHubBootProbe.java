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

/**
 * {@link UsbBootProbe} with a hub between the controller and the memory stick: the harness boots this one with
 * {@code -device usb-hub} and the stick on the hub's port 2 (the {@code usbhub} flag in probes.txt). What it prints
 * is the same; what differs is the driver's path to the stick (a hub slot, a route string, a full-speed stick).
 */
public final class UsbHubBootProbe
{
    private UsbHubBootProbe()
    {
    }

    public static void main(String[] args) throws Exception
    {
        UsbBootProbe.main(args);
    }
}
