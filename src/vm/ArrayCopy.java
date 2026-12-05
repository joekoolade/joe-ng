/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2026-10-22
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package vm;

import magic.Address;
import magic.DataReference;
import magic.Magic;
import magic.ObjectReference;
import objectmodel.ObjectModel;

/**
 * {@code java/lang/System.arraycopy}: the checks, the messages and the copy, in HotSpot's order
 * ({@code JVM_ArrayCopy}, then {@code TypeArrayKlass}/{@code ObjArrayKlass::copy_array} in the JDK 26 tree).
 *
 * <p>The native used to copy {@code len * elemSize(src)} bytes and check nothing: a null array read address 0, a
 * String was copied as if it were an array, {@code int[]} into {@code Object[]} stored int bits as references,
 * and a negative or overlong range wrote outside the destination. Every one was silent.
 *
 * <ul>
 * <li>A null array is a {@code NullPointerException} with no message.</li>
 * <li>A source that is not an array, then a destination that is not one or is the other KIND (primitive versus
 * reference), or a primitive destination of another element type, is an {@code ArrayStoreException} before
 * anything is copied.</li>
 * <li>A negative position or length, then a range past either end, is an
 * {@code ArrayIndexOutOfBoundsException}, also before anything is copied.</li>
 * <li>Reference arrays whose source element type is not a subtype of the destination's are checked ELEMENT BY
 * ELEMENT: the elements before the first unassignable one ARE copied, then it throws -- so a {@code String[]} of
 * nulls copies into an {@code Integer[]} without complaint, as on stock.</li>
 * </ul>
 *
 * <p>A RAW array (its TIB slot holds only the element size, no Type) cannot be named or kind-checked, so only
 * its bounds are checked, and a raw array is refused only against an array of another element SIZE.
 *
 * <p>The arrays are {@link ObjectReference}s and the element ranges {@link Address}es; a Type stays the Loader's
 * {@code long} id. The native's {@code long} arguments become references once, in {@code VMNatives.arraycopy}.
 */
final class ArrayCopy
{
    private ArrayCopy()
    {
    }

    private static final int NOT_ARRAY = 0;
    private static final int PRIM = 1;
    private static final int REF = 2;
    private static final int RAW = 3;

    /** What {@code arr} is: not an array, a primitive array, a reference array, or a raw (untyped) array. */
    private static int kindOf(ObjectReference arr)
    {
        DataReference tib = arr.toAddress().plus(ObjectModel.TIB_OFFSET).loadDataReference();
        if (tib.toLong() > 0L && tib.toLong() <= ObjectModel.MAX_RAW_ARRAY_TIB)
        {
            return RAW;
        }
        if (tib.isZero())
        {
            return NOT_ARRAY;
        }
        DataReference type = tib.loadDataReference();
        if (!ArrayTypes.isArrayType(type.toAddress()))
        {
            return NOT_ARRAY;
        }
        if (type.plus(ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET).loadLong() != 0L)
        {
            return REF;
        }
        return Primitives.primArrayElemChar(type.toAddress()) != 0 ? PRIM : REF;   // no element and no primitive: unresolved ref
    }

    private static Address typeOf(ObjectReference obj)
    {
        DataReference tib = obj.toAddress().plus(ObjectModel.TIB_OFFSET).loadDataReference();
        return tib.toLong() > ObjectModel.MAX_RAW_ARRAY_TIB ? tib.loadAddress() : Address.zero();
    }

    /** A reference array's element Type, or 0 if it is raw or the element never resolved. */
    private static Address elemTypeOf(ObjectReference arr)
    {
        Address type = typeOf(arr);
        return type.isZero() ? Address.zero() : type.plus(ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET).loadAddress();
    }

    private static int lengthOf(ObjectReference arr)
    {
        return (int) arr.toAddress().plus(ObjectModel.ARRAY_LENGTH_OFFSET).loadLong();
    }

    /** The name HotSpot prints for an array's element in a bounds message: "int", or "object array". */
    private static byte[] kindName(ObjectReference arr, int kind)
    {
        if (kind == PRIM)
        {
            return Primitives.primName(Primitives.primArrayElemChar(typeOf(arr)));
        }
        return Magic.bytes("object array");
    }

