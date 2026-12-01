/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-17
 */
package vm;

import board.Uart;
import classfile.ClassReader;
import magic.Address;
import magic.CodeArray;
import magic.DataReference;
import magic.Magic;
import magic.ObjectReference;
import objectmodel.ObjectModel;

import static vm.ClassBytes.u1;
import static vm.ClassBytes.u2;

/**
 * Stack traces (JikesRVM: {@code runtime/StackTrace}): walking the frame chain into {@code StackTraceElement[]}
 * for {@code Thread.getStackTrace()} and a Throwable's backtrace, the per-method PC -&gt; source-line tables built
 * from SourceFile + LineNumberTable when a method compiles, and the PC -&gt; method frame printers the collector,
 * scheduler and unwinder report through. Split out of {@link Loader}.
 */
final class StackTrace
{
    private StackTrace()
    {
    }

    // frameToElement's StackTraceElement layout, resolved once per TIB.
    private static Address steFieldsTib;
    private static long steSize;
    private static long steClassOff;
    private static long steMethodOff;
    private static long steFileOff;
    private static long steLineOff;
    /**
     * Object offset of {@code Throwable.backtrace}, found by name once: 0 until it is known, -1 when the class
     * is registered but has no such field (the eight inline slots are then the whole trace).
     */
    private static long thrBacktraceOff;
    /**
     * Build method {@code i}'s persistent line table from {@code bcToWord} (bci -> machine word offset, from
     * the compile just done) and the method's LineNumberTable. Layout: {@code {u32 count, (u32 wordOffset, u32 line) * count}}
     * -- one entry per source-line transition, in code-heap memory (persists, like the method buffer). The
     * frame resolver finds the largest {@code wordOffset <= (pc-base)/4} and reads its line. Returns 0 if the
     * class was compiled without line info (no {@code -g}).
     */
    /** buildLineTable's per-bytecode line scratch (see ClassReader.linesByBci); grown, never shrunk. */
    private static int[] lnAt;

    /** TIB of {@code java/lang/StackTraceElement}, pulling the class if it is not loaded yet (0 only if absent). */
    private static DataReference steTib()
    {
        int i = ClassRegistry.classIndexByName(Magic.bytes("java/lang/StackTraceElement"));
        if (i < 0)
        {
            // PULL IT, do not answer 0. The stack-trace natives build StackTraceElements whatever the program's
            // closure held, and a 0 TIB makes every element a receiver with no Type: its first virtual call
            // (getClassName) went through late dispatch on a garbage itable directory and surfaced as an NPE
            // inside resolveViaItableDir. It hid while the class rode into every batch by reference; deferring
            // the logger (closureDeferred) moved StackWalker -- the referrer -- to a late pull, and
            // SystemLoggerProbe's caller lookup found it.
            VM.loaderLock(VM.LOCK_REFLECT);
            try
            {
                if (ClassRegistry.classIndexByName(Magic.bytes("java/lang/StackTraceElement")) < 0)
                {
                    Loader.loadClassIncremental(Magic.bytes("java/lang/StackTraceElement"));
                }
            }
            finally
            {
                VM.loaderUnlock();
            }
            i = ClassRegistry.classIndexByName(Magic.bytes("java/lang/StackTraceElement"));
        }
        return i >= 0 ? ClassRegistry.clTab[i].tib : DataReference.zero();
    }

    /**
     * Build one {@code StackTraceElement} for machine PC {@code pc}: resolve its method (a JIT'd method, a
     * {@code <clinit>}, or a writer-compiled image method) to declaringClass / methodName / fileName / line and
     * write those four fields at their slot offsets. Mirrors {@link #printFrameAt}'s lookup, but materialises an
     * object instead of printing. Image frames carry the combined {@code owner/Class.method} as the method name
     * (they sit above the guest frames the caller inspects, so their exact split doesn't matter).
     */
    private static long frameToElement(Address pc, Address steTib)
    {
        return frameToElement(pc, steTib, 0);
    }

