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

import asm.A64Enc;
import board.Uart;
import compiler.Baseline;
import compiler.opt.MState;
import magic.Address;
import magic.Magic;
import magic.ObjectReference;
import objectmodel.ObjectModel;

/**
 * O5-2: deoptimization -- an optimizing-tier body that reaches a TRAP (HotSpot's uncommon trap) goes on as Baseline
 * code, from the trap's bytecode with the values its frame held (PLAN.md "O5-2 deoptimization").
 *
 * <p>The trap is a BL to {@link #stub}, which saves x0..x30 in its frame and calls {@link #trap}. That reads the
 * trap's record (after the body's GC map, {@link VM#deoptRecordAt}), copies each live value -- from the saved
 * registers or the trapping frame's slots -- into this task's holder, and finds (or compiles once) the record's
 * RESUME BODY: Baseline over a prologue that fetches those values back ({@link Baseline#DEOPT_OP}), stores the
 * locals, pushes the operand stack and jumps to the trap's bci, followed by the method's own bytecode (Jikes RVM's
 * OSR into its baseline compiler, with the prologue in front). The prologue reads values by index, so one resume
 * body serves every trap at that site. The stub then pops the trapping frame as the unwinder would (its caller's
 * x19..x28 back, the LR it saved) and branches to the resume body, which returns to that caller.
 */
final class Deopt
{
    private Deopt()
    {
    }

    /** The stub's frame: [sp] its LR (the trap's return), x0..x30 at [sp+8+8r], the new sp at +256. */
    static final int FRAME = 272;
    private static final int SAVE0 = 8;
    private static final int NEW_SP = 256;

    /** The generated trap stub every TRAP branches to (Symbols.DEOPT_TRAP), 0 until {@link #init}. */
    static long stub;
    /** {@code optdeopt=N}: the countdown cell every call site of an optimizing body decrements (0: off). */
    static long cell;
    private static Object cellHold;
    static int period;

    /** Per task: the values its last trap captured -- references, and everything else as raw words. */
    private static Object[] refsOf = new Object[VM.MAX_TASKS];
    private static Object[] primsOf = new Object[VM.MAX_TASKS];

    /** {@code deoptlog=1}: name each resume body as it is compiled (a diagnostic). */
    static boolean log;
    static long traps;            // traps taken
    static long resumeCompiles;   // resume bodies compiled (once per trap site)
    static long resumeFailed;     // traps whose resume body could not be compiled (fatal)

    // ---- O5-2 D2: failed speculation ------------------------------------------------------------------------------

    /** {@code opttrap=0}: a speculation's failing arm keeps its dispatch (O4-4b/O4-5) instead of trapping. */
    static boolean guards = true;

    /** {@code optnop=0|1}: whether optimizing bodies start with the NOP that makes them not-entrant-able; -1 (the
     *  default) = exactly when guard traps are on. A switch to measure the NOP alone (its 4-byte shift of every body). */
    static int entryNop = -1;

    /** Whether the next optimizing body starts with the entry NOP. */
    static boolean entryNop()
    {
        if (entryNop >= 0)
        {
            return entryNop == 1;
        }
        return guards && stub != 0L;
    }

    /**
     * Traps at one profile-guard site before its body is made not entrant and the site compiled without the guard:
     * HotSpot's {@code PerBytecodeTrapLimit} (4). A receiver type the profile never saw costs a few resumes, not the
     * guard.
     */
    static final int TRAP_LIMIT = 4;

    static long classTraps;       // traps taken at a profile guard (a receiver of another type)
    static long chaTraps;         // ... at a broken CHA patch point (a frame that was already in the body)

    /** The call sites (method bytecode address, bci) a recompile must not speculate on: their guard kept trapping. */
    private static long[] nsCode = new long[16];
    private static int[] nsBci = new int[16];
    static int nNoSpec;