    static void arraycopy(ObjectReference src, int srcPos, ObjectReference dst, int dstPos, int len)
    {
        if (src.isNull() || dst.isNull())
        {
            throw (NullPointerException) Magic.fromAddr(RuntimeEntrypoints.newExcWithMessage(
                    Magic.bytes("java/lang/NullPointerException"), null));
        }
        Address st = typeOf(src);
        if (!st.isZero() && st.EQ(typeOf(dst)) && ArrayTypes.isArrayType(st))
        {
            copySameType(src, srcPos, dst, dstPos, len, st);
            return;
        }
        int sk = kindOf(src);
        int dk = kindOf(dst);
        checkKinds(src, sk, dst, dk);
        checkBounds(src, sk, srcPos, dst, dk, dstPos, len);
        if (len == 0)
        {
            return;
        }
        long es = VMNatives.elemSize(src);
        boolean refs = dk != PRIM && es == 8L;
        long srcOff = (long) ObjectModel.ARRAY_BASE_OFFSET + (long) srcPos * es;
        long dstOff = (long) ObjectModel.ARRAY_BASE_OFFSET + (long) dstPos * es;
        if (sk == REF && dk == REF && src.NE(dst))
        {
            Address bound = elemTypeOf(dst);
            Address stype = elemTypeOf(src);
            if (!bound.isZero() && !stype.isZero() && VM.typesAssignable(stype, bound) == 0)
            {
                // JLS: the elements before the first that does not fit are copied, then ArrayStoreException
                int ok = firstMisfit(src, srcPos, len, bound);
                RawCopy.copy(src, srcOff, dst, dstOff, (long) ok * 8L, 8L, true);
                if (ok < len)
                {
                    throwMisfit(stype, bound);
                }
                return;
            }
        }
        // the copy itself has no safepoint, and logs a reference destination after it (RawCopy)
        RawCopy.copy(src, srcOff, dst, dstOff, (long) len * es, es, refs);
    }

    /**
     * Both arrays have the one array Type {@code type} -- the common case ({@code byte[]} to {@code byte[]} in every
     * String and StringBuilder copy). The kinds cannot mismatch and every element already fits, so only the bounds
     * remain. MEASURED (AWFY Json, qprof on QEMU, 2026-12-04): the general path's four element-type scans
     * ({@code kindOf} twice, then {@code checkKinds}' two {@code primArrayElemChar}, each a walk over the per-atype
     * TIB cache) were ~12% of the benchmark's non-idle time. The kind comes from the Type here: a reference element
     * slot means REF; otherwise an element size other than 8 can only be primitive; only an 8-byte element with no
     * element Type (long[]/double[], or a reference array whose element never resolved) still asks {@link #kindOf}.
     */
    private static void copySameType(ObjectReference src, int srcPos, ObjectReference dst, int dstPos, int len,
            Address type)
    {
        long es = type.loadLong() & 0xFFFFL;                // Type[0] = tag|elemSize, as VMNatives.elemSize
        int k = PRIM;
        if (type.plus(ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET).loadLong() != 0L)
        {
            k = REF;
        }
        else if (es == 8L)
        {
            k = kindOf(src);
        }
        checkBounds(src, k, srcPos, dst, k, dstPos, len);
        if (len == 0)
        {
            return;
        }
        long srcOff = (long) ObjectModel.ARRAY_BASE_OFFSET + (long) srcPos * es;
        long dstOff = (long) ObjectModel.ARRAY_BASE_OFFSET + (long) dstPos * es;
        RawCopy.copy(src, srcOff, dst, dstOff, (long) len * es, es, k != PRIM);
    }

    /** The ArrayStoreException checks that need no element: what each side IS. */
    private static void checkKinds(ObjectReference src, int sk, ObjectReference dst, int dk)
    {
        if (sk == NOT_ARRAY)
        {
            throwAse(cat(Magic.bytes("arraycopy: source type "), Loader.typeNameBytes(typeOf(src)),
                    Magic.bytes(" is not an array")));
        }
        if (dk == NOT_ARRAY)
        {
            throwAse(cat(Magic.bytes("arraycopy: destination type "), Loader.typeNameBytes(typeOf(dst)),
                    Magic.bytes(" is not an array")));
        }
        if (sk == RAW || dk == RAW)
        {
            if (VMNatives.elemSize(src) != VMNatives.elemSize(dst))
            {
                throwAse(Magic.bytes("arraycopy: type mismatch"));
            }
            return;
        }
        if (sk == PRIM && dk == REF)
        {
            throwAse(cat(Magic.bytes("arraycopy: type mismatch: can not copy "), kindName(src, sk),
                    Magic.bytes("[] into object array[]")));
        }
        if (sk == REF && dk == PRIM)
        {
            throwAse(cat(Magic.bytes("arraycopy: type mismatch: can not copy object array[] into "),
                    kindName(dst, dk), Magic.bytes("[]")));
        }
        if (sk == PRIM && Primitives.primArrayElemChar(typeOf(src)) != Primitives.primArrayElemChar(typeOf(dst)))
        {
            throwAse(cat(cat(Magic.bytes("arraycopy: type mismatch: can not copy "), kindName(src, sk),
                    Magic.bytes("[] into ")), kindName(dst, dk), Magic.bytes("[]")));
        }
    }

