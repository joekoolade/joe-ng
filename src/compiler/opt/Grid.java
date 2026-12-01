/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-30
 */
package compiler.opt;

/**
 * Two-dimensional arrays built a row at a time. The tier runs on the board too (O4-1b), so it is compiled by the image
 * writer, which does not lower {@code multianewarray} ({@code Symbols.arrayDescAddr}); {@code new long[a][b]} there
 * fails the build.
 */
final class Grid
{
    private Grid()
    {
    }

    static long[][] longs(int rows, int cols)
    {
        long[][] a = new long[rows][];
        for (int i = 0; i < rows; i++)
        {
            a[i] = new long[cols];
        }
        return a;
    }

    static int[][] ints(int rows, int cols)
    {
        int[][] a = new int[rows][];
        for (int i = 0; i < rows; i++)
        {
            a[i] = new int[cols];
        }
        return a;
    }

    /** {@code new int[rows][cols][]}: each row's entries start null. */
    static int[][][] intRows(int rows, int cols)
    {
        int[][][] a = new int[rows][][];
        for (int i = 0; i < rows; i++)
        {
            a[i] = new int[cols][];
        }
        return a;
    }

    /** {@code a.clone()}: the writer does not lower an array's {@code clone()} either. */
    static long[] copy(long[] a)
    {
        long[] c = new long[a.length];
        for (int i = 0; i < a.length; i++)
        {
            c[i] = a[i];
        }
        return c;
    }
}
