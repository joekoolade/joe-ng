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
import java.util.ArrayList;
import java.util.function.DoubleSupplier;
import java.util.function.IntBinaryOperator;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The opt tier creates lambdas itself now (A64Select.lambda: allocate, the synthetic TIB, the captures raw). Every
 * answer must equal the host's: no captures, one of each kind (int, long, float, double, reference), many at once,
 * a captured {@code this}, a method reference, a lambda made in a loop that a collection runs through while the
 * lambdas alone hold young objects, lambdas stored in a list and called later. In methods hot enough for the board
 * to recompile them.
 */
public final class OptLambdaProbe
{
    int base = 7;

    static final class Node
    {
        final int v;
        final Node next;

        Node(int v, Node next)
        {
            this.v = v;
            this.next = next;
        }
    }

    static int none()
    {
        IntSupplier s = () -> 42;
        return s.getAsInt();
    }

    static long kinds(int i, long l, float f, double d, String s)
    {
        LongSupplier ls = () -> i + l + (long) f + (long) d + s.length();
        DoubleSupplier ds = () -> i * 0.5 + l + f + d;
        return ls.getAsLong() + (long) ds.getAsDouble();
    }

    static int many(int a, int b, int c, int d, int e, int f, int g, int h, int i, int j)
    {
        IntSupplier s = () -> a + 2 * b + 3 * c + 4 * d + 5 * e + 6 * f + 7 * g + 8 * h + 9 * i + 10 * j;
        return s.getAsInt();
    }

    int withThis(int k)
    {
        IntSupplier s = () -> base * k;
        return s.getAsInt();
    }

    static int methodRef(int a, int b)
    {
        IntBinaryOperator op = Math::max;
        return op.applyAsInt(a, b);
    }

    /** A chain of young Nodes held only by the lambdas, through allocation enough to run minor collections. */
    static long churn(int n)
    {
        ArrayList<Supplier<Node>> keep = new ArrayList<>();
        Node head = null;
        for (int i = 0; i < n; i++)
        {
            head = new Node(i, head);
            Node captured = head;
            keep.add(() -> captured);
            int[] junk = new int[64];                         // pressure: forces minors with lambdas live
            junk[i & 63] = i;
        }
        long sum = 0;
        for (int i = 0; i < keep.size(); i++)
        {
            Node m = keep.get(i).get();
            sum += m.v;
            if (m.next != null)
            {
                sum += m.next.v;
            }
        }
        return sum;
    }

    public static void main(String[] args)
    {
        OptLambdaProbe p = new OptLambdaProbe();
        long a = 0;
        for (int r = 0; r < 20000; r++)
        {
            a += none();
            a += kinds(r, r * 3L, r * 0.25f, r * 1.5, "abc");
            a += many(r, 1, 2, 3, 4, 5, 6, 7, 8, r & 7);
            a += p.withThis(r & 15);
            a += methodRef(r, 9999);
        }
        System.out.println("calls " + a);
        long c = 0;
        for (int r = 0; r < 40; r++)
        {
            c += churn(5000);
        }
        System.out.println("churn " + c);
    }
}
