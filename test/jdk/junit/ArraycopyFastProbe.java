/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-06
 */

/**
 * System.arraycopy's fast path (vm.RawCopy.primFast) copies same-type primitive arrays in one frame, by words, ints
 * or bytes as the addresses allow, forward or backward as the overlap requires. Every primitive width, every source
 * and destination offset 0..9 and length 0..40, within one array (overlapping either way) and between two -- each
 * compared with an element-by-element reference; then the cases it must leave to the general path (null, out of
 * bounds, mismatched types) with stock's exception classes. Every count must equal the host's.
 */
public final class ArraycopyFastProbe
{
    static int bad;
    static long checks;

    static void expect(boolean ok)
    {
        checks += 1;
        if (!ok)
        {
            bad += 1;
        }
    }

    static void bytes()
    {
        for (int sp = 0; sp < 10; sp++)
        {
            for (int dp = 0; dp < 10; dp++)
            {
                for (int len = 0; len <= 40; len++)
                {
                    byte[] a = new byte[64];
                    byte[] ref = new byte[64];
                    for (int i = 0; i < 64; i++)
                    {
                        a[i] = (byte) (i * 7 + 3);
                        ref[i] = a[i];
                    }
                    byte[] tmp = new byte[len];
                    for (int i = 0; i < len; i++)
                    {
                        tmp[i] = ref[sp + i];
                    }
                    for (int i = 0; i < len; i++)
                    {
                        ref[dp + i] = tmp[i];
                    }
                    System.arraycopy(a, sp, a, dp, len);       // the same array: overlapping either way
                    boolean same = true;
                    for (int i = 0; i < 64; i++)
                    {
                        same &= a[i] == ref[i];
                    }
                    expect(same);
                    byte[] b = new byte[64];
                    System.arraycopy(ref, sp, b, dp, len);     // two arrays
                    boolean two = true;
                    for (int i = 0; i < 64; i++)
                    {
                        two &= b[i] == (i >= dp && i < dp + len ? ref[sp + i - dp] : 0);
                    }
                    expect(two);
                }
            }
        }
    }

    static void chars()
    {
        for (int sp = 0; sp < 10; sp++)
        {
            for (int dp = 0; dp < 10; dp++)
            {
                for (int len = 0; len <= 20; len++)
                {
                    char[] a = new char[40];
                    char[] ref = new char[40];
                    for (int i = 0; i < 40; i++)
                    {
                        a[i] = (char) (0x4100 + i * 13);
                        ref[i] = a[i];
                    }
                    char[] tmp = new char[len];
                    for (int i = 0; i < len; i++)
                    {
                        tmp[i] = ref[sp + i];
                    }
                    for (int i = 0; i < len; i++)
                    {
                        ref[dp + i] = tmp[i];
                    }
                    System.arraycopy(a, sp, a, dp, len);
                    boolean same = true;
                    for (int i = 0; i < 40; i++)
                    {
                        same &= a[i] == ref[i];
                    }
                    expect(same);
                }
            }
        }
    }

    static void ints()
    {
        for (int sp = 0; sp < 10; sp++)
        {
            for (int dp = 0; dp < 10; dp++)
            {
                for (int len = 0; len <= 20; len++)
                {
                    int[] a = new int[40];
                    int[] ref = new int[40];
                    for (int i = 0; i < 40; i++)
                    {
                        a[i] = i * 0x01010101 + 5;
                        ref[i] = a[i];
                    }
                    int[] tmp = new int[len];
                    for (int i = 0; i < len; i++)
                    {
                        tmp[i] = ref[sp + i];
                    }
                    for (int i = 0; i < len; i++)
                    {
                        ref[dp + i] = tmp[i];
                    }
                    System.arraycopy(a, sp, a, dp, len);
                    boolean same = true;
                    for (int i = 0; i < 40; i++)
                    {
                        same &= a[i] == ref[i];
                    }
                    expect(same);
                    long[] la = new long[40];
                    long[] lb = new long[40];
                    double[] da = new double[40];
                    double[] db = new double[40];
                    short[] sa = new short[40];
                    short[] sb = new short[40];
                    for (int i = 0; i < 40; i++)
                    {
                        la[i] = (long) i * 0x0102030405060708L;
                        da[i] = i * 1.5;
                        sa[i] = (short) (i * 77);
                    }
                    System.arraycopy(la, sp, lb, dp, len);
                    System.arraycopy(da, sp, db, dp, len);
                    System.arraycopy(sa, sp, sb, dp, len);
                    boolean wide = true;
                    for (int i = 0; i < 40; i++)
                    {
                        boolean in = i >= dp && i < dp + len;
                        wide &= lb[i] == (in ? la[sp + i - dp] : 0L);
                        wide &= db[i] == (in ? da[sp + i - dp] : 0.0);
                        wide &= sb[i] == (in ? sa[sp + i - dp] : (short) 0);
                    }
                    expect(wide);
                }
            }
        }
    }

    static String thrown(Object src, int sp, Object dst, int dp, int len)
    {
        try
        {
            System.arraycopy(src, sp, dst, dp, len);
            return "ok";
        }
        catch (RuntimeException e)
        {
            return e.getClass().getSimpleName();
        }
    }

    public static void main(String[] args)
    {
        for (int r = 0; r < 3; r++)
        {
            bytes();
            chars();
            ints();
        }
        System.out.println("checks " + checks + " bad " + bad);
        byte[] b = new byte[8];
        int[] i = new int[8];
        System.out.println(thrown(null, 0, b, 0, 1) + " " + thrown(b, 0, null, 0, 1) + " " + thrown(b, 4, b, 0, 5)
                           + " " + thrown(b, 0, b, 4, 5) + " " + thrown(b, -1, b, 0, 1) + " " + thrown(b, 0, b, 0, -1)
                           + " " + thrown(b, 0, i, 0, 1) + " " + thrown(i, 0, i, 7, 2) + " " + thrown(b, 8, b, 0, 0)
                           + " " + thrown(b, 9, b, 0, 0));
    }
}
