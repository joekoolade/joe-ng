/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-07-20
 */
package compiler;

import asm.A64;
import asm.CodeBuffer;
import classfile.ClassFile;
import objectmodel.ObjectModel;

import compiler.BaselineCompiler.CallSite;
import compiler.BaselineCompiler.StaticRef;
import compiler.BaselineCompiler.StrRef;
import compiler.BaselineCompiler.TibRef;
import compiler.BaselineCompiler.TypeRef;

/**
 * Writer implementation of the {@link Symbols} seam: emit a fixed-width
 * placeholder and record the site (with its resolved {@code String} key) for
 * {@link writer.ImageBuilder} to relocate after layout. The record lists it fills
 * are handed back through {@link BaselineCompiler.CompiledMethod}.
 *
 * <p>This is the ClassFile-bound half of the compiler — it resolves references by
 * {@code String} name against the parsed classfiles. The metal provides a
 * different {@code Symbols} that emits resolved addresses from its loaded-class
 * registries; the shared lowering above the seam is identical either way (§M5.4.4).
 */
public final class WriterSymbols implements Symbols, ClassFile.Resolver
{
    /**
     * Runtime-helper method keys, indexed by the ids in {@link Symbols}, and SPARSE: the host writer emits
     * only a handful of these, so ids it never reaches stay null rather than being padded with a guess. A
     * null is a hard build-time failure (see helperKey) instead of an index that silently names the wrong
     * method -- the old form was a 6-element literal, so ANY id above 5 was an ArrayIndexOutOfBounds.
     */
    private static final String[] HELPER_KEY = new String[81];
    static
    {
        HELPER_KEY[Symbols.HEAP_ALLOC]       = "vm/Heap.alloc(I)Lmagic/Address;";
        HELPER_KEY[Symbols.HEAP_ALLOC_ARRAY] = "vm/Heap.allocArray(II)Lmagic/Address;";
        HELPER_KEY[Symbols.GC_COLLECT]       = "vm/VMGc.gcCollect(J)V";
        HELPER_KEY[Symbols.INSTANCE_OF]      = "vm/VM.instanceOf(Lmagic/ObjectReference;Lmagic/Address;)I";
        HELPER_KEY[Symbols.CHECK_CAST]       = "vm/VM.checkCast(Lmagic/ObjectReference;Lmagic/Address;)J";
        HELPER_KEY[Symbols.UNWIND]           = "vm/VMUnwind.unwind(Lmagic/ObjectReference;Lmagic/Address;Lmagic/Address;)V";
        // frem/drem and multianewarray are METAL-JIT only today (arrayDescAddr refuses in the host writer),
        // but naming them costs nothing and keeps the table a statement about capability.
        HELPER_KEY[Symbols.DREM]             = "vm/VM.drem(DD)D";
        HELPER_KEY[Symbols.MULTI_NEW_ARRAY]  = "vm/VM.multiNewArray(JIIIII)J";
        // The implicit monitor is METAL-JIT ONLY (Baseline gates it on implicitChecks), so the writer never
        // asks for these -- naming them is a statement about capability, like DREM above, and NOT a claim
        // that a baked synchronized method locks. It does not: see the gate's comment in compileBody for
        // why (guestsrc Throwable.fillInStackTrace is baked, synchronized, and ON THE UNWIND PATH).
        HELPER_KEY[Symbols.MON_ENTER_SYNC]   = "vm/VM.monEnterSync(Lmagic/ObjectReference;J)V";
        HELPER_KEY[Symbols.MON_EXIT_SYNC]    = "vm/VM.monExitSync()V";
        // Unlike DREM/MULTI_NEW_ARRAY/MON_*_SYNC above, this one is REACHED: the writer lowers string
        // concat too, so a baked `"x" + aBoolean` resolves through here. It is why the self-hosting
        // fixpoint (`compiler: N checks`) is the gate on this change.
        HELPER_KEY[Symbols.SC_BOOL]          = "vm/VMConcat.scBool(Lmagic/Address;I)V";
        HELPER_KEY[Symbols.SC_DOUBLE]        = "vm/VMConcat.scDouble(Lmagic/Address;J)V";
        HELPER_KEY[Symbols.SC_FLOAT]         = "vm/VMConcat.scFloat(Lmagic/Address;I)V";
        // REACHED: the guard baked at a site that touches a class whose statics the image does not snapshot
        // (see needsInitGuard).
        HELPER_KEY[Symbols.ENSURE_INIT]      = "vm/VM.ensureInitByName(Lmagic/Address;)V";
        // REACHED: every baked getClass() call site (see isGetClass).
        HELPER_KEY[Symbols.GET_CLASS]        = "vm/VM.getClassOf(Lmagic/ObjectReference;)J";
        HELPER_KEY[Symbols.CALLER_CLASS]     = "vm/VMNatives.classAtPc(J)J";
        // REACHED: every baked yieldpoint's slow path (Baseline.emitYieldPoll).
        HELPER_KEY[Symbols.YIELDPOINT]       = "vm/VMScheduler.yieldpoint()V";
        HELPER_KEY[Symbols.SOE_ENTRY]        = "vm/VM.stackOverflowEntry()V";  // a stack check's exit
        // The metal JIT's implicit checks (O4-1a): reached only in writer.OptDiff's checks mode (TEST_CHECKS),
        // which compiles both tiers as the board does; a real build never asks for them.
        HELPER_KEY[Symbols.NEW_NPE]          = "vm/VM.newNpe()J";
        HELPER_KEY[Symbols.NEW_AIOOBE]       = "vm/VM.newAioobe()J";
        HELPER_KEY[Symbols.THROW_NPE]        = "vm/VM.throwNpe()V";
        HELPER_KEY[Symbols.THROW_AIOOBE]     = "vm/VM.throwAioobe()V";
        HELPER_KEY[Symbols.THROW_AIOOBE_IDX] = "vm/VM.throwAioobeIndex(JJ)V";
        HELPER_KEY[Symbols.HEAP_ALLOC_OLD]   = "vm/Heap.allocTenured(I)Lmagic/Address;";
        HELPER_KEY[Symbols.NEW_AIOOBE_IDX]   = "vm/VM.newAioobeIndex(JJ)J";
        HELPER_KEY[Symbols.NEW_ARITH]        = "vm/VM.newArith()J";
        HELPER_KEY[Symbols.NEW_NASE]         = "vm/VM.newNase(J)J";
        HELPER_KEY[Symbols.NEW_ASE]          = "vm/VM.newAse(J)J";
        HELPER_KEY[Symbols.NEW_CCE]          = "vm/VM.newCce(Lmagic/ObjectReference;Lmagic/DataReference;)J";
        HELPER_KEY[Symbols.ARRAY_STORE_OK]   = "vm/VM.arrayStoreOk(Lmagic/ObjectReference;Lmagic/ObjectReference;)I";
        HELPER_KEY[Symbols.CAST_OK]          = "vm/VM.castOk(Lmagic/ObjectReference;Lmagic/Address;)I";
        HELPER_KEY[Symbols.DEOPT_VALUE]      = "vm/Deopt.value(I)J";
        HELPER_KEY[Symbols.CAPTURE_TRACE]    = "vm/VMUnwind.captureTrace(Lmagic/ObjectReference;Lmagic/Address;Lmagic/Address;)V";
    }

