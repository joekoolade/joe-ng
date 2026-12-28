/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-27
 */

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

/**
 * {@code /boot} on a USB memory stick: the harness boots this with {@code bootdev=usb} and a FAT32 disk image on an
 * emulated stick that holds one file, {@code seed.bin}, whose bytes are {@link #pattern}. The probe reads it (the
 * read path, checked against bytes it computes itself), writes 2.5 MB in 64 KiB pieces and reads it back (commands
 * of the driver's largest size), rewrites a stretch in the middle, renames, deletes and removes the directory.
 * Nothing it prints depends on time or on the device.
 *
 * <p>Host control: {@code java UsbBootProbe <dir>} with the same {@code seed.bin} in {@code <dir>}.
 */
public final class UsbBootProbe
{
    private UsbBootProbe()
    {
    }

    static final int SEED_BYTES = 300_000;
    private static final int BIG_BYTES = 2_500_000;

    /** Byte {@code i} of the pattern with seed {@code s}: not periodic in any power of two. */
    static byte pattern(int s, long i)
    {
        return (byte) ((i * 31L + (i >>> 9) * 7L + s) & 0xFF);
    }

    public static void main(String[] args) throws Exception
    {
        File root = new File(args.length > 0 ? args[0] : "/boot");
        List<String> top = names(root);
        if (top.isEmpty())
        {
            System.out.println("stick: /boot is empty (no device, or it did not mount)");
            return;
        }
        System.out.println("stick: at the top " + top);

        File seed = new File(root, "seed.bin");
        MessageDigest want = MessageDigest.getInstance("SHA-256");
        for (int i = 0; i < SEED_BYTES; i++)
        {
            want.update(pattern(1, i));
        }
        String wantHex = HexFormat.of().formatHex(want.digest());
        System.out.println("stick: seed.bin " + seed.length() + " bytes, matches the pattern = " + wantHex.equals(sha(seed)));

        File dir = new File(root, "up");
        System.out.println("stick: mkdir " + dir.mkdir());
        File a = new File(dir, "a.bin");
        byte[] piece = new byte[64 * 1024];
        long at = 0L;
        try (OutputStream out = new FileOutputStream(a))
        {
            while (at < BIG_BYTES)
            {
                int n = (int) Math.min(piece.length, BIG_BYTES - at);
                for (int i = 0; i < n; i++)
                {
                    piece[i] = pattern(2, at + i);
                }
                out.write(piece, 0, n);
                at += n;
            }
        }
        System.out.println("stick: wrote a.bin " + a.length() + " bytes, sha256 " + sha(a));

        try (RandomAccessFile raf = new RandomAccessFile(a, "rw"))
        {
            raf.seek(1_000_001L);
            byte[] patch = new byte[70_000];
            for (int i = 0; i < patch.length; i++)
            {
                patch[i] = pattern(3, i);
            }
            raf.write(patch);
        }
        System.out.println("stick: patched a.bin " + a.length() + " bytes, sha256 " + sha(a));

        File b = new File(dir, "b.bin");
        System.out.println("stick: rename " + a.renameTo(b) + ", a exists " + a.exists() + ", b " + b.length() + " bytes");
        System.out.println("stick: in up " + names(dir));
        System.out.println("stick: delete " + b.delete() + ", rmdir " + dir.delete());
        System.out.println("stick: at the top " + names(root));
        System.out.println("stick: seed.bin still matches = " + wantHex.equals(sha(seed)));
    }

    /** The directory's entries, sorted, without the dot files macOS adds to a volume it has mounted. */
    private static List<String> names(File d)
    {
        List<String> out = new ArrayList<>();
        String[] all = d.list();
        if (all != null)
        {
            for (String n : all)
            {
                if (!n.startsWith("."))
                {
                    out.add(n);
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    private static String sha(File f) throws Exception
    {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = new FileInputStream(f))
        {
            int got = in.read(buf);
            while (got > 0)
            {
                md.update(buf, 0, got);
                got = in.read(buf);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
