/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2026-12-06
 */

/**
 * StringLatin1.equals is baked by hand (writer.BodyIntrinsics): eight bytes a load, the last partial word's bytes past
 * the length shifted out. Every length 0..40 against a copy (equal), against a copy differing in ONE byte at every
 * position -- the first, the last of each word, the last byte of a partial word -- against a string one longer and
 * one shorter, against itself, against a substring with the same contents, with high Latin-1 bytes; in a loop hot
 * enough for the board to recompile the callers. Every count must equal the host's.
 */
public final class Latin1EqualsProbe
{
    static String make(int n, int seed)
    {
        char[] c = new char[n];
        for (int i = 0; i < n; i++)
        {
            c[i] = (char) (0x41 + ((i * 7 + seed) % 26) + ((i % 5 == 0) ? 0x80 : 0));   // some bytes >= 0x80
        }
        return new String(c);
    }

    static String flip(String s, int at)
    {
        char[] c = s.toCharArray();
        c[at] = (char) (c[at] ^ 0x01);
        return new String(c);
    }

    static int check(Object a, Object b)
    {
        return a.equals(b) ? 1 : 0;
    }

    public static void main(String[] args)
    {
        int rounds = 300;
        long total = 0;
        StringBuilder out = new StringBuilder();
        for (int n = 0; n <= 40; n++)
        {
            String s = make(n, n);
            String copy = new String(s.toCharArray());
            String longer = make(n + 1, n);
            String wrapped = "<" + s + ">";
            String inner = wrapped.substring(1, 1 + n);
            int same = 0;
            int differ = 0;
            int lengths = 0;
            for (int r = 0; r < rounds; r++)
            {
                same += check(s, copy) + check(copy, s) + check(s, s) + check(s, inner);
                for (int at = 0; at < n; at++)
                {
                    String f = flip(s, at);
                    differ += check(s, f) + check(f, s) + check(f, flip(copy, at));
                }
                lengths += check(s, longer) + check(longer.substring(0, n), s) + (n > 0 ? check(s, s.substring(1)) : 0);
            }
            total += same + differ + lengths;
            out.append(n).append(": same ").append(same / rounds).append(" differ ").append(differ / rounds)
               .append(" lengths ").append(lengths / rounds).append('\n');
        }
        System.out.print(out);
        System.out.println("total " + total);
    }
}
