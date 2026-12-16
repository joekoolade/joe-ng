/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-16
 */

/**
 * Class hierarchy analysis INSIDE an inlined callee. The dispatches here are not in the hot method itself: each sits
 * in a callee the optimizing tier inlines (a static helper, a private method, a method inlined by hierarchy analysis,
 * and a callee of a callee), so its patch point is in a body that was spliced into another. Classes that override
 * are then loaded by name -- after the callers are compiled, and from inside a running loop -- and every one of
 * those sites must dispatch. The patch point's other arm in an inlined body is the dispatch itself, never a trap.
 * A null receiver must still throw, and a throw from the innermost body must still name every frame. Under Baseline
 * (opthot=0) the same output comes from plain dispatch, which is the control.
 */
public final class ChaNestProbe
{
    static class Shape
    {
        int sides = 4;

        int sides()
        {
            return sides;
        }

        int weight()
        {
            return 10;
        }

        /** A dispatch one level down: inlined into a caller, its sides() is a nested site. */
        int perSide(int total)
        {
            return total / sides();
        }

        /** Two levels down: scaled -> perSide -> sides. */
        int scaled(int total)
        {
            return perSide(total) * weight();
        }
    }

    static class Box extends Shape
    {
        int lid()
        {
            return 1;
        }
    }

    static class Circle extends Shape
    {
        int sides()
        {
            return 0;
        }
    }

    static class Heavy extends Shape
    {
        int weight()
        {
            return 1000;
        }
    }

    static class Crate extends Box
    {
        int lid()
        {
            return 7;
        }
    }

    /** A static helper (a direct call, inlined as a leaf) whose body dispatches. */
    static int sidesOf(Shape s)
    {
        return s.sides() + 100;
    }

    private int base = 5;

    /** A private method (binds statically) whose body dispatches. */
    private int withBase(Shape s)
    {
        return base + s.weight();
    }

    static int viaStatic(Shape s)
    {
        int r = sidesOf(s);
        return r;
    }

    int viaPrivate(Shape s)
    {
        int r = withBase(s);
        return r;
    }

    static int viaVirtual(Shape s, int total)
    {
        int r = s.perSide(total);
        return r;
    }

    static int viaTwo(Shape s, int total)
    {
        int r = s.scaled(total);
        return r;
    }

    static int lidOf(Box b)
    {
        return b.lid() * 3;
    }

    /**
     * Sums lids through the static helper; at iteration {@code swapAt} a Crate (loaded then) goes into arr[0]. Only
     * Crate overrides Box.lid, so the nested patch point in this loop's compiled body is broken while it runs.
     */
    static int loop(Box[] arr, int n, int swapAt)
    {
        int s = 0;
        for (int i = 0; i < n; i++)
        {
            if (i == swapAt)
            {
                arr[0] = (Box) make("ChaNestProbe$Crate");
            }
            s += lidOf(arr[i % arr.length]);
        }
        return s;
    }

    /** A new instance of the class named {@code name}, loaded now if it was not. */
    static Shape make(String name)
    {
        try
        {
            return (Shape) Class.forName(name).getDeclaredConstructor().newInstance();
        }
        catch (ReflectiveOperationException e)
        {
            throw new RuntimeException(e);
        }
    }

    static String all(ChaNestProbe p, Shape s)
    {
        return viaStatic(s) + " " + p.viaPrivate(s) + " " + viaVirtual(s, 8) + " " + viaTwo(s, 8);
    }

    public static void main(String[] args)
    {
        ChaNestProbe p = new ChaNestProbe();
        Box box = new Box();
        Shape plain = new Shape();
        Box[] boxes = { box, new Box() };
        long sum = 0L;
        for (int i = 0; i < 50000; i++)
        {
            Shape s = i % 2 == 0 ? box : plain;
            sum += viaStatic(s);
            sum += p.viaPrivate(s);
            sum += viaVirtual(s, 8);
            sum += viaTwo(s, 8);
        }
        for (int i = 0; i < 2000; i++)
        {
            sum += loop(boxes, 30, -1);
        }
        System.out.println("warm " + sum);
        System.out.println("box " + all(p, box));
        Shape heavy = make("ChaNestProbe$Heavy");
        System.out.println("heavy " + all(p, heavy));
        System.out.println("box again " + all(p, box));
        System.out.println("loop with crate " + loop(boxes, 30, 10));
        System.out.println("crate " + lidOf(boxes[0]) + " " + all(p, boxes[0]));
        Shape circle = make("ChaNestProbe$Circle");
        System.out.println("circle " + viaStatic(circle) + " " + p.viaPrivate(circle));
        System.out.println("plain again " + all(p, plain));
        try
        {
            viaStatic(null);
            System.out.println("null: no exception");
        }
        catch (NullPointerException e)
        {
            System.out.println("null: NullPointerException");
        }
        try
        {
            viaTwo(circle, 8);
            System.out.println("scaled circle: no exception");
        }
        catch (ArithmeticException e)
        {
            StringBuilder sb = new StringBuilder("scaled circle: " + e.getClass().getName());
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
        System.out.println("ChaNestProbe done");
    }
}
