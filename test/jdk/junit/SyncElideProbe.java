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
 * Lock elision's two sides. Where an object never leaves its method, a synchronized call on it may run without
 * the monitor, and must still compute the same thing -- including when the call throws, and when the method
 * itself needs the monitor (wait, holdsLock). Where the object DOES leave -- through its constructor, through a
 * callee, a static, an array, a return, a merge of two objects -- the monitor must still be taken: each such
 * case publishes its counter to a second thread that bumps it too, and a bump run without the monitor tears the
 * counter's two tallies apart.
 *
 * <p>NEGATIVE CONTROL (2027-01-01): with the escape test answering "local" for every use, this probe must FAIL.
 * Its first form did not -- the escape cases sat in one long-running method that only ever ran as an on-stack
 * replacement, where nothing is elided -- which is why each way out is now its own small method called
 * thousands of times.
 */
public class SyncElideProbe
{
    static final class Counter
    {
        /** Volatile: the second thread must see a published counter's fields, however it was published. */
        static volatile Counter leaked;
        int n;
        int[] cell = new int[1];

        Counter()
        {
        }

        Counter(boolean leak)
        {
            if (leak)
            {
                leaked = this;                               // escapes from its constructor
            }
        }

        final synchronized int bump(int by)
        {
            int v = n;
            cell[0] += by;
            n = v + by;
            return n;
        }

        final synchronized int bumpOrThrow(int by)
        {
            if (by < 0)
            {
                throw new IllegalArgumentException("neg");
            }
            n += by;
            return n;
        }

        final synchronized boolean held()
        {
            return Thread.holdsLock(this);
        }

        final synchronized int waits() throws InterruptedException
        {
            wait(1);                                         // IllegalMonitorStateException without the monitor
            n += 1;
            return n;
        }

        final synchronized Counter self()
        {
            n += 1;
            return this;
        }

        final void publish()
        {
            leaked = this;                                   // escapes through a callee
        }
    }

    static Counter field;
    static final Counter[] SLOT = new Counter[1];

    /** Never leaves: the monitor may go. */
    static long local(int n)
    {
        Counter c = new Counter();
        long h = 0;
        for (int i = 0; i < n; i++)
        {
            h += c.bump(i & 7);
        }
        return h * 31 + c.n + c.cell[0];
    }

    static long localThrows(int n)
    {
        Counter c = new Counter();
        long h = 0;
        for (int i = 0; i < n; i++)
        {
            try
            {
                h += c.bumpOrThrow((i & 63) == 63 ? -1 : 2);
            }
            catch (IllegalArgumentException e)
            {
                h += 7;
            }
        }
        boolean free = !Thread.holdsLock(c);                 // (and here it escapes, as an argument)
        return h * 31 + c.n + (free ? 1 : 0);
    }

    static long localNeedsMonitor(int n) throws InterruptedException
    {
        Counter c = new Counter();
        long h = 0;
        for (int i = 0; i < n; i++)
        {
            h += c.held() ? 3 : 1000;
        }
        h += c.waits();
        return h;
    }

    /** Hammer {@code c} from here and from a second thread; exactly 2 * n bumps must land. */
    static int contend(Counter c, int n) throws InterruptedException
    {
        Thread t = new Thread(() ->
        {
            for (int i = 0; i < n; i++)
            {
                c.bump(1);
            }
        });
        t.start();
        for (int i = 0; i < n; i++)
        {
            c.bump(1);
        }
        t.join();
        return c.n - 2 * n;
    }

    static volatile boolean stop;

    /** The second thread of the escape cases: bumps whatever object is published, for as long as it is. */
    static void hammer()
    {
        while (!stop)
        {
            Counter o = Counter.leaked;
            if (o != null)
            {
                o.bump(1);
            }
        }
    }

    /** {@code c}'s two tallies move together under its monitor; they differ once a bump ran without it. */
    static int torn(Counter c)
    {
        synchronized (c)
        {
            return c.n == c.cell[0] ? 0 : 1;
        }
    }

    // One method per way out, small and called thousands of times, so each runs as an ordinary optimized body
    // (not an on-stack replacement, where the object is no longer this method's allocation).

    static int viaConstructor(int n)
    {
        Counter c = new Counter(true);
        for (int i = 0; i < n; i++)
        {
            c.bump(1);
        }
        return torn(c);
    }

    static int viaCallee(int n)
    {
        Counter c = new Counter();
        c.publish();
        for (int i = 0; i < n; i++)
        {
            c.bump(1);
        }
        return torn(c);
    }

    static int viaStatic(int n)
    {
        Counter c = new Counter();
        Counter.leaked = c;
        for (int i = 0; i < n; i++)
        {
            c.bump(1);
        }
        return torn(c);
    }

    static int viaArray(int n)
    {
        Counter c = new Counter();
        SLOT[0] = c;                                         // the way out; the other thread finds it by what
        Counter.leaked = SLOT[0];                            //   is read back from there
        for (int i = 0; i < n; i++)
        {
            c.bump(1);
        }
        return torn(c);
    }

    static int viaReturn(int n)
    {
        Counter c = new Counter();
        Counter same = c.self();                             // the callee hands the object back under another name
        same.n = 0;
        Counter.leaked = same;
        for (int i = 0; i < n; i++)
        {
            c.bump(1);
        }
        return torn(c);
    }

    static int viaMerge(int n)
    {
        Counter a = new Counter();
        Counter b = new Counter();
        Counter.leaked = (n & 1) == 0 ? a : b;               // one of two: neither is local
        for (int i = 0; i < n; i++)
        {
            a.bump(1);
            b.bump(1);
        }
        return torn(a) + torn(b);
    }

    static int escapes(int way, int calls) throws InterruptedException
    {
        stop = false;
        Counter.leaked = null;
        Thread t = new Thread(SyncElideProbe::hammer);
        t.start();
        int bad = 0;
        for (int k = 0; k < calls; k++)
        {
            int n = 200 + (k & 1);
            if (way == 0)
            {
                bad += viaConstructor(n);
            }
            else if (way == 1)
            {
                bad += viaCallee(n);
            }
            else if (way == 2)
            {
                bad += viaStatic(n);
            }
            else if (way == 3)
            {
                bad += viaArray(n);
            }
            else if (way == 4)
            {
                bad += viaReturn(n);
            }
            else
            {
                bad += viaMerge(n);
            }
        }
        stop = true;
        t.join();
        return bad;
    }

    public static void main(String[] args) throws Exception
    {
        long a = 0;
        long b = 0;
        long d = 0;
        for (int r = 0; r < 4; r++)
        {
            a = local(300000);
            b = localThrows(300000);
            d = localNeedsMonitor(300000);
        }
        System.out.println("local " + Long.toHexString(a));
        System.out.println("localThrows " + Long.toHexString(b));
        System.out.println("localNeedsMonitor " + Long.toHexString(d));
        for (int way = 0; way < 6; way++)
        {
            System.out.println("escape " + way + " torn " + escapes(way, 6000));
        }
        Counter shared = new Counter();
        int lost = 0;
        for (int r = 0; r < 4; r++)
        {
            shared.n = 0;
            lost += contend(shared, 400000);
        }
        System.out.println("shared lost " + lost);
        System.out.println("SyncElideProbe done");
    }
}
