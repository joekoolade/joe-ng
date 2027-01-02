/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-01
 */
package vm;
import board.Uart;
import classfile.ClassReader;
import compiler.Symbols;
import compiler.opt.A64Select;
import compiler.opt.CalleeBodies;
import compiler.opt.MBlock;
import compiler.opt.MFunc;
import compiler.opt.OptCompiler;
import magic.Address;
import magic.DataReference;
import magic.Magic;

/**
 * The board's {@link CalleeBodies}: what the optimizing tier may inline into a board compile. The rules are the
 * writer's ({@code writer.OptTier.Leaves}):
 * <ul>
 * <li>a direct call (invokestatic, invokespecial) of the method declared in the named class, or an invokevirtual
 *     that BINDS statically -- the named class declares it private or final, or the class is final -- so no class
 *     loaded later can override it;</li>
 * <li>not the caller itself, at most {@link #INLINE_MAX} bytecode bytes, no handlers, not synchronized, not
 *     interrupt code;</li>
 * <li>a callee that calls is inlined too, except a constructor: a Throwable's constructor frames are dropped from a
 *     captured trace by frame, and an inlined one would leave its element in the caller's frame (the writer checks
 *     for a Throwable; the board declines every calling {@code <init>}).</li>
 * </ul>
 * <b>O4-3a, same class:</b> the callee resolves through the caller's own pool and the board's one {@link Symbols},
 * which reads the loader's single class context. <b>O4-3b, another class</b>, on the hot-recompile path only (the
 * caller's class is fully built, so its context can be restored): the callee is compiled and selected with ITS class
 * context current, then the caller's is restored. Selection resolves what it needs then (field offsets, vtable
 * slots, checks); a callee with any instruction that still resolves its pool when the CALLER is emitted
 * ({@link #needsPool}) is declined, since that context is gone by then. The callee's class must be initialized:
 * an invokestatic would run its {@code <clinit>} (JVMS 5.5), and an inlined one cannot.
 */
final class BoardCallees implements CalleeBodies
{
    /**
     * The largest callee inlined, in bytecode bytes. The writer's is 35, HotSpot's {@code MaxInlineSize}; everything
     * compiled here is hot, where HotSpot allows {@code FreqInlineSize} (325). MEASURED on the Pi, 2026-12-16, AWFY
     * steady state, 64 against 35 with {@link #chaNested} off in both: Queens -35%, Towers -22%, Richards +10%,
     * Sieve +5%, geometric mean of the 14 -3.6%. With {@link #chaNested} on in both the mean goes from -4.9% to
     * -9.6% and Richards from -7% to -11% (all against 35 with it off).
     */
    static final int INLINE_MAX = 64;

    /** {@code optinlinelog=1} names each inlined callee over this many bytecode bytes (HotSpot's MaxInlineSize). */
    static final int LOG_OVER = 35;

    /** {@code optinlinelog=1}: name each callee over {@link #LOG_OVER} bytes as it is inlined (a diagnostic). */
    static boolean log;

    /** The cap in force: {@link #INLINE_MAX} unless {@code optinlinemax=<bytes>} in {@code /etc/init} (an A/B). */
    static int inlineMax = INLINE_MAX;

    /**
     * The cap for the compiled method's OWN call sites (depth 0), when above {@link #inlineMax}; nested levels keep
     * {@link #inlineMax}. {@code optinlinetop=<bytes>} in {@code /etc/init}; 0 (the default) is no separate cap. An A/B
     * of whether a bigger callee pays where the profile says the method is hot -- a global cap of 64 did not
     * (2026-12-06: nested big bodies multiply the hot code).
     */
    static int inlineTop;

    static int inlined;           // callee bodies offered and taken
    static int inlinedVirtual;    // ... of them, invokevirtuals that bind statically
    static int inlinedForeign;    // ... of them, from another class (O4-3b)
    static int foreignPooled;     // ... of them, emitted through their own class's pool (O4-3c)
    static int foreignNeedsPool;  // other-class callees declined: an instruction resolves its pool at emit time

    /** O4-3b: inline callees of other classes; {@code optinline=1} keeps the same-class ones only. */
    static boolean foreign = true;