    /**
     * writer.OptDiff's CHECKS MODE (O4-1a, {@code JOENG_OPT_CHECKS=1}): answer as the board's JIT does --
     * implicit checks and throw-site trace capture on -- so Baseline and the optimizing tier can be compared on the
     * code they will produce on the board. The late-dispatch pieces (site index, trampoline address) become
     * placeholders, since the host has no trampoline. Never set in a real build: the image it produces is not one
     * that boots.
     */
    static final boolean TEST_CHECKS = System.getenv("JOENG_OPT_CHECKS") != null;

    public boolean implicitChecks()
    {
        return TEST_CHECKS;
    }

    /**
     * {@code JOENG_IMAGE_CHECKS=0} in the build's environment: image code with no runtime checks at all, as it was
     * before 2026-12-16 (the control for a size or speed comparison).
     */
    static final boolean IMAGE_CHECKS = !"0".equals(System.getenv("JOENG_IMAGE_CHECKS"));

    /**
     * {@code JOENG_IMAGE_UNCHECKED=<prefix>,<prefix>...} in the build's environment: class-name prefixes
     * ({@code vm/} or {@code vm/Heap}) whose image code is compiled without the checks. None by default. For
     * finding which code a check breaks, and for a size or speed comparison of part of the image.
     */
    private static final String[] UNCHECKED = unchecked();

    private static String[] unchecked()
    {
        String e = System.getenv("JOENG_IMAGE_UNCHECKED");
        if (e == null || e.isEmpty())
        {
            return new String[0];
        }
        return e.split(",");
    }

    /**
     * Whether class {@code cf}'s image code carries the JVMS runtime checks. A {@code magic.Uninterruptible}
     * class never does: it is the scheduler, the collector, the allocator and the interrupt path, where a throw
     * would allocate inside what it belongs to.
     */
    public static boolean checkedClass(ClassFile cf)
    {
        if (!checkedClass(cf.thisClassName()))
        {
            return false;
        }
        int afterCp = classfile.ClassReader.afterCp(cf.bytes(), cf.cpOff(), cf.cpTag());
        return !classfile.ClassReader.implementsDirectly(cf.bytes(), cf.cpOff(), afterCp, Baseline.UNINTERRUPTIBLE_HASH);
    }

    /** {@link #checkedClass(ClassFile)} by name alone: it cannot see the Uninterruptible marker. */
    public static boolean checkedClass(String name)
    {
        if (!IMAGE_CHECKS)
        {
            return false;
        }
        for (String p : UNCHECKED)
        {
            if (name.startsWith(p))
            {
                return false;
            }
        }
        return true;
    }

    public boolean runtimeChecks()
    {
        return TEST_CHECKS || checkedClass(cf);
    }

    /** Only where a literal is a real String: the stock classes, by the same rule as {@link #string}. */
    public boolean typeChecks()
    {
        return TEST_CHECKS || (checkedClass(cf) && stockClass(cf.thisClassName()));
    }

