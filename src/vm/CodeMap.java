/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-05
 */
package vm;

import board.Uart;
import magic.Address;
import magic.Magic;
import objectmodel.ObjectModel;

/**
 * {@code codemap=1} in {@code /etc/init}: when a launched program's main returns, print where every JIT-compiled body
 * lies, so the host-side profiler (scripts/qprof.pl, qprof-tally.pl) can name the samples it could only call
 * {@code <arena>}. One line per body:
 *
 * <pre>codemap &lt;start&gt; &lt;end&gt; &lt;tier&gt; &lt;class&gt;.&lt;name&gt;&lt;descriptor&gt;</pre>
 *
 * with {@code end} the end of the code block holding it and {@code tier} {@code B} (Baseline), {@code O} (the
 * optimizing tier's recompile of a hot body), {@code C} (a class initializer) or {@code S} (a shared generated stub:
 * the lazy-compile, link, virtual-resolve, MethodHandle and invokedynamic trampolines, the deopt trap, the allocation
 * stub, the exception vectors and the scheduler's switch stubs), then {@code codemap end}.
 *
 * <p>It names what the method registry and the hotness cells name, and those stubs -- not OSR or deopt-resume
 * bodies, per-method lazy stubs or lambda thunks, which stay {@code <arena>}. It is printed once, at the end, so a body swept during the run and its
 * space reused names the later occupant; for a benchmark whose methods stay compiled that does not arise.
 */
final class CodeMap
{
    private CodeMap()
    {
    }

    /** {@code codemap=1}. */
    static int on;

    /**
     * The window of the map's text that {@link #read} is filling: bytes [winOff, winOff + winLen) go into the long[]
     * at {@code winArr}, the rest are counted and dropped. There is no buffer: a 4 MB one, allocated after a program
     * had fragmented the large-object region, halted the board with {@code large region OOM} (2026-12-05).
     */
    private static boolean toWindow;
    private static long winArr;
    private static long winOff;
    private static long winLen;
    private static long winPos;

    /** Print the map if {@code codemap=1}; called before the {@code [main returned} line the profiler stops at. */
    static void dumpIfOn()
    {
        if (on == 0)
        {
            return;
        }
        toWindow = false;
        dump();
    }

    /**
     * Bytes [off, off + n) of the map's text, 8 to a word, into the long[] {@code arr} (the board profiler's
     * {@code /prof/codemap}, a window at a time); the count written -- less than {@code n} at the end. The text is
     * generated afresh for each window, so a compile between two windows can shift the later ones; the reader
     * stops at {@code codemap end}.
     */
    static long read(long off, long arr, long n)
    {
        winArr = arr;
        winOff = off;
        winLen = n;
        winPos = 0L;
        toWindow = true;
        dump();
        toWindow = false;
        long got = winPos - off;
        if (got < 0L)
        {
            return 0L;
        }
        return got < n ? got : n;
    }

    private static void out(int b)
    {
        if (!toWindow)
        {
            Uart.putc(b);
            return;
        }
        long k = winPos - winOff;
        if (k >= 0L && k < winLen)
        {
            Address.fromLong(winArr).plus(ObjectModel.ARRAY_BASE_OFFSET + k).store((byte) b);
        }
        winPos += 1L;
    }

    private static void out(byte[] s)
    {
        int i = 0;
        while (i < s.length)
        {
            out(s[i]);
            i += 1;
        }
    }

    /** {@code 0x} and 16 upper-case hex digits, as VM.printHex. */
    private static void outHex(long v)
    {
        out(0x30);
        out(0x78);
        int sh = 60;
        while (sh >= 0)
        {
            int d = (int) ((v >>> sh) & 0xFL);
            out(d < 10 ? 0x30 + d : 0x41 + d - 10);
            sh -= 4;
        }
    }

    /** A Utf8 name's bytes ({@code len} of them at {@code p}), as Loader.writeName. */
    private static void outName(Address p, int len)
    {
        int i = 0;
        while (i < len)
        {
            out(p.plus(i).loadUnsignedByte());
            i += 1;
        }
    }

