/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-07
 */
package demo;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Enumeration;
import jdk.internal.misc.MetalBoard;
import jdk.internal.misc.MetalStats;

/**
 * A web server on bare metal: stock {@code java.net.ServerSocket} over net.Tcp's passive open. The front page is
 * a welcome message with the current date and time (the wall clock SNTP set at WiFi bring-up), linking to the
 * VM's live statistics: {@code /memory}, {@code /gc}, {@code /locks}, {@code /threads} and {@code /net}, each
 * read from the VM's own counters ({@code jdk.internal.misc.MetalStats}) when the page is asked for. Launched from
 * /etc/init with {@code net=1}; {@code args=} may give the port (default 80) and a zone id (default UTC), e.g.
 * {@code args=80 America/Chicago}.
 *
 * <p>One connection at a time, each answered and closed ({@code Connection: close}). An accepted socket has a read
 * timeout, so a browser's speculative connection that never sends a request cannot hold the server up.
 *
 * <p>It also takes the Pi's boot files over the network -- {@code /version}, {@code PUT /boot/<name>.new},
 * {@code /reboot}, {@code /boot/commit}, {@code /boot/discard} -- see {@link BootUpdate} -- and runs a {@code .jar}
 * or {@code .class} uploaded to it or downloaded by it, at {@code /run} -- see {@link RunPage}.
 */
public class WebServerDemo
{
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, HH:mm:ss z");

    public static void main(String[] args) throws Exception
    {
        int port = 80;
        if (args.length > 0)
        {
            port = Integer.parseInt(args[0]);
        }
        ZoneId zone = ZoneId.of("UTC");
        if (args.length > 1)
        {
            zone = ZoneId.of(args[1]);
        }
        // The first format loads the CLDR locale data (~3.4 MB of bodies to compile, ~2.6 s on the Pi): do it
        // before listening, so the first visitor does not wait for it -- or time out, as curl's 10 s did.
        System.out.println("web: it is " + ZonedDateTime.now(zone).format(WHEN));
        ServerSocket server = new ServerSocket(port);
        System.out.println("web: listening on port " + server.getLocalPort());
        printUrls(server.getLocalPort());

        System.out.println("web: waiting for connections");
        int served = 0;
        while (true)
        {
            Socket s = server.accept();
            served = served + 1;
            int after = BootUpdate.NONE;
            try
            {
                after = serve(s, zone, served);
            }
            catch (Exception e)
            {
                System.out.println("web: #" + served + " " + e);
            }
            finally
            {
                s.close();
            }
            if (after == BootUpdate.REBOOT)
            {
                Thread.sleep(500);                       // let the reply and the FIN leave before the reset
                MetalBoard.reboot();
            }
        }
    }

