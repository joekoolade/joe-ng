/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-03
 */

/**
 * O5-1: implicit null checks. Each method below runs hot on real objects (40000 calls, past the default count of
 * 30000), so the optimizing tier recompiles it with its null checks left to the access (page 0 unmapped); then a
 * null reaches the same compiled access. The fault must come back as a NullPointerException thrown from that
 * access's bytecode: caught by a handler in the same method that still sees the locals it had (the registers at the
 * fault), caught over and over inside a running loop, and reported with the frames the host prints. Every access
 * kind the tier leaves to the fault is here -- getfield, putfield, a volatile read, arraylength, an array element --
 * plus a call on a null receiver, which keeps its explicit check. Under optnull=0 or opthot=0 the same output comes
 * from explicit checks, which is the control.
 */
public final class ImplicitNullProbe
{
    static final class Box
    {
        int v;
        long w;
        volatile int flag;
        Box next;

        Box(int v)
        {
            this.v = v;
            this.w = v * 3L;
            this.flag = v & 1;
        }

        int twice()
        {
            return v * 2;
        }
    }

    static int readV(Box b)
    {
        return b.v;
    }

    static void writeW(Box b, long x)
    {
        b.w = x;
    }

    static int readFlag(Box b)
    {
        return b.flag;
    }

    static int lengthOf(int[] a)
    {
        return a.length;
    }

    static int elementAt(int[] a, int i)
    {
        return a[i];
    }

    static int callTwice(Box b)
    {
        return b.twice();
    }

    static int nextV(Box b)
    {
        return b.next.v;
    }

    /** A handler in the same method: the sum and k computed before the fault must reach it intact. */
    static long sumWithHandler(Box[] boxes, int k)
    {
        long sum = 17L * k;
        int seen = 0;
        try
        {
            for (int i = 0; i < boxes.length; i++)
            {
                sum += boxes[i].v + k;
                seen += 1;
            }
        }
        catch (NullPointerException e)
        {
            return sum * 1000L + seen;
        }
        return sum;
    }

    /** The catch inside the loop: every null traps, and the loop goes on. */
    static long trapEveryNull(Box[] boxes, int rounds)
    {
        long sum = 0L;
        int npes = 0;
        for (int r = 0; r < rounds; r++)
        {
            for (int i = 0; i < boxes.length; i++)
            {
                try
                {
                    sum += boxes[i].w;
                }
                catch (NullPointerException e)
                {
                    npes += 1;
                }
            }
        }
        return sum * 100000L + npes;
    }

    static String npe(Runnable r)
    {
        try
        {
            r.run();
            return "no exception";
        }
        catch (NullPointerException e)
        {
            return e.getClass().getName();
        }
    }

    public static void main(String[] args)
    {
        Box[] boxes = new Box[64];
        int[] arr = new int[] { 5, 6, 7 };
        for (int i = 0; i < boxes.length; i++)
        {
            boxes[i] = new Box(i);
        }
        for (int i = 0; i < boxes.length; i++)
        {
            boxes[i].next = boxes[(i + 1) % boxes.length];
        }
        long warm = 0L;
        for (int r = 0; r < 40000; r++)
        {
            Box b = boxes[r & 63];
            warm += readV(b);
            writeW(b, r);
            warm += readFlag(b);
            warm += lengthOf(arr);
            warm += elementAt(arr, r % 3);
            warm += callTwice(b);
            warm += nextV(b);
        }
        Box[] few = new Box[] { boxes[1], boxes[2], boxes[3] };
        for (int r = 0; r < 40000; r++)                  // past the default count of 30000 entries: recompiled
        {
            warm += sumWithHandler(few, r);
            warm += trapEveryNull(few, 1);
        }
        System.out.println("warm " + warm);
        Box[] none = new Box[1];
        System.out.println("getfield " + npe(() -> readV(none[0])));
        System.out.println("putfield " + npe(() -> writeW(none[0], 9L)));
        System.out.println("volatile " + npe(() -> readFlag(none[0])));
        System.out.println("arraylength " + npe(() -> lengthOf(null)));
        System.out.println("element " + npe(() -> elementAt(null, 1)));
        System.out.println("receiver " + npe(() -> callTwice(none[0])));
        Box tail = new Box(5);
        System.out.println("chained " + npe(() -> nextV(tail)));
        System.out.println("still works " + readV(boxes[3]) + " " + lengthOf(arr) + " " + nextV(boxes[3]));

        Box[] holes = new Box[64];
        for (int i = 0; i < holes.length; i++)
        {
            holes[i] = i % 7 == 3 ? null : boxes[i];
        }
        System.out.println("handler " + sumWithHandler(holes, 11));
        System.out.println("loop " + trapEveryNull(holes, 50));

        try
        {
            nextV(tail);
        }
        catch (NullPointerException e)
        {
            System.out.println("trace " + e.getClass().getName());
            for (StackTraceElement s : e.getStackTrace())
            {
                if (s.getClassName().startsWith("ImplicitNullProbe"))
                {
                    System.out.println("  " + s.getClassName() + "." + s.getMethodName() + ":" + s.getLineNumber());
                }
            }
        }
        System.out.println("ImplicitNullProbe done");
    }
}
