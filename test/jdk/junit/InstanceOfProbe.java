/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2026-12-04
 */

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * instanceof is answered inline now (null, the exact Type, and a class target's superclass display), and a same-type
 * System.arraycopy skips the element-type checks. Every answer below must equal the host's: each inline arm and each
 * case it must hand to the runtime (an interface target, an array object with covariance, a raw or primitive array,
 * a lambda's class) -- in a loop hot enough for the optimizing tier to recompile it, so both compilers' sequences
 * are compared. The arraycopy half checks same-type copies (primitive of each width, reference, overlapping in
 * place) and that their bounds failures keep stock's messages.
 */
public final class InstanceOfProbe
{
    static class A
    {
    }

    static class B extends A implements Runnable
    {
        public void run()
        {
        }
    }

    static class C extends B
    {
    }

    static class D extends C implements Serializable
    {
    }

    static final class E extends A
    {
    }

    static int bits(Object o)
    {
        int r = 0;
        r |= (o instanceof Object) ? 1 : 0;
        r |= (o instanceof A) ? 2 : 0;
        r |= (o instanceof B) ? 4 : 0;
        r |= (o instanceof C) ? 8 : 0;
        r |= (o instanceof D) ? 16 : 0;
        r |= (o instanceof E) ? 32 : 0;
        r |= (o instanceof Runnable) ? 64 : 0;
        r |= (o instanceof Serializable) ? 128 : 0;
        r |= (o instanceof String) ? 256 : 0;
        r |= (o instanceof CharSequence) ? 512 : 0;
        r |= (o instanceof Object[]) ? 1024 : 0;
        r |= (o instanceof A[]) ? 2048 : 0;
        r |= (o instanceof B[]) ? 4096 : 0;
        r |= (o instanceof int[]) ? 8192 : 0;
        r |= (o instanceof Cloneable) ? 16384 : 0;
        r |= (o instanceof Number) ? 32768 : 0;
        r |= (o instanceof Integer) ? 65536 : 0;
        r |= (o instanceof List) ? 131072 : 0;
        r |= (o instanceof Supplier) ? 262144 : 0;
        return r;
    }

    static int cast(Object o, int which)
    {
        try
        {
            Object r = switch (which)
            {
                case 0 -> (A) o;
                case 1 -> (B) o;
                case 2 -> (C) o;
                case 3 -> (D) o;
                case 4 -> (Runnable) o;
                case 5 -> (Object[]) o;
                case 6 -> (A[]) o;
                case 7 -> (String) o;
                default -> (CharSequence) o;
            };
            return r == o ? 1 : 2;
        }
        catch (ClassCastException e)
        {
            return 0;
        }
    }

    static int casts(Object o)
    {
        int r = 0;
        for (int w = 0; w < 9; w++)
        {
            r = r * 3 + cast(o, w);
        }
        return r;
    }

    static String show(byte[] a)
    {
        StringBuilder sb = new StringBuilder();
        for (byte b : a)
        {
            sb.append(b).append(',');
        }
        return sb.toString();
    }

    static void copyFails(Object src, int sp, Object dst, int dp, int len)
    {
        try
        {
            System.arraycopy(src, sp, dst, dp, len);
            System.out.println("copied");
        }
        catch (RuntimeException e)
        {
            System.out.println(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    public static void main(String[] args)
    {
        Supplier<String> lambda = () -> "x";
        Object[] subjects = {
            null, new Object(), new A(), new B(), new C(), new D(), new E(), "str", new StringBuilder("sb"),
            Integer.valueOf(3), Long.valueOf(4L), new ArrayList<String>(), lambda, new Runnable()
            {
                public void run()
                {
                }
            },
            new Object[1], new A[1], new B[1], new C[1], new D[2], new String[1], new int[1], new long[1],
            new int[1][1], new Object[1][1], new A[1][1]
        };
        for (Object o : subjects)
        {
            String name = o == null ? "null" : o == lambda ? "lambda" : o.getClass().getSimpleName();
            if (name.isEmpty())
            {
                name = "anon";
            }
            System.out.println(name + " " + Integer.toHexString(bits(o)) + " casts " + casts(o));
        }
        long h = 0L;
        for (int i = 0; i < 40000; i++)
        {
            h = h * 31L + bits(subjects[i % subjects.length]) + casts(subjects[(i * 7) % subjects.length]);
        }
        System.out.println("hot " + Long.toHexString(h));

        byte[] b = { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10 };
        System.arraycopy(b, 0, b, 2, 6);
        System.out.println("overlap up " + show(b));
        System.arraycopy(b, 3, b, 0, 7);
        System.out.println("overlap down " + show(b));
        char[] cs = "hello world".toCharArray();
        char[] cd = new char[5];
        System.arraycopy(cs, 6, cd, 0, 5);
        System.out.println("chars " + new String(cd));
        int[] is = { 1, 2, 3 };
        int[] id = new int[3];
        System.arraycopy(is, 0, id, 0, 3);
        System.out.println("ints " + id[0] + id[1] + id[2]);
        long[] ls = { Long.MIN_VALUE, -1L, Long.MAX_VALUE };
        long[] ld = new long[3];
        System.arraycopy(ls, 0, ld, 0, 3);
        System.out.println("longs " + ld[0] + " " + ld[1] + " " + ld[2]);
        double[] ds = { -0.0, Double.NaN, 1.5 };
        double[] dd = new double[3];
        System.arraycopy(ds, 0, dd, 0, 3);
        System.out.println("doubles " + Double.doubleToRawLongBits(dd[0]) + " " + Double.isNaN(dd[1]) + " " + dd[2]);
        String[] ss = { "a", "b", null, "d" };
        String[] sd = new String[4];
        System.arraycopy(ss, 0, sd, 0, 4);
        System.out.println("strings " + String.join("|", String.valueOf(sd[0]), String.valueOf(sd[1]),
                String.valueOf(sd[2]), String.valueOf(sd[3])));
        A[] as = { new A(), new B(), new C() };
        A[] ad = new A[3];
        System.arraycopy(as, 0, ad, 0, 3);
        System.out.println("refs " + bits(ad[0]) + " " + bits(ad[1]) + " " + bits(ad[2]));
        copyFails(new byte[10], 5, new byte[10], 0, 6);
        copyFails(new byte[10], 0, new byte[4], 0, 5);
        copyFails(new int[3], -1, new int[3], 0, 1);
        copyFails(new int[3], 0, new int[3], 0, -1);
        copyFails(new long[2], 0, new long[2], 1, 2);
        copyFails(new String[2], 0, new String[2], 3, 0);
        copyFails(new String[2], 0, new String[2], 2, 0);
        copyFails(new byte[2], 0, new int[2], 0, 1);
        copyFails(new String[2], 0, new Integer[2], 0, 1);
    }
}
