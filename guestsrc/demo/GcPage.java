/*
 * Copyright (c) 2026 Joseph Kulig
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package demo;

import jdk.internal.misc.MetalStats;

/**
 * The garbage collector's counters as several short pages instead of one long one: {@code /gc} is the summary and
 * the list of groups, {@code /gc/<group>} is one group, {@code /gc/all} is every group on one page, and
 * {@code /gc/raw} is every counter as a line of text with its value a plain number (what a script reads). A group
 * begins at the row named in {@link #GROUPS} and runs to the next group's first row, so a
 * counter added to {@code MetalStats.GC_NAMES} lands in the group of the row before it; a first row that is no
 * longer in the list leaves its rows with the group before.
 */
final class GcPage
{
    private GcPage()
    {
    }

    /** Each group: its path under {@code /gc/}, its title, and the name of its first row. */
    private static final String[][] GROUPS = {
        { "summary", "Summary", "collections" },
        { "stacks", "Stack roots and reference maps", "reference-map shadow checks (gcmaps=1/2)" },
        { "heap", "Heap trace checks and refused words", "heap shadow checks (S6; gcheap=2)" },
        { "census", "Generational census and identity hashes", "generational census on (S7-0; gcgen=1)" },
        { "barrier", "Write barrier and pretenuring", "write barrier compiled in (S7-2)" },
        { "nursery", "Nursery and minor collections", "nursery (S7-4a; gcnursery=1, 2 = verify)" },
        { "full", "Full collections: phases and stack walks", "frame lookups by stack walks, all collections" },
        { "bitmap", "Block-start bitmap and crossing map", "bitmap builds asked by outside the stack walk" },
        { "trace", "Full trace", "full trace: first drain, from the roots (us)" },
        { "sweep", "Arena sweep, cores 1-3", "arena sweep, core 1: clearing its free lists (us)" },
        { "remset", "Remembered set and whole-object logs", "remembered set: reference arrays scanned whole" },
        { "parallel", "Parallel drains", "parallel drains (gcpar=1)" },
        { "guarantee", "Promotion guarantee",
          "promotion guarantee: minors that went on as full because the mature heap could not take every nursery" },
        { "why", "Why full collections started",
          "why full collections started: no reason stored (System.gc, the loader's reset, a probe)" },
    };

    /** The page at {@code path} ({@code /gc}, {@code /gc/all} or {@code /gc/<group>}), or null when there is none. */
    static String render(String path, String now)
    {
        String[] names = MetalStats.names(MetalStats.GC);
        long[] v = MetalStats.read(MetalStats.GC);
        int[] start = starts(names);
        if (path.equals("/gc") || path.equals("/gc/"))
        {
            return index(now, names, v, start);
        }
        String slug = path.substring("/gc/".length());
        if (slug.equals("all"))
        {
            return all(now, names, v, start);
        }
        if (slug.equals("raw"))
        {
            return raw(now, names, v);
        }
        int g = 0;
        while (g < GROUPS.length)
        {
            if (GROUPS[g][0].equals(slug) && start[g] >= 0)
            {
                StringBuilder sb = new StringBuilder();
                open(sb, "Garbage collector: " + GROUPS[g][1], now, start);
                table(sb, names, v, start[g], end(start, g, names.length));
                sb.append(WebServerDemo.FOOT);
                return sb.toString();
            }
            g = g + 1;
        }
        return null;
    }

    /** The summary rows, then every other group as a link. */
    private static String index(String now, String[] names, long[] v, int[] start)
    {
        StringBuilder sb = new StringBuilder();
        open(sb, "Garbage collector", now, start);
        table(sb, names, v, start[0], end(start, 0, names.length));
        sb.append("<h2>More counters</h2>\n<table>\n");
        int g = 1;
        while (g < GROUPS.length)
        {
            if (start[g] >= 0)
            {
                sb.append("<tr><td><a href=\"/gc/").append(GROUPS[g][0]).append("\">")
                        .append(WebServerDemo.escape(GROUPS[g][1])).append("</a></td><td class=\"n\">")
                        .append(end(start, g, names.length) - start[g]).append(" rows</td></tr>\n");
            }
            g = g + 1;
        }
        sb.append("</table>\n<p><a href=\"/gc/all\">Every counter on one page</a>, or ");
        sb.append("<a href=\"/gc/raw\">as plain numbers</a> for a script.</p>\n").append(WebServerDemo.FOOT);
        return sb.toString();
    }

    /** Every group under its own heading. */
    private static String all(String now, String[] names, long[] v, int[] start)
    {
        StringBuilder sb = new StringBuilder();
        open(sb, "Garbage collector: every counter", now, start);
        int g = 0;
        while (g < GROUPS.length)
        {
            if (start[g] >= 0)
            {
                sb.append("<h2>").append(WebServerDemo.escape(GROUPS[g][1])).append("</h2>\n");
                table(sb, names, v, start[g], end(start, g, names.length));
            }
            g = g + 1;
        }
        sb.append(WebServerDemo.FOOT);
        return sb.toString();
    }

    /** Every counter as one line of text: its name as it is in the list, its value a plain number. For a script. */
    private static String raw(String now, String[] names, long[] v)
    {
        StringBuilder sb = new StringBuilder();
        sb.append(WebServerDemo.head("Garbage collector: raw")).append("<pre>\n");
        int i = 0;
        while (i < names.length)
        {
            sb.append(WebServerDemo.escape(names[i])).append(' ').append(v[i]).append('\n');
            i = i + 1;
        }
        sb.append("</pre>\n").append(WebServerDemo.FOOT);
        return sb.toString();
    }

    /** The head, the title, the time and the links between the groups. */
    private static void open(StringBuilder sb, String title, String now, int[] start)
    {
        sb.append(WebServerDemo.head(title)).append("<h1>").append(WebServerDemo.escape(title)).append("</h1>\n");
        sb.append("<p><small>").append(WebServerDemo.escape(now)).append("</small></p>\n<nav>");
        sb.append("<a href=\"/gc\">summary</a>");
        int g = 1;
        while (g < GROUPS.length)
        {
            if (start[g] >= 0)
            {
                sb.append("<a href=\"/gc/").append(GROUPS[g][0]).append("\">").append(GROUPS[g][0]).append("</a>");
            }
            g = g + 1;
        }
        sb.append("<a href=\"/gc/all\">all</a></nav>\n");
    }

    private static void table(StringBuilder sb, String[] names, long[] v, int from, int to)
    {
        sb.append("<table>\n");
        int i = from;
        while (i < to)
        {
            WebServerDemo.row(sb, names[i], v[i]);
            i = i + 1;
        }
        sb.append("</table>\n");
    }

    /** Where each group's first row is in {@code names}; -1 for a group whose first row is not there. */
    private static int[] starts(String[] names)
    {
        int[] start = new int[GROUPS.length];
        int g = 0;
        while (g < GROUPS.length)
        {
            start[g] = -1;
            int i = 0;
            while (i < names.length && start[g] < 0)
            {
                if (names[i].equals(GROUPS[g][2]))
                {
                    start[g] = i;
                }
                i = i + 1;
            }
            g = g + 1;
        }
        return start;
    }

    /** One past group {@code g}'s last row: the first row of the next group that has one. */
    private static int end(int[] start, int g, int n)
    {
        int next = g + 1;
        while (next < start.length)
        {
            if (start[next] > start[g])
            {
                return start[next];
            }
            next = next + 1;
        }
        return n;
    }
}
