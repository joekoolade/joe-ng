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
package vm;

import magic.Address;

/**
 * The {@code <clinit>} records of one class, found by its blob base instead of by scanning every record
 * ({@link ClassInitializer}'s {@code clinit*} tables). The initialization checks -- is one pending, claimed, in
 * flight -- each scanned all records comparing bases, once per class per batch in {@code Loader.loadAllLocked}, so a
 * batch cost classes x records. A production VM keeps that state on the class itself (HotSpot's
 * {@code InstanceKlass::_init_state}); here the records stay where they are and this maps a base to its first record,
 * with the rest of that base's records chained in record order, so every walk visits exactly the records the scan
 * matched, in the same order. Records are only ever appended, and all of them are dropped together per launch
 * ({@link #reset}).
 */
final class ClinitIndex
{
    private ClinitIndex()
    {
    }

    /** Open-addressed slots: twice {@code Loader.MAXBLOB}, a power of two. */
    private static final int SLOTS = 8192;

    private static long[] key;        // blob base, 0 = empty
    private static int[] first;       // first record of that base
    private static int[] last;        // last record of that base (appends go after it)
    private static int[] next;        // per record: the next record of the same base, or -1

    /** Per launch, beside the record tables: no record is indexed. */
    static void reset()
    {
        key = new long[SLOTS];
        first = new int[SLOTS];
        last = new int[SLOTS];
        next = new int[Loader.MAXBLOB];
        int s = 0;
        while (s < SLOTS)
        {
            key[s] = 0L;                                  // explicit, as the record tables are
            s += 1;
        }
    }

    /** Record {@code i} (just filled in) belongs to the class whose blob is at {@code base}. */
    static void add(int i, Address base)
    {
        long b = base.toLong();
        next[i] = -1;
        int s = slotOf(b);
        if (key[s] == 0L)
        {
            first[s] = i;
            last[s] = i;
            key[s] = b;                                   // last: a reader that sees the key sees the record
            return;
        }
        next[last[s]] = i;
        last[s] = i;
    }

    /** The first record of the class whose blob is at {@code base}, or -1. */
    static int firstOf(Address base)
    {
        if (key == null)
        {
            return -1;
        }
        long b = base.toLong();
        int s = slotOf(b);
        return key[s] == b ? first[s] : -1;
    }

    /** The record after {@code i} of the same class, or -1. */
    static int nextOf(int i)
    {
        return next[i];
    }

    /** The slot holding {@code b}, or the empty one where it would go. */
    private static int slotOf(long b)
    {
        int s = (int) (((b >>> 3) * 0x9E3779B97F4A7C15L) >>> 51);   // 13 bits = SLOTS
        while (key[s] != 0L && key[s] != b)
        {
            s = (s + 1) & (SLOTS - 1);
        }
        return s;
    }
}
