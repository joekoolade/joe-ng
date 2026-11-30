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

import magic.Uninterruptible;

/**
 * JIT methods a collection found on a stack with no reference map ({@link LazyMaps}): the walk scanned their frames
 * conservatively and notes each method's code start here, so the next lazy compile builds its map. The collector
 * must not allocate, so the queue is a fixed array allocated by {@link #init}; past its capacity a method is simply
 * not noted -- its frames stay conservative, which is correct, and the next collection that sees one notes it again.
 */
final class MapQueue implements Uninterruptible
{
    private MapQueue()
    {
    }

    static final int CAP = 256;
    static long[] q;
    static int n;
    static long dropped;

    /** Allocate the queue (before any collection walks a stack). */
    static void init()
    {
        if (q == null)
        {
            q = new long[CAP];
        }
    }

    /** Note JIT method {@code start} (a code-arena address) as wanting a map; no-op if already noted. */
    static void note(long start)
    {
        if (q == null || start < Heap.CODE_BASE || start >= Heap.CODE_LIMIT)
        {
            return;
        }
        int i = 0;
        while (i < n)
        {
            if (q[i] == start)
            {
                return;
            }
            i += 1;
        }
        if (n >= CAP)
        {
            dropped += 1L;
            return;
        }
        q[n] = start;
        n += 1;
    }
}
