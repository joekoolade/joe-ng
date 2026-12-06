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

/**
 * The opt tier's failed null and bounds checks throw through one shared call (A64Select.throwNew -> VM.throwNpe /
 * VM.throwAioobe) when no handler of the compiled method covers them; the helper throws from the call site. Every
 * answer must equal the host's: a throw caught by the caller; a small callee (inlined) throwing inside the caller's
 * try, where the CALLER's handler must catch it; the handler reading values live across the throw in a loop (the
 * callee-saved registers the unwinder restores); a check inside the method's own try (the old path); and the top
 * frame's method and line of each kind. In loops hot enough for the board to recompile them.
 */
public final class SharedThrowProbe
{
    static int[] data = { 3, 1, 4, 1, 5, 9, 2, 6 };

    static final class Box
    {
        int v;

        Box(int v)
        {
            this.v = v;
        }
    }

    /** No handler here: both checks take the shared path when compiled. */
    static int at(int[] a, int i)
    {
        return a[i];
    }

    static int val(Box b)
    {
        return b.v;
    }

    /** The callee above is small enough to inline; this method's try covers the inlined checks. */
    static long callerCatches(int n)
    {
        long sum = 0;
        long live1 = 7;
        long live2 = 11;
        Box[] boxes = { new Box(1), null, new Box(3) };
        for (int r = 0; r < n; r++)
        {
            live1 = live1 * 31 + r;
            live2 = live2 ^ (live1 >>> 3);
            try
            {
                sum += at(data, r % 10);                     // 8 and 9 are out of bounds
                sum += val(boxes[r % 3]);                    // every third is null
            }
            catch (ArrayIndexOutOfBoundsException e)
            {
                sum += 1000 + (live1 & 0xFF) + (live2 & 0xF);
            }
            catch (NullPointerException e)
            {
                sum += 2000 + (live1 & 0x7F) + (live2 & 0x7);
            }
        }
        return sum + live1 + live2;
    }

    /** The check sits inside this method's own try: the handler is local. */
    static long ownTry(int n)
    {
        long sum = 0;
        for (int r = 0; r < n; r++)
        {
            int[] a = (r & 3) == 0 ? null : data;
            try
            {
                sum += a[r % 9];
            }
            catch (NullPointerException e)
            {
                sum += 5;
            }
            catch (ArrayIndexOutOfBoundsException e)
            {
                sum += 7;
            }
        }
        return sum;
    }

    /** Not inlined (too big to inline): a throw that leaves the method, caught one frame up. */
    static long deep(int[] a, int i, Box b)
    {
        long s = 0;
        for (int k = 0; k < 4; k++)
        {
            s = s * 3 + k;
            s = s ^ (s << 7);
            s = s + (s >>> 5);
            s = s * 17 + k;
        }
        return s + a[i] + b.v;
    }

    static long caughtAbove(int n)
    {
        long sum = 0;
        Box one = new Box(1);
        for (int r = 0; r < n; r++)
        {
            try
            {
                sum += deep(r % 5 == 0 ? null : data, r % 11, r % 7 == 0 ? null : one) & 0xFFFF;
            }
            catch (RuntimeException e)
            {
                sum += e instanceof NullPointerException ? 3 : 4;
            }
        }
        return sum;
    }

    static String top(Throwable t)
    {
        StackTraceElement[] st = t.getStackTrace();
        if (st.length == 0)
        {
            return "no frames";
        }
        return st[0].getMethodName() + ":" + st[0].getLineNumber();
    }

    public static void main(String[] args)
    {
        int rounds = 20;
        long a = 0;
        long b = 0;
        long c = 0;
        for (int k = 0; k < rounds; k++)
        {
            a += callerCatches(2000);
            b += ownTry(2000);
            c += caughtAbove(2000);
        }
        System.out.println("callerCatches " + a / rounds);
        System.out.println("ownTry " + b / rounds);
        System.out.println("caughtAbove " + c / rounds);
        String npe = "none";
        String oob = "none";
        String npeDeep = "none";
        try
        {
            val(null);
        }
        catch (NullPointerException e)
        {
            npe = top(e);
        }
        try
        {
            at(data, 8);
        }
        catch (ArrayIndexOutOfBoundsException e)
        {
            oob = top(e);
        }
        try
        {
            deep(data, 0, null);
        }
        catch (NullPointerException e)
        {
            npeDeep = top(e);
        }
        System.out.println("npe at " + npe);
        System.out.println("oob at " + oob);
        System.out.println("npe deep at " + npeDeep);
    }
}