    /** A stock java.base class: its {@code ldc} of a String is a String object, not the VM's byte[]. */
    static boolean stockClass(String name)
    {
        return name.startsWith("java/") || name.startsWith("jdk/") || name.startsWith("sun/");
    }

    public boolean captureTraces()
    {
        return TEST_CHECKS;
    }

    public void helperInto(CodeBuffer cb, int reg, int helper)
    {
        if (!TEST_CHECKS)
        {
            fail(Symbols.FAIL_ARG_COUNT, helper, reg);
        }
        cb.emit(asm.A64Enc.movz(reg, helper, 0));
    }

    /** The image method a helper id resolves to -- or a loud failure, never a silently wrong neighbour. */
    private static String helperKey(int helper)
    {
        String k = helper >= 0 && helper < HELPER_KEY.length ? HELPER_KEY[helper] : null;
        if (k == null)
        {
            throw new IllegalStateException("host writer cannot emit helper id " + helper
                    + " -- add it to WriterSymbols.HELPER_KEY");
        }
        return k;
    }

    private final ClassFile cf;
    private final BaselineCompiler.ClassResolver resolver;

    // The six relocation lists, bundled (a fresh WriterSymbols per method, so no
    // defensive copy needed). The driver reads them back through relocations().
    private final BaselineCompiler.Relocations relocs;

    WriterSymbols(ClassFile cf, BaselineCompiler.ClassResolver resolver)
    {
        this(cf, resolver, new BaselineCompiler.Relocations());
    }

    /** O3-2a: an inlined callee's symbols, recording into the CALLER's relocations (one code buffer). */
    WriterSymbols(ClassFile cf, BaselineCompiler.ClassResolver resolver, BaselineCompiler.Relocations relocs)
    {
        this.cf = cf;
        this.resolver = resolver;
        this.relocs = relocs;
    }

    BaselineCompiler.Relocations relocations() { return relocs; }

    // ----- Symbols: emit a placeholder, record the resolved key -----
    public void call(CodeBuffer cb, int methodCp)
    {
        ClassFile.MemberRef r = cf.memberRef(methodCp);
        relocs.callSites().add(new CallSite(cb.emit(A64.bl(0)), BaselineCompiler.key(r.owner(), r.name(), r.descriptor())));
    }
    public void callHelper(CodeBuffer cb, int helper)
    {
        relocs.callSites().add(new CallSite(cb.emit(A64.bl(0)), helperKey(helper)));
    }
    public void tib(CodeBuffer cb, int reg, int classCp)
    {
        relocs.tibRefs().add(new TibRef(cb.reserveAddr(reg), reg, cf.classAt(classCp)));
    }
    public void type(CodeBuffer cb, int reg, int classCp)
    {
        String cls = cf.classAt(classCp);
        if (cls.startsWith("[") && !arrayDescSupported(cls))
        {
            throw new UnsupportedOperationException("array type-check not compiled by the host writer: " + cls);
        }
        // Array targets ("[B", "[Ljava/lang/Integer;", "[[I"...) resolve against the baked
        // canonical array Types -- ImageBuilder registers them in typeWord under the descriptor.
        relocs.typeRefs().add(new TypeRef(cb.reserveAddr(reg), reg, cls));
    }
    /** A final, non-interface class the writer can resolve: the image bakes its one Type ({@code typeWord}). */
    public boolean exactClass(int classCp)
    {
        String cls = cf.classAt(classCp);
        if (cls.startsWith("["))
        {
            return false;
        }
        boolean self = cls.equals(cf.thisClassName());
        if (!self && (resolver == null || !resolver.canResolve(cls)))
        {
            return false;
        }
        try
        {
            ClassFile c = resolve(cls);
            return c != null && c.isFinal() && !c.isInterface();
        }
        catch (RuntimeException e)
        {
            return false;
        }
    }
    public void interfaceType(CodeBuffer cb, int reg, int ifaceMethodCp)
    {
        relocs.interfaceRefs().add(new TypeRef(cb.reserveAddr(reg), reg, cf.memberRef(ifaceMethodCp).owner()));
    }
    public void tagArray(CodeBuffer cb, int arrReg, int operand, boolean isRef)
    {
        // M8 array-Type unification: store the baked canonical array TIB into the new array's
        // header, so writer-world arrays carry the SAME Type node the loader adopts. Recorded as a
        // TibRef under the array descriptor ("[B" / "[Ljava/lang/Integer;" / "[[I") -- ImageBuilder
        // registers the baked array TIBs in tibWord under those keys, so the normal tib patch
        // resolves it. anewarray of an ARRAY element class prepends one '[' to the element's desc.
        String desc;
        if (isRef)
        {
            String elem = cf.classAt(operand);
            desc = elem.startsWith("[") ? "[" + elem : "[L" + elem + ";";
        }
        else
        {
            desc = PRIM_ARRAY_DESC[operand - 4];
        }
        relocs.tibRefs().add(new TibRef(cb.reserveAddr(16), 16, desc));
        cb.emit(A64.strx(16, arrReg, ObjectModel.TIB_OFFSET));
    }