    /** Build the stub and, with {@code optdeopt=N}, the countdown (before any optimizing compile reads either). */
    static void init(int n)
    {
        long raw = Heap.allocCode(512).toLong();
        Heap.pinCodeAt(Address.fromLong(raw));
        long s = (raw + (long) ObjectModel.HEADER_SIZE + 0xFL) & ~0xFL;
        Address at = Address.fromLong(s);
        int w = 0;
        w = put(at, w, A64Enc.subImm(31, 31, FRAME));
        int entered = w;                                  // the frame exists from here: the walk may see it
        w = put(at, w, A64Enc.strx(30, 31, 0));           // where every walk reads a frame's return address
        int r = 0;
        while (r <= 30)
        {
            w = put(at, w, A64Enc.strx(r, 31, SAVE0 + r * 8));
            r += 1;
        }
        w = put(at, w, A64Enc.addImm(0, 31, 0));          // x0 = sp
        int[] li = A64Enc.loadImm64(16, VM.deoptTrapJavaAddr);
        int k = 0;
        while (k < li.length)
        {
            w = put(at, w, li[k]);
            k += 1;
        }
        w = put(at, w, A64Enc.blr(16));
        w = put(at, w, A64Enc.movReg(16, 0));             // the resume body
        r = 19;
        while (r <= 30)
        {
            w = put(at, w, A64Enc.ldrx(r, 31, SAVE0 + r * 8));   // the caller's x19..x28, x29, the LR to return to
            r += 1;
        }
        w = put(at, w, A64Enc.ldrx(17, 31, NEW_SP));
        r = 0;
        while (r < 8)
        {
            w = put(at, w, A64Enc.movReg(r, 31));         // the resume body's arguments: its prologue sets them all
            r += 1;
        }
        w = put(at, w, A64Enc.addImm(31, 17, 0));         // sp = the trapping frame's caller's
        w = put(at, w, A64Enc.br(16));
        Heap.publishCode(at, at.plus(w * 4L));
        VM.addJitFrame(at.plus(entered * 4L), at.plus(w * 4L), FRAME, StubFrames.stubDesc(StubFrames.K_DEOPT, 0L));
        stub = s;
        if (n > 0)
        {
            // Old space does not move, so code may bake the cell's address -- but only a REFERENCE keeps it alive. A
            // raw address alone was freed by the first major collection, and every call site in optimized code went
            // on decrementing a word of whatever object took the memory next.
            Address arr = Heap.allocArrayOld(2, 8);
            cellHold = arr.toObject();
            cell = arr.plus(ObjectModel.ARRAY_BASE_OFFSET).toLong();
            Address.fromLong(cell).store((long) n);
            period = n;
        }
    }

    private static int put(Address at, int w, int word)
    {
        at.plus(w * 4L).store(word);
        return w + 1;
    }

    /** Count the records in a body's trap words ({@code A64Emit.deoptWords}'s format). */
    static int countRecords(int[] dw)
    {
        int n = 0;
        int k = 0;
        while (k + 7 <= dw.length)
        {
            k += 7 + dw[k + 2] + dw[k + 3];
            n += 1;
        }
        return n;
    }

    /** Symbols.DEOPT_VALUE: captured value {@code k} of this task (bit 15: a reference), as the prologue pushes it. */
    static long value(int k)
    {
        if (k < 0)
        {
            return 0L;
        }
        int t = VM.curTask();
        if ((k & 0x8000) != 0)
        {
            Object[] refs = (Object[]) refsOf[t];
            return ObjectReference.fromObject(refs[k & 0x7FFF]).toLong();
        }
        long[] prims = (long[]) primsOf[t];
        return prims[k];
    }

