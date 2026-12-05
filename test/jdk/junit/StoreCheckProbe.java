/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2026-12-05
 */

import java.io.Serializable;
import java.util.function.Supplier;

/**
 * The aastore store check is answered inline now: a null value, a null array, an Object[] (anything, arrays and
 * lambdas included), a value whose Type IS the element Type, or a subclass of it by the superclass display. Every
 * other case -- an interface element, an array value (covariance), a lambda into a class-element array, a miss --
 * still asks the runtime, which owns the ArrayStoreException. Each store below goes through an array whose STATIC
 * type is wider than its runtime type (Object[] or A[]), so the compiler cannot prove it safe, and every outcome
 * must equal the host's -- in a loop hot enough for the optimizing tier to recompile it.
 */
public final class StoreCheckProbe
{
    static class A
    {
    }

    static class B extends A implements Runnable
    {
        public void run()
        {
        }
    }

    static class C extends B
    {
    }

    static final class E extends A
    {
    }

    static int store(Object[] arr, Object v)
    {
        try
        {
            arr[0] = v;
            return arr[0] == v ? 1 : 3;
        }
        catch (ArrayStoreException e)
        {
            return 2;
        }
        catch (NullPointerException e)
        {
            return 4;
        }
    }

    static int storeA(A[] arr, A v)
    {
        try
        {
            arr[0] = v;
            return arr[0] == v ? 1 : 3;
        }
        catch (ArrayStoreException e)
        {
            return 2;
        }
    }

    static String message(Object[] arr, Object v)
    {
        try
        {
            arr[0] = v;
            return "stored";
        }
        catch (ArrayStoreException e)
        {
            String m = e.getMessage();
            return "ASE: " + (m != null && m.contains("$$Lambda") ? "<lambda>" : m);
        }
    }

    public static void main(String[] args)
    {
        Supplier<String> lambda = () -> "x";
        Runnable anon = new Runnable()
        {
            public void run()
            {
            }
        };
        Object[] values = {
            null, new Object(), new A(), new B(), new C(), new E(), "str", Integer.valueOf(7), lambda, anon,
            new Object[1], new A[1], new C[1], new int[1], new String[1], new int[1][1]
        };
        String[] vnames = {
            "null", "Object", "A", "B", "C", "E", "String", "Integer", "lambda", "anon",
            "Object[]", "A[]", "C[]", "int[]", "String[]", "int[][]"
        };
        Object[][] arrays = {
            new Object[1], new A[1], new B[1], new C[1], new E[1], new String[1], new Integer[1], new Number[1],
            new Runnable[1], new Supplier[1], new Serializable[1], new CharSequence[1], new Comparable[1],
            new Object[1][], new A[1][], new int[1][], new Cloneable[1]
        };
        for (int a = 0; a < arrays.length; a++)
        {
            StringBuilder sb = new StringBuilder();
            sb.append(arrays[a].getClass().getSimpleName()).append(':');
            for (int v = 0; v < values.length; v++)
            {
                sb.append(' ').append(store(arrays[a], values[v]));
            }
            System.out.println(sb);
        }
        System.out.println("null array " + store(null, "x") + " " + store(null, null));

        A[] as = new C[2];
        System.out.println("A[] as C[]: " + storeA(as, new C()) + storeA(as, new B()) + storeA(as, new A())
                + storeA(as, null) + storeA(as, new E()));

        long h = 0L;
        for (int i = 0; i < 60000; i++)
        {
            Object[] arr = arrays[i % arrays.length];
            h = h * 31L + store(arr, values[(i * 7) % values.length]);
            h = h * 31L + storeA(as, (i & 1) == 0 ? new C() : new B());
        }
        System.out.println("hot " + Long.toHexString(h));

        for (int v = 0; v < values.length; v++)
        {
            System.out.println(vnames[v] + " into C[]: " + message(new C[1], values[v]));
        }
        System.out.println("into int[][]: " + message(new int[1][], new long[1]));
        System.out.println("into Runnable[]: " + message(new Runnable[1], lambda));
    }
}