    /** O4-3c: emit an other-class callee's pool-resolving instructions in its class; {@code optinline=2} declines them. */
    static boolean foreignPool = true;

    /** O4-4b: inline a monomorphic site's receiver method behind a TIB compare; {@code optguard=0} turns it off. */
    static boolean guarded = true;

    static int guardedInlined;    // O4-4b: dispatches given an inlined arm for their profiled receiver
    static int guardNoClass;      // ... declined: no registered, initialized class has the profiled TIB
    static int guardDeclined;     // ... declined: the selected method may not be inlined (or selection was unsure)

    /** O4-5: inline what no loaded subclass overrides, behind a patch point; {@code optcha=0} turns it off. */
    static boolean cha = true;

    /**
     * Class hierarchy analysis inside an inlined callee too (depth above 0); {@code optchanest=0} turns it off. It
     * needs no profile, and the patch point's other arm there is the dispatch itself (an inlined body never
     * deoptimizes). MEASURED on the Pi, 2026-12-16: without it, inlining {@code TaskControlBlock.runTask} (63 bytes)
     * into Richards' {@code Scheduler.schedule} left runTask's own virtual calls as dispatches, which compiled alone
     * it had inlined -- Richards 970 ms against 865 with runTask not inlined, and 735 with this on. AWFY's geometric
     * mean at a cap of 35: -4.9% (List -46%, Richards -7%, Havlak -6%, Sieve +5%).
     */
    static boolean chaNested = true;

    static int chaNestedInlined;  // O4-5: ... of them, inside an inlined callee

    static int chaInlined;        // O4-5: dispatches given an inlined arm behind a patch point
    static int chaOverridden;     // ... declined: a loaded subclass overrides the method (or might: no vtable entry)
    static int chaDeclined;       // ... declined: no override, but the method may not be inlined
    static int chaNoClass;        // ... not asked: the named class is not registered
    static int chaNoEntry;        // ... not asked: no vtable registry entry for the method in the named class

    /** {@link #selectFrom}'s last answer's declaring class blob; 0 = none. */
    private long selectedBase;

    private int chaDepIndex = -1;

    /** {@link #declared}'s last search matched a name and descriptor, with code or without (abstract, native). */
    private static boolean declaredAny;

    private long guardTib;

    private final long callerCode;
    private final Symbols syms;

    /** O5-2 D3: an OSR body's prologue length -- its bcis less this are the method's own. */
    private final int bciShift;

    BoardCallees(long callerCode, Symbols syms)
    {
        this(callerCode, syms, 0);
    }

    /** {@code depth}: 0 for the method being compiled, 1 for a callee's own calls, and so on ({@link #MAX_DEPTH}). */
    private BoardCallees(long callerCode, Symbols syms, int depth)
    {
        this.callerCode = callerCode;
        this.syms = syms;
        this.bciShift = OptJit.osrShift;
        this.depth = depth;
    }

    /**
     * Inlining levels: a callee's own calls are offered too, down to this depth (HotSpot's {@code MaxInlineLevel} is
     * 15, bounded by size; the board's budget is a compile under the loader lock). MEASURED (Json on the Pi, board
     * profiler, 2026-12-06): with one level, {@code String.equals} inlined into the parser but its call to
     * {@code StringLatin1.equals} stayed a call -- and both were ~18% of the benchmark's core. {@code optinlinedepth=}
     * in {@code /etc/init} sets it (1: the old single level).
     */
    static int maxDepth = 3;

    static int nestedInlined;     // callee bodies inlined INTO a callee (depth >= 1)

    /** This instance's level: nonzero is a callee's own calls, where nothing is speculated (see {@link #speculate}). */
    private final int depth;

    public MFunc leafBody(int cp, boolean hasReceiver)
    {
        return leafBody0(cp, hasReceiver);
    }

    /** What {@link #body} is being asked for: a body to inline, a synchronized body without its monitor, or only
     *  whether the method keeps its receiver local ({@link #KEEPS} for yes). */
    private static final int M_BODY = 0;
    private static final int M_UNLOCKED = 1;
    private static final int M_SUMMARY = 2;
    private int mode = M_BODY;
    /** {@link #M_SUMMARY}'s yes: never spliced, never read. */
    private static final MFunc KEEPS = new MFunc();