    /**
     * The stub's call: the trap whose frame is at {@code sp} (the stub's). Captures the trapping frame's values for
     * this task, rewrites the stub's saved x19..x28 and LR as the caller's and leaves the caller's sp at
     * [sp+256], and answers the resume body the stub branches to.
     */
    static long trap(long sp)
    {
        traps += 1L;
        long pc = Address.fromLong(sp).loadLong() - 4L;
        long rec = VM.deoptRecordAt(pc);
        long opt = VM.deoptRecordStart;
        long fsp = sp + FRAME;
        long fs = VM.frameSizeAt(Address.fromLong(pc));
        if (rec == 0L || fs <= 0L)
        {
            fatal(pc, Magic.bytes("no trap record"));
        }
        Address r = Address.fromLong(rec);
        int nl = r.plus(8L).loadInt();
        int ns = r.plus(12L).loadInt();
        int n = nl + ns;
        int nRefs = 0;
        int nPrims = 0;
        int j = 0;
        while (j < n)
        {
            int kind = r.plus(28L + j * 4L).loadInt() & 15;
            if (kind == Baseline.DEOPT_A)
            {
                nRefs += 1;
            }
            else if (kind != 0)
            {
                nPrims += 1;
            }
            j += 1;
        }
        Object[] refs = new Object[nRefs];
        long[] prims = new long[nPrims];
        // No allocation from here until both arrays hold every value: a collection inside the two above has moved
        // what the trapping frame's typed slots name and updated them, and pinned what its registers name.
        int ri = 0;
        int pi = 0;
        j = 0;
        while (j < n)
        {
            int e = r.plus(28L + j * 4L).loadInt();
            int kind = e & 15;
            if (kind != 0)
            {
                long at = (e & 0x10) != 0 ? fsp + (long) (e >>> 8) : sp + SAVE0 + 8L * (long) (e >>> 8);
                long v = Address.fromLong(at).loadLong();
                if (kind == Baseline.DEOPT_A)
                {
                    refs[ri] = ObjectReference.fromLong(v).toObject();
                    ri += 1;
                }
                else
                {
                    if (kind == Baseline.DEOPT_I)
                    {
                        v = (long) (int) v;                   // Baseline's canonical int: sign-extended
                    }
                    else if (kind == Baseline.DEOPT_F)
                    {
                        v = v & 0xFFFF_FFFFL;
                    }
                    prims[pi] = v;
                    pi += 1;
                }
            }
            j += 1;
        }
        int t = VM.curTask();
        refsOf[t] = refs;
        primsOf[t] = prims;
        long body = r.plus(16L).loadLong();
        if (body == 0L)
        {
            body = resumeBody(r, opt);
            if (body == 0L)
            {
                resumeFailed += 1L;
                fatal(pc, Magic.bytes("no resume body"));
            }
            r.plus(16L).store(body);                          // every later trap here reuses it
            if (log)
            {
                Uart.write(Magic.bytes("deopt resume body="));
                VM.printHex(body);
                Uart.write(Magic.bytes(" bci="));
                VM.printDec(r.plus(4L).loadInt());
                Uart.write(Magic.bytes(" locals="));
                VM.printDec(nl);
                Uart.write(Magic.bytes(" stack="));
                VM.printDec(ns);
                Uart.write(Magic.bytes(" from "));
                StackTrace.printFrameAt(Address.fromLong(pc));
                Uart.putc(0x0A);
                j = 0;
                while (j < n)
                {
                    int e = r.plus(28L + j * 4L).loadInt();
                    Uart.write(Magic.bytes("  slot "));
                    VM.printDec(j);
                    Uart.write(Magic.bytes(" kind "));
                    VM.printDec(e & 15);
                    Uart.write((e & 0x10) != 0 ? Magic.bytes(" sp+") : Magic.bytes(" x"));
                    VM.printDec(e >>> 8);
                    Uart.putc(0x0A);
                    j += 1;
                }
            }
        }
        VMUnwind.restoreSaved(Address.fromLong(pc), Address.fromLong(fsp), fs, Address.fromLong(sp + SAVE0 + 19L * 8L));
        Address.fromLong(sp + SAVE0 + 30L * 8L).store(Address.fromLong(fsp).loadLong());   // the LR it saved
        Address.fromLong(sp + NEW_SP).store(fsp + fs);
        if (period > 0)
        {
            Address.fromLong(cell).store((long) period);
        }
        int rw = r.plus(24L).loadInt();
        int reason = rw & 0xFF;
        if (reason == MState.CLASS_CHECK || reason == MState.CHA)
        {
            failed(r, rw, opt);
        }
        return body;
    }

    /**
     * D2: a speculation failed at record {@code r} of the body at {@code opt}. A CHA patch point's body was made not
     * entrant when the patch broke ({@link ChaDeps}), so this frame was already in it: only counted. A profile guard
     * counts its traps, and at {@link #TRAP_LIMIT} its site goes on the no-speculation list and the body is made not
     * entrant, so the method recompiles with that call a dispatch (HotSpot's Reason_class_check, make_not_entrant).
     */
    private static void failed(Address r, int rw, long opt)
    {
        int fired = (rw >>> 8) + 1;
        r.plus(24L).store((rw & 0xFF) | (fired << 8));
        if ((rw & 0xFF) == MState.CHA)
        {
            chaTraps += 1L;
            return;
        }
        classTraps += 1L;
        if (fired != TRAP_LIMIT)
        {
            return;
        }
        VM.loaderLock(VM.LOCK_OPT_HOT);
        try
        {
            long code = OptJit.codeOf(opt);
            if (code != 0L)
            {
                noSpeculation(code, r.plus(4L).loadInt());
            }
            OptJit.invalidate(opt);
            Osr.forget(opt);                            // D3: an OSR body is recompiled at the next long loop
        }
        finally
        {
            VM.loaderUnlock();
        }
    }

    /** Record that the call at {@code bci} of the method at {@code code} is not to be speculated on. Loader lock. */
    private static void noSpeculation(long code, int bci)
    {
        if (!speculate(code, bci))
        {
            return;
        }
        if (nNoSpec == nsCode.length)
        {
            long[] c = new long[nNoSpec * 2];
            int[] b = new int[nNoSpec * 2];
            for (int i = 0; i < nNoSpec; i++)
            {
                c[i] = nsCode[i];
                b[i] = nsBci[i];
            }
            nsCode = c;
            nsBci = b;
        }
        nsCode[nNoSpec] = code;
        nsBci[nNoSpec] = bci;
        nNoSpec += 1;
    }

