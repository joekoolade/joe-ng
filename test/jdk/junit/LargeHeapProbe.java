/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-24
 */
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Large objects past what the large-object region holds (64 MiB on core 0), and zip streams nobody ends.
 * Three rounds keep 80 MB of 1 MB arrays at once, with holes freed between them so the region is in pieces
 * when a 6 MB array is asked for; every array is checked. Then 600 Deflaters and 600 Inflaters are used and
 * dropped without {@code end()}: each owns about 0.5 MB of tables, so they must die with their owners.
 * The output must equal the host's.
 */
public final class LargeHeapProbe
{
    static long fill(byte[] b, int seed)
    {
        long s = 0;
        for (int i = 0; i < b.length; i += 4093)
        {
            b[i] = (byte) (seed + i);
            s += b[i];
        }
        return s;
    }

    static long sum(byte[] b)
    {
        long s = 0;
        for (int i = 0; i < b.length; i += 4093)
        {
            s += b[i];
        }
        return s;
    }

    static void largeRound(int round)
    {
        byte[][] keep = new byte[80][];
        long want = 0;
        for (int i = 0; i < keep.length; i++)
        {
            keep[i] = new byte[(1 << 20) + i * 4096];
            want += fill(keep[i], round * 131 + i);
        }
        for (int i = 0; i < keep.length; i += 2)
        {
            want -= sum(keep[i]);
            keep[i] = null;                              // holes of about 1 MB each
        }
        System.gc();
        long[] big = new long[(6 << 20) / 8];            // larger than any hole
        for (int i = 0; i < big.length; i += 511)
        {
            big[i] = (long) i * round;
        }
        long got = 0;
        for (int i = 0; i < keep.length; i++)
        {
            if (keep[i] != null)
            {
                got += sum(keep[i]);
            }
        }
        long bigSum = 0;
        for (int i = 0; i < big.length; i += 511)
        {
            bigSum += big[i];
        }
        System.out.println("round " + round + " arrays " + (got == want ? "intact" : "DAMAGED") + " big " + bigSum);
    }

    static int zipRound(int n) throws Exception
    {
        byte[] text = new byte[3000];
        for (int i = 0; i < text.length; i++)
        {
            text[i] = (byte) ('a' + (i * 7 + n) % 13);
        }
        byte[] packed = new byte[4000];
        Deflater d = new Deflater();
        d.setInput(text);
        d.finish();
        int len = d.deflate(packed);
        Inflater f = new Inflater();
        f.setInput(packed, 0, len);
        byte[] back = new byte[3000];
        int got = f.inflate(back);
        if (got != text.length || !java.util.Arrays.equals(text, back))
        {
            System.out.println("BAD round trip at " + n);
        }
        return len;                                      // neither stream is ended
    }

    public static void main(String[] args) throws Exception
    {
        for (int round = 1; round <= 3; round++)
        {
            largeRound(round);
        }
        long total = 0;
        for (int n = 0; n < 600; n++)
        {
            total += zipRound(n);
        }
        // the packed size is not printed: it is the compressor's choice (measured 2026-12-24: 40 bytes a stream
        // here, 41 from the host's zlib; both inflate to the text)
        System.out.println("600 round trips, packed " + (total > 0 && total < 600L * 3000L ? "smaller" : "NOT SMALLER"));
        Deflater d = new Deflater();
        d.end();
        try
        {
            d.setInput(new byte[4]);
            d.deflate(new byte[16]);
            System.out.println("ended deflater answered");
        }
        catch (IllegalStateException e)
        {
            System.out.println("ended deflater: " + e);
        }
        largeRound(4);
        System.out.println("done");
    }
}
