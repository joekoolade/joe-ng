/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-07
 */
import java.util.ArrayList;

/**
 * Pretenuring by Type (vm.Nursery's census, A64Select's old {@code new}): a class whose objects nearly all survive
 * their first minor collection is allocated in the mature heap by opt code. This makes one -- tens of megabytes of
 * {@code Cell}s kept in a list -- and then keeps allocating Cells from a method first called after the flag (so
 * compiled to allocate them old) while storing YOUNG objects
 * into their fields through minor collections, so the write barrier and the remembered set are what keep those young
 * objects alive; garbage churns throughout. Every value is checked at the end. The output must equal the host's.
 */
public final class PretenureProbe
{
    static final class Leaf
    {
        final int v;

        Leaf(int v)
        {
            this.v = v;
        }
    }

    static final class Cell
    {
        final int id;
        Cell next;
        Leaf leaf;
        Object other;

        Cell(int id, Cell next)
        {
            this.id = id;
            this.next = next;
        }
    }

    static Cell make(int id, Cell next)
    {
        return new Cell(id, next);
    }

    /** First called after the census has flagged Cell, so compiled with the old allocation. */
    static Cell makeLater(int id, Cell next)
    {
        return new Cell(id, next);
    }

    static long churn(int n)
    {
        long s = 0;
        for (int i = 0; i < n; i++)
        {
            int[] junk = new int[16];
            junk[i & 15] = i;
            s += junk[i & 15];
        }
        return s;
    }

    public static void main(String[] args)
    {
        ArrayList<Cell> all = new ArrayList<>();
        Cell head = null;
        long junk = 0;
        for (int round = 0; round < 12; round++)
        {
            for (int i = 0; i < 120000; i++)
            {
                head = round < 6 ? make(round * 120000 + i, head) : makeLater(round * 120000 + i, head);
                all.add(head);
                if ((i & 7) == 0)
                {
                    junk += churn(4);
                }
            }
            // young objects stored into (possibly old) Cells: only the barrier keeps them alive
            for (int i = 0; i < all.size(); i += 3)
            {
                Cell c = all.get(i);
                c.leaf = new Leaf(c.id ^ round);
                c.other = (i & 1) == 0 ? new int[] { c.id, round } : "s" + (c.id % 97);
            }
            junk += churn(20000);
        }
        long sum = 0;
        long leaves = 0;
        int n = 0;
        for (Cell c = head; c != null; c = c.next)
        {
            sum += c.id;
            n += 1;
            if (c.leaf != null)
            {
                leaves += c.leaf.v;
            }
            if (c.other instanceof int[] a)
            {
                if (a[0] != c.id)
                {
                    System.out.println("BAD int[] at " + c.id);
                }
                sum += a[1];
            }
            else if (c.other instanceof String s)
            {
                if (!s.equals("s" + (c.id % 97)))
                {
                    System.out.println("BAD string at " + c.id);
                }
            }
        }
        System.out.println("cells " + n + " sum " + sum + " leaves " + leaves + " junk " + junk);
    }
}
