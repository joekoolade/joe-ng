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

import magic.Address;
import magic.ObjectReference;
import objectmodel.ObjectModel;

/**
 * Copies between the storage driver's fixed buffer and the caller's memory. A Java array can move at a collection,
 * so its address is taken and used here with no yieldpoint in between ({@link magic.Uninterruptible}): the transfer
 * itself, which can be preempted, never holds an array address.
 *
 * <p>Lengths are whole sectors and offsets are multiples of 4 ({@code MetalBlock.check}), so the copy moves 32-bit
 * words.
 */
public final class UsbCopy implements magic.Uninterruptible
{
    private UsbCopy()
    {
    }

    static void raw(long from, long to, int bytes)
    {
        int i = 0;
        while (i < bytes)
        {
            Address.fromLong(to + i).store(Address.fromLong(from + i).loadInt());
            i += 4;
        }
    }

    static void toArray(long from, ObjectReference arr, long off, int bytes)
    {
        raw(from, arr.toLong() + ObjectModel.ARRAY_BASE_OFFSET + off, bytes);
    }

    static void fromArray(ObjectReference arr, long off, long to, int bytes)
    {
        raw(arr.toLong() + ObjectModel.ARRAY_BASE_OFFSET + off, to, bytes);
    }
}
