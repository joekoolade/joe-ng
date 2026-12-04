/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-03
 */
package vm;

import board.Uart;
import compiler.Baseline;
import magic.Address;
import magic.DataReference;
import magic.Magic;
import magic.ObjectReference;

/**
 * O5-2 D3: on-stack replacement -- a Baseline activation running a hot loop goes on in optimized code from the loop
 * header (HotSpot's OSR; built as Jikes RVM builds its OSR method, PLAN.md "D3"). The OSR BODY is an optimizing compile
 * of {@code prologue ++ the method's code}: the prologue fetches each live local from this task's deopt holder
 * ({@link Deopt#value}), stores it and {@code goto_w}s the header -- D1's resume prologue, compiled by the other tier.
 *
 * <p>The trigger is Baseline's loop-header count ({@link compiler.Symbols#OPT_OSR}). {@link OptJit#hot} re-arms the
 * counter once a body is queued, so once the method is compiled only activations that were already running in
 * Baseline -- every new call takes the patched entry -- reach zero again: those are the long-running loops. Each
 * (method, header) is compiled once and cached (a decline too); its body is pinned and an alias of the method's
 * counter cell, so its traps resume and its failed speculations are recorded as the method's.
 */
final class Osr
{
    private Osr()
    {
    }

    /** {@code optosr=0}: loop headers only count (O4-2), no on-stack replacement. */
    static boolean on = true;

    static int compiled;          // OSR bodies compiled
    static int declined;          // (method, header)s the optimizing tier would not take
    static int entered;           // Baseline activations that went on in an OSR body
    static int dropped;           // OSR bodies dropped: made not entrant, or a dependency broke

    private static long[] cCode = new long[16];   // the method's bytecode address
    private static int[] cBci = new int[16];      // the loop header
    private static long[] cBody = new long[16];   // the OSR body; 0 = declined
    private static Object[] cKinds = new Object[16];   // byte[]: each local's deopt kind at the header
    private static int nCache;

    /**
     * {@link compiler.Symbols#OPT_OSR}: the counter in {@code cell} reached zero at the loop header {@code bci} of a
     * Baseline frame whose local 0 is at {@code locals}. Answers the OSR body to continue in (this task's holder
     * filled), or 0 to stay in Baseline.
     */
    static long backEdge(long cell, long locals, int bci)
    {
        if (cell == 0L || bci < 0)
        {
            return 0L;
        }
        Address c = Address.fromLong(cell);
        long body = c.plus(24L).loadLong();
        if ((body & 1L) == 0L)
        {
            OptJit.hot(cell);                           // not compiled yet: as a prologue count would (it re-arms)
            return 0L;
        }
        if (!on)
        {
            return 0L;
        }
        long code = c.plus(8L).loadLong();
        long osr;
        byte[] kinds;
        VM.loaderLock(VM.LOCK_OPT_HOT);
        try
        {
            int i = find(code, bci);
            if (i < 0)
            {
                i = compile(c, code, bci);
            }
            osr = cBody[i];
            kinds = (byte[]) cKinds[i];
        }
        finally
        {
            VM.loaderUnlock();
        }
        if (osr == 0L)
        {
            return 0L;                                  // declined: the count goes on below zero, never meets it again
        }
        capture(locals, kinds);
        c.store(OptJit.hotThreshold);                   // another long-running activation may follow
        entered += 1;
        return osr;
    }

    /** Copy the live locals at {@code locals} into this task's holder, in the prologue's order. */
    private static void capture(long locals, byte[] kinds)
    {
        int nRefs = 0;
        int nPrims = 0;
        int j = 0;
        while (j < kinds.length)
        {
            if (kinds[j] == Baseline.DEOPT_A)
            {
                nRefs += 1;
            }
            else if (kinds[j] != 0)
            {
                nPrims += 1;
            }
            j += 1;
        }
        Object[] refs = new Object[nRefs];
        long[] prims = new long[nPrims];
        // No allocation from here until both arrays hold every value: the frame's reference slots are typed at the
        // helper call, so a collection in the two above has updated them.
        int ri = 0;
        int pi = 0;
        j = 0;
        while (j < kinds.length)
        {
            int k = kinds[j];
            if (k != 0)
            {
                long v = Address.fromLong(locals + 8L * (long) j).loadLong();
                if (k == Baseline.DEOPT_A)
                {
                    refs[ri] = ObjectReference.fromLong(v).toObject();
                    ri += 1;
                }
                else
                {
                    if (k == Baseline.DEOPT_I)
                    {
                        v = (long) (int) v;
                    }
                    else if (k == Baseline.DEOPT_F)
                    {
                        v = v & 0xFFFF_FFFFL;
                    }
                    prims[pi] = v;
                    pi += 1;
                }
            }
            j += 1;
        }
        Deopt.hold(refs, prims);
    }

