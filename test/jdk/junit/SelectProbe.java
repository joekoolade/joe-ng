/*
 * Copyright (c) 2027 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2027-01-01
 *
 * SPDX-License-Identifier: EPL-2.0
 */

/**
 * Branches the optimizing tier turns into conditional selects, and ones it must not: every compare form (int,
 * long, reference, null, float and double with NaN on either side) choosing an int, a long, a double, a float
 * and a reference; triangles and diamonds; two values merged by one branch; an arm that loads through the
 * reference its branch tests; an arm that divides. Each case runs long enough to reach the optimizing tier and
 * folds everything into a hash the host JVM must agree with.
 *
 * <p>What it does NOT prove (negative control, 2027-01-01): letting the pass hoist loads still passes, because a
 * field load in an arm brings its own null check and so is never a single-block arm. The guarded-load cases
 * are here for the shape, not as a test of the pass's list of instructions safe to run unconditionally.
 */
public class SelectProbe
{
    int f = 7;
    double g = 2.5;

    static final double[] DV = { 0.0, -0.0, 1.0, -1.0, 1.5, Double.NaN, Double.POSITIVE_INFINITY,
                                 Double.NEGATIVE_INFINITY, 1e-300, -1e300 };
    static final float[] FV = { 0.0f, -0.0f, 1.0f, -1.0f, 1.5f, Float.NaN, Float.POSITIVE_INFINITY,
                                Float.NEGATIVE_INFINITY, 1e-30f, -1e30f };

    static long ints(int n)
    {
        long h = 0;
        int x = 12345;
        for (int i = 0; i < n; i++)
        {
            x = x * 1103515245 + 12345;
            int k = x >> 3;
            int y = i - (n >> 1);
            if (k < 0)
            {
                k += 0x7FFFFFFF;
            }
            int m = k > y ? k : y;
            int c = 0;
            if ((k & 7) <= 1)
            {
                c++;
            }
            if (k == y)
            {
                c += 2;
            }
            if (k != 0)
            {
                c ^= 5;
            }
            int lo = k;
            int hi = y;
            if (lo > hi)
            {
                int t = lo;
                lo = hi;
                hi = t;
            }
            long w = (long) k * y;
            long v = w >= 0L ? w : -w;
            if (w < 1000L)
            {
                v += 3L;
            }
            if (v != 0L)
            {
                v -= 1L;
            }
            h = h * 31 + m + c + lo * 7L + hi * 13L + v;
        }
        return h;
    }

    static long doubles(int n)
    {
        long h = 0;
        for (int i = 0; i < n; i++)
        {
            double a = DV[i % 10];
            double b = DV[(i / 10) % 10];
            float fa = FV[i % 10];
            float fb = FV[(i / 10) % 10];
            int c = 0;
            if (a < b)
            {
                c += 1;
            }
            if (a <= b)
            {
                c += 2;
            }
            if (a > b)
            {
                c += 4;
            }
            if (a >= b)
            {
                c += 8;
            }
            if (a == b)
            {
                c += 16;
            }
            if (a != b)
            {
                c += 32;
            }
            if (!(a < b))
            {
                c += 64;
            }
            if (!(a >= b))
            {
                c += 128;
            }
            if (fa < fb)
            {
                c += 256;
            }
            if (fa <= fb)
            {
                c += 512;
            }
            if (fa > fb)
            {
                c += 1024;
            }
            if (fa >= fb)
            {
                c += 2048;
            }
            if (fa == fb)
            {
                c += 4096;
            }
            if (fa != fb)
            {
                c += 8192;
            }
            double mx = a > b ? a : b;
            double mn = a < b ? a : b;
            float fm = fa >= fb ? fa : fb;
            double pick = (i & 1) == 0 ? a : b;
            float fpick = i > 100 ? fa : fb;
            double acc = a;
            if (b > 0.5)
            {
                acc = acc * 2.0 + 1.0;
            }
            h = h * 31 + c + Double.doubleToRawLongBits(mx) + Double.doubleToRawLongBits(mn) * 3
                + Float.floatToRawIntBits(fm) + Double.doubleToRawLongBits(pick) * 5
                + Float.floatToRawIntBits(fpick) * 7 + Double.doubleToRawLongBits(acc);
        }
        return h;
    }

    static long refs(int n)
    {
        long h = 0;
        SelectProbe one = new SelectProbe();
        SelectProbe two = new SelectProbe();
        two.f = 11;
        two.g = -4.0;
        String s = "s";
        String t = "tt";
        for (int i = 0; i < n; i++)
        {
            SelectProbe p = (i & 3) == 0 ? null : ((i & 4) == 0 ? one : two);
            int v = -1;
            if (p != null)
            {
                v = p.f;                                     // a load its own test guards
            }
            double d = 0.25;
            if (p != null)
            {
                d = p.g;
            }
            SelectProbe q = p == null ? one : p;
            String w = p == one ? s : t;
            int den = i % 7;
            int quo = 99;
            if (den != 0)
            {
                quo = i / den;                               // a divide its test guards
            }
            Object o = (i & 8) == 0 ? (Object) s : (Object) q;
            int isS = 0;
            if (o == s)
            {
                isS = 1;
            }
            h = h * 31 + v + q.f + w.length() + quo + isS + Double.doubleToRawLongBits(d);
        }
        return h;
    }

    public static void main(String[] args)
    {
        long a = 0;
        long b = 0;
        long c = 0;
        for (int r = 0; r < 3; r++)
        {
            a = ints(300000);
            b = doubles(300000);
            c = refs(300000);
        }
        System.out.println("ints " + Long.toHexString(a));
        System.out.println("doubles " + Long.toHexString(b));
        System.out.println("refs " + Long.toHexString(c));
        System.out.println("SelectProbe done");
    }
}
