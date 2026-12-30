/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-29
 */

/**
 * A monitor that lives in the object's header (a thin lock) and moves to the VM's monitor table only when it must.
 * Each case is one of the moves, or a place the header word is shared with something else:
 * <ul>
 * <li>recursion past the header's count (the lock moves to the table mid-recursion and unwinds from there);
 * <li>{@code wait} at depth 3 (the monitor is released whole and comes back at the same depth);
 * <li>four threads on one monitor, by block and by synchronized method (contention moves it; the sum is exact);
 * <li>an exception leaving a synchronized method (the unwinder releases a lock the fast path took);
 * <li>the same exits 20,000 times, so the optimizing tier compiles them: thrown out of the method, caught inside it
 *     (the return is reached through a handler), and thrown with the monitor held twice;
 * <li>locks held ACROSS collections, minor and full, on a young object, one already old, a large array, a boxed
 *     constant, a string literal and a class -- the header word that holds the lock also holds the block's size and
 *     the collector's marks, and a young object's lock has to follow its copy;
 * <li>fifty young objects locked at once across a collection (each lock moves with its object);
 * <li>the same with another thread blocked on the monitor while the collections run;
 * <li>a clone of a locked array is not locked.
 * </ul>
 */
public class ThinLockProbe
{
    static class Counter
    {
        int n;

        synchronized void inc()
        {
            n += 1;
        }

        synchronized void boom()
        {
            n += 1000;
            throw new IllegalStateException("boom");
        }

        /** Throws from a callee and catches it here: the return is reached through the handler. */
        synchronized int caught(int k)
        {
            try
            {
                if ((k & 1) == 0)
                {
                    boom();
                }
                return 1;
            }
            catch (IllegalStateException e)
            {
                return Thread.holdsLock(this) ? 2 : -1000000;
            }
        }

        /** Holds the monitor twice over the throw: the unwinder gives back one level, not both. */
        synchronized int outer()
        {
            try
            {
                boom();
            }
            catch (IllegalStateException e)
            {
                return Thread.holdsLock(this) ? 1 : 0;
            }
            return -1;
        }

        static int sn;

        static synchronized void sinc()
        {
            sn += 1;
        }
    }

    static int sink;

    public static void main(String[] args) throws Exception
    {
        recursion();
        waitAtDepth();
        contention();
        unwind();
        hot();
        acrossCollections();
        manyYoung();
        blockedAcrossCollections();
        cloneLocked();
        System.out.println("ThinLockProbe done");
    }

    static int recurse(Object o, int depth)
    {
        synchronized (o)
        {
            if (depth == 0)
            {
                return Thread.holdsLock(o) ? 1 : 0;
            }
            return recurse(o, depth - 1) + (Thread.holdsLock(o) ? 1 : 0);
        }
    }

    static void recursion() throws Exception
    {
        Object o = new Object();
        System.out.println("recursion 5: held at every level " + recurse(o, 5) + ", after " + Thread.holdsLock(o));
        System.out.println("recursion 300: held at every level " + recurse(o, 300) + ", after " + Thread.holdsLock(o));
        System.out.println("recursion 5 again: " + recurse(o, 5) + ", free for another thread " + otherCanLock(o));
    }

    /** Whether another thread can take {@code o}'s monitor within two seconds. */
    static boolean otherCanLock(Object o) throws Exception
    {
        boolean[] got = new boolean[1];
        Thread t = new Thread(() ->
        {
            synchronized (o)
            {
                got[0] = true;
            }
        });
        t.start();
        t.join(2000);
        return got[0];
    }

    static void waitAtDepth() throws Exception
    {
        Object o = new Object();
        boolean[] ready = new boolean[1];
        Thread t = new Thread(() ->
        {
            synchronized (o)
            {
                ready[0] = true;
                o.notifyAll();
            }
        });
        int levels = 0;
        synchronized (o)
        {
            synchronized (o)
            {
                synchronized (o)
                {
                    t.start();
                    while (!ready[0])
                    {
                        o.wait();
                    }
                    levels += Thread.holdsLock(o) ? 1 : 0;
                }
                levels += Thread.holdsLock(o) ? 1 : 0;
            }
            levels += Thread.holdsLock(o) ? 1 : 0;
        }
        t.join();
        System.out.println("wait at depth 3: notified " + ready[0] + ", held at " + levels + " levels, after "
            + Thread.holdsLock(o) + ", free " + otherCanLock(o));
    }

    static void contention() throws Exception
    {
        Counter c = new Counter();
        int[] byBlock = new int[1];
        Thread[] ts = new Thread[4];
        int i = 0;
        while (i < ts.length)
        {
            ts[i] = new Thread(() ->
            {
                int k = 0;
                while (k < 20000)
                {
                    c.inc();
                    synchronized (byBlock)
                    {
                        byBlock[0] += 1;
                    }
                    Counter.sinc();
                    k += 1;
                }
            });
            i += 1;
        }
        i = 0;
        while (i < ts.length)
        {
            ts[i].start();
            i += 1;
        }
        i = 0;
        while (i < ts.length)
        {
            ts[i].join();
            i += 1;
        }
        System.out.println("contention: method " + c.n + " block " + byBlock[0] + " static " + Counter.sn);
        System.out.println("contention: free afterwards " + otherCanLock(c) + " " + otherCanLock(byBlock) + " "
            + otherCanLock(Counter.class));
    }

