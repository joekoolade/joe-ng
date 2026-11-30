/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-30
 */
package vm;

import magic.Address;
import magic.ObjectReference;
import magic.Uninterruptible;

/**
 * The raw copies that can carry references -- {@code System.arraycopy}'s and an array clone's -- with NO SAFEPOINT
 * inside: a copy runs over raw addresses of its source and destination, and a minor collection in the middle of it
 * moves either array (the rest of the copy then reads or writes evacuated space) or forwards and un-logs the slots
 * copied so far (the rest then go in unlogged). Both happened: the 256 KB nursery corruption (2026-11-30) was an
 * {@code int[][]} in the mature heap whose slots named young arrays with its log bit clear. So this class has no
 * yieldpoints ({@link Uninterruptible}), and the write barrier follows the last store with nothing between --
 * what production VMs do with their array-copy stubs.
 */
final class RawCopy implements Uninterruptible
{
    private RawCopy()
    {
    }

    /**
     * Copy {@code n} bytes from {@code src}+{@code srcOff} to {@code dst}+{@code dstOff} (byte offsets from each
     * array's start), overlap-safe like {@code memmove}, a whole element of {@code es} bytes at a time where it is a
     * word or an int. {@code refs}: the elements are references -- log the destination after.
     */
    static void copy(ObjectReference src, long srcOff, ObjectReference dst, long dstOff, long n, long es, boolean refs)
    {
        Address from = src.toAddress().plus(srcOff);
        Address to = dst.toAddress().plus(dstOff);
        long step = es == 8L || es == 4L ? es : 1L;
        if (to.LE(from))
        {
            long i = 0L;
            while (i < n)
            {
                moveOne(from.plus(i), to.plus(i), step);
                i += step;
            }
        }
        else
        {
            long i = n;
            while (i > 0L)
            {
                i -= step;
                moveOne(from.plus(i), to.plus(i), step);
            }
        }
        if (refs)
        {
            WriteBarrier.log(dst.toLong());             // references stored raw: log the destination (S7-2)
        }
    }

    private static void moveOne(Address from, Address to, long step)
    {
        if (step == 8L)
        {
            to.store(from.loadLong());
        }
        else if (step == 4L)
        {
            to.store(from.loadInt());
        }
        else
        {
            to.store((byte) from.loadUnsignedByte());
        }
    }

    /** An array clone's body: {@code copy} (just allocated, {@code size} bytes) takes {@code ref}'s TIB and words,
     *  and is logged unless it is young (a large or mature copy holds raw stores of young referents). */
    static void cloneInto(ObjectReference ref, ObjectReference copy, long size)
    {
        copy.toAddress().store(ref.toAddress().loadLong());          // same TIB (raw elem size or typed array TIB)
        long i = 16L;
        while (i < size)
        {
            copy.toAddress().plus(i).store(ref.toAddress().plus(i).loadLong());
            i += 8L;
        }
        if (!Nursery.contains(copy.toLong()))
        {
            WriteBarrier.log(copy.toLong());
        }
    }
}
