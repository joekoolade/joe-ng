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
import objectmodel.ObjectModel;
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

    static long logArraycopy;          // 2026-12-10 census: reference copies that logged the destination whole
    static long logArraycopySlots;     // ... the slots they copied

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
            logArraycopy = logArraycopy + 1L;
            logArraycopySlots = logArraycopySlots + (n >> 3);
        }
    }

    /**
     * {@code System.arraycopy}'s common case in one frame, with no call: both arrays non-null with the SAME typed TIB,
     * that TIB's Type a primitive array Type (the tag, no element Type, none of the data/code/reference flags), and
     * both ranges inside their arrays. Copies and answers true; anything else answers false and leaves every check,
     * message and reference copy to {@link ArrayCopy#arraycopy}. Here, not in the native, because the copy runs over
     * raw addresses and must have no safepoint (this class is {@link Uninterruptible}).
     *
     * <p>MEASURED why (AWFY Json on virt, 2026-12-06): after #710 the Json core spent ~44% in the arraycopy chain
     * (VMNatives.arraycopy, ArrayCopy.arraycopy, copySameType, checkBounds, typeOf, isArrayType, RawCopy.copy, a
     * moveOne call per element) -- mostly one-byte copies from {@code String.substring} -> {@code Arrays.copyOfRange}.
     * HotSpot intrinsifies the same case.
     */
    static boolean primFast(long src, int srcPos, long dst, int dstPos, int len)
    {
        if (src == 0L || dst == 0L || (srcPos | dstPos | len) < 0)
        {
            return false;
        }
        long tib = Address.fromLong(src).loadLong();
        if (tib <= (long) ObjectModel.MAX_RAW_ARRAY_TIB || Address.fromLong(dst).loadLong() != tib)
        {
            return false;
        }
        Address type = Address.fromLong(tib).loadAddress();
        long w = type.loadLong();
        if ((w & 0xFFFF_FFFF_FFFF_0000L) != ObjectModel.ARRAY_TYPE_TAG
                || type.plus(ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET).loadLong() != 0L)
        {
            return false;                               // not an array Type, a flagged one, or a reference element
        }
        long es = w & 0xFFFFL;
        long sl = Address.fromLong(src).plus(ObjectModel.ARRAY_LENGTH_OFFSET).loadLong();
        long dl = Address.fromLong(dst).plus(ObjectModel.ARRAY_LENGTH_OFFSET).loadLong();
        if ((long) srcPos + (long) len > sl || (long) dstPos + (long) len > dl)
        {
            return false;                               // out of bounds: ArrayCopy throws with stock's message
        }
        long n = (long) len * es;
        long from = src + (long) ObjectModel.ARRAY_BASE_OFFSET + (long) srcPos * es;
        long to = dst + (long) ObjectModel.ARRAY_BASE_OFFSET + (long) dstPos * es;
        boolean forward = to <= from || to >= from + n;
        long align = from | to | n;
        if ((align & 7L) == 0L)
        {
            copyWords(from, to, n, forward);
        }
        else if ((align & 3L) == 0L && es <= 4L)
        {
            copyInts(from, to, n, forward);
        }
        else if (es == 1L)
        {
            copyBytes(from, to, n, forward);
        }
        else
        {
            return false;                               // no unit as wide as the element: no torn element here
        }
        return true;
    }

    /** {@code n} bytes, all three of {@code from}, {@code to}, {@code n} multiples of 4, an int at a time. */
    private static void copyInts(long from, long to, long n, boolean forward)
    {
        if (forward)
        {
            long i = 0L;
            while (i < n)
            {
                Address.fromLong(to + i).store(Address.fromLong(from + i).loadInt());
                i += 4L;
            }
            return;
        }
        long i = n;
        while (i > 0L)
        {
            i -= 4L;
            Address.fromLong(to + i).store(Address.fromLong(from + i).loadInt());
        }
    }

    /** {@code n} bytes, all three of {@code from}, {@code to}, {@code n} multiples of 8, a word at a time. */
    private static void copyWords(long from, long to, long n, boolean forward)
    {
        if (forward)
        {
            long i = 0L;
            while (i < n)
            {
                Address.fromLong(to + i).store(Address.fromLong(from + i).loadLong());
                i += 8L;
            }
            return;
        }
        long i = n;
        while (i > 0L)
        {
            i -= 8L;
            Address.fromLong(to + i).store(Address.fromLong(from + i).loadLong());
        }
    }

    /** {@code n} bytes of a {@code byte[]}/{@code boolean[]}, a byte at a time. */
    private static void copyBytes(long from, long to, long n, boolean forward)
    {
        if (forward)
        {
            long i = 0L;
            while (i < n)
            {
                Address.fromLong(to + i).store((byte) Address.fromLong(from + i).loadUnsignedByte());
                i += 1L;
            }
            return;
        }
        long i = n;
        while (i > 0L)
        {
            i -= 1L;
            Address.fromLong(to + i).store((byte) Address.fromLong(from + i).loadUnsignedByte());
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
