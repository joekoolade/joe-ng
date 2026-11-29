/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-29
 */
package writer;

/**
 * O3-2a: leaf callees in ANOTHER class that name their own constant pool (statics, a string literal), for
 * {@link OptShapes#shapeCrossPool}. Inlined into the caller, their pool operands must resolve against THIS
 * class's pool, not the caller's. No {@code <clinit>}: the inliner refuses a callee whose class initializes.
 */
final class OptShapesPool
{
    static int base;
    static long total;

    private OptShapesPool()
    {
    }

    static int bump(int x)
    {
        base = base + x;
        return base;
    }

    static long add(long v)
    {
        total = total + v;
        return total;
    }

    static String name()
    {
        return "pool";
    }
}