    /** The largest synchronized callee inlined without its monitor, in bytecode bytes ({@code optunlockmax=}). The
     *  monitor is two exclusive pairs, MEASURED at 44 ns on the Pi (2027-01-01) -- more than a body this size runs. */
    static int unlockedMax = 160;
    /** The largest callee whose receiver's escape is looked into, and how deep its own callees are followed. */
    static final int SUMMARY_MAX = 512;
    static final int SUMMARY_DEPTH = 4;
    /** Lock elision; {@code optelide=0} turns it off. */
    static boolean elide = true;
    static int locksElided;       // synchronized callees inlined without their monitor
    static int summariesAsked;    // callees whose receiver's escape was looked into
    static int summariesLocal;    // ... of them, the receiver stays local

    public boolean keepsReceiver(int cp, boolean virtual)
    {
        if (!elide || depth >= SUMMARY_DEPTH)
        {
            return false;
        }
        int i0 = inlined;
        int v0 = inlinedVirtual;
        int f0 = inlinedForeign;
        int p0 = foreignPooled;
        int n0 = foreignNeedsPool;
        mode = M_SUMMARY;
        MFunc r;
        try
        {
            r = virtual ? virtualBody0(cp) : leafBody0(cp, true);
        }
        finally
        {
            mode = M_BODY;
            inlined = i0;                               // a summary inlines nothing
            inlinedVirtual = v0;
            inlinedForeign = f0;
            foreignPooled = p0;
            foreignNeedsPool = n0;
        }
        summariesAsked += 1;
        if (r != null)
        {
            summariesLocal += 1;
        }
        return r != null;
    }

    public MFunc unlockedBody(int cp, boolean virtual)
    {
        if (!elide || depth != 0)
        {
            return null;
        }
        mode = M_UNLOCKED;
        MFunc g;
        try
        {
            g = virtual ? virtualBody0(cp) : leafBody0(cp, true);
        }
        finally
        {
            mode = M_BODY;
        }
        if (g != null)
        {
            locksElided += 1;
        }
        return g;
    }

    /** {@link #M_SUMMARY}: whether {@code f} (of the current class context) keeps its receiver local. */
    private boolean summary(FoundMethod f, int len)
    {
        if (f.isStatic != 0 || len > SUMMARY_MAX || ClassBytes.u2(f.code + len) != 0)
        {
            return false;                               // no receiver, too big to look at, or handlers
        }
        long base = Loader.gView.base.toLong();
        byte[] code = new byte[len];
        int off = (int) (f.code - base);
        int k = 0;
        while (k < len)
        {
            code[k] = Loader.gView.bytes[off + k];
            k += 1;
        }
        OptCompiler oc = new OptCompiler();
        int[] none = new int[0];
        try
        {
            if (oc.compile(Loader.gView.bytes, Loader.gView.cp, Loader.gView.cpTag, code, f.descOff, false,
                           false, ClassBytes.maxLocals(f.code), none, none, none, none, 0) != OptCompiler.ACCEPTED)
            {
                return false;
            }
            return compiler.opt.Escape.receiverStaysLocal(oc.graph(), new BoardCallees(f.code, syms, depth + 1));
        }
        catch (RuntimeException e)
        {
            return false;
        }
    }

    public MFunc virtualBody(int cp)
    {
        return virtualBody0(cp);
    }

    public long receiverTib()
    {
        return guardTib;
    }

    public boolean speculate(int bci)
    {
        if (depth > 0)
        {
            // a callee's bci is not the profiled method's: no profile's guess (receiverBody declines), but the
            // hierarchy's answer needs none
            return chaNested;
        }
        return Deopt.speculate(callerCode, bci - bciShift);         // O5-2 D2: not where a guard kept trapping
    }

