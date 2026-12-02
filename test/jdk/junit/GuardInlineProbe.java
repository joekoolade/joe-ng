/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-02
 */

/**
 * O4-4b: guarded inlining from a receiver profile. Each call site sees ONE receiver type while its caller runs hot
 * (past the default hotness threshold), so the recompile inlines that type's method behind a TIB compare. Then the
 * same compiled site gets what the profile never saw -- another implementation, a SUBCLASS of the profiled type
 * (a different TIB, an override of its own), the profiled type's sibling through an interface -- and each must
 * take the dispatch arm and answer what a JVM answers. A throw from inside the guarded inline must still name its
 * frame. Under Baseline (opthot=0, optguard=0) the same output comes from plain dispatch, which is the control.
 */
public final class GuardInlineProbe
{
    abstract static class Shape
    {
        int side = 3;

        abstract int area();

        int twice()
        {
            return area() * 2;
        }
    }

    static class Square extends Shape
    {
        int area()
        {
            return side * side;
        }
    }

    static final class BigSquare extends Square
    {
        int area()
        {
            return side * side * 100;
        }
    }

    static final class Tri extends Shape
    {
        int area()
        {
            return side * side / 2;
        }
    }

    interface Op
    {
        int apply(int x);
    }

    static final class Inc implements Op
    {
        public int apply(int x)
        {
            return x + 1;
        }
    }

    static final class Neg implements Op
    {
        public int apply(int x)
        {
            return -x;
        }
    }

    static final class Div implements Op
    {
        int d = 1;

        public int apply(int x)
        {
            return x / d;
        }
    }

    static int callArea(Shape s)
    {
        int r = s.area();
        return r;
    }

    static int callTwice(Shape s)
    {
        int r = s.twice();
        return r;
    }

    static int callOp(Op o, int x)
    {
        int r = o.apply(x);
        return r;
    }

    static int callDiv(Op o, int x)
    {
        int r = o.apply(x);
        return r;
    }

    public static void main(String[] args)
    {
        Shape sq = new Square();
        Op inc = new Inc();
        Div div = new Div();
        long sum = 0L;
        for (int i = 0; i < 50000; i++)
        {
            sum += callArea(sq);
            sum += callTwice(sq);
            sum += callOp(inc, i);
            sum += callDiv(div, i);
        }
        System.out.println("warm " + sum);
        System.out.println("profiled square " + callArea(sq) + " " + callTwice(sq));
        System.out.println("other class tri " + callArea(new Tri()) + " " + callTwice(new Tri()));
        System.out.println("subclass big " + callArea(new BigSquare()) + " " + callTwice(new BigSquare()));
        System.out.println("profiled op " + callOp(inc, 41));
        System.out.println("other op " + callOp(new Neg(), 41));
        int mixed = 0;
        Shape[] all = { sq, new Tri(), new BigSquare() };
        for (int i = 0; i < 3000; i++)
        {
            mixed += callArea(all[i % 3]);
        }
        System.out.println("mixed " + mixed);
        div.d = 0;
        try
        {
            callDiv(div, 7);
            System.out.println("div: no exception");
        }
        catch (ArithmeticException e)
        {
            StringBuilder sb = new StringBuilder("div: " + e.getClass().getName());
            for (StackTraceElement f : e.getStackTrace())
            {
                sb.append("\n  ").append(f.getClassName()).append('.').append(f.getMethodName()).append(':')
                  .append(f.getLineNumber());
                if (f.getMethodName().equals("main"))
                {
                    break;
                }
            }
            System.out.println(sb);
        }
        System.out.println("GuardInlineProbe done");
    }
}