    public void tagUnboxedArray(CodeBuffer cb, int arrReg, int methodCp)
    {
        String desc = unboxedArrayDesc(Unboxed.ownerKind(new StringUtf8(cf.memberRef(methodCp).owner())));
        if (desc != null)
        {
            relocs.tibRefs().add(new TibRef(cb.reserveAddr(16), 16, desc));
            cb.emit(A64.strx(16, arrReg, ObjectModel.TIB_OFFSET));
        }
    }

    /** The array class an unboxed array of {@code kind} is at run time, when that is not {@code long[]}; else null. */
    public static String unboxedArrayDesc(int kind)
    {
        if (kind == Unboxed.OBJECT_REFERENCE_ARRAY)
        {
            return Unboxed.OBJECT_ARRAY_DESC;
        }
        if (kind == Unboxed.DATA_REFERENCE_ARRAY)
        {
            return Unboxed.DATA_ARRAY_DESC;
        }
        if (kind == Unboxed.CODE_ARRAY)
        {
            return Unboxed.CODE_ARRAY_DESC;
        }
        return null;
    }

    /** The element class of a single-dim reference-array descriptor "[L<cls>;", or null. */
    static String refArrayElement(String desc)
    {
        if (desc.length() > 3 && desc.startsWith("[L") && desc.endsWith(";"))
        {
            return desc.substring(2, desc.length() - 1);
        }
        return null;
    }

    /** True for a well-formed array descriptor the bake can lay out: any depth of '[' over a
     *  primitive element char or an "L<cls>;" element. */
    static boolean arrayDescSupported(String desc)
    {
        int i = 0;
        while (i < desc.length() && desc.charAt(i) == '[')
        {
            i += 1;
        }
        if (i == 0 || i >= desc.length())
        {
            return false;
        }
        String base = desc.substring(i);
        if (base.length() == 1 && "ZCFDBSIJ".indexOf(base.charAt(0)) >= 0)
        {
            return true;
        }
        return base.length() > 2 && base.charAt(0) == 'L' && base.endsWith(";");
    }

    /** Descriptor per newarray atype (4..11). */
    static final String[] PRIM_ARRAY_DESC = {"[Z", "[C", "[F", "[D", "[B", "[S", "[I", "[J"};

    /** The newarray atype (4..11) for a single-dim primitive-array descriptor, or -1. */
    static int primArrayAtype(String desc)
    {
        for (int a = 0; a < PRIM_ARRAY_DESC.length; a++)
        {
            if (PRIM_ARRAY_DESC[a].equals(desc))
            {
                return 4 + a;
            }
        }
        return -1;
    }
    public void classLiteral(CodeBuffer cb, int reg, int classCp)
    {
        throw new UnsupportedOperationException("ldc class-literal not compiled by the host writer");
    }
    public boolean isWatchedField(int fieldCp)
    {
        return false;   // host writer: never watches a field store
    }

    public void reportX21Site(int id)
    {
    }

    public boolean checkX21()
    {
        return false;
    }

    public boolean watchLocal2()
    {
        return false;
    }

    public void reportLocalsUndersized(int needed, int declared)
    {
    }

    /** The writer never watches a receiver: baked codegen must stay byte-for-byte identical
     *  or the self-hosting fixpoint (compiler: 39 checks) moves. */
    public boolean isWatchedRecv(int methodCp)
    {
        return false;
    }

    public boolean isWatchedCallArgs(int methodCp)
    {
        return false;
    }

    public boolean isWatchedCall(int methodCp)
    {
        return false;   // host writer: never watches a call site
    }

    /**
     * {@code getClass()} is intrinsified HERE TOO, exactly as the metal JIT does it (Loader.isGetClass: the name
     * and descriptor, owner-agnostic, since getClass is final in Object). The VM's own code never calls it, but
     * baked java.base code can, and without the intrinsic a baked call dispatched to Object.getClass()'s body,
     * which is {@code return null}: a silent null where the same source, JIT-compiled on metal, answers the
     * mirror. It is what kept Throwable.toString out of the overlay.
     */
    public boolean isGetClass(int methodCp)
    {
        ClassFile.MemberRef r = cf.memberRef(methodCp);
        return r.name().equals("getClass") && r.descriptor().equals("()Ljava/lang/Class;");
    }

    /**
     * A MethodHandle signature-polymorphic call needs the metal's MH_INVOKE trampoline, which the image does not
     * carry, so the writer refuses the method and it compiles on metal on first call (a bake stub) -- the
     * answer the writer gives every construct it cannot compile.
     */
    public boolean isMhSigPoly(int methodCp)
    {
        ClassFile.MemberRef r = cf.memberRef(methodCp);
        if (!r.owner().equals("java/lang/invoke/MethodHandle"))
        {
            return false;
        }
        switch (r.name())
        {
            case "invokeExact", "invoke", "invokeBasic", "linkToStatic", "linkToSpecial", "linkToVirtual",
                    "linkToInterface":
                throw new UnsupportedOperationException("signature-polymorphic MethodHandle." + r.name()
                        + " not compiled by the host writer");
            default:
                return false;
        }
    }

