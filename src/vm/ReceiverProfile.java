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
package vm;

import magic.Address;
import magic.DataReference;
import magic.DataReferenceArray;

/**
 * O4-4a: receiver-type profiles for the virtual and interface call sites of COUNTED Baseline bodies -- HotSpot's
 * {@code ReceiverTypeData} cut to one row and no hit count: the first receiver TIB the site saw, and how often it
 * saw another (to {@code Baseline.PROFILE_MISS_CAP}). A call with the row's type writes nothing, which is what keeps
 * the profile affordable in bodies that never get hot ({@code Baseline.emitReceiverProfile}). The hot recompile
 * reads the row. A row is 32 bytes in a mature data CHUNK of {@link #CHUNK_ROWS}, made as rows are needed (its
 * address is baked into code, so it never moves). One 2 MiB table made up front moved a ~123 ms major collection
 * into the Pi's define in 2 of 7 runs; the Pi uses ~12,100 rows (387 KB):
 * <pre>
 *   +0   the counter cell of the body that owns the site
 *   +8   the site's bytecode index
 *   +16  the first receiver's TIB (0 = the site never ran)
 *   +24  calls with another type, to the cap
 * </pre>
 * Without hits there is no percentage: a site is MONOMORPHIC (no other type ever), RARELY OTHER (some, under the
 * cap) or POLYMORPHIC (the cap reached). The miss count races between cores and may lose an increment, as HotSpot's
 * counters do; a profile is a hint, never a fact the code relies on.
 */
final class ReceiverProfile
{
    static final int ROW_BYTES = 32;
    static final int CHUNK_ROWS = 2048;          // 64 KiB
    static final int MAX_ROWS = 65536;           // 32 chunks; SslEngineProbe makes 30,689

    /** {@code optprof=0}: Baseline emits no profiling. */
    static boolean on = true;

    private static DataReferenceArray chunks;          // the collector keeps each chunk alive through it
    private static int nRows;

    static int rowsFull;          // sites left unprofiled: the table was full
    static int sites;             // rows read by recompiles
    static int unreached;         // ... the site never ran
    static int mono;              // ... one receiver type only
    static int major;             // ... another type now and then, under the cap
    static int poly;              // ... other types to the cap

    private ReceiverProfile()
    {
    }

    /**
     * The row for the site at {@code bci} of the body counted in {@code cell}, made on first asking and the same row
     * after (Baseline lowers a body more than once and the address it bakes must agree); 0 = none. Under the
     * loader lock, like every compile.
     */
    static long rowFor(long cell, int bci)
    {
        if (cell == 0L || !on)
        {
            return 0L;
        }
        if (chunks == null)
        {
            chunks = DataReferenceArray.create(MAX_ROWS / CHUNK_ROWS);
        }
        long first = Address.fromLong(cell).plus(OptJit.CELL_ROWS).loadLong();
        if (first != 0L)
        {
            int k = (int) first - 1;
            while (k < nRows)
            {
                Address r = row(k);
                if (r.loadLong() == cell && r.plus(8L).loadLong() == (long) bci)
                {
                    return r.toLong();
                }
                k += 1;
            }
        }
        if (nRows >= MAX_ROWS)
        {
            rowsFull += 1;
            return 0L;
        }
        if (nRows % CHUNK_ROWS == 0)
        {
            chunks.set(nRows / CHUNK_ROWS, Heap.allocData(CHUNK_ROWS * ROW_BYTES));
        }
        if (first == 0L)
        {
            Address.fromLong(cell).plus(OptJit.CELL_ROWS).store((long) nRows + 1L);
        }
        Address r = row(nRows);
        nRows += 1;
        r.store(cell);
        r.plus(8L).store((long) bci);
        r.plus(16L).store(0L);
        r.plus(24L).store(0L);
        return r.toLong();
    }

    /** Tally the rows of the body counted in {@code cell}, as its recompile reads them. */
    static void tally(Address cell)
    {
        long first = cell.plus(OptJit.CELL_ROWS).loadLong();
        if (first == 0L)
        {
            return;
        }
        int k = (int) first - 1;
        while (k < nRows)
        {
            Address r = row(k);
            if (r.loadLong() == cell.toLong())
            {
                sites += 1;
                long misses = r.plus(24L).loadLong();
                if (r.plus(16L).loadLong() == 0L)
                {
                    unreached += 1;
                }
                else if (misses == 0L)
                {
                    mono += 1;
                }
                else if (misses < (long) compiler.Baseline.PROFILE_MISS_CAP)
                {
                    major += 1;
                }
                else
                {
                    poly += 1;
                }
            }
            k += 1;
        }
    }

    /** O4-4b: the counter cell of the body being recompiled (its rows are what {@link #monoTib} reads); 0 = none. */
    static long reading;

    /**
     * O4-4b: the one receiver TIB the site at {@code bci} of the body being recompiled ever saw, or 0 (no row, never
     * ran, or another type seen). Under the loader lock.
     */
    static long monoTib(int bci)
    {
        if (reading == 0L)
        {
            return 0L;
        }
        long first = Address.fromLong(reading).plus(OptJit.CELL_ROWS).loadLong();
        if (first == 0L)
        {
            return 0L;
        }
        int k = (int) first - 1;
        while (k < nRows)
        {
            Address r = row(k);
            if (r.loadLong() == reading && r.plus(8L).loadLong() == (long) bci)
            {
                return r.plus(24L).loadLong() == 0L ? r.plus(16L).loadLong() : 0L;
            }
            k += 1;
        }
        return 0L;
    }

    /** Rows made. */
    static int rows()
    {
        return nRows;
    }

    private static Address row(int k)
    {
        return chunks.get(k / CHUNK_ROWS).toAddress().plus((long) (k % CHUNK_ROWS) * ROW_BYTES);
    }
}