    private static int find(long code, int bci)
    {
        int i = 0;
        while (i < nCache)
        {
            if (cCode[i] == code && cBci[i] == bci)
            {
                return i;
            }
            i += 1;
        }
        return -1;
    }

    /** Compile the OSR body of the method of {@code c} at {@code bci} and cache it (0 = declined); its index. */
    private static int compile(Address c, long code, int bci)
    {
        long body = 0L;
        byte[] kinds = null;
        long blob = c.plus(16L).loadLong();
        long w32 = c.plus(32L).loadLong();
        long w40 = c.plus(40L).loadLong();
        int blobLen = (int) (w32 >>> 32);
        int nameOff = (int) w32;
        int reg = ClassRegistry.classRegByNameAt(Address.fromLong(blob), nameOff);
        if (reg >= 0 && ClassRegistry.clTab[reg].base.toAddress().toLong() == blob && ((w40 >>> 33) & 1L) == 0L)
        {
            long t0 = Magic.readCNTPCT_EL0();
            LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(Address.fromLong(blob)), blobLen, reg);
            ReceiverProfile.reading = c.toLong();
            ChaDeps.clearPending();
            OptJit.takeLastCompile();
            try
            {
                body = Loader.compileOsr(code, (int) w40, (int) ((w40 >>> 32) & 1L), bci);
                kinds = Loader.osrKinds;
            }
            finally
            {
                ReceiverProfile.reading = 0L;
                OptJit.osrShift = 0;
            }
            if (body != 0L)
            {
                Heap.pinCodeAt(Address.fromLong(body));
                OptJit.alias(body, c.toLong());         // its traps resume, its failed guards are the method's
                compiler.opt.OptCompiler oc = OptJit.takeLastCompile();
                if (oc != null)
                {
                    ChaDeps.commit(oc, body);           // its patch points break as a recompile's do
                }
            }
            OptJit.recompileTicks += Magic.readCNTPCT_EL0() - t0;
        }
        if (body == 0L)
        {
            declined += 1;
        }
        else
        {
            compiled += 1;
            if (Deopt.log)
            {
                Uart.write(Magic.bytes("osr body="));
                VM.printHex(body);
                Uart.write(Magic.bytes(" bci="));
                VM.printDec(bci);
                Uart.write(Magic.bytes(" locals="));
                VM.printDec(kinds.length);
                Uart.putc(0x0A);
            }
        }
        grow();
        cCode[nCache] = code;
        cBci[nCache] = bci;
        cBody[nCache] = body;
        cKinds[nCache] = kinds;
        nCache += 1;
        return nCache - 1;
    }

    /** The OSR body {@code body} must not be entered again (made not entrant, or a dependency broke): drop it, so the
     *  next long-running loop compiles another. Loader lock. */
    static void forget(long body)
    {
        if (body == 0L)
        {
            return;
        }
        int i = 0;
        while (i < nCache)
        {
            if (cBody[i] == body)
            {
                nCache -= 1;
                cCode[i] = cCode[nCache];
                cBci[i] = cBci[nCache];
                cBody[i] = cBody[nCache];
                cKinds[i] = cKinds[nCache];
                dropped += 1;
                return;
            }
            i += 1;
        }
    }

    private static void grow()
    {
        if (nCache < cCode.length)
        {
            return;
        }
        int n = nCache * 2;
        long[] a = new long[n];
        int[] b = new int[n];
        long[] d = new long[n];
        Object[] k = new Object[n];
        for (int i = 0; i < nCache; i++)
        {
            a[i] = cCode[i];
            b[i] = cBci[i];
            d[i] = cBody[i];
            k[i] = cKinds[i];
        }
        cCode = a;
        cBci = b;
        cBody = d;
        cKinds = k;
    }
}
