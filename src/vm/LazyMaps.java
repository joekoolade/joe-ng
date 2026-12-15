/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-30
 */
package vm;

import board.Uart;
import compiler.MapInputs;
import magic.ObjectReference;
import magic.Address;
import magic.DataReference;
import magic.Magic;

/**
 * DEFERRED REFERENCE MAPS for JIT code. Building a method's map ({@code compiler.RefMaps}: a type dataflow over the
 * bytecode, then the per-call-site encoding) was ~14% of a /run define on the board, and most methods are never on
 * a stack when a collection walks it. So the board's JIT compiles without a map and keeps what building one takes
 * -- the compile's own spill and transient notes and bci -> word table ({@link MapInputs}); a collection that finds
 * such a frame scans it conservatively -- the walk's existing, always-correct fallback -- and notes the method
 * ({@link MapQueue}); the next top-level lazy compile, which already holds the loader lock, builds the noted maps
 * from those inputs and the installed code ({@link #drain}). The map is the one an eager compile would have
 * appended: same inputs, same code.
 *
 * <p>Production VMs build a frame's map on demand too: HotSpot's OopMapCache and OpenJ9's stack mapper compute an
 * interpreted frame's map when a collection first asks. Here the collector must not allocate, so the map is built
 * after the pause; until then that method's frames are scanned conservatively (pinned in a minor collection).
 *
 * <p>Off with {@code lazymaps=0} in /etc/init, and whenever the gcmaps= shadow check is on (it audits every map it
 * finds) unless {@code lazymaps=2} keeps it deferred there -- the way to audit the maps built late.
 */
final class LazyMaps
{
    private LazyMaps()
    {
    }

    /** Defer JIT maps (the default). */
    static boolean on = true;
    /** {@code lazymaps=2}: defer even under the gcmaps= shadow check, which then audits every late-built map. */
    static boolean forced;
    private static boolean building;

    // ---- the deferred maps, by code start ----
    private static long[] pStart;
    private static long[] pBlob;
    private static int[] pNameOff;                  // the class's own name (in the blob): finds its registry entry
    private static int[] pBlobLen;
    private static int[] pWords;                    // the installed code's length in words
    private static MapInputs[] pIn;                 // null once built (or given up)
    private static int pN;

    static long deferred;                           // compiles that kept inputs instead of a map
    static long built;                              // maps built and installed
    static long noMap;                              // built, and the method has no map (RefMaps could not solve it)
    static long gone;                               // noted, but the code there is no longer this method's

    /** Whether the compile about to run should defer its map. */
    static boolean defer()
    {
        return on && (forced || GcMapShadow.on == 0) && StackRoots.on != 0;
    }

    /** A compile at {@code start} deferred its map: keep its inputs. */
    static void record(long start, Address blob, int nameOff, int blobLen, MapInputs in, int words)
    {
        if (pStart == null || pN == pStart.length)
        {
            grow();
        }
        pStart[pN] = start;
        pBlob[pN] = blob.toLong();
        pNameOff[pN] = nameOff;
        pBlobLen[pN] = blobLen;
        pWords[pN] = words;
        pIn[pN] = in;
        pN += 1;
        deferred += 1L;
    }

    private static void grow()
    {
        int cap = pStart == null ? 1024 : pStart.length * 2;
        long[] s = new long[cap];
        long[] b = new long[cap];
        int[] no = new int[cap];
        int[] bl = new int[cap];
        int[] w = new int[cap];
        MapInputs[] in = new MapInputs[cap];
        int k = 0;
        while (k < pN)
        {
            s[k] = pStart[k];
            b[k] = pBlob[k];
            no[k] = pNameOff[k];
            bl[k] = pBlobLen[k];
            w[k] = pWords[k];
            in[k] = pIn[k];
            k += 1;
        }
        pStart = s;
        pBlob = b;
        pNameOff = no;
        pBlobLen = bl;
        pWords = w;
        pIn = in;
    }

    /**
     * Build the maps the collections asked for. The caller holds the loader lock at depth 1 (nothing of its own
     * compile set up yet), and restores its own class context after: this re-points it.
     */
    static void drain()
    {
        if (building || MapQueue.n == 0)
        {
            return;
        }
        building = true;
        try
        {
            while (MapQueue.n > 0)
            {
                int last = MapQueue.n - 1;
                long start = MapQueue.q[last];
                MapQueue.n = last;
                build(start);
            }
        }
        finally
        {
            building = false;
        }
    }

    private static void build(long start)
    {
        int k = pN - 1;
        while (k >= 0 && pStart[k] != start)            // the newest entry: the arena reuses freed code
        {
            k -= 1;
        }
        if (k < 0 || pIn[k] == null)
        {
            return;
        }
        MapInputs in = pIn[k];
        pIn[k] = null;                                  // one attempt; the inputs are garbage after it
        if (VM.gcMapAt(Address.fromLong(start)) != 0L || VM.codeStartAt(Address.fromLong(start)) != start)
        {
            gone += 1L;
            return;
        }
        int reg = ClassRegistry.classRegByNameAt(Address.fromLong(pBlob[k]), pNameOff[k]);
        if (reg < 0 || ClassRegistry.clTab[reg].base.toAddress().toLong() != pBlob[k])
        {
            gone += 1L;
            return;
        }
        LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(Address.fromLong(pBlob[k])), pBlobLen[k], reg);
        int n = pWords[k];
        int[] code = new int[n];
        int i = 0;
        while (i < n)
        {
            code[i] = Address.fromLong(start + (long) i * 4L).loadInt();
            i += 1;
        }
        int[] all = in.build(Loader.gView.bytes, Loader.gView.cp, Loader.gView.cpTag, code);
        if (all == null)
        {
            noMap += 1L;
            return;
        }
        ObjectReference map = Loader.mapOf(all, n);
        VM.setJitMap(start, Loader.mapAddr(map));
        Loader.mapHold = map.toObject();                // after the publish: see Loader.gcMapOf
        built += 1L;
    }

    /** One line of counters. */
    static void report()
    {
        Uart.write(Magic.bytes("lazymaps: deferred="));
        VM.printDec((int) deferred);
        Uart.write(Magic.bytes(" built="));
        VM.printDec((int) built);
        Uart.write(Magic.bytes(" nomap="));
        VM.printDec((int) noMap);
        Uart.write(Magic.bytes(" gone="));
        VM.printDec((int) gone);
        Uart.write(Magic.bytes(" queued="));
        VM.printDec(MapQueue.n);
        Uart.write(Magic.bytes(" dropped="));
        VM.printDec((int) MapQueue.dropped);
        Uart.putc(0x0A);
    }
}
