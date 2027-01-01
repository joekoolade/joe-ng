/**
 * Floats and doubles in floating-point registers (the optimizing tier, {@code compiler.opt.FpLegal}): every place a
 * value crosses between a floating-point register and anything else. Each case runs hot enough to be recompiled
 * and prints exact bits, so the host JVM's output is the expected one.
 *
 * <p>The cases: every conversion with its edge values, NaN through all four compare forms, values kept across a
 * call and round a polled loop, more doubles live at once than there are registers, mixed arguments past the
 * eighth, a handler reading a double local, fields, statics and arrays, and eight threads computing at once --
 * more than the cores, so a task is switched out with live values in its registers (the context switch saves
 * d0..d31 since this change; it saved none before).
 */
public class FpRegProbe
{
    static double sd = 1.5;
    static float sf = 2.5f;
    double fd = 3.25;
    float ff = 4.75f;

    static long bits(double d)
    {
        return Double.doubleToRawLongBits(d);
    }

    static int bits(float f)
    {
        return Float.floatToRawIntBits(f);
    }

    static final double[] DV = { 0.0, -0.0, 1.0, -1.5, 3.9999, -3.9999, 2147483647.0, 2147483648.0, -2147483649.0,
                                 9.3e18, -9.3e18, 1e300, -1e300, Double.NaN, Double.POSITIVE_INFINITY,
                                 Double.NEGATIVE_INFINITY, Double.MIN_VALUE, 16777217.0, 0.1 };
    static final float[] FV = { 0.0f, -0.0f, 1.0f, -1.5f, 3.99f, -3.99f, 2.14748365e9f, -2.14748365e9f, 9.3e18f, -9.3e18f,
                                3e38f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.MIN_VALUE, 0.1f };
    static final int[] IV = { 0, 1, -1, 16777217, Integer.MAX_VALUE, Integer.MIN_VALUE, 123456789 };
    static final long[] LV = { 0L, 1L, -1L, 9007199254740993L, Long.MAX_VALUE, Long.MIN_VALUE, 1234567890123456789L };

    static long conversions()
    {
        long h = 0;
        for (int i = 0; i < DV.length; i++)
        {
            double d = DV[i];
            h = h * 31 + (int) d;
            h = h * 31 + (long) d;
            h = h * 31 + bits((float) d);
            h = h * 31 + bits(-d);
        }
        for (int i = 0; i < FV.length; i++)
        {
            float f = FV[i];
            h = h * 31 + (int) f;
            h = h * 31 + (long) f;
            h = h * 31 + bits((double) f);
            h = h * 31 + bits(-f);
        }
        for (int i = 0; i < IV.length; i++)
        {
            h = h * 31 + bits((double) IV[i]);
            h = h * 31 + bits((float) IV[i]);
        }
        for (int i = 0; i < LV.length; i++)
        {
            h = h * 31 + bits((double) LV[i]);
            h = h * 31 + bits((float) LV[i]);
        }
        return h;
    }

    static long compares()
    {
        long h = 0;
        for (int i = 0; i < DV.length; i++)
        {
            for (int j = 0; j < DV.length; j++)
            {
                double a = DV[i];
                double b = DV[j];
                int m = (a < b ? 1 : 0) | (a <= b ? 2 : 0) | (a > b ? 4 : 0) | (a >= b ? 8 : 0) | (a == b ? 16 : 0)
                        | (a != b ? 32 : 0);
                h = h * 67 + m;
            }
        }
        for (int i = 0; i < FV.length; i++)
        {
            for (int j = 0; j < FV.length; j++)
            {
                float a = FV[i];
                float b = FV[j];
                int m = (a < b ? 1 : 0) | (a <= b ? 2 : 0) | (a > b ? 4 : 0) | (a >= b ? 8 : 0) | (a == b ? 16 : 0)
                        | (a != b ? 32 : 0);
                h = h * 67 + m;
            }
        }
        return h;
    }

    static long arithmetic()
    {
        long h = 0;
        for (int i = 0; i < DV.length; i++)
        {
            for (int j = 0; j < DV.length; j++)
            {
                double a = DV[i];
                double b = DV[j];
                h = h * 31 + bits(a + b);
                h = h * 31 + bits(a - b);
                h = h * 31 + bits(a * b);
                h = h * 31 + (Double.isNaN(a / b) ? 7 : bits(a / b));
                h = h * 31 + (Double.isNaN(a % b) ? 7 : bits(a % b));
                h = h * 31 + (Double.isNaN(Math.sqrt(a)) ? 7 : bits(Math.sqrt(a)));
            }
        }
        for (int i = 0; i < FV.length; i++)
        {
            for (int j = 0; j < FV.length; j++)
            {
                float a = FV[i];
                float b = FV[j];
                h = h * 31 + bits(a + b);
                h = h * 31 + bits(a - b);
                h = h * 31 + bits(a * b);
                h = h * 31 + (Float.isNaN(a / b) ? 7 : bits(a / b));
                h = h * 31 + (Float.isNaN(a % b) ? 7 : bits(a % b));
            }
        }
        return h;
    }