    /** Read one request, log its first line, and answer it; what to do once the connection is closed. */
    private static int serve(Socket s, ZoneId zone, int n) throws Exception
    {
        s.setSoTimeout(5000);
        Http.Request req = Http.read(s.getInputStream());
        if (req == null)
        {
            System.out.println("web: #" + n + " " + s.getInetAddress().getHostAddress() + " sent no request");
            return BootUpdate.NONE;
        }
        System.out.println("web: #" + n + " " + s.getInetAddress().getHostAddress() + " " + req.line);
        OutputStream out = s.getOutputStream();
        if (!req.complete)
        {
            Http.text(out, "431 Request Header Fields Too Large", "the request head did not end");
            return BootUpdate.NONE;
        }
        int boot = BootUpdate.handle(req, out);
        if (boot >= 0)
        {
            return boot;
        }
        String path = req.path;
        String now = ZonedDateTime.now(zone).format(WHEN);
        if (RunPage.handle(req, out, zone, now))
        {
            return BootUpdate.NONE;
        }
        String status = "200 OK";
        String body;
        if (path.equals("/") || path.equals("/index.html"))
        {
            body = page(now, n);
        }
        else if (path.equals("/memory"))
        {
            body = statsPage("Memory", now, MetalStats.MEMORY);
        }
        else if (path.equals("/gc") || path.startsWith("/gc/"))
        {
            body = GcPage.render(path, now);
            if (body == null)
            {
                status = "404 Not Found";
                body = head("Not found") + "<h1>404</h1><p>No page at " + escape(path) + "</p>\n" + FOOT;
            }
        }
        else if (path.equals("/locks"))
        {
            body = statsPage("Locks", now, MetalStats.LOCKS);
        }
        else if (path.equals("/threads"))
        {
            body = threadsPage(now);
        }
        else if (path.equals("/net"))
        {
            body = statsPage("Network", now, MetalStats.NET);
        }
        else if (path.equals("/prof") || path.startsWith("/prof/"))
        {
            profile(req, out);
            return BootUpdate.NONE;
        }
        else if (path.equals("/boot") || path.equals("/boot/"))
        {
            body = BootPage.render(now, zone);
        }
        else
        {
            status = "404 Not Found";
            body = head("Not found") + "<h1>404</h1><p>No page at " + escape(path) + "</p>\n" + FOOT;
        }
        Http.respond(out, status, "text/html; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
        return BootUpdate.NONE;
    }

    static final String FOOT = "</body></html>\n";

    /**
     * The board profiler (vm.Prof), as plain text for scripts/piprof.sh: {@code /prof?start[&n=<per core>]},
     * {@code /prof?stop}, {@code /prof} (status), {@code /prof/samples?from=<i>} (up to 16384 samples, one
     * {@code core pc lr sp-word} line each, hex), {@code /prof/codemap} (vm.CodeMap's lines) and
     * {@code /prof/code?lo=<hex>&hi=<hex>} (the JIT code arena's 32-bit instruction words in [lo, hi), hex, one a
     * line, to disassemble a body the code map names).
     */
    static void profile(Http.Request req, OutputStream out) throws IOException
    {
        String q = req.query;
        if (req.path.equals("/prof/codemap"))
        {
            Http.respond(out, "200 OK", "text/plain; charset=utf-8", MetalStats.codeMap());
            return;
        }
        if (req.path.equals("/prof/code"))
        {
            long lo = 0L;
            long hi = 0L;
            for (String part : q.split("&"))
            {
                if (part.startsWith("lo="))
                {
                    lo = Long.parseLong(part.substring(3), 16);
                }
                else if (part.startsWith("hi="))
                {
                    hi = Long.parseLong(part.substring(3), 16);
                }
            }
            lo = lo & ~7L;
            int words = (int) Math.min(Math.max(hi - lo, 0L) / 4L + 2L, 65536L);
            long[] w = new long[(words + 1) / 2];
            int n = MetalStats.code(lo, w);
            StringBuilder sb = new StringBuilder(n * 18);
            for (int i = 0; i < n; i++)
            {
                for (int h = 0; h < 2; h++)
                {
                    long a = lo + (long) i * 8L + (long) h * 4L;
                    if (a < hi)
                    {
                        sb.append(Long.toHexString(a)).append(' ')
                          .append(Long.toHexString((w[i] >>> (h * 32)) & 0xFFFFFFFFL)).append('\n');
                    }
                }
            }
            Http.respond(out, "200 OK", "text/plain; charset=utf-8", sb.toString().getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (req.path.equals("/prof/samples"))
        {
            long from = 0L;
            for (String part : q.split("&"))
            {
                if (part.startsWith("from="))
                {
                    from = Long.parseLong(part.substring(5));
                }
            }
            long[] w = new long[4 * 16384];
            int n = MetalStats.profSamples(from, w);
            StringBuilder sb = new StringBuilder(n * 12);
            for (int i = 0; i + 3 < n; i += 4)
            {
                sb.append(w[i]).append(' ').append(Long.toHexString(w[i + 1])).append(' ')
                        .append(Long.toHexString(w[i + 2])).append(' ').append(Long.toHexString(w[i + 3])).append('\n');
            }
            Http.respond(out, "200 OK", "text/plain; charset=utf-8", sb.toString().getBytes(StandardCharsets.UTF_8));
            return;
        }
        long cmd = 2L;
        long perCore = 0L;
        for (String part : q.split("&"))
        {
            if (part.equals("start"))
            {
                cmd = 1L;
            }
            else if (part.equals("stop"))
            {
                cmd = 0L;
            }
            else if (part.startsWith("n="))
            {
                perCore = Long.parseLong(part.substring(2));
            }
        }
        long[] s = MetalStats.prof(cmd, perCore);
        StringBuilder t = new StringBuilder();
        t.append("samples ").append(s[0]).append(" dropped ").append(s[1]).append(" capacity ").append(s[2])
         .append(" on ").append(s[3]).append('\n');
        for (int c = 0; c < 4 && s.length >= 24; c++)
        {
            int b = 4 + c * 5;
            if (s[b] != 0)
            {
                // the core's performance monitors while it ran tasks (vm.Pmu): the Pi only
                t.append("pmu core ").append(c).append(" cycles ").append(s[b]).append(" instructions ").append(s[b + 1])
                 .append(" l1i-refills ").append(s[b + 2]).append(" mispredicts ").append(s[b + 3])
                 .append(" itlb-refills ").append(s[b + 4]).append('\n');
            }
        }
        Http.text(out, "200 OK", t.toString());
    }

    /** The document head, the style and the link bar every page shares. */
    static String head(String title)
    {
        return "<!doctype html>\n"
                + "<html><head><meta charset=\"utf-8\"><title>" + escape(title) + " - joe-ng</title>"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                + "<style>body{font-family:system-ui,sans-serif;margin:3em auto;max-width:44em;padding:0 1em}"
                + "p.t{font-size:1.4em}nav a{margin-right:1em;display:inline-block}h2{font-size:1.1em;margin-top:1.6em}"
                + "table{border-collapse:collapse}td,th{padding:.2em .8em;border-bottom:1px solid #ddd;text-align:left}"
                + "td.n{text-align:right;font-variant-numeric:tabular-nums}</style></head>\n"
                + "<body><nav><a href=\"/\">home</a><a href=\"/memory\">memory</a><a href=\"/gc\">gc</a>"
                + "<a href=\"/locks\">locks</a><a href=\"/threads\">threads</a><a href=\"/net\">network</a>"
                + "<a href=\"/boot\">boot</a><a href=\"/run\">run</a></nav>\n";
    }

    private static String page(String now, int n)
    {
        return head("Welcome")
                + "<h1>Welcome to joe-ng!</h1>\n"
                + "<p>This page is served by a Java VM running bare-metal on a Raspberry Pi 4.</p>\n"
                + "<p class=\"t\">" + escape(now) + "</p>\n"
                + "<p>Live VM statistics: <a href=\"/memory\">memory usage</a>, <a href=\"/gc\">garbage collection</a>, "
                + "<a href=\"/locks\">lock statistics</a>, <a href=\"/threads\">threads</a> and "
                + "<a href=\"/net\">network</a>.</p>\n"
                + "<p>The SD card's <a href=\"/boot\">boot files</a>: upload a new kernel, trial-boot it, "
                + "commit it.</p>\n"
                + "<p><a href=\"/run\">Run a program</a>: upload a <code>.jar</code> or <code>.class</code>, or have "
                + "the board download one, and see what it prints.</p>\n"
                + "<p><small>request #" + n + "</small></p>\n"
                + FOOT;
    }

    /** A name/value table of one MetalStats group, read now. */
    private static String statsPage(String title, String now, int group)
    {
        long[] v = MetalStats.read(group);
        String[] names = MetalStats.names(group);
        StringBuilder sb = new StringBuilder();
        sb.append(head(title)).append("<h1>").append(escape(title)).append("</h1>\n");
        sb.append("<p><small>").append(escape(now)).append("</small></p>\n<table>\n");
        int i = 0;
        while (i < names.length)
        {
            row(sb, names[i], v[i]);
            i = i + 1;
        }
        sb.append("</table>\n").append(FOOT);
        return sb.toString();
    }

    /** The scheduler's summary, then one row per task: its Thread's name where it has one. */
    private static String threadsPage(String now)
    {
        StringBuilder sb = new StringBuilder();
        sb.append(head("Threads")).append("<h1>Threads</h1>\n");
        sb.append("<p><small>").append(escape(now)).append("</small></p>\n<table>\n");
        long[] v = MetalStats.read(MetalStats.THREADS);
        String[] names = MetalStats.THREADS_NAMES;
        int i = 0;
        while (i < names.length)
        {
            row(sb, names[i], v[i]);
            i = i + 1;
        }
        sb.append("</table>\n<h2>Tasks</h2>\n<table>\n");
        sb.append("<tr><th>task</th><th>name</th><th>state</th><th>priority</th><th>core</th><th>daemon</th></tr>\n");
        int count = (int) v[0];
        int t = 0;
        while (t < count)
        {
            long[] r = MetalStats.task(t);
            if (r != null && r[MetalStats.TASK_STATE] != 0)
            {
                sb.append("<tr><td class=\"n\">").append(t).append("</td><td>").append(escape(taskName(t, r)))
                        .append("</td><td>").append(stateName(r)).append("</td><td class=\"n\">")
                        .append(priority(r)).append("</td><td class=\"n\">")
                        .append(r[MetalStats.TASK_ON_CORE] < 0 ? "" : String.valueOf(r[MetalStats.TASK_ON_CORE]))
                        .append("</td><td>").append(daemon(t)).append("</td></tr>\n");
            }
            t = t + 1;
        }
        sb.append("</table>\n").append(FOOT);
        return sb.toString();
    }

    private static String taskName(int t, long[] r)
    {
        Thread th = MetalStats.taskThread(t);
        if (th != null)
        {
            String name = th.getName();                  // null for a Thread the VM wrapped itself (task 0's)
            return name != null ? name : "(unnamed Thread)";
        }
        if (r[MetalStats.TASK_IDLE] != 0)
        {
            return "(idle, core " + r[MetalStats.TASK_AFFINITY] + ")";
        }
        if (t == 0)
        {
            return "(boot)";
        }
        return "(kernel task)";
    }

    private static String stateName(long[] r)
    {
        if (r[MetalStats.TASK_DONE] != 0)
        {
            return "terminated";
        }
        int s = (int) r[MetalStats.TASK_STATE];
        String name = s >= 0 && s < MetalStats.STATE_NAMES.length ? MetalStats.STATE_NAMES[s] : "state " + s;
        if (s == 3)
        {
            long w = r[MetalStats.TASK_WAIT_ON];
            if (w == -1)
            {
                name = "waiting (Object.wait)";
            }
            else if (w == -2)
            {
                name = "blocked on a monitor";
            }
            else if (w == -3)
            {
                name = "parked";
            }
            else if (w >= 0)
            {
                name = "blocked on semaphore " + w;
            }
        }
        return name;
    }

    private static String priority(long[] r)
    {
        long p = r[MetalStats.TASK_PRIO];
        long base = r[MetalStats.TASK_BASE_PRIO];
        return p == base ? String.valueOf(p) : p + " (base " + base + ")";
    }

    private static String daemon(int t)
    {
        Thread th = MetalStats.taskThread(t);
        if (th == null)
        {
            return "";
        }
        return th.isDaemon() ? "yes" : "no";
    }

    /**
     * One table row. A counter whose name ends {@code (us)} or {@code (ms)} is a time: the unit leaves the name
     * and the value is shown with three decimals, in milliseconds below a second and in seconds from there up.
     */
    static void row(StringBuilder sb, String name, long v)
    {
        String label = name;
        String value;
        if (name.endsWith(" (us)"))
        {
            label = name.substring(0, name.length() - 5);
            value = time(v);
        }
        else if (name.endsWith(" (ms)"))
        {
            label = name.substring(0, name.length() - 5);
            value = time(v * 1000L);
        }
        else
        {
            value = grouped(v);
        }
        sb.append("<tr><td>").append(escape(label)).append("</td><td class=\"n\">").append(value)
                .append("</td></tr>\n");
    }

    /** {@code us} microseconds: {@code 163.556 ms} below a second, {@code 3.108 s} (rounded) from there up. */
    static String time(long us)
    {
        long a = Math.abs(us);
        long whole;
        long frac;
        String unit;
        if (a < 1000000L)
        {
            whole = a / 1000L;
            frac = a % 1000L;
            unit = " ms";
        }
        else
        {
            long ms = (a + 500L) / 1000L;
            whole = ms / 1000L;
            frac = ms % 1000L;
            unit = " s";
        }
        String f = Long.toString(frac);
        while (f.length() < 3)
        {
            f = "0" + f;
        }
        return (us < 0 ? "-" : "") + grouped(whole) + "." + f + unit;
    }

    /** {@code v} with thousands separators. */
    static String grouped(long v)
    {
        String d = Long.toString(Math.abs(v));
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < d.length())
        {
            if (i > 0 && (d.length() - i) % 3 == 0)
            {
                sb.append(',');
            }
            sb.append(d.charAt(i));
            i = i + 1;
        }
        return v < 0 ? "-" + sb : sb.toString();
    }

    static String escape(String s)
    {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Print the URL a browser on the network should open: one per IPv4 address java.net reports (the stack is IPv4-only). */
    private static void printUrls(int port) throws Exception
    {
        String suffix = port == 80 ? "/" : ":" + port + "/";
        Enumeration<NetworkInterface> nis;
        try
        {
            nis = NetworkInterface.getNetworkInterfaces();
        }
        catch (SocketException e)
        {
            System.out.println("web: no network interface yet (" + e.getMessage() + ")");
            return;
        }
        while (nis.hasMoreElements())
        {
            NetworkInterface ni = nis.nextElement();
            for (InterfaceAddress ia : ni.getInterfaceAddresses())
            {
                InetAddress a = ia.getAddress();
                if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isAnyLocalAddress())
                {
                    System.out.println("web: open http://" + a.getHostAddress() + suffix);
                }
            }
        }
    }
}
