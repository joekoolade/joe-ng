/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-24
 */
import java.util.ArrayList;

/**
 * A heap with no room throws {@code OutOfMemoryError} to the task that asked, and the VM goes on: an array
 * larger than any heap, a heap filled with 1 MB arrays, a heap filled with small objects (no room left even
 * for an error), the same on other threads, and after each one the garbage is dropped and new work -- a class
 * never loaded before among it -- runs. Host recipe: {@code java -Xmx64m -XX:+UseSerialGC}. The output must
 * equal the host's.
 */
public final class OomProbe
{
    static Object held;

    static final class Node
    {
        final Node next;
        final int[] pad = new int[6];

        Node(Node next)
        {
            this.next = next;
        }
    }

    static final class After1
    {
        static int twice(int v)
        {
            return v * 2;
        }
    }

    static final class After2
    {
        static String name(int v)
        {
            return "n" + v;
        }
    }

    static final class After3
    {
        static long sum(int[] a)
        {
            long s = 0;
            for (int v : a)
            {
                s += v;
            }
            return s;
        }
    }

    static String huge()
    {
        try
        {
            long[] a = new long[0x20000000];
            return "allocated " + a.length;
        }
        catch (OutOfMemoryError e)
        {
            return "OutOfMemoryError: " + e.getMessage();
        }
    }

    static String fillLarge()
    {
        try
        {
            ArrayList<byte[]> all = new ArrayList<>();
            held = all;
            while (true)
            {
                all.add(new byte[1 << 20]);
            }
        }
        catch (OutOfMemoryError e)
        {
            held = null;
            return "OutOfMemoryError: " + e.getMessage();
        }
    }

    static String fillSmall()
    {
        try
        {
            Node head = null;
            while (true)
            {
                head = new Node(head);
                held = head;
            }
        }
        catch (OutOfMemoryError e)
        {
            held = null;
            return "OutOfMemoryError: " + e.getMessage();
        }
    }

    static void onThread(String label, boolean small) throws Exception
    {
        String[] out = new String[1];
        Thread t = new Thread(() -> out[0] = small ? fillSmall() : fillLarge());
        t.start();
        t.join();
        System.out.println(label + ": " + out[0]);
    }

    public static void main(String[] args) throws Exception
    {
        System.out.println("huge array: " + huge());
        System.out.println("large fill: " + fillLarge());
        System.out.println("after: " + After1.twice(21));
        System.out.println("small fill: " + fillSmall());
        System.out.println("after: " + After2.name(7));
        onThread("thread large fill", false);
        onThread("thread small fill", true);
        System.out.println("after: " + After3.sum(new int[] { 1, 2, 3, 4 }));
        for (int round = 0; round < 3; round++)
        {
            System.out.println("again " + round + ": " + fillSmall() + " / " + fillLarge());
        }
        byte[] ok = new byte[8 << 20];
        ok[ok.length - 1] = 5;
        System.out.println("8 MB after it all: " + ok[ok.length - 1]);
        System.out.println("done");
    }
}