    /**
     * O4-4b: the method a dispatch of {@code cp} selects (JVMS 5.4.6) for the site's one profiled receiver type,
     * compiled in its declaring class's context. Selection walks the receiver's class and its superclasses for the
     * first declaration of the name and descriptor. That declaration must be an instance method with code that
     * OVERRIDES what the site named: public or protected, or package-private in the named class's own package
     * (anything else -- private, static, a package-private method across packages -- and the walk is not sure it
     * found what the vtable holds, so it declines). An interface default is never found this way: declined.
     */
    public MFunc receiverBody(int cp, int bci)
    {
        guardTib = 0L;
        if (depth > 0 || !guarded || !foreign || !Loader.optRecompile)
        {
            return null;
        }
        long tib = ReceiverProfile.monoTib(bci - bciShift);
        if (tib == 0L)
        {
            return null;
        }
        int reg = classOfTib(tib);
        if (reg < 0)
        {
            guardNoClass += 1;
            return null;
        }
        MFunc g = selectFrom(reg, cp);
        if (g == null)
        {
            guardDeclined += 1;
            return null;
        }
        guardedInlined += 1;
        guardTib = tib;
        return g;
    }

    /**
     * O4-5: class hierarchy analysis. The method an invokevirtual of {@code cp} selects for EVERY receiver the loaded
     * classes allow: the named class's vtable slot for it names one declaring class (the vtable registry records,
     * per slot, the blob of the class that declared what fills it -- an override writes its own), and no loaded
     * subclass's slot names another. That method is selected from the named class as {@link #receiverBody} selects
     * it, and the Inliner puts it behind a patch point recorded as a dependency in {@link ChaDeps}: loading a class
     * whose slot names another declaration breaks it, and the patch point becomes a branch to the dispatch (Jikes
     * RVM's patch-point inlining; HotSpot invalidates by deoptimization instead). Not for java/lang/Object, whose
     * every class is a subclass, and not for interfaces (no vtable).
     */
    public MFunc chaBody(int cp)
    {
        chaDepIndex = -1;
        if ((depth > 0 && !chaNested) || !cha || !foreign || !Loader.optRecompile)
        {
            return null;
        }
        Address callerBase = Loader.gView.base.toAddress();
        int namedOff = Loader.refClassNameOff(cp);
        int c = ClassRegistry.classRegByNameAt(callerBase, namedOff);
        if (c < 0)
        {
            chaNoClass += 1;
            return null;                                // the named class is not registered
        }
        if (ClassRegistry.clTab[c].isIface || ClassRegistry.superRegOf(c) < 0)
        {
            return null;                                // an interface, or Object (no superclass)
        }
        RVMClass named = ClassRegistry.clTab[c];
        int e = VtableLayout.vtEntryOf(named.base.toAddress(), named.nameOff, callerBase, Loader.mrefNameOff(cp),
                                       callerBase, Loader.mrefDescOff(cp));
        if (e < 0)
        {
            chaNoEntry += 1;
            return null;                                // the named class's vtable registry has no entry for it
        }
        int slot = VtableLayout.vtSlot[e];
        long decl = VtableLayout.vtNameBase.get(e).toLong();
        if (ChaDeps.overriddenBelow(c, slot, decl, -1))
        {
            chaOverridden += 1;
            return null;
        }
        MFunc g = selectFrom(c, cp);
        if (g == null || selectedBase != decl)
        {
            chaDeclined += 1;
            return null;
        }
        chaDepIndex = ChaDeps.pend(c, slot, decl);
        chaInlined += 1;
        if (depth > 0)
        {
            chaNestedInlined += 1;
        }
        return g;
    }

    public int chaDep()
    {
        return chaDepIndex;
    }

