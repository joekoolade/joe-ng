/*
 * Copyright (c) 2027 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2027-01-01
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package compiler.opt;

/**
 * A small escape analysis, for one purpose: finding the calls whose receiver no other thread can reach, so a
 * synchronized callee inlined there needs no monitor ({@link CalleeBodies#unlockedBody}).
 *
 * <p>An object stays LOCAL to a method when every use of it is one of: the object of a field read or write (never
 * the value written), a monitor enter or exit, a null or identity test, an {@code instanceof}, or the receiver of
 * a statically bound call whose callee keeps its own receiver local ({@link CalleeBodies#keepsReceiver}, the
 * same test one level down). Anything else -- stored anywhere, passed as an argument, returned, thrown, merged
 * in a phi, kept in a home slot a handler could read back under another name -- is an escape. The test is
 * flow-insensitive: one escape anywhere in the method and the object is not local anywhere.
 *
 * <p>Nothing here speculates, and a deoptimization needs no repair: an inlined body never deoptimizes, and the
 * caller's own state holds the object like any other reference.
 */
public final class Escape
{
    private Escape()
    {
    }

    /** The most callee summaries one method's analysis may ask for (each compiles a callee's IR). */
    static final int MAX_QUERIES = 12;

    private static final int[] NONE = new int[0];

    /**
     * The bytecode offsets of {@code g}'s invokes whose receiver is an object {@code g} allocates and that stays
     * local to it.
     */
    public static int[] localReceiverCalls(Graph g, CalleeBodies bodies)
    {
        int[] out = NONE;
        int n = 0;
        int[] budget = new int[] { MAX_QUERIES };
        for (int b = 0; b < g.nBlocks; b++)
        {
            Block blk = g.blocks[b];
            for (int i = 0; i < blk.nCode; i++)
            {
                Instr x = blk.code[i];
                if (x.removed || x.forward != null || x.op != Op.NEW || !receives(g, x))
                {
                    continue;
                }
                if (!local(g, x, bodies, budget))
                {
                    continue;
                }
                for (int c = 0; c < g.nBlocks; c++)
                {
                    Block cb = g.blocks[c];
                    for (int j = 0; j < cb.nCode; j++)
                    {
                        Instr y = cb.code[j];
                        if (!y.removed && y.forward == null && receiverCall(y) && Instr.resolve(y.in[0]) == x)
                        {
                            if (n == out.length)
                            {
                                int[] bigger = new int[n * 2 + 4];
                                for (int k = 0; k < n; k++)
                                {
                                    bigger[k] = out[k];
                                }
                                out = bigger;
                            }
                            out[n] = y.bci;
                            n += 1;
                        }
                    }
                }
            }
        }
        int[] exact = new int[n];
        for (int k = 0; k < n; k++)
        {
            exact[k] = out[k];
        }
        return exact;
    }

    /** Whether {@code g}'s receiver (parameter 0 of an instance method) stays local to it. */
    public static boolean receiverStaysLocal(Graph g, CalleeBodies bodies)
    {
        if (g.isStatic)
        {
            return false;
        }
        int[] budget = new int[] { MAX_QUERIES };
        for (int b = 0; b < g.nBlocks; b++)
        {
            Block blk = g.blocks[b];
            for (int i = 0; i < blk.nCode; i++)
            {
                Instr x = blk.code[i];
                if (!x.removed && x.forward == null && x.op == Op.PARAM && x.aux == 0L && !local(g, x, bodies, budget))
                {
                    return false;
                }
            }
        }
        return true;
    }

    /** An invokevirtual or invokespecial: a call with a receiver that can bind statically. */
    private static boolean receiverCall(Instr y)
    {
        return y.op == Op.INVOKE && (y.aux2 == 0xB6 || y.aux2 == 0xB7) && y.in != null && y.in.length > 0;
    }

    /** Whether {@code obj} is the receiver of a call other than a constructor: something there could be to elide. */
    private static boolean receives(Graph g, Instr obj)
    {
        for (int b = 0; b < g.nBlocks; b++)
        {
            Block blk = g.blocks[b];
            for (int i = 0; i < blk.nCode; i++)
            {
                Instr y = blk.code[i];
                if (!y.removed && y.forward == null && y.op == Op.INVOKE && y.aux2 == 0xB6 && y.in != null
                    && y.in.length > 0 && Instr.resolve(y.in[0]) == obj)
                {
                    return true;
                }
            }
        }
        return false;
    }

    /** The test of the class comment, for {@code obj} in {@code g}. Structure first: a callee is asked about only
     *  when nothing in this method already lets the object out. */
    private static boolean local(Graph g, Instr obj, CalleeBodies bodies, int[] budget)
    {
        for (int pass = 0; pass < 2; pass++)
        {
            for (int b = 0; b < g.nBlocks; b++)
            {
                Block blk = g.blocks[b];
                for (int i = 0; i < blk.nPhis; i++)
                {
                    Instr p = blk.phis[i];
                    if (!p.removed && p.forward == null && reads(p, obj) >= 0)
                    {
                        return false;
                    }
                }
                for (int i = 0; i < blk.nCode; i++)
                {
                    Instr y = blk.code[i];
                    if (y.removed || y.forward != null || y.in == null)
                    {
                        continue;
                    }
                    for (int k = 0; k < y.in.length; k++)
                    {
                        if (Instr.resolve(y.in[k]) != obj)
                        {
                            continue;
                        }
                        if (receiverCall(y) && k == 0 && reads(y, obj) == 0 && readCount(y, obj) == 1)
                        {
                            if (pass == 1)
                            {
                                if (budget[0] <= 0)
                                {
                                    return false;
                                }
                                budget[0] -= 1;
                                if (!bodies.keepsReceiver((int) y.aux, y.aux2 == 0xB6))
                                {
                                    return false;
                                }
                            }
                        }
                        else if (!harmless(y, k))
                        {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    /** A use that cannot let the object out: operand {@code k} of {@code y}. */
    private static boolean harmless(Instr y, int k)
    {
        int op = y.op;
        if (op == Op.GETFIELD || op == Op.PUTFIELD)
        {
            return k == 0;                                   // the object read or written, never the value stored
        }
        return op == Op.MONITORENTER || op == Op.MONITOREXIT || op == Op.IF || op == Op.INSTANCEOF;
    }

    /** The first operand of {@code y} that is {@code obj}, or -1. */
    private static int reads(Instr y, Instr obj)
    {
        if (y.in == null)
        {
            return -1;
        }
        for (int k = 0; k < y.in.length; k++)
        {
            if (Instr.resolve(y.in[k]) == obj)
            {
                return k;
            }
        }
        return -1;
    }

    private static int readCount(Instr y, Instr obj)
    {
        int n = 0;
        for (int k = 0; k < y.in.length; k++)
        {
            if (Instr.resolve(y.in[k]) == obj)
            {
                n += 1;
            }
        }
        return n;
    }
}