    /** A dynamic site links through the metal's guest linker: the method compiles on metal on first call. */
    public int dynSiteIndex(int cpIndex)
    {
        throw new UnsupportedOperationException("invokedynamic / dynamic constant not compiled by the host writer");
    }

    /** {@code Reflection.getCallerClass()}: intrinsified here too, so a BAKED caller-sensitive method agrees. */
    public boolean isGetCallerClass(int methodCp)
    {
        ClassFile.MemberRef r = cf.memberRef(methodCp);
        return r.owner().equals("jdk/internal/reflect/Reflection") && r.name().equals("getCallerClass")
                && r.descriptor().equals("()Ljava/lang/Class;");
    }
    public void staticField(CodeBuffer cb, int reg, int fieldCp)
    {
        relocs.staticRefs().add(new StaticRef(cb.reserveAddr(reg), reg, staticKey(cf.memberRef(fieldCp))));
    }
    public void string(CodeBuffer cb, int reg, int stringCp)
    {
        // The literal is laid out as a US-ASCII byte[]; carry its raw bytes as the key
        // (the writer's identities are byte content, not String — §M5.5b). Decoding here
        // is fine: WriterSymbols is the seed-side Symbols; only the record is metal-bound.
        byte[] text = cf.stringAt(stringCp).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        // M8 bake: vm-side code takes its literal as a raw byte[] (the Magic.bytes contract), but a
        // STOCK java.base method's ldc must produce a real java/lang/String OBJECT -- the writer
        // interns the host String and bakes it (stock layout: value byte[] + coder) via the
        // deep-snapshot graph, and this site is patched with that object's address.
        String caller = cf.thisClassName();
        if (stockClass(caller))
        {
            relocs.stringObjs().add(new StrRef(cb.reserveAddr(reg), reg, text));
            return;
        }
        relocs.strRefs().add(new StrRef(cb.reserveAddr(reg), reg, text));
    }
    /**
     * JVMS 5.5 at a BAKED active use of a class whose statics the image leaves ZERO for the metal
     * {@code <clinit>} to fill ({@code ImageBuilder.noSnapshot}). Every other baked class carries its seed-JVM
     * snapshot and is initialized before any code runs, which is why the writer emits no guards at all -- but a
     * no-snapshot class is initialized only at its first active use, and baked code calling baked code has no
     * site where that can happen. {@code String.format} reached from a baked {@code Preconditions} message reads
     * {@code Locale.getDefault} that way, and found {@code defaultLocale} null (ByteViewProbe, since #326).
     *
     * <p>Only {@code java/util/Locale} for now: it is the one MEASURED hole, and the other no-snapshot classes
     * include {@code Atomic*}, which baked VM code may touch before the loader tables exist. A site inside the
     * class itself needs no guard (its own code runs only once it is being initialized).
     */
    public boolean needsInitGuard(int refCp)
    {
        return guardedClass(cf.memberRef(refCp).owner());
    }

    public boolean needsInitGuardClass(int classCp)
    {
        return guardedClass(cf.classAt(classCp));
    }

    public void initGuard(CodeBuffer cb, int refCp)
    {
        emitInitGuard(cb, cf.memberRef(refCp).owner());
    }

    public void initGuardClass(CodeBuffer cb, int classCp)
    {
        emitInitGuard(cb, cf.classAt(classCp));
    }

    private boolean guardedClass(String cls)
    {
        return cls.equals("java/util/Locale") && !cls.equals(cf.thisClassName());
    }

