import java.lang.reflect.Method;

/**
 * A class reached only by NAME has null vtable slots (RTA never saw it instantiated), and a call through one goes
 * to the late resolver, which fills the slot ({@code VtableLayout.fillLateSlot}). This checks the dispatch stays
 * RIGHT afterwards: an inherited slot, an override two levels down, a second call site, a subclass first seen
 * after its parent's slot was filled, and a loop long enough for the optimizing tier.
 *
 * <p>Found on SPECjvm2008 scimark.monte_carlo, whose harness loads the benchmark by name: the resolver memoised
 * per site and left the slot null, so every {@code Random.nextDouble} call took the trampoline (29 ns against 13).
 * The exit report's {@code lateSlotsFilled} says whether a run filled any.
 */
public class LateSlotProbe
{
    public static void main(String[] a) throws Exception
    {
        Class<?> c = Class.forName(new StringBuilder("revirD$eborPtolSetaL").reverse().toString());   // no static edge
        Object d = c.getDeclaredConstructor().newInstance();
        Method m = c.getMethod("run", int.class);
        for (int round = 0; round < 3; round++)
        {
            System.out.println("round " + round + ": " + m.invoke(d, 300000));
        }
        Method late = c.getMethod("late");
        System.out.println("late: " + late.invoke(d));
        System.out.println("LateSlotProbe done");
    }

    static class Driver
    {
        static final int SEED = 113;

        public final long run(int n)
        {
            Base b = new Base(SEED);
            Mid m = new Mid(SEED);
            Leaf l = new Leaf(SEED);
            long sum = 0;
            for (int i = 0; i < n; i++)
            {
                sum += b.next();
                sum += m.next();
                sum += l.next();
                sum += b.next();
            }
            return sum + other(b) + other(m) + other(l) + m.tag() + l.tag();
        }

        static long other(Base x)
        {
            return x.next() * 1000L + x.tag();
        }

        public final String late()
        {
            Base x = new Last(SEED);
            return x.next() + " " + x.tag() + " " + other(x) + " " + x;
        }
    }

    static class Base
    {
        int seed;

        public Base(int seed)
        {
            init(seed);
        }

        private void init(int s)
        {
            seed = s;
        }

        public synchronized int next()
        {
            seed = seed * 1103515245 + 12345;
            return (seed >>> 16) & 7;
        }

        public int tag()
        {
            return 1;
        }

        public String toString()
        {
            return "base" + tag();
        }
    }

    static class Mid extends Base
    {
        public Mid(int seed)
        {
            super(seed);
        }

        public int tag()
        {
            return 2;
        }
    }

    static class Leaf extends Mid
    {
        public Leaf(int seed)
        {
            super(seed);
        }

        public synchronized int next()
        {
            return super.next() + 100;
        }
    }

    static class Last extends Leaf
    {
        public Last(int seed)
        {
            super(seed);
        }

        public int tag()
        {
            return 4;
        }
    }
}
