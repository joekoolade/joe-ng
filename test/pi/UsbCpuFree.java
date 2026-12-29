/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-28
 */

import java.io.FileInputStream;

/**
 * How much CPU a read of the boot device takes from other work, measured on the board. Compute threads count
 * loop iterations alone for 3 s, then again while the main thread reads {@code /boot/kernel8.img}; three rounds.
 * Not part of any build or regression: compile it, jar the two classes and send the jar to a running Pi,
 * <pre>
 * javac --release 17 -d . UsbCpuFree.java
 * jar cf UsbCpuFree.jar UsbCpuFree.class 'UsbCpuFree$Spinner.class'
 * curl -T UsbCpuFree.jar -H "X-Boot-Token: ..." "http://PI/run/UsbCpuFree.jar?main=UsbCpuFree&amp;args=4+2"
 * </pre>
 * then {@code GET /run/<n>} for the output. Arguments: compute threads, reads of the file per round.
 */
public class UsbCpuFree
{
    static volatile boolean stop;

    static final class Spinner extends Thread
    {
        long count;

        public void run()
        {
            long n = 0L;
            long x = 1L;
            while (!stop)
            {
                for (int i = 0; i < 100000; i++)
                {
                    x = x * 6364136223846793005L + 1442695040888963407L;
                }
                n += 100000L;
            }
            count = n + (x & 1L) - (x & 1L);
        }
    }

    static Spinner[] start(int n)
    {
        stop = false;
        Spinner[] s = new Spinner[n];
        for (int i = 0; i < n; i++)
        {
            s[i] = new Spinner();
            s[i].start();
        }
        return s;
    }

    static long finish(Spinner[] s) throws Exception
    {
        stop = true;
        long total = 0L;
        for (int i = 0; i < s.length; i++)
        {
            s[i].join();
            total += s[i].count;
        }
        return total;
    }

    static long read(String path, byte[] buf, int times) throws Exception
    {
        long bytes = 0L;
        for (int t = 0; t < times; t++)
        {
            FileInputStream in = new FileInputStream(path);
            int n = in.read(buf);
            while (n > 0)
            {
                bytes += n;
                n = in.read(buf);
            }
            in.close();
        }
        return bytes;
    }

    public static void main(String[] args) throws Exception
    {
        int threads = Integer.parseInt(args[0]);
        int times = Integer.parseInt(args[1]);
        byte[] buf = new byte[65536];
        String path = "/boot/kernel8.img";
        for (int round = 1; round <= 3; round++)
        {
            Spinner[] s = start(threads);
            long t0 = System.nanoTime();
            Thread.sleep(3000L);
            long alone = finish(s);
            long aloneMs = (System.nanoTime() - t0) / 1000000L;

            long r0 = System.nanoTime();
            long quietBytes = read(path, buf, times);
            long quietMs = (System.nanoTime() - r0) / 1000000L;

            s = start(threads);
            long t1 = System.nanoTime();
            long bytes = read(path, buf, times);
            long readMs = (System.nanoTime() - t1) / 1000000L;
            long busy = finish(s);
            long busyMs = (System.nanoTime() - t1) / 1000000L;

            long aloneRate = alone / aloneMs;
            long busyRate = busy / busyMs;
            System.out.println("round " + round + " threads " + threads
                + " alone " + aloneRate + " iter/ms (" + aloneMs + " ms)"
                + " | read with no load " + quietBytes + " bytes " + quietMs + " ms"
                + " | under load read " + bytes + " bytes " + readMs + " ms, compute " + busyRate + " iter/ms = "
                + (busyRate * 1000L / aloneRate) + " per mille of alone");
        }
    }
}