    /**
     * x0 = an absolute {@code {u2 len}{bytes}} class name -- the form {@code VM.ensureInitByName} takes -- then
     * the helper. The name is baked as a raw byte[] whose payload starts with the length, so x0 is the array plus
     * its element offset.
     */
    private void emitInitGuard(CodeBuffer cb, String cls)
    {
        byte[] name = cls.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] lenName = new byte[name.length + 2];
        lenName[0] = (byte) (name.length >> 8);
        lenName[1] = (byte) name.length;
        System.arraycopy(name, 0, lenName, 2, name.length);
        relocs.strRefs().add(new StrRef(cb.reserveAddr(0), 0, lenName));
        cb.emit(A64.addImm(0, 0, ObjectModel.ARRAY_BASE_OFFSET));
        callHelper(cb, Symbols.ENSURE_INIT);
    }

    // ----- Symbols: numeric / boolean queries resolved against the classfiles -----
    public int fieldOffset(int fieldCp)
    {
        // M8 world unification: inherited fields lay out FIRST (chainFieldBase), matching the
        // loader; the Fieldref's owner is the declaring class, so its own index sits on top.
        ClassFile.MemberRef ref = cf.memberRef(fieldCp);
        ClassFile owner = resolve(ref.owner());
        return ObjectModel.fieldOffset(chainBase(ref.owner()) + owner.instanceFieldIndex(ref.name()));
    }
    /** Owner first, then up the superclass chain -- javac may name the field through a subclass. */
    public boolean isVolatileField(int fieldCp, boolean isStatic)
    {
        ClassFile.MemberRef ref = cf.memberRef(fieldCp);
        String c = ref.owner();
        int hops = 0;
        while (c != null && hops < 64 && canResolve(c))
        {
            ClassFile k = resolve(c);
            int v = k.declaredFieldVolatile(ref.name(), isStatic);
            if (v >= 0)
            {
                return v == 1;
            }
            c = k.superClassName();
            hops += 1;
        }
        return false;
    }

    /** The writer resolves against a closed world where every virtual target is known, so an inherited
     *  interface default never reaches the vtable fallback that makes this necessary on metal. */
    public boolean defaultDispatch(int methodCp)
    {
        return false;
    }

    public void defaultIfaceType(CodeBuffer cb, int reg, int methodCp)
    {
        throw new UnsupportedOperationException("default-method dispatch is metal-only");
    }

    public int defaultIfaceSlot(int methodCp)
    {
        return 0;
    }

    public int objectSize(int classCp)
    {
        String cls = cf.classAt(classCp);
        return ObjectModel.scalarSize(chainBase(cls) + resolve(cls).instanceFieldCount());
    }

    /** Inherited-field slot count of {@code cls}; 0 in resolver-less fixture compiles (flat classes). */
    private int chainBase(String cls)
    {
        if (resolver == null)
        {
            return 0;
        }
        return ClassFile.chainFieldBase(cls, this);
    }
    /** Never reached: the writer compiles a closed world, so every vtable slot resolves. */
    public void virtualSite(CodeBuffer cb, int methodCp)
    {
        if (!TEST_CHECKS)
        {
            fail(Symbols.FAIL_ARG_COUNT, methodCp, 0);
        }
        cb.emit(asm.A64Enc.movz(17, methodCp, 0));
    }

    public int vtableSlot(int methodCp)
    {
        ClassFile.MemberRef ref = cf.memberRef(methodCp);
        return ClassFile.vtableSlot(ref.owner(), ref.name(), ref.descriptor(), this);
    }
    public int interfaceSlot(int ifaceMethodCp)
    {
        ClassFile.MemberRef ref = cf.memberRef(ifaceMethodCp);
        return ClassFile.interfaceSlot(ref.owner(), ref.name(), ref.descriptor(), this);
    }
    public boolean isIntrinsicCall(int methodCp)
    {
        String owner = cf.memberRef(methodCp).owner();
        return owner.equals("magic/Magic") || Unboxed.ownerKind(new StringUtf8(owner)) != Unboxed.NONE;
    }

    /** A host String as {@link Unboxed.Utf8} (class and member names are ASCII). */
    private static final class StringUtf8 implements Unboxed.Utf8
    {
        private final String s;

        StringUtf8(String s)
        {
            this.s = s;
        }

        @Override
        public int length()
        {
            return s.length();
        }

        @Override
        public int byteAt(int i)
        {
            return s.charAt(i);
        }
    }
    public int mathIntrinsicId(int methodCp)
    {
        ClassFile.MemberRef ref = cf.memberRef(methodCp);
        if ((ref.owner().equals("java/lang/Math") || ref.owner().equals("java/lang/StrictMath"))
                && ref.name().equals("sqrt") && ref.descriptor().equals("(D)D"))
        {
            return Intrinsics.FSQRT;
        }
        if (!ref.owner().equals("java/lang/Math") || !ref.descriptor().equals("(JJ)J"))
        {
            return -1;
        }
        if (ref.name().equals("multiplyHigh"))
        {
            return Intrinsics.SMULH;
        }
        if (ref.name().equals("unsignedMultiplyHigh"))
        {
            return Intrinsics.UMULH;
        }
        return -1;
    }
    public boolean intrinsicEmitsCall(int methodCp)
    {
        if (Unboxed.ownerKind(new StringUtf8(cf.memberRef(methodCp).owner())) != Unboxed.NONE)
        {
            return false;                               // magic.Address etc.: instructions only, never a call
        }
        String n = cf.memberRef(methodCp).name();
        return n.equals("gc") || n.equals("call0") || n.equals("call2") || n.equals("call3") || n.equals("callN");
    }
    public int intrinsicId(int methodCp)
    {
        ClassFile.MemberRef ref = cf.memberRef(methodCp);
        int kind = Unboxed.ownerKind(new StringUtf8(ref.owner()));
        if (kind != Unboxed.NONE)
        {
            int op = Unboxed.op(kind, new StringUtf8(ref.name()), new StringUtf8(ref.descriptor()));
            if (op < 0)
            {
                throw new UnsupportedOperationException("no lowering for " + ref.owner() + "." + ref.name()
                        + ref.descriptor());
            }
            return op;
        }
        String key = ref.name() + ref.descriptor();
        return switch (key)
        {
        case "wfe()V" -> Intrinsics.WFE;
        case "isb()V" -> Intrinsics.ISB;
        case "svc()V" -> Intrinsics.SVC;
        case "sev()V" -> Intrinsics.SEV;
        case "writeMAIR_EL1(J)V" -> Intrinsics.WRITE_MAIR_EL1;
        case "writeTCR_EL1(J)V" -> Intrinsics.WRITE_TCR_EL1;
        case "writeTTBR0_EL1(J)V" -> Intrinsics.WRITE_TTBR0_EL1;
        case "tlbiAll()V" -> Intrinsics.TLBI_ALL;
        case "cas64(JJJ)Z" -> Intrinsics.CAS64;
        case "spinLock(J)V" -> Intrinsics.SPIN_LOCK;
        case "spinUnlock(J)V" -> Intrinsics.SPIN_UNLOCK;
        case "dsb()V" -> Intrinsics.DSB;
        case "dcCVAU(J)V" -> Intrinsics.DC_CVAU;
        case "dcCVAC(J)V" -> Intrinsics.DC_CVAC;
        case "copyWords(JJJ)V" -> Intrinsics.COPY_WORDS;
        case "logRef(Ljava/lang/Object;Ljava/lang/Object;)V" -> Intrinsics.LOG_REF;
        case "logSlot(JLjava/lang/Object;)V" -> Intrinsics.LOG_SLOT;
        case "dcCIVAC(J)V" -> Intrinsics.DC_CIVAC;
        case "prefetch(J)V" -> Intrinsics.PREFETCH;
        case "icIALLU()V" -> Intrinsics.IC_IALLU;
        case "icIVAU(J)V" -> Intrinsics.IC_IVAU;
        case "readCurrentEL()J" -> Intrinsics.READ_CURRENT_EL;
        case "readMPIDR()J" -> Intrinsics.READ_MPIDR;
        case "mpidr()J" -> Intrinsics.READ_MPIDR;         // the guest-callable (short-named) spelling
        case "readCNTFRQ_EL0()J" -> Intrinsics.READ_CNTFRQ_EL0;
        case "readCNTPCT_EL0()J" -> Intrinsics.READ_CNTPCT_EL0;
        case "writeCNTP_TVAL_EL0(J)V" -> Intrinsics.WRITE_CNTP_TVAL_EL0;
        case "writeCNTP_CTL_EL0(J)V" -> Intrinsics.WRITE_CNTP_CTL_EL0;
        case "enableIrq()V" -> Intrinsics.ENABLE_IRQ;
        case "readDaif()J" -> Intrinsics.READ_DAIF;
        case "disableIrq()V" -> Intrinsics.DISABLE_IRQ;
        case "readCNTP_CTL_EL0()J" -> Intrinsics.READ_CNTP_CTL_EL0;
        case "writeVBAR_EL1(J)V" -> Intrinsics.WRITE_VBAR_EL1;
        case "readESR_EL1()J" -> Intrinsics.READ_ESR_EL1;
        case "readELR_EL1()J" -> Intrinsics.READ_ELR_EL1;
        case "readFAR_EL1()J" -> Intrinsics.READ_FAR_EL1;
        case "readTPIDR_EL1()J" -> Intrinsics.READ_TPIDR_EL1;
        case "writeTPIDR_EL1(J)V" -> Intrinsics.WRITE_TPIDR_EL1;
        case "readTPIDR_EL0()J" -> Intrinsics.READ_TPIDR_EL0;
        case "writeTPIDR_EL0(J)V" -> Intrinsics.WRITE_TPIDR_EL0;
        case "gc()V" -> Intrinsics.GC;
        case "call0(J)J" -> Intrinsics.CALL0;
        case "call2(JJJ)J" -> Intrinsics.CALL2;
        case "call3(JJJJ)J" -> Intrinsics.CALL3;
        case "callN(JJ)J" -> Intrinsics.CALL_N;
        case "addrOf(Ljava/lang/Object;)J" -> Intrinsics.ADDR_OF;
        case "fromAddr(J)Ljava/lang/Object;" -> Intrinsics.FROM_ADDR;
        case "eret()V" -> Intrinsics.ERET;
        case "dropToEL1()V" -> Intrinsics.DROP_TO_EL1;
        case "writeHCR_EL2(J)V" -> Intrinsics.WRITE_HCR_EL2;
        case "writeCPTR_EL2(J)V" -> Intrinsics.WRITE_CPTR_EL2;
        case "writeCNTHCTL_EL2(J)V" -> Intrinsics.WRITE_CNTHCTL_EL2;
        case "writeCNTVOFF_EL2(J)V" -> Intrinsics.WRITE_CNTVOFF_EL2;
        case "writeSCTLR_EL1(J)V" -> Intrinsics.WRITE_SCTLR_EL1;
        case "writeSPSR_EL2(J)V" -> Intrinsics.WRITE_SPSR_EL2;
        case "writeELR_EL2(J)V" -> Intrinsics.WRITE_ELR_EL2;
        case "writeCPACR_EL1(J)V" -> Intrinsics.WRITE_CPACR_EL1;
        case "writeSP(J)V" -> Intrinsics.WRITE_SP;
        case "readSP()J" -> Intrinsics.READ_SP;
        case "readLR()J" -> Intrinsics.READ_LR;
        case "readX16()J" -> Intrinsics.READ_X16;
        case "readX0()J" -> Intrinsics.READ_X0;
        case "readX19()J" -> Intrinsics.READ_X19;
        case "resume(JJJJJ)V" -> Intrinsics.RESUME;
        case "saveCalleeSaved(J)V" -> Intrinsics.SAVE_CALLEE_SAVED;
        case "store32(JI)V" -> Intrinsics.STORE32;
        case "store8(JI)V" -> Intrinsics.STORE8;
        case "store64(JJ)V" -> Intrinsics.STORE64;
        case "load32(J)I" -> Intrinsics.LOAD32;
        case "load8(J)I" -> Intrinsics.LOAD8;
        case "load64(J)J" -> Intrinsics.LOAD64;
        case "bytes(Ljava/lang/String;)[B" -> Intrinsics.BYTES;
        default -> throw new UnsupportedOperationException("unknown intrinsic magic/Magic." + key);
        };
    }
    public boolean isSkippableInit(int methodCp)
    {
        ClassFile.MemberRef r = cf.memberRef(methodCp);
        if (!ClassFile.isRoot(r.owner()) || !r.name().equals("<init>"))
        {
            return false;
        }
        // The skip is the vm-side shim: a vm/... class's super() into a JDK class it doesn't
        // compile (throwables extending java/lang/Exception etc.). Inside the M8 bake domain the
        // stock <init>s ARE real compiled code -- java.base calling a java.base <init> (e.g.
        // Integer.valueOf's `new Integer(i)` -> Integer.<init> -> Number.<init> -> Object.<init>)
        // must run, or the constructed object's fields stay zero.
        String caller = cf.thisClassName();
        boolean callerBaked = caller.startsWith("java/") || caller.startsWith("jdk/") || caller.startsWith("sun/");
        return !callerBaked;
    }

    // invokedynamic never occurs in the image's own (JDK-free) classes, so the writer never lowers it.
    public boolean isConcatIndy(int idx) { return false; }
    public int concatRecipeOff(int idx) { return -1; }
    public void concatResult(CodeBuffer cb) { throw new IllegalStateException("no invokedynamic in image code"); }
    public boolean isLambdaIndy(int idx) { return false; }
    public int lambdaSize(int idx) { return 0; }
    public int lambdaSamArgc(int idx) { return 0; }
    public void lambdaTib(CodeBuffer cb, int reg, int idx) { throw new IllegalStateException("no invokedynamic in image code"); }
    public boolean isRecordIndy(int idx) { return false; }

    private boolean yieldPolls;

    void setYieldPolls(boolean on)
    {
        yieldPolls = on;
    }

    /** Image code polls the yieldpoint word like JIT code: the same cell, baked as an immediate. */
    public long yieldCellAddr()
    {
        return yieldPolls ? Symbols.YIELD_CELL : 0L;
    }
    public void recordTrap(CodeBuffer cb) { throw new IllegalStateException("no invokedynamic in image code"); }

    // ----- fatal diagnostics: the writer-side rendering of the core's fail() seam -----
    // The exception *types* matter: an unsupported opcode/atype/etc. is an
    // UnsupportedOperationException (how gaps stay loud and how M5Gap classifies
    // them, keyed on the "opcode 0xNN at bc=" prefix); an internal invariant break is
    // an IllegalStateException.
    public void fail(int reason, int a, int b)
    {
        switch (reason)
        {
        case FAIL_OPCODE -> throw new UnsupportedOperationException(
            String.format("opcode 0x%02X at bc=%d not yet supported", a, b));
        case FAIL_NEWARRAY_ATYPE -> throw new UnsupportedOperationException("bad newarray atype " + a);
        case FAIL_INTRINSIC_ID -> throw new UnsupportedOperationException("unknown intrinsic id " + a);
        case FAIL_LDC_CONST -> throw new UnsupportedOperationException("ldc of unsupported constant #" + a);
        case FAIL_LOCAL_SLOT -> throw new IllegalStateException("local slot out of range: " + a);
        case FAIL_STACK_NOT_EMPTY -> throw new IllegalStateException(
            "operand stack not empty at " + (b == SITE_NEW ? "new" : "dropToEL1") + ": " + a);
        case FAIL_STACK_DEPTH -> throw new IllegalStateException("inconsistent stack depth at bc: " + a);
        case FAIL_BRANCH_TARGET -> throw new IllegalStateException("branch to non-instruction bc: " + a);
        case FAIL_BRANCH_RANGE -> throw new IllegalStateException(
            "branch to bc " + a + " out of reach: " + b + " words");
        case FAIL_STACK_OVERFLOW -> throw new IllegalStateException("operand stack too deep");
        case FAIL_STACK_UNDERFLOW -> throw new IllegalStateException("operand stack underflow");
        default -> throw new IllegalStateException("compile failure " + reason + " (" + a + ", " + b + ")");
        }
    }

    // ----- classfile resolution (also the ClassFile.Resolver seam for vtableSlot) -----
    public boolean canResolve(String owner)
    {
        return resolver != null || owner.equals(cf.thisClassName());
    }
    public ClassFile resolve(String owner)
    {
        if (owner.equals(cf.thisClassName()))
        {
            return cf;
        }
        if (resolver == null)
        {
            throw new IllegalStateException("no class resolver for " + owner);
        }
        return resolver.resolve(owner);
    }

    /** Static-field key: {@code owner.name} (no descriptor — statics are unique by name). */
    private static String staticKey(ClassFile.MemberRef ref)
    {
        return ref.owner() + "." + ref.name();
    }
}
