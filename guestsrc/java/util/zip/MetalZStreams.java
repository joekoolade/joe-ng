/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-10-18
 */
package java.util.zip;

import jdk.internal.misc.Unsafe;

/** The raw-memory copies the direct-buffer zip natives need. */
final class MetalZStreams
{
    private MetalZStreams()
    {
    }

    /** {@code len} bytes at a direct buffer's {@code address}, as an array. */
    static byte[] fromAddress(long address, int len)
    {
        Unsafe u = Unsafe.getUnsafe();
        byte[] b = new byte[len];
        int i = 0;
        while (i < len)
        {
            b[i] = u.getByte(address + i);
            i += 1;
        }
        return b;
    }

    /** The first {@code len} bytes of {@code b} to a direct buffer's {@code address}. */
    static void toAddress(byte[] b, int len, long address)
    {
        Unsafe u = Unsafe.getUnsafe();
        int i = 0;
        while (i < len)
        {
            u.putByte(address + i, b[i]);
            i += 1;
        }
    }
}
