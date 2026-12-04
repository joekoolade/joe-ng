/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2026-12-04
 */

/**
 * Unbounded recursion on a SPAWNED thread must throw StackOverflowError, and the thread must go on. A task's stack is
 * a heap block growing down toward its own header; with no limit check, AWFY Havlak's recursion through /run wrote
 * through that header into the heap (STATUS.md "HAVLAK") and every Pi crash looked different. Three overflows in a
 * row prove the limit is re-armed after each catch (the throw lowers it to a floor); allocation and a checked
 * computation after them prove nothing below the stack was written; a bounded deep recursion must not throw. Only
 * booleans are printed: depths differ between the host and the metal.
 */
public final class StackOverflowProbe
{
    static int depth;

    static int down(int n)
    {
        depth = n;
        return down(n + 1) + 1;
    }

    static int bounded(int n)
    {
        if (n == 0)
        {
            return 0;
        }
        return bounded(n - 1) + 1;
    }

    public static void main(String[] args) throws Throwable
    {
        boolean[] caught = new boolean[3];
        int[] depths = new int[3];
        boolean[] after = new boolean[1];
        boolean[] boundedOk = new boolean[1];
        Thread t = new Thread(() ->
        {
            for (int i = 0; i < 3; i += 1)
            {
                try
                {
                    down(0);
                }
                catch (StackOverflowError e)
                {
                    caught[i] = true;
                    depths[i] = depth;
                }
            }
            int[][] grid = new int[200][];
            long sum = 0L;
            for (int i = 0; i < grid.length; i += 1)
            {
                grid[i] = new int[100];
                for (int j = 0; j < 100; j += 1)
                {
                    grid[i][j] = i * j;
                    sum += grid[i][j];
                }
            }
            after[0] = sum == 4950L * 19900L;
            boundedOk[0] = bounded(500) == 500;
        }, "deep");
        t.start();
        t.join();
        System.out.println("overflow 1 caught: " + caught[0]);
        System.out.println("overflow 2 caught: " + caught[1]);
        System.out.println("overflow 3 caught: " + caught[2]);
        System.out.println("each overflow went deep: " + (depths[0] > 100 && depths[1] > 100 && depths[2] > 100));
        System.out.println("heap intact after: " + after[0]);
        System.out.println("bounded recursion of 500 fine: " + boundedOk[0]);
        System.out.println("main goes on: true");
    }
}
