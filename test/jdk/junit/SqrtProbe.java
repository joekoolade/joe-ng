/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2026-12-04
 */

/**
 * Math.sqrt and StrictMath.sqrt are lowered to one FSQRT instead of stock's FdLibm.Sqrt loop. That is only right if
 * every result is BIT-IDENTICAL, so this prints raw bits, never a rounded decimal: the IEEE specials (NaN, -0.0,
 * negatives, infinities), the subnormal range, perfect squares, values one ulp either side of them (where a
 * mis-rounded root shows), and a seeded sweep of random bit patterns folded into a checksum. The sweep runs often
 * enough for the optimizing tier to recompile it, so both compilers' lowerings are compared; sqrt is also used deep
 * inside an expression, with other operands live around it.
 */
public final class SqrtProbe
{
    static long fold(long h, double r)
    {
        return h * 31L + Double.doubleToRawLongBits(r);
    }

    static long sweep(long seed, int n)
    {
        long h = 17L;
        long s = seed;
        for (int i = 0; i < n; i++)
        {
            s = s * 6364136223846793005L + 1442695040888963407L;
            double x = Double.longBitsToDouble(s);
            h = fold(h, Math.sqrt(x));
            h = fold(h, StrictMath.sqrt(x));
        }
        return h;
    }

    static double mixed(double a, double b, double c, double d)
    {
        return a + Math.sqrt(b * b + c * c) * d - StrictMath.sqrt(Math.sqrt(a * a + d));
    }

    static void show(String label, double x)
    {
        System.out.println(label + " " + Long.toHexString(Double.doubleToRawLongBits(Math.sqrt(x))) + " "
                + Long.toHexString(Double.doubleToRawLongBits(StrictMath.sqrt(x))));
    }

    public static void main(String[] args)
    {
        show("NaN", Double.NaN);
        show("+0", 0.0);
        show("-0", -0.0);
        show("-1", -1.0);
        show("-min", -Double.MIN_VALUE);
        show("+inf", Double.POSITIVE_INFINITY);
        show("-inf", Double.NEGATIVE_INFINITY);
        show("min", Double.MIN_VALUE);
        show("minNormal", Double.MIN_NORMAL);
        show("subnormal", Double.longBitsToDouble(0x000F_FFFF_FFFF_FFFFL));
        show("max", Double.MAX_VALUE);
        show("2", 2.0);
        show("0.5", 0.5);
        for (int k = 1; k <= 7; k++)
        {
            double sq = (double) (k * k * 1000003L) * (k * k * 1000003L);
            show("sq" + k, sq);
            show("sq" + k + "+", Math.nextUp(sq));
            show("sq" + k + "-", Math.nextDown(sq));
        }
        long h = 0L;
        for (int round = 0; round < 40; round++)
        {
            h = h * 31L + sweep(0x5DEECE66DL + round, 2000);
        }
        System.out.println("sweep " + Long.toHexString(h));
        double m = 0.0;
        for (int i = 0; i < 50000; i++)
        {
            m += mixed(i * 0.25, 3.0 + i, 4.0 - i * 0.5, 1.0 / (i + 1));
        }
        System.out.println("mixed " + Long.toHexString(Double.doubleToRawLongBits(m)));
        float f = (float) Math.sqrt(2.0f);
        System.out.println("float " + Integer.toHexString(Float.floatToRawIntBits(f)));
    }
}