    /** Negative positions and length, then the unsigned end of each range against its array's length. */
    private static void checkBounds(ObjectReference src, int sk, int srcPos, ObjectReference dst, int dk, int dstPos,
            int len)
    {
        int sl = lengthOf(src);
        int dl = lengthOf(dst);
        if (srcPos < 0)
        {
            throwAioobe(cat(Magic.bytes("arraycopy: source index "), dec(srcPos), outOf(src, sk, sl)));
        }
        if (dstPos < 0)
        {
            throwAioobe(cat(Magic.bytes("arraycopy: destination index "), dec(dstPos), outOf(dst, dk, dl)));
        }
        if (len < 0)
        {
            throwAioobe(cat(Magic.bytes("arraycopy: length "), dec(len), Magic.bytes(" is negative")));
        }
        long srcEnd = (long) srcPos + (long) len;          // both non-negative now, so no unsigned wrap
        long dstEnd = (long) dstPos + (long) len;
        if (srcEnd > (long) sl)
        {
            throwAioobe(cat(Magic.bytes("arraycopy: last source index "), decLong(srcEnd), outOf(src, sk, sl)));
        }
        if (dstEnd > (long) dl)
        {
            throwAioobe(cat(Magic.bytes("arraycopy: last destination index "), decLong(dstEnd), outOf(dst, dk, dl)));
        }
    }

    /** " out of bounds for int[2]". */
    private static byte[] outOf(ObjectReference arr, int kind, int length)
    {
        return cat(cat(Magic.bytes(" out of bounds for "), kindName(arr, kind), Magic.bytes("[")), dec(length),
                Magic.bytes("]"));
    }

    /**
     * The element-by-element copy between reference arrays of unrelated element types: each non-null element must
     * be an instance of the destination's element type, and the ones before the first that is not stay copied.
     */
    /**
     * How many of {@code src}'s {@code len} elements from {@code srcPos} fit an array of {@code bound} before the first
     * that does not. Reads through {@code src} each time -- never a raw address held across this loop's yieldpoint,
     * where a minor collection can move the array.
     */
    private static int firstMisfit(ObjectReference src, int srcPos, int len, Address bound)
    {
        int i = 0;
        while (i < len)
        {
            ObjectReference v = src.toAddress().plus((long) ObjectModel.ARRAY_BASE_OFFSET + (long) (srcPos + i) * 8L)
                    .loadObjectReference();
            if (!v.isNull() && VM.instanceOf(v, bound) == 0)
            {
                return i;
            }
            i += 1;
        }
        return len;
    }

    private static void throwMisfit(Address stype, Address bound)
    {
        byte[] s = Loader.typeNameBytes(stype);
        byte[] b = Loader.typeNameBytes(bound);
        if (VM.typesAssignable(bound, stype) == 0)
        {
            throwAse(cat(cat(Magic.bytes("arraycopy: type mismatch: can not copy "), s,
                    Magic.bytes("[] into ")), b, Magic.bytes("[]")));
        }
        throwAse(cat(cat(Magic.bytes("arraycopy: element type mismatch: can not cast one of the elements of "),
                s, Magic.bytes("[] to the type of the destination array, ")), b, new byte[0]));
    }

    private static void throwAse(byte[] msg)
    {
        throw (ArrayStoreException) Magic.fromAddr(RuntimeEntrypoints.newExcWithMessage(
                Magic.bytes("java/lang/ArrayStoreException"), msg));
    }

    private static void throwAioobe(byte[] msg)
    {
        throw (ArrayIndexOutOfBoundsException) Magic.fromAddr(RuntimeEntrypoints.newExcWithMessage(
                Magic.bytes("java/lang/ArrayIndexOutOfBoundsException"), msg));
    }

    private static byte[] cat(byte[] a, byte[] b, byte[] c)
    {
        byte[] out = new byte[a.length + b.length + c.length];
        int p = 0;
        int k = 0;
        while (k < a.length)
        {
            out[p] = a[k];
            p += 1;
            k += 1;
        }
        k = 0;
        while (k < b.length)
        {
            out[p] = b[k];
            p += 1;
            k += 1;
        }
        k = 0;
        while (k < c.length)
        {
            out[p] = c[k];
            p += 1;
            k += 1;
        }
        return out;
    }

    private static byte[] dec(int v)
    {
        return decLong(v);
    }

    /** {@code v} in decimal; long math, so -MIN_VALUE of an int fits. */
    private static byte[] decLong(long v)
    {
        byte[] tmp = new byte[21];
        int n = 0;
        long m = v < 0L ? -v : v;
        do
        {
            tmp[n] = (byte) (0x30 + (int) (m % 10L));
            n += 1;
            m = m / 10L;
        }
        while (m > 0L);
        int sign = v < 0L ? 1 : 0;
        byte[] out = new byte[n + sign];
        if (sign == 1)
        {
            out[0] = 0x2D;
        }
        int k = 0;
        while (k < n)
        {
            out[sign + k] = tmp[n - 1 - k];
            k += 1;
        }
        return out;
    }
}
