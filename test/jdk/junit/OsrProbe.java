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
 * O5-2 D3: on-stack replacement. Each method here is called ONCE and spends its time in a loop, so only OSR can move
 * it to optimized code: the Baseline frame is replaced at a loop header, with every local handed over -- an int, a
 * long, a float, a double, a reference and an array live across the header, a local the header holds no value in,
 * an outer loop's state around an inner loop, a handler inside the loop, an instance method's {@code this}, and a
 * virtual call whose receiver changes type late (the OSR body's guard then deoptimizes it back to Baseline). Every
 * result must equal the host JVM's.
 */
public final class OsrProbe
{
    static class Shape
    {
        int area(int k)
        {
            return k;
        }
    }

    static final class Sq extends Shape
    {
        int area(int k)
        {
            return k * k;
        }
    }

    static final class Tri extends Shape
    {
        int area(int k)
        {
            return k * k / 2;
        }
    }

    int field = 7;

    static long mAcc;
    static float mF;
    static double mD;
    static int mArr;

    /** Every kind live at the header. No string concatenation here: that is an invokedynamic, which the optimizing
     *  tier declines -- and a method it declines has no OSR body. */
    static String mixed(int n)
    {
        int i = 0;
        long acc = 1L;
        float f = 0.5f;
        double d = 1.25;
        StringBuilder sb = new StringBuilder("m");
        int[] arr = new int[16];
        while (i < n)
        {
            acc = acc * 31L + i;
            f = f * 0.999f + 1.0f;
            d = d + i * 0.001;
            arr[i & 15] += i;
            if ((i & 0xFFFFF) == 0)
            {
                sb.append(i);
            }
            i += 1;
        }
        mAcc = acc;
        mF = f;
        mD = d;
        mArr = arr[3];
        return sb.toString();
    }

    /** The outer loop's values live around an inner loop: OSR may come at either header. */
    static long nested(int n, int m)
    {
        long s = 0L;
        int outer = 0;
        for (int a = 0; a < n; a++)
        {
            int inner = 0;
            for (int b = 0; b < m; b++)
            {
                inner += (a ^ b) & 7;
            }
            s += inner;
            outer += a;
        }
        return s * 31L + outer;
    }

    /** A handler inside the loop: the OSR body's exception table is shifted past its prologue. */
    static int handler(int n)
    {
        int caught = 0;
        int sum = 0;
        int[] small = new int[4];
        for (int i = 0; i < n; i++)
        {
            try
            {
                sum += small[i & 7];
            }
            catch (ArrayIndexOutOfBoundsException e)
            {
                caught += 1;
            }
            small[i & 3] = i;
        }
        return sum + caught;
    }

    /** An instance method: {@code this} is local 0 of the OSR body. */
    long instance(int n)
    {
        long s = 0L;
        for (int i = 0; i < n; i++)
        {
            s += field + (i & 3);
        }
        return s;
    }

    /** A dispatch the OSR body may guard on Sq; Tri arrives near the end and must still be dispatched right. */
    static long virt(Shape[] shapes, int n)
    {
        long s = 0L;
        for (int i = 0; i < n; i++)
        {
            Shape sh = shapes[i > n - 50 ? 1 : 0];
            s += sh.area(i & 31);
        }
        return s;
    }

    /** A local defined only after the header on some paths: the header holds no value for it. */
    static int topLocal(int n)
    {
        int r = 0;
        for (int i = 0; i < n; i++)
        {
            int t;
            if ((i & 1) == 0)
            {
                t = i;
            }
            else
            {
                t = -i;
            }
            r += t;
        }
        return r;
    }

    public static void main(String[] args)
    {
        String m = mixed(3000000);
        System.out.println("mixed " + m + " " + mAcc + " " + mF + " " + mD + " " + mArr);
        System.out.println("nested " + nested(3000, 1000));
        System.out.println("handler " + handler(2000000));
        System.out.println("instance " + new OsrProbe().instance(3000000));
        System.out.println("virt " + virt(new Shape[] { new Sq(), new Tri() }, 3000000));
        System.out.println("top " + topLocal(3000000));
        System.out.println("OsrProbe done");
    }
}