    /** Whether a compile of the method at {@code code} may speculate at its call at {@code bci}. Loader lock. */
    static boolean speculate(long code, int bci)
    {
        for (int i = 0; i < nNoSpec; i++)
        {
            if (nsCode[i] == code && nsBci[i] == bci)
            {
                return false;
            }
        }
        return true;
    }

    /** Compile the resume body for record {@code r} of the optimizing body at {@code opt}, pinned (the record holds
     *  it, and the collector does not follow that). */
    private static long resumeBody(Address r, long opt)
    {
        byte[] pro = prologue(r);
        long body;
        VM.loaderLock(VM.LOCK_OPT_HOT);
        try
        {
            body = OptJit.compileResume(opt, pro);
        }
        finally
        {
            VM.loaderUnlock();
        }
        if (body != 0L)
        {
            Heap.pinCodeAt(Address.fromLong(body));
            resumeCompiles += 1L;
        }
        return body;
    }

    /**
     * The resume prologue for record {@code r}: each live local fetched and stored, then each live stack value
     * fetched (left pushed), then nops to a multiple of 4 and a goto_w to the trap's bci in the code that follows.
     */
    static byte[] prologue(Address r)
    {
        int nl = r.plus(8L).loadInt();
        int ns = r.plus(12L).loadInt();
        byte[] kinds = new byte[nl + ns];
        int j = 0;
        while (j < nl + ns)
        {
            kinds[j] = (byte) (r.plus(28L + j * 4L).loadInt() & 15);
            j += 1;
        }
        return prologueOf(r.plus(4L).loadInt(), nl, kinds);
    }

    /** This task's holder: the values the next resume or OSR prologue fetches ({@link #value}). */
    static void hold(Object[] refs, long[] prims)
    {
        int t = VM.curTask();
        refsOf[t] = refs;
        primsOf[t] = prims;
    }

    /**
     * The prologue for a frame at {@code bci} whose first {@code nl} of {@code kinds} are its locals and the rest its
     * operand stack (a D1 resume, or a D3 OSR entry with an empty stack); values numbered as {@link #trap} and
     * {@link Osr} capture them -- references and the rest separately, in slot order.
     */
    static byte[] prologueOf(int bci, int nl, byte[] kinds)
    {
        int ns = kinds.length - nl;
        byte[] b = new byte[(nl + ns) * 8 + 16];
        int p = 0;
        int ri = 0;
        int pi = 0;
        int j = 0;
        while (j < nl + ns)
        {
            int kind = kinds[j];
            if (kind != 0)
            {
                int k;
                if (kind == Baseline.DEOPT_A)
                {
                    k = 0x8000 | ri;
                    ri += 1;
                }
                else
                {
                    k = pi;
                    pi += 1;
                }
                b[p] = (byte) Baseline.DEOPT_OP;
                b[p + 1] = (byte) kind;
                b[p + 2] = (byte) (k >> 8);
                b[p + 3] = (byte) k;
                p += 4;
                if (j < nl)
                {
                    int op = kind == Baseline.DEOPT_I ? 0x36 : kind == Baseline.DEOPT_J ? 0x37
                             : kind == Baseline.DEOPT_F ? 0x38 : kind == Baseline.DEOPT_D ? 0x39 : 0x3A;
                    if (j < 256)
                    {
                        b[p] = (byte) op;
                        b[p + 1] = (byte) j;
                        p += 2;
                    }
                    else
                    {
                        b[p] = (byte) 0xC4;                    // wide <store> u2
                        b[p + 1] = (byte) op;
                        b[p + 2] = (byte) (j >> 8);
                        b[p + 3] = (byte) j;
                        p += 4;
                    }
                }
            }
            j += 1;
        }
        while (((p + 5) & 3) != 0)
        {
            b[p] = 0;                                        // nop
            p += 1;
        }
        int len = p + 5;
        int off = bci + len - p;                             // goto_w from p to bci in the shifted code
        b[p] = (byte) 0xC8;
        b[p + 1] = (byte) (off >> 24);
        b[p + 2] = (byte) (off >> 16);
        b[p + 3] = (byte) (off >> 8);
        b[p + 4] = (byte) off;
        byte[] out = new byte[len];
        int k = 0;
        while (k < len)
        {
            out[k] = b[k];
            k += 1;
        }
        return out;
    }

    private static void fatal(long pc, byte[] why)
    {
        Uart.write(Magic.bytes("\nDEOPT FAILED: "));
        Uart.write(why);
        Uart.write(Magic.bytes(" at pc="));
        VM.printHex(pc);
        Uart.putc(0x0A);
        StackTrace.printFrameAt(Address.fromLong(pc));
        Uart.putc(0x0A);
        while (true)
        {
            Magic.wfe();
        }
    }
}