    static void unwind() throws Exception
    {
        Counter c = new Counter();
        String caught = "none";
        try
        {
            c.boom();
        }
        catch (IllegalStateException e)
        {
            caught = e.getMessage();
        }
        System.out.println("unwind: caught " + caught + ", n " + c.n + ", held " + Thread.holdsLock(c) + ", free "
            + otherCanLock(c));
        try
        {
            synchronized (c)
            {
                c.boom();
            }
        }
        catch (IllegalStateException e)
        {
            caught = "again";
        }
        System.out.println("unwind in a block: " + caught + ", held " + Thread.holdsLock(c) + ", free " + otherCanLock(c));
    }

    /** The same exits, twenty thousand times each: by then the methods are compiled by the optimizing tier. */
    static void hot() throws Exception
    {
        Counter c = new Counter();
        int thrown = 0;
        int viaHandler = 0;
        int nested = 0;
        int k = 0;
        while (k < 20000)
        {
            c.inc();
            try
            {
                c.boom();
            }
            catch (IllegalStateException e)
            {
                thrown += Thread.holdsLock(c) ? 1000000 : 1;
            }
            viaHandler += c.caught(k);
            nested += c.outer();
            synchronized (c)
            {
                c.inc();
            }
            k += 1;
        }
        System.out.println("hot: thrown " + thrown + ", via a handler " + viaHandler + ", nested " + nested + ", n " + c.n
            + ", held " + Thread.holdsLock(c) + ", free " + otherCanLock(c));
    }

    /** Garbage enough for several minor collections, then a full one. */
    static void collect()
    {
        int i = 0;
        while (i < 3000)
        {
            byte[] junk = new byte[16 * 1024];
            junk[i & 1023] = (byte) i;
            sink += junk[i & 1023];
            i += 1;
        }
        System.gc();
    }

    static String heldAcross(String name, Object o) throws Exception
    {
        int hash = System.identityHashCode(o);
        Class<?> cls = o.getClass();
        boolean held;
        boolean heldTwice;
        synchronized (o)
        {
            collect();
            held = Thread.holdsLock(o);
            synchronized (o)
            {
                collect();
                heldTwice = Thread.holdsLock(o);
            }
            held = held && Thread.holdsLock(o);
        }
        return name + ": held " + held + " " + heldTwice + ", after " + Thread.holdsLock(o) + ", hash same "
            + (hash == System.identityHashCode(o)) + ", class same " + (cls == o.getClass()) + ", free " + otherCanLock(o);
    }

    static void acrossCollections() throws Exception
    {
        int[] young = new int[100];
        int i = 0;
        while (i < young.length)
        {
            young[i] = i * 7;
            i += 1;
        }
        System.out.println(heldAcross("young array", young));
        long sum = 0L;
        i = 0;
        while (i < young.length)
        {
            sum += young[i];
            i += 1;
        }
        System.out.println("young array: contents " + sum);
        Counter old = new Counter();
        old.n = 42;
        collect();
        System.out.println(heldAcross("old object", old) + ", n " + old.n);
        byte[] large = new byte[2 * 1024 * 1024];
        large[large.length - 1] = 9;
        System.out.println(heldAcross("large array", large) + ", last " + large[large.length - 1] + ", length " + large.length);
        System.out.println(heldAcross("boxed constant", Integer.valueOf(5)));
        System.out.println(heldAcross("string literal", "a literal"));
        System.out.println(heldAcross("class", ThinLockProbe.class));
        Object fresh = new Object();
        synchronized (fresh)                               // never referenced again but by this frame and its lock
        {
            collect();
            System.out.println("fresh object: held " + Thread.holdsLock(fresh));
        }
    }

    /** Lock {@code os[i..]}, one frame each, collect with all of them held, and count the ones still held. */
    static int lockAll(Object[] os, int i)
    {
        if (i == os.length)
        {
            collect();
            int held = 0;
            int k = 0;
            while (k < os.length)
            {
                held += Thread.holdsLock(os[k]) ? 1 : 0;
                k += 1;
            }
            return held;
        }
        synchronized (os[i])
        {
            return lockAll(os, i + 1);
        }
    }

    static void manyYoung() throws Exception
    {
        Object[] os = new Object[50];
        int i = 0;
        while (i < os.length)
        {
            os[i] = new int[] { i };
            i += 1;
        }
        int held = lockAll(os, 0);
        int after = 0;
        int sum = 0;
        i = 0;
        while (i < os.length)
        {
            after += Thread.holdsLock(os[i]) ? 1 : 0;
            sum += ((int[]) os[i])[0];
            i += 1;
        }
        System.out.println("50 young objects: held across collections " + held + ", after " + after + ", contents " + sum
            + ", free " + otherCanLock(os[0]) + " " + otherCanLock(os[49]));
    }

    static void blockedAcrossCollections() throws Exception
    {
        Counter c = new Counter();
        boolean[] started = new boolean[1];
        boolean[] got = new boolean[1];
        Thread t = new Thread(() ->
        {
            started[0] = true;
            synchronized (c)
            {
                got[0] = true;
                c.n += 1;
            }
        });
        boolean early;
        synchronized (c)
        {
            t.start();
            while (!started[0])
            {
                Thread.sleep(1);
            }
            Thread.sleep(50);                              // it is blocked on the monitor by now
            collect();
            collect();
            early = got[0];
            c.n += 10;
        }
        t.join(5000);
        System.out.println("blocked across collections: entered early " + early + ", entered " + got[0] + ", n " + c.n
            + ", free " + otherCanLock(c));
    }

    static void cloneLocked() throws Exception
    {
        int[] a = new int[] { 1, 2, 3 };
        synchronized (a)
        {
            int[] b = a.clone();
            System.out.println("clone of a locked array: free " + otherCanLock(b) + ", held " + Thread.holdsLock(b)
                + ", contents " + (b[0] + b[1] + b[2]) + ", original held " + Thread.holdsLock(a));
        }
    }
}