    static int calls;

    static double bump(double x)
    {
        calls++;
        return x * 0.5 + 1.0;
    }

    /** Values live across a call, and round a loop with a yieldpoint. */
    static double acrossCalls(int n)
    {
        double a = 1.0;
        double b = 2.0;
        float c = 3.0f;
        for (int i = 0; i < n; i++)
        {
            double t = bump(a);
            a = t + b * 1e-9;
            b = b + c * 1e-6;
            c = c * 0.999999f + (float) t * 1e-7f;
        }
        return a + b + c;
    }

    /** Thirty doubles live at once: more than the registers, so some live in the frame. */
    static double manyLive(double s)
    {
        double a0 = s + 0.5;
        double a1 = a0 * 1.01;
        double a2 = a1 * 1.02;
        double a3 = a2 * 1.03;
        double a4 = a3 * 1.04;
        double a5 = a4 * 1.05;
        double a6 = a5 * 1.06;
        double a7 = a6 * 1.07;
        double a8 = a7 * 1.08;
        double a9 = a8 * 1.09;
        double b0 = a9 - 0.5;
        double b1 = b0 * 0.91;
        double b2 = b1 * 0.92;
        double b3 = b2 * 0.93;
        double b4 = b3 * 0.94;
        double b5 = b4 * 0.95;
        double b6 = b5 * 0.96;
        double b7 = b6 * 0.97;
        double b8 = b7 * 0.98;
        double b9 = b8 * 0.99;
        double c0 = b9 + a0;
        double c1 = c0 + a1;
        double c2 = c1 + a2;
        double c3 = c2 + a3;
        double c4 = c3 + a4;
        double c5 = c4 + a5;
        double c6 = c5 + a6;
        double c7 = c6 + a7;
        double c8 = c7 + a8;
        double c9 = c8 + a9;
        return a0 + a1 + a2 + a3 + a4 + a5 + a6 + a7 + a8 + a9 + b0 + b1 + b2 + b3 + b4 + b5 + b6 + b7 + b8 + b9
               + c0 * c1 - c2 * c3 + c4 * c5 - c6 * c7 + c8 * c9;
    }

    static double mixed(int i0, double d0, long l0, float f0, int i1, double d1, float f1, long l1, double d2, float f2,
                        int i2, double d3)
    {
        return i0 + d0 * 2 + l0 * 3 + f0 * 4 + i1 * 5 + d1 * 6 + f1 * 7 + l1 * 8 + d2 * 9 + f2 * 10 + i2 * 11 + d3 * 12;
    }

    static double handler(int n)
    {
        double acc = 0.25;
        int[] one = new int[1];
        for (int i = 0; i < n; i++)
        {
            double local = acc * 1.0000001 + i;
            try
            {
                acc = local + one[i & 1 + (i % 1000 == 999 ? 1 : 0)];
            }
            catch (ArrayIndexOutOfBoundsException e)
            {
                acc = local * 0.5;
            }
        }
        return acc;
    }

    double memory(int n)
    {
        double[] da = new double[16];
        float[] fa = new float[16];
        for (int i = 0; i < n; i++)
        {
            int k = i & 15;
            da[k] = da[(k + 5) & 15] * 0.75 + fd + sd;
            fa[k] = fa[(k + 3) & 15] * 0.5f + ff + sf;
            fd = fd * 0.5 + da[k] * 1e-3;
            ff = ff * 0.5f + fa[k] * 1e-3f;
            sd = sd * 0.999 + 1e-4;
            sf = sf * 0.999f + 1e-4f;
        }
        double s = fd + ff + sd + sf;
        for (int k = 0; k < 16; k++)
        {
            s += da[k] + fa[k];
        }
        return s;
    }

    volatile double vd = 1.0;
    volatile float vf = 1.0f;

    static double field(FpRegProbe p)
    {
        return p.fd * 2.0;
    }

    static void setField(FpRegProbe p, double v)
    {
        p.fd = v + 0.5;
    }

