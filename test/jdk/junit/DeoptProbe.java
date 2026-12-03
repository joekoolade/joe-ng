/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2026-12-03
 */

/**
 * O5-2: deoptimization shapes. Each method runs hot (past the default count of 30000), so the optimizing tier
 * compiles it; under {@code optdeopt=N} every Nth call made from optimized code traps instead and is re-executed by
 * a Baseline resume body built from the trapped frame. The output must be the host's whatever N is: every value
 * kind in locals and on the operand stack at the call (int, long, float, double, reference, null), more live values
 * than registers (spilled), a call in the middle of an expression (operands below its arguments), a call inside a
 * try whose handler reads the locals, an instance method's receiver and fields, recursion, and a long and a double
 * argument. With no optdeopt (or optdeopt=0) the same output is the control.
 */
public final class DeoptProbe
{
    int field = 7;
    long total;

    static int id(int x)
    {
        return x;
    }

    static long lid(long x)
    {
        return x;
    }

    static String tag(String s, int n)
    {
        return n % 3 == 0 ? s : null;
    }

    /** Every kind live across the calls, and a call mid-expression. */
    static long kinds(int a, long b, float c, double d, String s, int[] arr)
    {
        String t = tag(s, a);
        long r = a + b * id(a & 15) + (long) (c * id(2)) + (long) (d * 3.0) + lid(b >> 3);
        r += arr[a & 3] + id(arr.length) + (t == null ? 1 : t.length());
        float f2 = c + id(a);
        double d2 = d * id(5);
        return r + (long) f2 + (long) d2 + (s == null ? 0 : id(s.length()));
    }

    /** More live longs than registers: some spill, and each call site sees them in frame slots. */
    static long spills(long x)
    {
        long a = x + 1;
        long b = x * 3;
        long c = x ^ 0x55;
        long d = x - 9;
        long e = x << 2;
        long f = x >> 1;
        long g = x | 0x100;
        long h = x & 0xFFF;
        long i = x * x;
        long j = x + 77;
        long k = x * 5 + 3;
        long l = x - 100;
        long m = x + 1000;
        long n = x * 11;
        long o = x ^ 0xABCDEF;
        long p = x + 31;
        long q = lid(a + b) + lid(c + d) + lid(e + f);
        return a + b + c + d + e + f + g + h + i + j + k + l + m + n + o + p + q + lid(g + h);
    }

    /** A handler in the same method: a call that throws after the frame was resumed in Baseline. */
    static int handler(int[] arr, int k)
    {
        int seen = k;
        try
        {
            seen += id(arr[k]);
            seen += id(arr[k + 1]);
        }
        catch (ArrayIndexOutOfBoundsException e)
        {
            return seen * 1000 + id(7);
        }
        return seen;
    }

    int instance(int x)
    {
        total += x;
        return field + id(x) + (int) (total & 0xFF);
    }

    static int fib(int n)
    {
        return n < 2 ? n : fib(n - 1) + id(fib(n - 2));
    }

    static double mixed(long a, double b, int c)
    {
        return a * 2 + b / 4.0 + c;
    }

    static double mixedCaller(int i)
    {
        double acc = 0.5;
        acc += mixed(i * 3L, i * 1.5, id(i));
        acc += mixed(lid(i), acc, i & 7);
        return acc;
    }

    public static void main(String[] args)
    {
        int[] arr = new int[] { 3, 1, 4, 1, 5 };
        DeoptProbe self = new DeoptProbe();
        long sum = 0L;
        double dsum = 0.0;
        for (int r = 0; r < 40000; r++)
        {
            sum += kinds(r, r * 7L, r * 0.25f, r * 0.125, (r & 1) == 0 ? "even" : null, arr);
            sum += spills(r);
            sum += handler(arr, r % 6);
            sum += self.instance(r);
            dsum += mixedCaller(r);
        }
        System.out.println("kinds+spills+handler+instance " + sum);
        System.out.println("mixed " + (long) dsum);
        long f = 0L;
        for (int r = 0; r < 300; r++)
        {
            f += fib(14);
        }
        System.out.println("fib " + f);
        System.out.println("kinds " + kinds(5, 11L, 2.5f, 3.25, "xyz", arr) + " " + kinds(6, -4L, -1.5f, 0.0, null, arr));
        System.out.println("spills " + spills(12345L) + " handler " + handler(arr, 4) + " " + handler(arr, 1));
        System.out.println("instance " + self.instance(3) + " total " + self.total);
        System.out.println("DeoptProbe done");
    }
}
