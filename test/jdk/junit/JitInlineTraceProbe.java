/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-01
 */

/**
 * O4-3a: a throw from code the BOARD's optimizing tier inlined. Each caller runs hot first (past the default hotness
 * threshold), so its recompile inlines its same-class callees -- a static two deep, a private virtual, a final
 * virtual -- and then throws from inside them. The trace must still name every inlined frame with its line, as a
 * JVM's does; under Baseline (or opthot=0) the same output comes from real frames, which is the control.
 */
public final class JitInlineTraceProbe
{
    /** O4-3b: callees in ANOTHER class (a nest member, so its private method is reachable). */
    static final class Box
    {
        int v = 3;

        static int at(int[] a, int i)
        {
            return a[i];
        }

        final int div(int d)
        {
            return v * 100 / d;
        }

        private int get(int[] a)
        {
            return a[v];
        }
    }

    private int idx;

    private static int check(Object o)
    {
        return o.hashCode();
    }

    private static int twoDeep(Object o)
    {
        return check(o) + 1;
    }

    private int priv(int[] a)
    {
        return a[idx];
    }

    final int fin(int d)
    {
        return 10 / d;
    }

    static int callStatic(Object o)
    {
        int r = twoDeep(o);
        return r;
    }

    int callPriv(int[] a)
    {
        int r = priv(a);
        return r;
    }

    int callFinal(int d)
    {
        int r = fin(d);
        return r;
    }

    static int callAt(int[] a, int i)
    {
        int r = Box.at(a, i);
        return r;
    }

    static int callDiv(Box b, int d)
    {
        int r = b.div(d);
        return r;
    }

    static int callGet(Box b, int[] a)
    {
        int r = b.get(a);
        return r;
    }

    public static void main(String[] args)
    {
        JitInlineTraceProbe p = new JitInlineTraceProbe();
        // the boot's FIRST VM-made exception: newExc handed out a stale copy of it when its first-call setup moved
        // the young object (an empty trace, or garbage); a getfield on null, from Baseline code
        JitInlineTraceProbe none = null;
        arm("first", () -> System.out.println(none.idx));
        Object o = new Object();
        int[] a = new int[4];
        Box box = new Box();
        long sum = 0L;
        for (int i = 0; i < 50000; i++)
        {
            sum += callStatic(o) & 1;
            sum += p.callPriv(a);
            sum += p.callFinal(1 + (i & 3));
            sum += callAt(a, i & 3);
            sum += callDiv(box, 1 + (i & 3));
            sum += callGet(box, a);
        }
        System.out.println("warm " + (sum > 0L));
        arm("static", () -> callStatic(null));
        p.idx = 9;
        arm("private", () -> p.callPriv(a));
        arm("final", () -> p.callFinal(0));
        arm("other static", () -> callAt(a, 7));
        arm("other final", () -> callDiv(box, 0));
        box.v = 11;
        arm("other private", () -> callGet(box, a));
        System.out.println("JitInlineTraceProbe done");
    }

    private static void arm(String what, Runnable r)
    {
        try
        {
            r.run();
            System.out.println(what + ": no exception");
        }
        catch (RuntimeException e)
        {
            StringBuilder sb = new StringBuilder(what + ": " + e.getClass().getName());
            for (StackTraceElement f : e.getStackTrace())
            {
                sb.append("\n  ").append(f.getClassName()).append('.').append(f.getMethodName()).append(':')
                  .append(f.getLineNumber());
                if (f.getMethodName().startsWith("lambda$"))
                {
                    break;
                }
            }
            System.out.println(sb);
        }
    }
}