    private static void dump()
    {
        int nOpt = OptJit.recompiledCells();
        long[] base = new long[nOpt];                          // per recompiled cell: its Baseline body and its
        long[] opt = new long[nOpt];                           //   optimizing body
        int k = 0;
        int j = 0;
        while (k < OptJit.cellCount() && j < nOpt)
        {
            long b = OptJit.cellBody(k);
            if ((b & 1L) != 0L)
            {
                base[j] = OptJit.cellBaseline(k);
                opt[j] = b & ~1L;
                j += 1;
            }
            k += 1;
        }
        int i = 0;
        while (i < MethodRegistry.rgCount)
        {
            RVMMethod m = MethodRegistry.rgTab[i];
            long buf = m.buf.toLong();
            if (inArena(buf))
            {
                int hit = indexOf(opt, j, buf);
                line(buf, hit >= 0 ? 'O' : 'B', m);
                int c = hit >= 0 ? hit : indexOf(base, j, buf);
                if (c >= 0)
                {
                    // The cell's other body: the registry names one of the two (redirectBody may have moved it to
                    // the optimizing one), and the other runs too -- activations that entered before the switch.
                    long other = hit >= 0 ? base[c] : opt[c];
                    if (inArena(other))
                    {
                        line(other, hit >= 0 ? 'B' : 'O', m);
                    }
                }
            }
            i += 1;
        }
        int c = 0;
        while (c < ClassInitializer.clinitN)
        {
            long e = ClassInitializer.clinitEntry.get(c);
            if (inArena(e))
            {
                head(e, 'C');
                Address nb = ClassInitializer.clinitBase.get(c).plus(ClassInitializer.clinitNameOff[c]);
                outName(nb.plus(2), u2(nb));
                out(Magic.bytes(".<clinit>\n"));
            }
            c += 1;
        }
        stub(LazyCompiler.lazyTrampAddr, Magic.bytes("<lazy-compile trampoline>"));
        stub(DynamicLinker.linkTrampAddr, Magic.bytes("<link trampoline>"));
        stub(VirtualDispatch.virtualTrampAddr, Magic.bytes("<virtual-resolve trampoline>"));
        stub(MethodHandles.mhTrampAddr, Magic.bytes("<MethodHandle trampoline>"));
        stub(Indy.indyTrampAddr, Magic.bytes("<invokedynamic trampoline>"));
        stub(Deopt.stub, Magic.bytes("<deopt trap stub>"));
        stub(AllocStub.addr, Magic.bytes("<allocation stub>"));          // both entries: one block
        stub(VM.vbarBase, Magic.bytes("<exception vectors>"));          // a pc here: an exception just taken
        stub(VM.irqSwitchStub, Magic.bytes("<IRQ switch stub>"));
        stub(VM.svcSwitchStub, Magic.bytes("<SVC yield switch stub>"));
        out(Magic.bytes("codemap end\n"));
    }

    /** A shared generated stub, tier {@code S}. */
    private static void stub(long at, byte[] name)
    {
        if (inArena(at))
        {
            head(at, 'S');
            out(name);
            out(0x0A);
        }
    }

    private static boolean inArena(long a)
    {
        return a >= Heap.CODE_BASE && a < Heap.CODE_LIMIT;
    }

    private static int indexOf(long[] a, int n, long v)
    {
        int i = 0;
        while (i < n)
        {
            if (a[i] == v)
            {
                return i;
            }
            i += 1;
        }
        return -1;
    }

    private static int u2(Address p)
    {
        return (p.loadUnsignedByte() << 8) | p.plus(1).loadUnsignedByte();
    }

    private static void head(long start, int tier)
    {
        out(Magic.bytes("codemap "));
        outHex(start);
        out(0x20);
        outHex(Heap.codeBlockEndAt(Address.fromLong(start)).toLong());
        out(0x20);
        out(tier);
        out(0x20);
    }

    private static void line(long start, int tier, RVMMethod m)
    {
        head(start, tier);
        Address cn = m.base.toAddress().plus(m.classOff);
        outName(cn.plus(2), u2(cn));
        out(0x2E);
        Address nn = m.base.toAddress().plus(m.nameOff);
        outName(nn.plus(2), u2(nn));
        Address dn = m.base.toAddress().plus(m.descOff);
        outName(dn.plus(2), u2(dn));
        out(0x0A);
    }
}