    /**
     * Element {@code d} of the frame at {@code pc}: with inlining (O3-2b) one physical opt frame stands for
     * {@link #inlineDepth}{@code (pc) + 1} Java frames, innermost first -- {@code d = 0} the innermost inlined
     * callee, {@code d = inlineDepth(pc)} the method the code belongs to. Without inlining, {@code d} is 0.
     */
    private static long frameToElement(Address pc, Address steTib, int d)
    {
        long inl = inlineElement(pc, steTib, d);
        if (inl != 0L)
        {
            return inl;
        }
        // THE BLOCK LOOKUP IS HOISTED, as in printFrameAt and for the same reason: inSameCodeBlock scans every
        // code block, and calling it per candidate made each element O(rgCount * codeBlockN). Pi, 2026-11-05:
        // a failed TLS handshake spent ~465 s here materialising its exceptions' stack traces (hang dump in
        // Heap.codeBlockEndAt), long after the connection was dead. pc's block is the same for every candidate,
        // so "buf is in pc's block" is the range test buf >= pStart; a pc in no block keeps the exact call.
        long pEnd = Heap.codeBlockEndAt(pc).toLong();
        long pStart = pEnd == 0L ? 0L : Heap.codeBlockStartAt(pc).toLong();
        long bestBuf = 0L;
        int bestReg = -1;
        int bestClin = -1;
        int i = 0;
        while (i < MethodRegistry.rgCount)
        {
            long b = MethodRegistry.rgTab[i].buf.toLong();
            if (b != 0L && b <= pc.toLong() && b > bestBuf
                    && (pEnd != 0L ? b >= pStart : inSameCodeBlock(Address.fromLong(b), pc))) { bestBuf = b; bestReg = i; bestClin = -1; }
            i += 1;
        }
        int c = 0;
        while (c < ClassInitializer.clinitN)
        {
            long b = ClassInitializer.clinitEntry.get(c);
            if (b != 0L && b <= pc.toLong() && b > bestBuf
                    && (pEnd != 0L ? b >= pStart : inSameCodeBlock(Address.fromLong(b), pc))) { bestBuf = b; bestClin = c; bestReg = -1; }
            c += 1;
        }
        long clsStr = 0L;
        long methStr = 0L;
        long fileStr = 0L;
        long line = 0L;
        if (bestReg >= 0)
        {
            clsStr = Loader.guestBinaryName(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].classOff + 2L),
                    u2(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].classOff)));
            methStr = Loader.guestStringUtf8(MethodRegistry.rgTab[bestReg].base.toAddress(), MethodRegistry.rgTab[bestReg].nameOff);
            fileStr = Loader.guestStringUtf8(MethodRegistry.rgTab[bestReg].src, 0);
            line = lineAtOffset(MethodRegistry.rgTab[bestReg].line.toLong(), (int) ((pc.toLong() - bestBuf) >> 2));
        }
        else if (bestClin >= 0)
        {
            clsStr = Loader.guestBinaryName(ClassInitializer.clinitBase.get(bestClin).plus(ClassInitializer.clinitNameOff[bestClin] + 2L),
                    u2(ClassInitializer.clinitBase.get(bestClin).plus(ClassInitializer.clinitNameOff[bestClin])));
            methStr = Loader.guestString(Magic.bytes("<clinit>"));
        }
        else
        {
            long tab = VM.imageSymTable;                    // writer-compiled VM/board method: image symbol table
            long n = VM.imageSymCount;
            long k = 0;
            while (k < n)
            {
                Address e = Address.fromLong(tab + k * SYM_ENTRY);
                long start = e.loadLong();
                if (pc.toLong() >= start && pc.toLong() < e.plus(8L).loadLong())
                {
                    // The symbol is "owner/Class.method", combined: split it at the LAST '.' (a method name
                    // has none) so the class is a class and the method a method, as on a JVM.
                    Address sym = e.plus(16L).loadAddress();
                    int symLen = u2(sym);
                    int dot = symLen - 1;
                    while (dot > 0 && u1(sym.plus(2L + dot)) != 0x2E)
                    {
                        dot -= 1;
                    }
                    if (dot > 0)
                    {
                        clsStr = Loader.guestBinaryName(sym.plus(2L), dot);
                        methStr = Loader.guestBytes(sym.plus(2L + dot + 1L), symLen - dot - 1);
                    }
                    else
                    {
                        methStr = Loader.guestStringUtf8(sym, 0);
                    }
                    fileStr = Loader.guestStringUtf8(e.plus(24L).loadAddress(), 0);
                    line = lineAtOffset(e.plus(32L).loadLong(), (int) ((pc.toLong() - start) >> 2));
                    k = n;
                }
                else
                {
                    k += 1;
                }
            }
        }
        return element(clsStr, methStr, fileStr, line, steTib);
    }

    /** Allocate a StackTraceElement with these four fields (the strings are guest Strings, or 0). */
    private static long element(long clsStr0, long methStr0, long fileStr, long line, Address steTib)
    {
        long clsStr = clsStr0;
        long methStr = methStr0;
        // declaringClass MUST NOT be null, and this is not tidiness: a caller that walks EVERY element and
        // asks getClassName() gets a null and NPEs inside its own code, naming ITS class rather than this gap.
        // JUnit's ExceptionUtils.pruneStackTrace does exactly that (className.startsWith("org.junit.start.")),
        // and it is what stopped the console launcher while it was REPORTING an engine failure -- so the real
        // failure was replaced by a mystery NPE in the reporter.
        //
        // The image-frame branch above fills in only the method (the combined "owner/Class.method"), on the
        // premise -- stated in this method's own comment -- that such frames "sit above the guest frames the
        // caller inspects, so their exact split doesn't matter". That holds for PRINTING and is false for any
        // caller that reads the fields. A pc found in no table at all leaves BOTH null.
        //
        // The placeholder is deliberately not a plausible class name: it must not collide with a prefix a
        // caller prunes on, and a reader seeing it should know the frame was unnameable rather than believe it.
        if (clsStr == 0L)
        {
            clsStr = Loader.guestString(Magic.bytes("<vm>"));
        }
        if (methStr == 0L)
        {
            methStr = Loader.guestString(Magic.bytes("<unknown>"));
        }
        // The four fields are found BY NAME: StackTraceElement is the JDK 26 class, whose layout puts the
        // class-loader, module and Class-object fields first. Its other fields stay null/0 -- format 0 is
        // stock's "show all", and toString prints no loader or module for a null name.
        if (steTib.NE(steFieldsTib))
        {
            int si = ClassRegistry.classIndexByName(Magic.bytes("java/lang/StackTraceElement"));
            steSize = 16L + ClassRegistry.clTab[si].fieldCount * 8L;
            steClassOff = FieldRegistry.instanceFieldOffset(si, Magic.bytes("declaringClass"));
            steMethodOff = FieldRegistry.instanceFieldOffset(si, Magic.bytes("methodName"));
            steFileOff = FieldRegistry.instanceFieldOffset(si, Magic.bytes("fileName"));
            steLineOff = FieldRegistry.instanceFieldOffset(si, Magic.bytes("lineNumber"));
            steFieldsTib = steTib;
        }
        ObjectReference ste = Heap.alloc((int) steSize).toObjectReference();
        ste.toAddress().store(steTib);
        ste.toAddress().plus(steClassOff).store(clsStr);
        ste.toAddress().plus(steMethodOff).store(methStr);
        ste.toAddress().plus(steFileOff).store(fileStr);
        ste.toAddress().plus(steLineOff).store(line);
        return ste.toLong();
    }


    /** Bytes per image symbol entry: {codeStart, codeEnd, nameAddr, srcAddr, lineAddr, inlineAddr}. */
    static final long SYM_ENTRY = 48L;

    /** The image symbol entry whose code contains {@code pc}, or zero. */
    static Address imageEntryAt(Address pc)
    {
        long tab = VM.imageSymTable;
        long n = VM.imageSymCount;
        long k = 0;
        while (tab != 0L && k < n)
        {
            Address e = Address.fromLong(tab + k * SYM_ENTRY);
            if (pc.toLong() >= e.loadLong() && pc.toLong() < e.plus(8L).loadLong())
            {
                return e;
            }
            k += 1;
        }
        return Address.zero();
    }

    /** The image entry, or else the JIT inline entry ({@link #addJitInline}), whose code contains {@code pc}. */
    private static Address inlineEntryAt(Address pc)
    {
        Address e = imageEntryAt(pc);
        if (!e.isZero())
        {
            return e;
        }
        int k = 0;
        while (k < jitInlN)
        {
            Address j = Address.fromLong(jitInl[k]);
            if (pc.toLong() >= j.loadLong() && pc.toLong() < j.plus(8L).loadLong())
            {
                return j;
            }
            k += 1;
        }
        return Address.zero();
    }

    // ---- O4-3a: inline tables for board-compiled opt bodies --------------------------------------------------

    /** The JIT inline entries, in the image entry's shape ({@link #SYM_ENTRY}); their bodies are pinned. */
    private static long[] jitInl;
    private static int jitInlN;

    /** A {u2 len}{bytes} utf8 of length 0: the source of a class with no SourceFile attribute. */
    private static long noSource;

    /**
     * O4-3a: give the opt body of method {@code i} of the current class, words {@code [start, end)}, an inline entry
     * the trace walk reads as it reads the image's: {codeStart, codeEnd, symbol, source, 0, table}, the table
     * {nSites, nRanges}{symbol, source, parent, callLine}*{start, end, site, line}*. A site's callee is
     * {@code int[]{nameOff, codeOff}} in the current blob ({@link BoardCallees}). The entry, its symbols and its
     * table go in one code-arena block, pinned with the body: neither moves nor dies, so the raw addresses hold.
     */
    static void addJitInline(long start, long end, int i, compiler.opt.OptCompiler.InlineRanges r)
    {
        Address base = Loader.gView.base.toAddress();
        int clsOff = Loader.gView.thisNameOff;
        int rootName = Loader.findNameByCode(Loader.mCode[i]);
        int ns = r.nSites;
        int nr = r.n;
        long symBytes = symbolBytes(base, clsOff, rootName);
        int s = 0;
        while (s < ns)
        {
            InlineSite c = (InlineSite) r.siteCallee[s];
            symBytes += symbolBytes(Address.fromLong(c.blob), c.classOff, c.nameOff);
            s += 1;
        }
        long tableBytes = 8L + ns * 24L + nr * 16L;
        Address blk = Heap.allocCode((int) (SYM_ENTRY + tableBytes + symBytes));
        Heap.pinCodeAt(blk);
        Heap.pinCodeAt(Address.fromLong(start));
        Address t = blk.plus(SYM_ENTRY);
        Address sym = t.plus(tableBytes);
        t.store(ns);
        t.plus(4L).store(nr);
        s = 0;
        while (s < ns)
        {
            InlineSite c = (InlineSite) r.siteCallee[s];
            Address site = t.plus(8L + s * 24L);
            int parent = r.siteParent[s];
            site.store(sym.toLong());
            site.plus(8L).store(sourceOr(c.src).toLong());
            site.plus(16L).store(parent);
            site.plus(20L).store(parent < 0 ? lineOf(Loader.mCode[i], r.siteCallBci[s])
                                            : ((InlineSite) r.siteCallee[parent]).lineAt(r.siteCallBci[s]));
            sym = writeSymbol(sym, Address.fromLong(c.blob), c.classOff, c.nameOff);
            s += 1;
        }
        Address rr = t.plus(8L + ns * 24L);
        int k = 0;
        while (k < nr)
        {
            rr.store(r.start[k]);
            rr.plus(4L).store(r.end[k]);
            rr.plus(8L).store(r.site[k]);
            rr.plus(12L).store(((InlineSite) r.siteCallee[r.site[k]]).lineAt(r.bci[k]));
            rr = rr.plus(16L);
            k += 1;
        }
        blk.store(start);
        blk.plus(8L).store(end);
        blk.plus(16L).store(sym.toLong());
        writeSymbol(sym, base, clsOff, rootName);
        blk.plus(24L).store(sourceOr(sourceFileAddr().toLong()).toLong());
        blk.plus(32L).store(0L);
        blk.plus(40L).store(t.toLong());
        if (jitInl == null || jitInlN == jitInl.length)
        {
            long[] g = new long[jitInl == null ? 64 : jitInl.length * 2];
            int c = 0;
            while (c < jitInlN)
            {
                g[c] = jitInl[c];
                c += 1;
            }
            jitInl = g;
        }
        jitInl[jitInlN] = blk.toLong();
        jitInlN += 1;
    }

    /** The bytes {@link #writeSymbol} takes for class {@code clsOff} and method {@code nameOff} of {@code blob}. */
    private static long symbolBytes(Address blob, int clsOff, int nameOff)
    {
        return (2L + u2(blob.plus(clsOff)) + 1L + (nameOff == 0 ? 0 : u2(blob.plus(nameOff))) + 7L) & ~7L;
    }

    /** {@code src}, or an empty Utf8 when a class has no SourceFile attribute. */
    private static Address sourceOr(long src)
    {
        if (src != 0L)
        {
            return Address.fromLong(src);
        }
        if (noSource == 0L)
        {
            Address z = Heap.allocCode(8);
            Heap.pinCodeAt(z);
            z.store(0L);
            noSource = z.toLong();
        }
        return Address.fromLong(noSource);
    }

    /** {u2 len}"owner/Class.method" at {@code at} (8-byte aligned after it): the next free address. */
    private static Address writeSymbol(Address at, Address base, int clsOff, int nameOff)
    {
        int cl = u2(base.plus(clsOff));
        int nl = nameOff == 0 ? 0 : u2(base.plus(nameOff));
        int len = cl + 1 + nl;
        at.store((byte) (len >> 8));
        at.plus(1L).store((byte) len);
        int k = 0;
        while (k < cl)
        {
            at.plus(2L + k).store((byte) u1(base.plus(clsOff + 2 + k)));
            k += 1;
        }
        at.plus(2L + cl).store((byte) 0x2E);
        k = 0;
        while (k < nl)
        {
            at.plus(3L + cl + k).store((byte) u1(base.plus(nameOff + 2 + k)));
            k += 1;
        }
        return at.plus((2L + len + 7L) & ~7L);
    }

    /** The source line of {@code bci} in the method whose bytecode is at {@code code} (current blob), or -1. */
    private static int lineOf(long code, int bci)
    {
        int codeBodyOff = (int) (code - Loader.gView.base.toLong()) - 8;
        int lnt = ClassReader.lineNumberTableOff(Loader.gView.bytes, Loader.gView.cp, codeBodyOff, Magic.bytes("LineNumberTable"));
        return lnt < 0 || bci < 0 ? -1 : ClassReader.lineForBci(Loader.gView.bytes, lnt, bci);
    }

    /**
     * O3-2b: the inline range record ({@code {start, end, site, line}}, word offsets) of entry {@code e}'s table
     * that contains {@code pc}, or zero when the code there is the method's own. The table is
     * {@code {nSites, nRanges} {nameAddr, srcAddr, parent, callLine}* {start, end, site, line}*}.
     */
    private static Address inlineRangeAt(Address e, Address pc)
    {
        Address t = e.plus(40L).loadAddress();
        if (t.isZero())
        {
            return Address.zero();
        }
        int ns = t.loadInt();
        int nr = t.plus(4L).loadInt();
        int off = (int) ((pc.toLong() - e.loadLong()) >> 2);
        Address r = t.plus(8L + ns * 24L);
        int k = 0;
        while (k < nr)
        {
            if (off >= r.loadInt() && off < r.plus(4L).loadInt())
            {
                return r;
            }
            r = r.plus(16L);
            k += 1;
        }
        return Address.zero();
    }

    /** Site {@code s}'s record in inline table {@code t}: {nameAddr, srcAddr, int parent, int callLine}. */
    private static Address inlineSite(Address t, int s)
    {
        return t.plus(8L + s * 24L);
    }

    /** O3-2b: how many inlined callees the code at {@code pc} stands inside (0: none, or not image code). */
    static int inlineDepth(Address pc)
    {
        Address e = inlineEntryAt(pc);
        if (e.isZero())
        {
            return 0;
        }
        Address r = inlineRangeAt(e, pc);
        if (r.isZero())
        {
            return 0;
        }
        Address t = e.plus(40L).loadAddress();
        int n = 0;
        int s = r.plus(8L).loadInt();
        while (s >= 0 && n < 64)
        {
            n += 1;
            s = inlineSite(t, s).plus(16L).loadInt();
        }
        return n;
    }

    /**
     * O3-2b: element {@code d} (innermost first) of an opt frame whose code at {@code pc} was inlined, or 0 when
     * the code there is the method's own (the ordinary lookup names it). The innermost element's line is the
     * range's; each enclosing one's is the line of the call in it.
     */
    private static long inlineElement(Address pc, Address steTib, int d)
    {
        Address e = inlineEntryAt(pc);
        if (e.isZero())
        {
            return 0L;
        }
        Address r = inlineRangeAt(e, pc);
        if (r.isZero())
        {
            return 0L;
        }
        Address t = e.plus(40L).loadAddress();
        int s = r.plus(8L).loadInt();
        long line = r.plus(12L).loadInt();
        int k = 0;
        while (k < d && s >= 0)
        {
            line = inlineSite(t, s).plus(20L).loadInt();
            s = inlineSite(t, s).plus(16L).loadInt();
            k += 1;
        }
        Address sym = s >= 0 ? inlineSite(t, s).loadAddress() : e.plus(16L).loadAddress();
        Address src = s >= 0 ? inlineSite(t, s).plus(8L).loadAddress() : e.plus(24L).loadAddress();
        return element(symClass(sym), symMethod(sym), Loader.guestStringUtf8(src, 0), line, steTib);
    }

    /** The index of the last '.' in an {@code owner/Class.method} symbol ({u2 len}{bytes}), or 0 when none. */
    private static int symDot(Address sym)
    {
        int dot = u2(sym) - 1;
        while (dot > 0 && u1(sym.plus(2L + dot)) != 0x2E)
        {
            dot -= 1;
        }
        return dot;
    }

    /** The class half of an image symbol, as a guest String (0 when it has no '.'). */
    private static long symClass(Address sym)
    {
        int dot = symDot(sym);
        return dot > 0 ? Loader.guestBinaryName(sym.plus(2L), dot) : 0L;
    }

    /** The method half of an image symbol, as a guest String. */
    private static long symMethod(Address sym)
    {
        int dot = symDot(sym);
        return dot > 0 ? Loader.guestBytes(sym.plus(2L + dot + 1L), u2(sym) - dot - 1) : Loader.guestStringUtf8(sym, 0);
    }

    /**
     * Walk the frame chain from ({@code pc},{@code sp}) with {@link VM#frameSizeAt}: record each frame's PC into
     * {@code arr} (a StackTraceElement[]) if non-0, else just count. Stops at the run-trampoline (so a spawned
     * thread's bottom frame is run(), not the trampoline) and at main()'s caller ({@link VM#isLaunchFrame}). {@code savedX30} (non-0 only for a parked thread) lets
     * the FIRST frame step over a leaf {@code taskYield} whose caller return is in x30, not on the stack.
     */
    private static int traceWalk(long pc, long sp, long savedX30, ObjectReference arr, Address steTib)
    {
        long cpc = pc;
        long csp = sp;
        boolean first = true;
        int n = 0;
        while (n < 64 && cpc > 0x1000L)
        {
            if (VM.runTrampAddr != 0L && cpc >= VM.runTrampAddr && cpc < VM.runTrampAddr + 64L)
            {
                break;                                     // run-trampoline: end the trace at run()
            }
            int dd = inlineDepth(Address.fromLong(cpc));     // O3-2b: the frames inlining folded into this one
            int k = 0;
            while (k <= dd)
            {
                if (!arr.isNull())
                {
                    long ste = frameToElement(Address.fromLong(cpc), steTib, k);   // allocates: store after it (S7-4d''')
                    WriteBarrier.putElem(arr.toAddress(), n, ste);                // arr is a reference: a move updates it
                }
                n += 1;
                k += 1;
            }
            long cfs = VM.frameSizeAt(Address.fromLong(cpc));
            if (cfs == 0L)
            {
                if (first && savedX30 > 0x1000L)
                {
                    cpc = savedX30 - 4L;                   // leaf top frame (taskYield): caller return is x30, SP unchanged
                    first = false;
                    continue;
                }
                break;                                     // top of the resolvable stack
            }
            cpc = Address.fromLong(csp).loadLong() - 4L;                  // caller's return address (the call site)
            csp += cfs;
            first = false;
            if (VM.isLaunchFrame(Address.fromLong(cpc)))
            {
                break;                                     // below main(): end the trace at main, as on a JVM
            }
        }
        return n;
    }

    /**
     * Materialise a {@code StackTraceElement[]} from a Throwable's INLINE backtrace ({@code bt0..bt7} at
     * {@code obj+16..+72}, 0-terminated), which {@link VM#unwind} fills at THROW time -- or, when the trace was
     * deeper than eight frames, from the full-depth {@code long[]} in {@code Throwable.backtrace} that
     * {@code VMUnwind.fillInTrace} records (DeepTraceProbe: a 20-deep throw used to come back as 8 frames).
     *
     * <p>An exception that has been constructed but not yet thrown therefore yields an EMPTY array, which is
     * correct rather than merely convenient: stock semantics would capture at construction, and joe-ng
     * deliberately captures at throw so that propagation allocates nothing. Callers that walk the result are
     * fine with empty -- JUnit's {@code maybeTrimStackTrace}, the reason this exists, loops over the array and
     * returns early when it finds no match.
     */
    static long traceFromThrowable(ObjectReference exc)
    {
        if (exc.isNull())
        {
            return 0L;
        }
        DataReference tib = steTib();
        Address deep = Address.fromLong(throwableBacktrace(exc));             // every frame, when there were more than eight
        int n = 0;
        if (!deep.isZero())
        {
            n = deep.plus(ObjectModel.ARRAY_LENGTH_OFFSET).loadInt();
        }
        else
        {
            while (n < 8 && exc.toAddress().plus(16L).plus((long) n * 8L).loadLong() != 0L)
            {
                n += 1;
            }
        }
        // O3-2b: a pc in inlined code is several Java frames; count them all before allocating
        int total = 0;
        int i = 0;
        while (i < n)
        {
            total += 1 + inlineDepth(backtracePc(exc, deep, i));
            i += 1;
        }
        ObjectReference arr = Heap.allocArray(total, 8).toObjectReference();
        if (!tib.isZero())
        {
            arr.toAddress().plus(ObjectModel.TIB_OFFSET).store(ArrayTypes.refArrayTib(tib.loadAddress()));
        }
        i = 0;
        int at = 0;
        while (i < n)
        {
            Address fpc = backtracePc(exc, deep, i);
            int dd = inlineDepth(fpc);
            int k = 0;
            while (k <= dd)
            {
                long ste = frameToElement(fpc, tib.toAddress(), k);     // allocates: arr may be old after it (S7-4d''')
                WriteBarrier.putElem(arr.toAddress(), at, ste);
                at += 1;
                k += 1;
            }
            i += 1;
        }
        return arr.toLong();
    }

    /** Backtrace pc {@code i} of {@code exc}: from the full-depth array when there is one, else the inline slots. */
    private static Address backtracePc(ObjectReference exc, Address deep, int i)
    {
        return !deep.isZero() ? deep.plus(ObjectModel.ARRAY_BASE_OFFSET).plus((long) i * 8L).loadAddress()
                              : exc.toAddress().plus(16L).plus((long) i * 8L).loadAddress();
    }

    static long throwableBacktraceOff()
    {
        if (thrBacktraceOff == 0L && ClassRegistry.clTab != null)
        {
            int ti = ClassRegistry.classIndexByName(Magic.bytes("java/lang/Throwable"));
            if (ti >= 0)
            {
                thrBacktraceOff = FieldRegistry.instanceFieldOffset(ti, Magic.bytes("backtrace"));   // -1 if absent: cached
            }
        }
        return thrBacktraceOff;
    }

    /**
     * {@code exc}'s full-depth backtrace ({@code long[]} of pcs), or 0 when its trace is the inline slots. The
     * field holds {@code exc} ITSELF for an inline trace (see {@link #newThrowableBacktrace}), and null when none
     * was captured; both answer 0 here.
     */
    static long throwableBacktrace(ObjectReference exc)
    {
        long off = throwableBacktraceOff();
        ObjectReference bt = off > 0L ? exc.toAddress().plus(off).loadObjectReference() : ObjectReference.nullReference();
        return bt.EQ(exc) ? 0L : bt.toLong();
    }

    /**
     * Whether {@code exc} is a VM-allocated exception still waiting for its trace: {@link RuntimeEntrypoints#newExc} sets its
     * backtrace to itself, and nothing has filled the inline slots yet. These, and only these, are filled at the
     * throw ({@code VMUnwind.captureTrace}); a constructed exception has its trace from construction, or none
     * when stock would have none (a false {@code writableStackTrace}, or an overridden {@code fillInStackTrace}).
     */
    static boolean awaitsThrowTrace(ObjectReference exc)
    {
        long off = throwableBacktraceOff();
        return off > 0L && exc.toAddress().plus(off).loadObjectReference().EQ(exc) && exc.toAddress().plus(16L).loadLong() == 0L;
    }

    /**
     * Give {@code exc} a fresh backtrace of {@code n} pcs (a {@code magic.CodeArray}, read as a {@code long[]}) and
     * return it, or 0 when the field is unknown. With
     * {@code n == 0} it records that the trace is the INLINE slots instead, by storing {@code exc} itself:
     * stock's Throwable reads a null backtrace as "no trace captured", so it must be non-null, and a re-capture
     * ({@code fillInStackTrace()} again) that now fits the slots must not leave an older, deeper trace in place.
     */
    static long newThrowableBacktrace(ObjectReference exc, int n)
    {
        long off = throwableBacktraceOff();
        if (off <= 0L)
        {
            return 0L;
        }
        if (n == 0)
        {
            exc.toAddress().plus(off).store(exc);
            return 0L;
        }
        CodeArray pcs = CodeArray.create(n);           // a vm.CodeElem[]: its pcs are code roots (frames/GC arc S6b-3)
        long arr = Magic.addrOf(pcs);
        WriteBarrier.putRef(exc.toAddress(), off, arr);  // exc may be old: the create above can collect (S7-4d''')
        return arr;
    }

    /** Materialise a {@code StackTraceElement[]} for the frame chain at ({@code pc},{@code sp}). */
    static long buildTrace(long pc, long sp, long savedX30)
    {
        DataReference tib = steTib();
        int count = traceWalk(pc, sp, savedX30, ObjectReference.nullReference(), tib.toAddress());  // pass 1: count
        ObjectReference arrRef = Heap.allocArray(count, 8).toObjectReference();              // StackTraceElement[count]
        if (!tib.isZero())
        {
            // Give the array the [LStackTraceElement; TIB (element Type = TIB[0]) so a `checkcast
            // [LStackTraceElement;` on a Map.Entry.getValue() result passes instead of walking a null Type.
            arrRef.toAddress().plus(ObjectModel.TIB_OFFSET).store(ArrayTypes.refArrayTib(tib.loadAddress()));
        }
        // pass 2: fill. It ALLOCATES an element per frame, so the array may move: a raw copy taken before it (as
        // this was) would be filled in the old place and returned stale -- the newExc bug (O4-3a) in another shape.
        traceWalk(pc, sp, savedX30, arrRef, tib.toAddress());
        return arrRef.toLong();
    }

    /** Print the ONE demand-compiled method (or {@code <clinit>}) containing {@code addr} as a single line
     *  "class.method +0xoff" -- the printStackTrace frame formatter (compact vs {@link Loader#reportMethodAt}). */
    /**
     * Whether {@code pc} lies in the same code block as the compiled buffer {@code buf}.
     *
     * <p>The pc -> method lookups pick the nearest registered buffer at-or-below the pc, which has no upper
     * bound of its own: an address in an UNREGISTERED buffer -- a lambda thunk, a line table, a stub, or
     * plain garbage from a derailed unwind -- silently borrows the name of whatever method sits below it.
     * Every bogus pc then reports as the same method (the one with the highest registered buffer), which is
     * how a fault report came to blame {@code LinkedKeySet.toArray} for addresses that were not code at all,
     * and {@code String.<clinit>+0xC8} for a buffer that was never String's.
     *
     * <p>A method's buffer IS a code block, so the block containing {@code buf} is the method's extent and a
     * pc outside it belongs to something else. An unregistered block ({@code 0}) is ACCEPTED rather than
     * rejected: that is the pre-existing behaviour, and image/native addresses must keep resolving.
     */
    private static boolean inSameCodeBlock(Address buf, Address pc)
    {
        long end = Heap.codeBlockEndAt(buf).toLong();
        return end == 0L || pc.toLong() < end;
    }

    /**
     * Name the nearest registered body BELOW {@code addr}, ignoring the code-block bound. A frame that no
     * table claims is either compiled by a path that never registers it, or registered but rejected because
     * the pc ran past its block end -- and only the distance to the nearest entry tells those apart.
     */
    private static void printNearestBelow(Address addr)
    {
        long best = 0L;
        int bestReg = -1;
        int i = 0;
        while (i < MethodRegistry.rgCount)
        {
            if (MethodRegistry.rgTab[i].buf.toLong() != 0L && MethodRegistry.rgTab[i].buf.toLong() <= addr.toLong() && MethodRegistry.rgTab[i].buf.toLong() > best)
            {
                best = MethodRegistry.rgTab[i].buf.toLong();
                bestReg = i;
            }
            i += 1;
        }
        if (bestReg < 0)
        {
            return;
        }
        Uart.write(Magic.bytes(" after "));
        Loader.writeName(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].classOff + 2), u2(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].classOff)));
        Uart.putc(0x2E);
        Loader.writeName(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].nameOff + 2), u2(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].nameOff)));
        Uart.write(Magic.bytes(" +"));
        VM.printHex(addr.toLong() - best);
        Uart.write(Magic.bytes(" end="));
        VM.printHex(Heap.codeBlockEndAt(Address.fromLong(best)).toLong());
    }

    static void printFrameAt(Address addr)
    {
        // THE BLOCK LOOKUP IS HOISTED, and that is the whole cost of a stack trace. `inSameCodeBlock` calls
        // `Heap.codeBlockEndAt`, which LINEARLY SCANS EVERY CODE BLOCK -- and it was called once per registry
        // entry that beat the running best, so naming ONE frame was O(rgCount * codeBlockN) with both tables
        // growing all boot. The user's report is the signature: each printed frame took longer than the last.
        //
        // addr's block is the same for every candidate, so it is computed ONCE. With it known, "buf is in
        // addr's block" is a RANGE TEST: the scan already requires buf <= addr, so buf >= aStart settles it
        // exactly, with no inner scan at all.
        //
        // When addr is in NO block -- image/baked code, where codeBlockEndAt answers 0 -- the original
        // predicate degenerates to "buf is in no block either", which cannot be answered by a range test. That
        // path keeps the per-candidate call: it is exact, it is rare, and such a frame is about to be named by
        // printImageFrameAt anyway.
        long aEnd = Heap.codeBlockEndAt(addr).toLong();
        long aStart = aEnd == 0L ? 0L : Heap.codeBlockStartAt(addr).toLong();
        long bestBuf = 0L;
        int bestReg = -1;
        int bestClin = -1;
        int i = 0;
        while (i < MethodRegistry.rgCount)
        {
            long b = MethodRegistry.rgTab[i].buf.toLong();
            if (b != 0L && b <= addr.toLong() && b > bestBuf
                    && (aEnd != 0L ? b >= aStart : inSameCodeBlock(Address.fromLong(b), addr))) { bestBuf = b; bestReg = i; bestClin = -1; }
            i += 1;
        }
        int c = 0;
        while (c < ClassInitializer.clinitN)
        {
            long b = ClassInitializer.clinitEntry.get(c);
            if (b != 0L && b <= addr.toLong() && b > bestBuf
                    && (aEnd != 0L ? b >= aStart : inSameCodeBlock(Address.fromLong(b), addr))) { bestBuf = b; bestClin = c; bestReg = -1; }
            c += 1;
        }
        if (bestReg < 0 && bestClin < 0)
        {
            if (!printImageFrameAt(addr))                            // writer-compiled VM/driver code: image symbol table
            {
                Uart.write(Magic.bytes("<unclaimed pc="));
                VM.printHex(addr.toLong());
                printNearestBelow(addr);                        // the only handle on a frame no table claims
                Uart.putc(0x3E);

            }
            return;
        }
        if (bestReg >= 0)
        {
            Loader.writeName(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].classOff + 2),
                    u2(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].classOff)));
            Uart.putc(0x2E);
            Loader.writeName(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].nameOff + 2), u2(MethodRegistry.rgTab[bestReg].base.plus(MethodRegistry.rgTab[bestReg].nameOff)));
            int line = lineAtOffset(MethodRegistry.rgTab[bestReg].line.toLong(), (int) ((addr.toLong() - bestBuf) >> 2)); // (pc-base)/4 = word offset
            if (!MethodRegistry.rgTab[bestReg].src.isZero())
            {
                Uart.putc(0x28);                                 // '('
                Loader.writeName(MethodRegistry.rgTab[bestReg].src.plus(2), u2(MethodRegistry.rgTab[bestReg].src));   // SourceFile filename
                if (line >= 0)
                {
                    Uart.putc(0x3A);                             // ':'
                    VM.printDec(line);
                }
                Uart.putc(0x29);                                 // ')'
            }
        }
        else
        {
            Loader.writeName(ClassInitializer.clinitBase.get(bestClin).plus(ClassInitializer.clinitNameOff[bestClin] + 2),
                    u2(ClassInitializer.clinitBase.get(bestClin).plus(ClassInitializer.clinitNameOff[bestClin])));
            Uart.write(Magic.bytes(".<clinit>"));
        }
        Uart.write(Magic.bytes(" [pc="));                        // debug: absolute PC + offset into the method
        VM.printHex(addr.toLong());                                       // printHex already prints the "0x" prefix
        Uart.write(Magic.bytes(" +"));
        VM.printHex(addr.toLong() - bestBuf);
        Uart.putc(0x5D);                                         // ']'
    }

    /**
     * Resolve a writer-compiled (image) code address via the embedded image symbol table (built by
     * ImageBuilder): entries {@code {codeStart, codeEnd, nameAddr, srcAddr, lineAddr}} (5 longs). Prints
     * {@code owner/Class.method(SourceFile.java:line) [pc=... +off]} like a loaded frame, or returns false
     * if {@code addr} is in no image method. Linear scan (traces are rare).
     */
    private static boolean printImageFrameAt(Address addr)
    {
        long tab = VM.imageSymTable;
        if (tab == 0L)
        {
            return false;
        }
        long n = VM.imageSymCount;
        long i = 0;
        while (i < n)
        {
            Address e = Address.fromLong(tab + i * SYM_ENTRY);                     // 6 longs per entry
            long start = e.loadLong();
            if (addr.toLong() >= start && addr.toLong() < e.plus(8L).loadLong())
            {
                Address nameAddr = e.plus(16L).loadAddress();
                Address srcAddr = e.plus(24L).loadAddress();
                printInlined(e, addr);                           // O3-2b: the callees inlined at addr, innermost first
                Loader.writeName(nameAddr.plus(2), u2(nameAddr));    // "owner/Class.method"
                int srcLen = u2(srcAddr);
                if (srcLen > 0)
                {
                    Uart.putc(0x28);                             // '('
                    Loader.writeName(srcAddr.plus(2), srcLen);       // SourceFile filename
                    int line = inlineRootLine(e, addr);
                    if (line == -2)
                    {
                        line = lineAtOffset(e.plus(32L).loadLong(), (int) ((addr.toLong() - start) >> 2));
                    }
                    if (line >= 0)
                    {
                        Uart.putc(0x3A);                         // ':'
                        VM.printDec(line);
                    }
                    Uart.putc(0x29);                             // ')'
                }
                Uart.write(Magic.bytes(" [pc="));
                VM.printHex(addr.toLong());
                Uart.write(Magic.bytes(" +"));
                VM.printHex(addr.toLong() - start);
                Uart.putc(0x5D);
                return true;
            }
            i += 1;
        }
        return false;
    }

    /**
     * O3-2b: in inlined code, the line of the outermost inlined call in the method itself (the line table there
     * maps the inlined words by the call's bci, which the monotone filter may have dropped), or -2: not inlined.
     */
    private static int inlineRootLine(Address e, Address addr)
    {
        Address r = inlineRangeAt(e, addr);
        if (r.isZero())
        {
            return -2;
        }
        Address t = e.plus(40L).loadAddress();
        int s = r.plus(8L).loadInt();
        int line = -1;
        int guard = 0;
        while (s >= 0 && guard < 64)
        {
            line = inlineSite(t, s).plus(20L).loadInt();
            s = inlineSite(t, s).plus(16L).loadInt();
            guard += 1;
        }
        return line;
    }

    /** O3-2b: for a pc in inlined code, print each inlined callee as {@code Class.method(File:line) <- }. */
    private static void printInlined(Address e, Address addr)
    {
        Address r = inlineRangeAt(e, addr);
        if (r.isZero())
        {
            return;
        }
        Address t = e.plus(40L).loadAddress();
        int s = r.plus(8L).loadInt();
        int line = r.plus(12L).loadInt();
        int guard = 0;
        while (s >= 0 && guard < 64)
        {
            Address site = inlineSite(t, s);
            Address name = site.loadAddress();
            Address src = site.plus(8L).loadAddress();
            Loader.writeName(name.plus(2), u2(name));
            Uart.putc(0x28);                                     // '('
            Loader.writeName(src.plus(2), u2(src));
            Uart.putc(0x3A);                                     // ':'
            VM.printDec(line);
            Uart.write(Magic.bytes(") <- "));
            line = site.plus(20L).loadInt();
            s = site.plus(16L).loadInt();
            guard += 1;
        }
    }

    /** Address of the current class's SourceFile filename Utf8 (persists in the blob), or 0 if none. */
    static Address sourceFileAddr()
    {
        int off = ClassReader.sourceFileNameOff(Loader.gView.bytes, Loader.gView.cp, Loader.gView.afterCp, Magic.bytes("SourceFile"));
        return off < 0 ? Address.zero() : Loader.gView.base.plus(off);
    }

    static long buildLineTable(int i, int[] bcToWord)
    {
        if (bcToWord == null)
        {
            return 0L;
        }
        int codeBodyOff = (int) (Loader.mCode[i] - Loader.gView.base.toLong()) - 8;   // Code attr body (max_stack) sits 8 bytes before code[]
        int lntOff = ClassReader.lineNumberTableOff(Loader.gView.bytes, Loader.gView.cp, codeBodyOff, Magic.bytes("LineNumberTable"));
        if (lntOff < 0)
        {
            return 0L;
        }
        int len = bcToWord.length;
        if (lnAt == null || lnAt.length < len)
        {
            lnAt = new int[len < 4096 ? 4096 : len];      // scratch, reused: compiles hold the loader lock
        }
        ClassReader.linesByBci(Loader.gView.bytes, lntOff, lnAt, len);
        int n = 0;
        int prev = -1;
        int bci = 0;
        while (bci < len)                                 // pass 1: count line transitions
        {
            if (bcToWord[bci] >= 0)
            {
                int line = lnAt[bci];
                if (line != prev)
                {
                    n += 1;
                    prev = line;
                }
            }
            bci += 1;
        }
        if (4 + n * 8 >= 0x80000)
        {
            Uart.write(Magic.bytes("  HUGE lineTable n="));
            VM.printDec(n);
            Uart.write(Magic.bytes(" for "));
            Loader.printCurrentClass();
            Uart.putc(0x0A);
        }
        Address tab = Heap.allocCode(4 + n * 8);
        tab.store(n);
        Address w = tab.plus(4);
        prev = -1;
        bci = 0;
        while (bci < len)                                 // pass 2: emit (wordOffset, line) at each transition
        {
            if (bcToWord[bci] >= 0)
            {
                int line = lnAt[bci];
                if (line != prev)
                {
                    w.store(bcToWord[bci]);
                    w.plus(4).store(line);
                    w = w.plus(8);
                    prev = line;
                }
            }
            bci += 1;
        }
        return tab.toLong();
    }

    /**
     * O4-1b: an optimizing-tier body's line table, from its (word, bci) pairs in CODE order -- its blocks are not in bci
     * order, so {@link #buildLineTable}'s bci walk would hand a word the line of a different block (the image's opt
     * methods take the same pairs in the writer). The same table shape: {@link #lineAtOffset} takes the nearest
     * transition at or below a word, whatever order they are in.
     */
    static long buildOptLineTable(int i, int[] pcBci)
    {
        int codeBodyOff = (int) (Loader.mCode[i] - Loader.gView.base.toLong()) - 8;
        int lntOff = ClassReader.lineNumberTableOff(Loader.gView.bytes, Loader.gView.cp, codeBodyOff, Magic.bytes("LineNumberTable"));
        if (lntOff < 0 || pcBci == null)
        {
            return 0L;
        }
        int len = Loader.mLen[i];
        if (lnAt == null || lnAt.length < len)
        {
            lnAt = new int[len < 4096 ? 4096 : len];
        }
        ClassReader.linesByBci(Loader.gView.bytes, lntOff, lnAt, len);
        int n = 0;
        int prev = -1;
        int k = 0;
        while (k + 1 < pcBci.length)                       // pass 1: count line transitions in code order
        {
            int bci = pcBci[k + 1];
            int line = bci >= 0 && bci < len ? lnAt[bci] : -1;
            if (line != prev)
            {
                n += 1;
                prev = line;
            }
            k += 2;
        }
        Address tab = Heap.allocCode(4 + n * 8);
        tab.store(n);
        Address w = tab.plus(4);
        prev = -1;
        k = 0;
        while (k + 1 < pcBci.length)                       // pass 2: (wordOffset, line) at each transition
        {
            int bci = pcBci[k + 1];
            int line = bci >= 0 && bci < len ? lnAt[bci] : -1;
            if (line != prev)
            {
                w.store(pcBci[k]);
                w.plus(4).store(line);
                w = w.plus(8);
                prev = line;
            }
            k += 2;
        }
        return tab.toLong();
    }

    /** Source line for machine word offset {@code wordOff} within a method's line table, or -1. */
    private static int lineAtOffset(long tab, int wordOff)
    {
        if (tab == 0L)
        {
            return -1;
        }
        int n = Address.fromLong(tab).loadInt();
        Address w = Address.fromLong(tab + 4);
        int best = -1;
        int bestOff = -1;
        int i = 0;
        while (i < n)
        {
            int off = w.loadInt();
            if (off <= wordOff && off > bestOff)
            {
                bestOff = off;
                best = w.plus(4).loadInt();
            }
            w = w.plus(8);
            i += 1;
        }
        return best;
    }
}
