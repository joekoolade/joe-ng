/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-06
 */
import java.util.function.Supplier;

/**
 * The opt tier tests a FINAL class by its exact Type alone (A64Select.exactInstanceOf), and drops a checkcast that a
 * passing instanceof of the same value and class dominates (A64Select.castProven). Every answer must equal the host's:
 * instanceof and checkcast of final classes (String, Integer, a final nested class, a final class with a non-final
 * superclass) against null, an instance, a superclass instance, an unrelated object, arrays and a lambda; the
 * pattern-match form in both branch senses; and the casts that must NOT be dropped -- a different class after the
 * test, a different value after the test, and a cast where the test's false edge also reaches it. In a loop hot
 * enough for the board to recompile the callers.
 */
public final class FinalTypeTestProbe
{
    static class Base
    {
        int v = 1;

        int kind()
        {
            return 10;
        }

        int inherited()
        {
            return 20 + v;
        }
    }

    static final class Leaf extends Base
    {
        int w = 2;

        @Override
        int kind()
        {
            return 30 + w;
        }

        int own(int k)
        {
            return w * k + v;
        }
    }

    /** Virtual calls on a FINAL receiver type: declared here (bound directly by the board), inherited (dispatched). */
    static long finalCalls(Leaf l, String s, int k)
    {
        long r = l.kind() + l.own(k) + l.inherited();
        r = r * 31 + s.length() + s.hashCode() + (s.equals("abc") ? 7 : 0) + s.indexOf('b');
        return r;
    }

    static final class Lone
    {
        int z = 3;
    }

    static int isString(Object o)
    {
        return o instanceof String ? 1 : 0;
    }

    static int isInteger(Object o)
    {
        return o instanceof Integer ? 1 : 0;
    }

    static int isLeaf(Object o)
    {
        return o instanceof Leaf ? 1 : 0;
    }

    static int isBase(Object o)
    {
        return o instanceof Base ? 1 : 0;
    }

    static int isLone(Object o)
    {
        return o instanceof Lone ? 1 : 0;
    }

    /** checkcast String: 1 when it held (null included), 2 on ClassCastException. */
    static int castString(Object o)
    {
        try
        {
            String s = (String) o;
            return s == null ? 1 : 1 + 0 * s.length();
        }
        catch (ClassCastException e)
        {
            return 2;
        }
    }

    static int castLeaf(Object o)
    {
        try
        {
            Leaf l = (Leaf) o;
            return l == null ? 1 : l.w - 1;
        }
        catch (ClassCastException e)
        {
            return 2;
        }
    }

    /** The pattern, true edge: javac's ifeq over the test, then the cast on the fall-through. */
    static int patternLen(Object o)
    {
        if (o instanceof String s)
        {
            return s.length();
        }
        return -1;
    }

    /** The negated pattern: ifne-style flow, the cast after the early exit. */
    static int patternLeaf(Object o)
    {
        if (!(o instanceof Leaf l))
        {
            return -1;
        }
        return l.w + l.v;
    }

    /** Tested as String, cast to Integer: must still throw for a String. */
    static int otherClass(Object o)
    {
        if (o instanceof String)
        {
            try
            {
                Integer i = (Integer) o;
                return i;
            }
            catch (ClassCastException e)
            {
                return 7;
            }
        }
        return 0;
    }

    /** Tested a, cast b: must still throw when b is not a String. */
    static int otherValue(Object a, Object b)
    {
        if (a instanceof String)
        {
            try
            {
                String s = (String) b;
                return s == null ? 5 : s.length();
            }
            catch (ClassCastException e)
            {
                return 9;
            }
        }
        return 0;
    }

    /** The cast sits where the test's false edge also arrives: not proven. */
    static int joined(Object o, boolean force)
    {
        int r = 0;
        if (o instanceof String || force)
        {
            try
            {
                String s = (String) o;
                r = s == null ? 3 : s.length();
            }
            catch (ClassCastException e)
            {
                r = 11;
            }
        }
        return r;
    }

    public static void main(String[] args)
    {
        Supplier<String> lam = () -> "x";
        Object[] vals = { null, "abc", "", Integer.valueOf(5), new Leaf(), new Base(), new Lone(), new Object(),
                          new String[] { "a" }, new int[3], new Object[0], lam, Long.valueOf(4L), new StringBuilder("q") };
        int rounds = 3000;
        long[] sums = new long[13];
        for (int r = 0; r < rounds; r++)
        {
            for (int i = 0; i < vals.length; i++)
            {
                Object o = vals[i];
                int k = i + 1;
                sums[0] += (long) isString(o) * k;
                sums[1] += (long) isInteger(o) * k;
                sums[2] += (long) isLeaf(o) * k;
                sums[3] += (long) isBase(o) * k;
                sums[4] += (long) isLone(o) * k;
                sums[5] += (long) castString(o) * k;
                sums[6] += (long) castLeaf(o) * k;
                sums[7] += (long) patternLen(o) * k;
                sums[8] += (long) patternLeaf(o) * k;
                sums[9] += (long) otherClass(o) * k;
                sums[10] += (long) otherValue(o, vals[(i + 3) % vals.length]) * k;
                sums[11] += (long) joined(o, (r & 1) == 0) * k;
                sums[12] += (long) joined(o, false) * k;
            }
        }
        long fc = 0;
        Leaf leaf = new Leaf();
        String[] strs = { "abc", "xbz", "", "abcabc" };
        for (int r = 0; r < rounds; r++)
        {
            fc += finalCalls(leaf, strs[r & 3], r & 15);
        }
        System.out.println("finalCalls " + fc);
        String[] names = { "isString", "isInteger", "isLeaf", "isBase", "isLone", "castString", "castLeaf",
                           "patternLen", "patternLeaf", "otherClass", "otherValue", "joinedForced", "joined" };
        for (int j = 0; j < sums.length; j++)
        {
            System.out.println(names[j] + " " + sums[j] / rounds);
        }
        StringBuilder per = new StringBuilder();
        for (int i = 0; i < vals.length; i++)
        {
            Object o = vals[i];
            per.append(i).append(':').append(isString(o)).append(isInteger(o)).append(isLeaf(o)).append(isBase(o))
               .append(isLone(o)).append(castString(o)).append(castLeaf(o)).append(' ')
               .append(patternLen(o)).append(' ').append(patternLeaf(o)).append(' ').append(otherClass(o)).append(' ')
               .append(otherValue(o, vals[(i + 3) % vals.length])).append(' ').append(joined(o, true)).append('\n');
        }
        System.out.print(per);
    }
}
