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
 * O5-2 D2: a failed speculation deoptimizes. A profile guard's other receiver type and a CHA patch point an
 * overriding class broke both trap to Baseline, which re-executes the invoke with every local and operand-stack value
 * the optimized frame held -- an int, a long, a float, a double and a reference live across the call, and an operand
 * stack holding a partial expression under its arguments. A guard that keeps trapping makes its body not entrant,
 * and the recompile dispatches there; a broken patch point does the same at once. Each phase's sums are printed, and
 * must equal the host JVM's.
 */
public final class DeoptGuardProbe
{
    interface Shape
    {
        int area(int k);
    }

    static class Sq implements Shape
    {
        public int area(int k)
        {
            return k * k;
        }
    }

    static class Tri implements Shape
    {
        public int area(int k)
        {
            return k * k / 2;
        }
    }

    static class Base
    {
        int f(int x)
        {
            return x + 1;
        }
    }

    static class Mid extends Base
    {
    }

    static class Over extends Mid
    {
        int f(int x)
        {
            return x * 3;
        }
    }

    static final class Box
    {
        int v;

        Box(int v)
        {
            this.v = v;
        }
    }

    /** A virtual call through Shape's class type (a profile guard), with a mixed state live across it. */
    static long virt(Sq s, int k, long acc, float fl, double d, Box b)
    {
        long r = acc + 7L * s.area(k) + (long) fl + (long) d + b.v;
        return r + b.v * 2L + (long) (fl * 2f) + (long) (d * 2.0);
    }

    /** The same through the interface: invokeinterface, with an operand-stack partial under the arguments. */
    static long iface(Shape s, int k, long acc, double d, Box b)
    {
        return acc * 3L + s.area(k + b.v) - (long) d + b.v;
    }

    /** A CHA site: no loaded class overrides Base.f until Over is loaded. */
    static long cha(Mid m, int x, long acc, double d)
    {
        return acc + m.f(x) * 5L + (long) d;
    }

    /** Runs {@code cha} in a loop, loading Over mid-way: the running frame must leave the broken patch point. */
    static long chaLoop(Mid[] arr, int n, int swapAt)
    {
        long s = 0L;
        double d = 0.5;
        for (int i = 0; i < n; i++)
        {
            if (i == swapAt)
            {
                arr[0] = (Mid) make("DeoptGuardProbe$Over");
            }
            s += arr[i % arr.length].f(i) + (long) d;
            d += 0.25;
        }
        return s + (long) d;
    }

    static Object make(String name)
    {
        try
        {
            return Class.forName(name).getDeclaredConstructor().newInstance();
        }
        catch (ReflectiveOperationException e)
        {
            throw new RuntimeException(e);
        }
    }

    /** A subclass of Sq that the warm-up never sees: the guard on Sq fails for it. */
    static class BigSq extends Sq
    {
        public int area(int k)
        {
            return k * k * 10;
        }
    }

    public static void main(String[] args)
    {
        Sq sq = new Sq();
        Box box = new Box(3);
        long sum = 0L;
        for (int i = 0; i < 60000; i++)
        {
            sum += virt(sq, i & 15, i, 1.5f, 2.25, box);
            sum += iface(sq, i & 7, i, 0.75, box);
        }
        System.out.println("warm " + sum);

        // A few receivers of other types: each traps and resumes in Baseline (fewer than the trap limit).
        BigSq big = new BigSq();
        Shape tri = new Tri();
        long few = 0L;
        for (int i = 0; i < 3; i++)
        {
            few += virt(big, i + 2, 100L * i, 2.5f, 3.75, box);
            few += iface(tri, i + 1, 50L * i, 1.25, box);
        }
        System.out.println("few " + few);

        // Many: past the limit the bodies are made not entrant, and recompile without the guard once hot.
        long many = 0L;
        for (int i = 0; i < 60000; i++)
        {
            Sq s = (i & 1) == 0 ? sq : big;
            Shape t = (i % 3) == 0 ? tri : sq;
            many += virt(s, i & 15, i, 0.5f, 1.5, box);
            many += iface(t, i & 7, i, 2.5, box);
        }
        System.out.println("many " + many);

        // CHA: warm on Mid (inherits Base.f), then load Over -- from outside the hot loop and from inside it.
        Mid mid = new Mid();
        long c = new Base().f(1);                            // Base is initialized itself, not only as Mid's super
        for (int i = 0; i < 60000; i++)
        {
            c += cha(mid, i & 31, i, 0.5);
        }
        Mid[] arr = { mid, new Mid() };
        for (int i = 0; i < 3000; i++)
        {
            c += chaLoop(arr, 20, -1);
        }
        System.out.println("cha warm " + c);
        System.out.println("cha loop with over " + chaLoop(arr, 40, 15));
        Mid over = arr[0];
        long after = 0L;
        for (int i = 0; i < 60000; i++)
        {
            after += cha((i & 1) == 0 ? mid : over, i & 31, i, 0.5);
        }
        System.out.println("cha after " + after);
        System.out.println("DeoptGuardProbe done");
    }
}
