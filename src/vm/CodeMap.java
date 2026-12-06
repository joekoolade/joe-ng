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

    /** Print the map if {@code codemap=1}; called before the {@code [main returned} line the profiler stops at. */
    static void dumpIfOn()
    {
        if (on == 0)
        {
            return;
        }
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
                Loader.writeName(nb.plus(2), u2(nb));
                Uart.write(Magic.bytes(".<clinit>\n"));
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
        Uart.write(Magic.bytes("codemap end\n"));
    }

    /** A shared generated stub, tier {@code S}. */
    private static void stub(long at, byte[] name)
    {
        if (inArena(at))
        {
            head(at, 'S');
            Uart.write(name);
            Uart.putc(0x0A);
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
        Uart.write(Magic.bytes("codemap "));
        VM.printHex(start);
        Uart.putc(0x20);
        VM.printHex(Heap.codeBlockEndAt(Address.fromLong(start)).toLong());
        Uart.putc(0x20);
        Uart.putc(tier);
        Uart.putc(0x20);
    }

    private static void line(long start, int tier, RVMMethod m)
    {
        head(start, tier);
        Address cn = m.base.toAddress().plus(m.classOff);
        Loader.writeName(cn.plus(2), u2(cn));
        Uart.putc(0x2E);
        Address nn = m.base.toAddress().plus(m.nameOff);
        Loader.writeName(nn.plus(2), u2(nn));
        Address dn = m.base.toAddress().plus(m.descOff);
        Loader.writeName(dn.plus(2), u2(dn));
        Uart.putc(0x0A);
    }
}
