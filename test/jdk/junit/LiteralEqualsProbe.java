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
 * The board's opt tier compares {@code s.equals("lit")} at the site for a literal of 0..8 Latin-1 characters
 * (A64Select.literalEquals): coders, the value array's length, one masked word. Every answer must equal the host's:
 * receivers equal to the literal but not the same object (substring, StringBuilder, new String), one byte off at
 * each position, a prefix, a longer and a shorter string, the empty string, UTF-16 strings, literals with high
 * Latin-1 characters and with NUL (a two-byte modified UTF-8 sequence), lengths 7, 8 and 9 (9 is not specialized),
 * and a null receiver. In loops hot enough for the board to recompile the callers.
 */
public final class LiteralEqualsProbe
{
    static int empty(String s)
    {
        return s.equals("") ? 1 : 0;
    }

    static int one(String s)
    {
        return s.equals("x") ? 1 : 0;
    }

    static int ws(String s)
    {
        return s.equals(" ") || s.equals("\t") || s.equals("\n") || s.equals("\r") ? 1 : 0;
    }

    static int seven(String s)
    {
        return s.equals("abcdefg") ? 1 : 0;
    }

    static int eight(String s)
    {
        return s.equals("abcdefgh") ? 1 : 0;
    }

    static int nine(String s)
    {
        return s.equals("abcdefghi") ? 1 : 0;
    }

    static int high(String s)
    {
        return s.equals("étéÿ") ? 1 : 0;
    }

    static int nul(String s)
    {
        return s.equals("a\u0000b") ? 1 : 0;
    }

    static int utf16(String s)
    {
        return s.equals("Ā") ? 1 : 0;                   // not Latin-1: the ordinary call
    }

    /** The literal as the receiver, AWFY Json's form; the argument may be anything. */
    static int yoda(Object o)
    {
        return " ".equals(o) || "\t".equals(o) ? 1 : ("abcdefgh".equals(o) ? 2 : ("".equals(o) ? 3 : 0));
    }

    static String fresh(String s)
    {
        return new StringBuilder(s).toString();
    }

    static String flip(String s, int at)
    {
        char[] c = s.toCharArray();
        c[at] = (char) (c[at] ^ 1);
        return new String(c);
    }

    public static void main(String[] args)
    {
        String[] lits = { "", "x", " ", "\t", "\n", "\r", "abcdefg", "abcdefgh", "abcdefghi", "étéÿ",
                          "a\u0000b", "Ā" };
        java.util.ArrayList<String> rs = new java.util.ArrayList<>();
        for (String l : lits)
        {
            rs.add(l);
            rs.add(fresh(l));
            rs.add(new String(l.toCharArray()));
            rs.add("<" + l + ">");
            rs.add(("<" + l + ">").substring(1, 1 + l.length()));
            rs.add(l + "z");
            if (l.length() > 0)
            {
                rs.add(l.substring(0, l.length() - 1));
                rs.add(l.substring(1));
                for (int at = 0; at < l.length(); at++)
                {
                    rs.add(flip(l, at));
                }
            }
        }
        rs.add("Āx");
        rs.add("xĀ");
        rs.add(fresh("Ā"));
        int rounds = 2000;
        long[] sums = new long[10];
        Object[] others = { null, Integer.valueOf(32), new StringBuilder(" "), new char[] { ' ' }, new Object(),
                            new String[] { " " } };
        for (int r = 0; r < rounds; r++)
        {
            for (int i = 0; i < rs.size(); i++)
            {
                String s = rs.get(i);
                int w = i + 1;
                sums[0] += (long) empty(s) * w;
                sums[1] += (long) one(s) * w;
                sums[2] += (long) ws(s) * w;
                sums[3] += (long) seven(s) * w;
                sums[4] += (long) eight(s) * w;
                sums[5] += (long) nine(s) * w;
                sums[6] += (long) high(s) * w;
                sums[7] += (long) nul(s) * w;
                sums[8] += (long) utf16(s) * w;
                sums[9] += (long) yoda(s) * w;
            }
            for (int i = 0; i < others.length; i++)
            {
                sums[9] += (long) yoda(others[i]) * (100 + i);
            }
        }
        String[] names = { "empty", "one", "ws", "seven", "eight", "nine", "high", "nul", "utf16", "yoda" };
        for (int j = 0; j < sums.length; j++)
        {
            System.out.println(names[j] + " " + sums[j] / rounds);
        }
        StringBuilder per = new StringBuilder();
        for (int i = 0; i < rs.size(); i++)
        {
            String s = rs.get(i);
            per.append(empty(s)).append(one(s)).append(ws(s)).append(seven(s)).append(eight(s)).append(nine(s))
               .append(high(s)).append(nul(s)).append(utf16(s)).append(yoda(s));
            per.append(i % 8 == 7 ? '\n' : ' ');
        }
        System.out.println(per);
        try
        {
            one(null);
            System.out.println("null: no exception");
        }
        catch (NullPointerException e)
        {
            System.out.println("null: NullPointerException");
        }
    }
}