    /**
     * Loads, stores and constants that go straight to a floating-point register: a NaN's payload through an
     * array and a field (a copy must not quieten or rewrite it), volatile fields, a null receiver on a double
     * read and a double write, an index out of range on each array kind, and constants with and without an
     * immediate form.
     */
    long direct(int n)
    {
        double[] da = new double[8];
        float[] fa = new float[8];
        double[] nan = { Double.longBitsToDouble(0x7FF0000000000ABCL), Double.longBitsToDouble(0xFFF8000000000123L),
                         -0.0, Double.MIN_VALUE };
        float[] fnan = { Float.intBitsToFloat(0x7F800ABC), Float.intBitsToFloat(0xFFC00123), -0.0f, Float.MIN_VALUE };
        long h = 0;
        int caught = 0;
        for (int i = 0; i < n; i++)
        {
            int k = i & 7;
            da[k] = nan[i & 3];
            fa[k] = fnan[i & 3];
            fd = da[k];
            ff = fa[k];
            h = h * 31 + bits(fd) + bits(ff);
            vd = vd * 0.5 + 0.1 + k;
            vf = vf * 0.5f + 32.0f - k;
            double c = 1.0 + 2.5 - 0.125 + 31.0 + 0.0 + 1e-7 + 3.141592653589793 + k;
            float cf = 1.0f - 0.5f + 0.0f + 1e-7f + 2.7182817f + k;
            h = h * 31 + bits(c) + bits(cf) + bits(vd) + bits(vf);
            FpRegProbe p = (i & 1023) == 1023 ? null : this;
            try
            {
                h += bits(field(p));
                setField(p, c);
            }
            catch (NullPointerException e)
            {
                caught += 1;
            }
            int idx = (i & 2047) == 2047 ? 8 : k;
            try
            {
                da[idx] = c;
                fa[idx] = cf;
                h += bits(da[idx]) + bits(fa[idx]);
            }
            catch (ArrayIndexOutOfBoundsException e)
            {
                caught += 3;
            }
        }
        return h * 31 + caught;
    }

    /** The Monte Carlo shape: an integer generator feeding doubles kept round the loop. */
    static double series(int seed, int n)
    {
        int s = seed;
        double sum = 0.0;
        double prev = 0.0;
        for (int i = 0; i < n; i++)
        {
            s = s * 1103515245 + 12345;
            double v = ((s >>> 8) & 0xFFFFFF) * (1.0 / 16777216.0);
            if (v * v + prev * prev <= 1.0)
            {
                sum += v;
            }
            prev = v;
        }
        return sum;
    }

    public static void main(String[] args) throws Exception
    {
        long conv = 0;
        long cmp = 0;
        long ar = 0;
        for (int r = 0; r < 300; r++)
        {
            conv = conversions();
            cmp = compares();
            ar = arithmetic();
        }
        System.out.println("conversions " + Long.toHexString(conv));
        System.out.println("compares " + Long.toHexString(cmp));
        System.out.println("arithmetic " + Long.toHexString(ar));
        double ac = 0;
        for (int r = 0; r < 3; r++)
        {
            ac = acrossCalls(200000);
        }
        System.out.println("acrossCalls " + Long.toHexString(bits(ac)) + " calls " + calls);
        double ml = 0;
        for (int i = 0; i < 100000; i++)
        {
            ml += manyLive(i * 1e-5);
        }
        System.out.println("manyLive " + Long.toHexString(bits(ml)));
        double mx = 0;
        for (int i = 0; i < 100000; i++)
        {
            mx += mixed(i, i * 0.5, i * 3L, i * 0.25f, -i, i * 1.5, i * 0.125f, -i * 7L, i * 2.5, i * 0.0625f, i + 1,
                        i * 3.5);
        }
        System.out.println("mixed " + Long.toHexString(bits(mx)));
        double hd = 0;
        for (int r = 0; r < 3; r++)
        {
            hd = handler(200000);
        }
        System.out.println("handler " + Long.toHexString(bits(hd)));
        double mem = 0;
        for (int r = 0; r < 3; r++)
        {
            mem = new FpRegProbe().memory(200000);
        }
        System.out.println("memory " + Long.toHexString(bits(mem)));
        long dir = 0;
        for (int r = 0; r < 3; r++)
        {
            dir = new FpRegProbe().direct(200000);
        }
        System.out.println("direct " + Long.toHexString(dir));
        final long[] out = new long[8];
        Thread[] th = new Thread[8];
        for (int t = 0; t < 8; t++)
        {
            final int id = t;
            th[t] = new Thread(() ->
            {
                double s = 0;
                for (int r = 0; r < 6; r++)
                {
                    s = series(113 + id, 2000000);
                }
                out[id] = bits(s);
            });
            th[t].start();
        }
        for (int t = 0; t < 8; t++)
        {
            th[t].join();
            System.out.println("thread " + t + " " + Long.toHexString(out[t]));
        }
        System.out.println("FpRegProbe done");
    }
}
