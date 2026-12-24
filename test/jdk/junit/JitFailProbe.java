/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-21
 */
import java.lang.reflect.InvocationTargetException;

/**
 * A method the compiler cannot compile must fail by itself and leave the VM running. The baseline compiler
 * refuses a {@code multianewarray} of more than four dimensions, which javac writes and the verifier accepts;
 * until 2026-12-21 the refusal printed {@code JIT unsupported} and then spun for ever holding the loader
 * lock, so nothing compiled again. Each such method here is reached a different way -- a first call, a
 * class initializer, a constructor through reflection, a static method through reflection -- and must either
 * run (a stock JVM, or a compiler that has learned to) or throw {@code InternalError}; both print the same
 * line. After each, classes that were never loaded are compiled and run, on this thread and on another, and
 * the collector runs, which is what shows the failed compile left nothing behind.
 */
public class JitFailProbe
{
    static class Lazy
    {
        static Object deep()
        {
            return new int[1][1][1][1][1];
        }

        static int fine()
        {
            return 7;
        }
    }

    static class Init
    {
        static final Object DEEP = new int[1][1][1][1][1];
        static int v = 3;
    }

    static class Ctor
    {
        Object o;

        public Ctor()
        {
            o = new int[1][1][1][1][1];
        }
    }

    static class Stat
    {
        public static Object deep()
        {
            return new long[1][1][1][1][1][1];
        }
    }

    static class After1
    {
        static int sum(int n)
        {
            int s = 0;
            for (int i = 1; i <= n; i++)
            {
                s += i;
            }
            return s;
        }
    }

    static class After2
    {
        static String join(String a, int b)
        {
            return a + b;
        }
    }

    static class After3
    {
        static int[][] grid()
        {
            return new int[3][4];
        }
    }

    static class After4 implements Runnable
    {
        volatile int got;

        public void run()
        {
            got = new int[2][2][2][2].length + After1.sum(4);
        }
    }

    interface Body
    {
        Object run() throws Throwable;
    }

    static void attempt(String what, Body b)
    {
        String got;
        try
        {
            b.run();
            got = "ran or refused";
        }
        catch (InvocationTargetException e)
        {
            got = verdict(e.getCause());
        }
        catch (Throwable t)
        {
            got = verdict(t);
        }
        System.out.println(what + ": " + got);
    }

    static String verdict(Throwable t)
    {
        Throwable cause = t;
        while (cause.getCause() != null)
        {
            cause = cause.getCause();
        }
        if (cause instanceof InternalError || cause instanceof NoClassDefFoundError)
        {
            return "ran or refused";                    // NoClassDefFoundError: a class whose initializer failed before
        }
        return cause.toString();
    }

    public static void main(String[] args) throws Exception
    {
        attempt("first call", () -> Lazy.deep());
        attempt("second call", () -> Lazy.deep());
        System.out.println("same class, another method: " + Lazy.fine());
        System.out.println("after a failed call: " + After1.sum(100));
        attempt("class initializer", () -> Init.v);
        attempt("class initializer again", () -> Init.v);
        System.out.println("after a failed initializer: " + After2.join("x", 5));
        attempt("constructor by reflection", () -> Ctor.class.getConstructor().newInstance());
        attempt("static method by reflection", () -> Stat.class.getMethod("deep").invoke(null));
        System.out.println("after reflection: " + After3.grid()[2].length);
        System.gc();
        After4 a = new After4();
        Thread t = new Thread(a);
        t.start();
        t.join();
        System.out.println("another thread, after a collection: " + a.got);
        attempt("third call", () -> Lazy.deep());
        System.out.println("done");
    }
}