    /**
     * The method a dispatch of {@code cp} selects (JVMS 5.4.6) for a receiver of class {@code reg}, compiled in its
     * declaring class's context, or null. Selection walks the class and its superclasses for the first declaration
     * of the name and descriptor; that declaration must be an instance method with code that OVERRIDES what the site
     * named: public or protected, or package-private in the named class's own package (anything else, and the walk
     * is not sure it found what the vtable holds: null). {@link #selectedBase} is then the declaring class's blob.
     */
    private MFunc selectFrom(int reg, int cp)
    {
        selectedBase = 0L;
        Address callerBase = Loader.gView.base.toAddress();
        Address nameU = callerBase.plus(Loader.mrefNameOff(cp));
        Address descU = callerBase.plus(Loader.mrefDescOff(cp));
        Address namedU = callerBase.plus(Loader.refClassNameOff(cp));
        if (nameU.plus(2).loadUnsignedByte() == 0x3C)
        {
            return null;                                // <init>: never dispatched
        }
        int callerReg = ClassRegistry.classRegByNameAt(callerBase, Loader.gView.thisNameOff);
        if (callerReg < 0 || ClassRegistry.clTab[callerReg].base.toAddress().NE(callerBase))
        {
            return null;
        }
        int callerLen = Loader.gView.bytes.length;
        MFunc g = null;
        int r = reg;
        int depth = 0;
        try
        {
            while (r >= 0 && depth < 64)
            {
                RVMClass k = ClassRegistry.clTab[r];
                int pd = Loader.findPdByName(k.base.toAddress(), k.nameOff);
                if (pd < 0 || k.state < RVMClass.ST_INITIALIZED || k.base.toAddress().NE(Loader.pdBase.get(pd)))
                {
                    break;
                }
                LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(Loader.pdBase.get(pd)), Loader.pdLen[pd], r);
                FoundMethod f = declared(nameU, descU);
                if (declaredAny)
                {
                    boolean overrides = (f != null && (f.access & 0x0005) != 0)
                            || (f != null && (f.access & 0x0002) == 0
                                && samePackage(k.base.toAddress().plus(k.nameOff), namedU));
                    if (f != null && f.isStatic == 0 && (f.access & 0x0002) == 0 && overrides && f.code != callerCode
                            && !ClassReader.implementsDirectly(Loader.gView.bytes, Loader.gView.cp, Loader.gView.afterCp,
                                                               compiler.Baseline.UNINTERRUPTIBLE_HASH))
                    {
                        boolean other = k.base.toAddress().NE(callerBase);
                        selectedBase = k.base.toAddress().toLong();
                        g = body(f, nameOffOf(nameU), other);
                        if (g != null && other && needsPool(g))
                        {
                            setPool(g, new ForeignPool(Loader.pdBase.get(pd), Loader.pdLen[pd], r,
                                                       callerBase, callerLen, callerReg));
                            foreignPooled += 1;
                        }
                    }
                    break;
                }
                r = ClassRegistry.superRegOf(r);
                depth += 1;
            }
        }
        finally
        {
            LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(callerBase), callerLen, callerReg);
        }
        return g;
    }

    /** The registry index of the initialized class whose TIB is {@code tib}, or -1. */
    private static int classOfTib(long tib)
    {
        int k = 0;
        while (k < ClassRegistry.clCount)
        {
            RVMClass c = ClassRegistry.clTab[k];
            if (c != null && !c.isIface && c.tib.toLong() == tib)
            {
                return c.state >= RVMClass.ST_INITIALIZED ? k : -1;
            }
            k += 1;
        }
        return -1;
    }

    /** Two {u2 len}{bytes} binary class names (in any blobs) name the same package: equal up to the last '/'. */
    private static boolean samePackage(Address a, Address b)
    {
        int na = lastSlash(a);
        if (na != lastSlash(b))
        {
            return false;
        }
        int k = 0;
        while (k < na)
        {
            if (a.plus(2 + k).loadUnsignedByte() != b.plus(2 + k).loadUnsignedByte())
            {
                return false;
            }
            k += 1;
        }
        return true;
    }

    private static int lastSlash(Address u)
    {
        int n = ClassBytes.u2(u);
        int last = -1;
        int k = 0;
        while (k < n)
        {
            if (u.plus(2 + k).loadUnsignedByte() == 0x2F)
            {
                last = k;
            }
            k += 1;
        }
        return last < 0 ? 0 : last;
    }

    private MFunc leafBody0(int cp, boolean hasReceiver)
    {
        if (!Loader.utf8Eq(Loader.refClassNameOff(cp), Loader.gView.thisNameOff))
        {
            return foreignBody(cp, hasReceiver ? 1 : 0, false);
        }
        FoundMethod f = Loader.calleeOf(cp);
        if (f == null || f.code == callerCode || (f.isStatic != 0) == hasReceiver)
        {
            return null;
        }
        return body(f, Loader.mrefNameOff(cp), false);
    }

    private MFunc virtualBody0(int cp)
    {
        if (Loader.gView.base.toAddress().plus(Loader.mrefNameOff(cp) + 2).loadUnsignedByte() == 0x3C)
        {
            return null;                                // <init>: never a virtual call
        }
        if (!Loader.utf8Eq(Loader.refClassNameOff(cp), Loader.gView.thisNameOff))
        {
            return foreignBody(cp, 1, true);
        }
        FoundMethod f = Loader.calleeOf(cp);
        if (f == null || f.code == callerCode || f.isStatic != 0)
        {
            return null;
        }
        boolean finalClass = (Loader.gView.accessFlags & 0x0010) != 0;
        if ((f.access & 0x0012) == 0 && !finalClass)
        {
            return null;                                // neither private nor final: a subclass may override it
        }
        MFunc g = body(f, Loader.mrefNameOff(cp), false);
        if (g != null)
        {
            inlinedVirtual += 1;
        }
        return g;
    }

    /**
     * O4-3b: the body of Methodref {@code cp}'s method in ANOTHER class, or null. {@code hasReceiver} 1 for
     * invokespecial/invokevirtual; {@code virtual} for an invokevirtual, which must bind statically.
     */
    private MFunc foreignBody(int cp, int hasReceiver, boolean virtual)
    {
        if (!foreign || !Loader.optRecompile)
        {
            return null;                                // the caller's context must be restorable (see the class)
        }
        Address callerBase = Loader.gView.base.toAddress();
        int clsOff = Loader.refClassNameOff(cp);
        Address nameU = callerBase.plus(Loader.mrefNameOff(cp));
        Address descU = callerBase.plus(Loader.mrefDescOff(cp));
        int reg = ClassRegistry.classRegByNameAt(callerBase, clsOff);
        int pd = Loader.findPdByName(callerBase, clsOff);
        if (reg < 0 || pd < 0 || ClassRegistry.clTab[reg].isIface
                || ClassRegistry.clTab[reg].state < RVMClass.ST_INITIALIZED
                || ClassRegistry.clTab[reg].base.toAddress().NE(Loader.pdBase.get(pd)))
        {
            return null;                                // unknown, an interface, or not initialized (JVMS 5.5)
        }
        int callerReg = ClassRegistry.classRegByNameAt(callerBase, Loader.gView.thisNameOff);
        if (callerReg < 0 || ClassRegistry.clTab[callerReg].base.toAddress().NE(callerBase))
        {
            return null;
        }
        int callerLen = Loader.gView.bytes.length;
        MFunc g = null;
        LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(Loader.pdBase.get(pd)), Loader.pdLen[pd], reg);
        try
        {
            if (!ClassReader.implementsDirectly(Loader.gView.bytes, Loader.gView.cp, Loader.gView.afterCp,
                                                compiler.Baseline.UNINTERRUPTIBLE_HASH))
            {
                FoundMethod f = declared(nameU, descU);
                boolean binds = f != null && (!virtual || (f.access & 0x0012) != 0
                                              || (Loader.gView.accessFlags & 0x0010) != 0);
                if (binds && f.code != callerCode && f.isStatic == (hasReceiver == 0 ? 1 : 0))
                {
                    g = body(f, nameOffOf(nameU), true);
                }
                if (g != null && needsPool(g))
                {
                    // O4-3c: its pool-resolving instructions are emitted back in this class's context
                    setPool(g, new ForeignPool(Loader.pdBase.get(pd), Loader.pdLen[pd], reg,
                                               callerBase, callerLen, callerReg));
                    foreignPooled += 1;
                }
            }
        }
        finally
        {
            LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(callerBase), callerLen, callerReg);
        }
        if (g != null)
        {
            inlinedForeign += 1;
            if (virtual)
            {
                inlinedVirtual += 1;
            }
        }
        return g;
    }

    /** The current class's method named {@code nameU}{@code descU} (Utf8s in another blob), with code; else null. */
    private static FoundMethod declared(Address nameU, Address descU)
    {
        declaredAny = false;
        Address p = Loader.gView.methodsStart;
        int mcount = ClassBytes.u2(p);
        p = p.plus(2);
        int m = 0;
        while (m < mcount)
        {
            int attrs = ClassBytes.u2(p.plus(6));
            Address base = Loader.gView.base.toAddress();
            if (utf8Same(base.plus(Loader.gView.cp[ClassBytes.u2(p.plus(2))]), nameU)
                    && utf8Same(base.plus(Loader.gView.cp[ClassBytes.u2(p.plus(4))]), descU))
            {
                declaredAny = true;
                long c = Loader.findCode(base, p.plus(8), attrs);
                return c != 0L ? new FoundMethod(c, Loader.gView.cp[ClassBytes.u2(p.plus(4))], ClassBytes.u2(p)) : null;
            }
            p = Loader.skipAttributes(p.plus(8), attrs);
            m += 1;
        }
        return null;
    }

    /** The current class's Utf8 offset of the method name equal to {@code nameU} (found by {@link #declared}). */
    private static int nameOffOf(Address nameU)
    {
        Address p = Loader.gView.methodsStart;
        int mcount = ClassBytes.u2(p);
        p = p.plus(2);
        int m = 0;
        while (m < mcount)
        {
            int attrs = ClassBytes.u2(p.plus(6));
            int off = Loader.gView.cp[ClassBytes.u2(p.plus(2))];
            if (utf8Same(Loader.gView.base.toAddress().plus(off), nameU))
            {
                return off;
            }
            p = Loader.skipAttributes(p.plus(8), attrs);
            m += 1;
        }
        return 0;
    }

    /** Two {u2 len}{bytes} Utf8s, in any blobs, are equal. */
    private static boolean utf8Same(Address a, Address b)
    {
        int n = ClassBytes.u2(a);
        if (n != ClassBytes.u2(b))
        {
            return false;
        }
        int k = 0;
        while (k < n)
        {
            if (a.plus(2 + k).loadUnsignedByte() != b.plus(2 + k).loadUnsignedByte())
            {
                return false;
            }
            k += 1;
        }
        return true;
    }

    /** {@code f}'s body (in the CURRENT class context), selected, when it may be inlined at all; else null. */
    private MFunc body(FoundMethod f, int nameOff, boolean foreignCtx)
    {
        int len = ClassBytes.codeLength(f.code);
        int cap = depth == 0 && inlineTop > inlineMax ? inlineTop : inlineMax;
        if (mode == M_SUMMARY)
        {
            return summary(f, len) ? KEEPS : null;
        }
        if (mode == M_UNLOCKED)
        {
            if (f.isSync == 0 || f.isStatic != 0)
            {
                return null;                            // only a monitor on the (local) receiver is left out
            }
            cap = cap > unlockedMax ? cap : unlockedMax;
        }
        else if (f.isSync != 0)
        {
            return null;                                // a monitor
        }
        if (len > cap || ClassBytes.u2(f.code + len) != 0)
        {
            return null;                                // too big, or handlers
        }
        long base = Loader.gView.base.toLong();
        byte[] code = new byte[len];
        int off = (int) (f.code - base);
        int k = 0;
        while (k < len)
        {
            code[k] = Loader.gView.bytes[off + k];
            k += 1;
        }
        OptCompiler oc = new OptCompiler();
        int[] none = new int[0];
        MFunc g;
        try
        {
            if (oc.compile(Loader.gView.bytes, Loader.gView.cp, Loader.gView.cpTag, code, f.descOff, f.isStatic != 0,
                           false, ClassBytes.maxLocals(f.code), none, none, none, none, 0) != OptCompiler.ACCEPTED)
            {
                return null;
            }
            A64Select sel = new A64Select(oc.graph(), syms, false);
            sel.noTraps = true;                         // O5-2: an inlined body never deoptimizes
            sel.noStackCheck = true;                    // ... nor checks the stack: the caller's prologue did
            sel.noEntryPoll = true;                     // ... nor polls at its entry: the caller's prologue did
            g = sel.select();
            if (g == null)
            {
                return null;
            }
            if (depth + 1 < maxDepth)
            {
                // The callee's own calls, while ITS class context is current (its pool names them); their sites hang
                // under this one when the Inliner splices g into the caller.
                int before = inlined;
                compiler.opt.Inliner.run(g, new BoardCallees(f.code, syms, depth + 1));
                nestedInlined += inlined - before;
            }
            if (sel.nonLeaf && Loader.gView.base.toAddress().plus(nameOff + 2).loadUnsignedByte() == 0x3C)
            {
                return null;                            // a constructor that calls (see the class comment)
            }
        }
        catch (RuntimeException e)
        {
            return null;
        }
        if (foreignCtx && !foreignPool && needsPool(g))
        {
            foreignNeedsPool += 1;
            return null;
        }
        if (log && len > LOG_OVER)
        {
            Address cb = Loader.gView.base.toAddress();
            Uart.write(Magic.bytes("optinline big "));
            Loader.writeName(cb.plus(Loader.gView.thisNameOff + 2), ClassBytes.u2(cb.plus(Loader.gView.thisNameOff)));
            Uart.putc(0x2E);
            Loader.writeName(cb.plus(nameOff + 2), ClassBytes.u2(cb.plus(nameOff)));
            Uart.write(Magic.bytes(" len "));
            VM.printDec(len);
            Uart.write(Magic.bytes(" depth "));
            VM.printDec(depth);
            Uart.putc(0x0A);
        }
        InlineSite id = new InlineSite();
        id.blob = base;
        id.classOff = Loader.gView.thisNameOff;
        id.nameOff = nameOff;
        id.src = StackTrace.sourceFileAddr().toLong();
        id.lines = new int[len];
        int lnt = ClassReader.lineNumberTableOff(Loader.gView.bytes, Loader.gView.cp, off - 8,
                                                 Magic.bytes("LineNumberTable"));
        if (lnt >= 0)
        {
            ClassReader.linesByBci(Loader.gView.bytes, lnt, id.lines, len);
        }
        else
        {
            k = 0;
            while (k < len)
            {
                id.lines[k] = -1;
                k += 1;
            }
        }
        g.callee = id;
        inlined += 1;
        return g;
    }

    /**
     * Whether an instruction of {@code g} resolves its constant pool when the method it sits in is EMITTED
     * ({@code A64Emit.one}: through {@code MInstr.pool}, the callee's Symbols) -- a call, a static's address, a
     * literal, a TIB/Type/descriptor load, an interface or late dispatch. The board has one Symbols over one class
     * context, which is the caller's again by then.
     */
    static boolean needsPool(MFunc g)
    {
        int b = 0;
        while (b < g.nBlocks)
        {
            MBlock blk = g.blocks[b];
            int i = 0;
            while (i < blk.n)
            {
                if (poolOp(blk.code[i].op))
                {
                    return true;
                }
                i += 1;
            }
            b += 1;
        }
        return false;
    }

    /** {@code op} names a constant-pool entry the emitter resolves ({@code A64Emit.one}'s {@code syms} calls). */
    private static boolean poolOp(int op)
    {
        return op == A64Select.CALL || op == A64Select.STATICADDR || op == A64Select.LDCSTR
                || op == A64Select.LDCCLASS || op == A64Select.TIBSTORE || op == A64Select.LAMBDATIB
                || op == A64Select.TAGARRAY
                || op == A64Select.TAGUNBOXED || op == A64Select.TYPEADDR || op == A64Select.DESCADDR
                || op == A64Select.ICALL || op == A64Select.ITARGET || op == A64Select.CALLR;
    }

    /**
     * O4-3c: give {@code g}'s pool-resolving instructions {@code pool}, which the emitter enters around each; the
     * rest resolve nothing and emit in the caller's context. As the writer's {@code OptTier.setPool}, for the board.
     */
    private static void setPool(MFunc g, Symbols pool)
    {
        int b = 0;
        while (b < g.nBlocks)
        {
            MBlock blk = g.blocks[b];
            int i = 0;
            while (i < blk.n)
            {
                if (poolOp(blk.code[i].op))
                {
                    if (blk.code[i].pool instanceof ForeignPool inner && pool instanceof ForeignPool outer)
                    {
                        if (inner != outer)
                        {
                            inner.reparent(outer);              // a nested callee's: still its own class's pool
                        }
                    }
                    else
                    {
                        blk.code[i].pool = pool;
                    }
                }
                i += 1;
            }
            b += 1;
        }
    }
}
