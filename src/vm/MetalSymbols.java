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
package vm;

import board.Uart;
import magic.Address;
import magic.Magic;
import asm.A64Enc;
import asm.CodeBuffer;
import compiler.Intrinsics;
import compiler.Symbols;
import objectmodel.ObjectModel;

/**
 * The on-metal implementation of the compiler's {@link Symbols} seam (PLAN.md
 * §M5.4.c): the other half of {@code compiler/WriterSymbols}. Where the writer
 * emits a placeholder and records a String-keyed relocation for later layout,
 * the metal JIT has already loaded its dependencies, so every reference resolves
 * to a concrete address <em>now</em> — straight from {@link Loader}'s registries
 * and the writer-stashed helper addresses in {@link VM}. The shared
 * {@code Baseline} core drives this exactly as it drives the writer's version.
 *
 * <p>This runs while {@code Loader} is compiling a class, so its resolvers read
 * {@code Loader}'s current-class state (gView) and the loaded-class tables.
 */
class MetalSymbols implements Symbols
{
    // ----- calls: emit a BL/BLR-free BL straight to the resolved code address -----
    public void call(CodeBuffer cb, int methodCp)
    {
        call(cb, methodCp, -1);
    }

    public void call(CodeBuffer cb, int methodCp, boolean hasReceiver)
    {
        call(cb, methodCp, hasReceiver ? 1 : 0);
    }

    /** {@code recv}: 1 = the callee takes a receiver, 0 = static, -1 = not known (see {@link Relocator#rcRecv}). */
    private void call(CodeBuffer cb, int methodCp, int recv)
    {
        long cell = LazyCompiler.lazyStaticCell(methodCp);    // M8 1c: 0 unless LAZY_STATIC && gated && registered
        if (cell != 0L)
        {
            emitIndirectCall(cb, cell);                 // ldr x16,[cell]; blr x16 -> lazy on first call
            return;
        }
        long target = Loader.resolveCallBuf(methodCp);
        JitFixups fx = JitFixups.current;
        if (target == 0L)                               // callee's class not loaded yet (dependency cycle):
        {                                               // record the bl for patchRelocs to fix after loadAll
            Relocator.recordCallReloc(fx != null ? JitFixups.relSite(cb.wordCount())
                                                 : cb.base() + (long) cb.wordCount() * 4L, methodCp, recv);
        }
        else
        {
            // CODE->CODE edge: once emitBl runs, the only record of `target` is a displacement inside these
            // instructions, and nothing scans encodings. The DEFERRED path above is pinned for us by
            // patchRelocsFrom; this one -- resolved at compile time, emitted immediately -- was not, so a
            // buffer reachable only through such a call was swept and zeroed under a live caller. Same
            // asymmetry the lambda thunks had before it was fixed: late-bound path pins, immediate path did
            // not. Symptom: `US_ASCII.<clinit>+0x50` calling a 64-byte buffer freed at the previous
            // collection, executing zeros, reported as InternalError.
            Heap.pinCodeAt(Address.fromLong(target));
            if (fx != null)
            {
                fx.edge(cb.wordCount(), target);
            }
            else
            {
                Loader.noteCodeEdge(cb.base() + (long) cb.wordCount() * 4L, target);
            }
        }
        emitBl(cb, target);
    }

    /** M8 1c: an indirect call through the offset-table {@code cell} (a data word holding the stub, then the
     *  compiled buffer after first call). x0..x7 args untouched; blr sets x30 -- same ABI as a direct bl. */
    private static void emitIndirectCall(CodeBuffer cb, long cell)
    {
        cb.emit(A64Enc.movz(17, (int) (cell & 0xFFFF), 0));
        cb.emit(A64Enc.movk(17, (int) ((cell >> 16) & 0xFFFF), 1));
        cb.emit(A64Enc.movk(17, (int) ((cell >> 32) & 0xFFFF), 2));
        cb.emit(A64Enc.ldrx(16, 17, 0));                // x16 = *cell (stub, or the buffer after first call)
        cb.emit(A64Enc.blr(16));
    }
    public void callHelper(CodeBuffer cb, int helper)
    {
        emitBl(cb, helperAddr(helper));
    }

    // ----- address loads: the target is known, so load it directly into reg -----
    // Always a fixed 2-word MOVZ+MOVK (addresses are <4 GiB on the Pi 4, as the
    // loader already assumes). Fixed width keeps a compiled method's size
    // placement-independent, so the metal can size/place/emit in phases.
    public void tib(CodeBuffer cb, int reg, int classCp)
    {
        emitData(cb, reg, DynamicTypeCheck.tibOfClass(classCp));
    }
    public void type(CodeBuffer cb, int reg, int classCp)
    {
        emitData(cb, reg, DynamicTypeCheck.typeOfCheckedClass(classCp));
    }
    /**
     * A registered final class that is not an interface (an array class or one still loading is not registered under
     * its name, so answers false): {@link #type} then loads its registered Type, never 0.
     */
    public boolean exactClass(int classCp)
    {
        int r = ClassRegistry.classRegOf(classCp);
        if (r < 0)
        {
            return false;
        }
        RVMClass c = ClassRegistry.clTab[r];
        return c != null && !c.isIface && (c.modifiers & 0x0010) != 0 && !c.type.isZero();
    }
    /**
     * The named class is registered, final and not an interface, and its vtable entry for the method was written by
     * the class itself (the registry records each entry's declaring blob, as {@code BoardCallees.chaBody} reads it).
     */
    /** String.value and String.coder's offsets, looked up once in the field registry. */
    private static long stringFields;

    public long stringFieldOffsets()
    {
        if (stringFields == 0L && ClassRegistry.clTab != null)
        {
            int s = ClassRegistry.classIndexByName(Magic.bytes("java/lang/String"));
            if (s >= 0)
            {
                long v = FieldRegistry.instanceFieldOffset(s, Magic.bytes("value"));
                long c = FieldRegistry.instanceFieldOffset(s, Magic.bytes("coder"));
                if (v > 0L && c > 0L)
                {
                    stringFields = (v << 32) | c;
                }
            }
        }
        return stringFields;
    }

    /** The class's row in the census (Nursery), created if need be: its flag word's address, or 0. */
    public long pretenureFlag(int classCp)
    {
        int r = ClassRegistry.classRegOf(classCp);
        if (r < 0 || ClassRegistry.clTab[r] == null || ClassRegistry.clTab[r].type.isZero())
        {
            return 0L;
        }
        return Nursery.flagCell(ClassRegistry.clTab[r].type.toLong());
    }

    public boolean exactVirtual(int methodCp)
    {
        Address callerBase = Loader.gView.base.toAddress();
        int c = ClassRegistry.classRegByNameAt(callerBase, Loader.refClassNameOff(methodCp));
        if (c < 0)
        {
            return false;
        }
        RVMClass named = ClassRegistry.clTab[c];
        if (named == null || named.isIface || (named.modifiers & 0x0010) == 0 || named.type.isZero())
        {
            return false;
        }
        int e = VtableLayout.vtEntryOf(named.base.toAddress(), named.nameOff, callerBase, Loader.mrefNameOff(methodCp),
                                       callerBase, Loader.mrefDescOff(methodCp));
        return e >= 0 && VtableLayout.vtNameBase.get(e).toLong() == named.base.toLong();
    }
    public void interfaceType(CodeBuffer cb, int reg, int ifaceMethodCp)
    {
        emitData(cb, reg, InterfaceInvocation.ifaceTypeOfMethod(ifaceMethodCp));
    }
    public void arrayDescAddr(CodeBuffer cb, int reg, int classCp)
    {
        emitAddr(cb, reg, ArrayTypes.arrayDescAddr(classCp));
    }
    public void classLiteral(CodeBuffer cb, int reg, int classCp)
    {
        emitObject(cb, reg, ClassMirrors.classLiteral(classCp));
    }
    public long selfClassMonitor()
    {
        return ClassMirrors.selfClassMirror();
    }
    public void emitSelfClassMonitor(CodeBuffer cb, int reg)
    {
        emitObject(cb, reg, ClassMirrors.selfClassMirror());
    }
    public boolean isWatchedField(int fieldCp)
    {
        return Loader.isWatchedField(fieldCp);
    }

    public boolean isWatchedRecv(int methodCp)
    {
        return Loader.isWatchedRecv(methodCp);
    }

    public boolean isWatchedCallArgs(int methodCp)
    {
        return Loader.isWatchedCallArgs(methodCp);
    }

    public void reportLocalsUndersized(int needed, int declared)
    {
        Loader.reportLocalsUndersized(needed, declared);
    }

    public boolean watchLocal2()
    {
        return Loader.watchLocal2();
    }

    public boolean checkX21()
    {
        return Loader.checkX21();
    }

    public void reportX21Site(int id)
    {
        Loader.reportX21Site(id);
    }

    public boolean isWatchedCall(int methodCp)
    {
        return Loader.isWatchedCall(methodCp);
    }

    public boolean isGetClass(int methodCp)
    {
        return Loader.isGetClass(methodCp);
    }
    public boolean isMhSigPoly(int methodCp)
    {
        return MethodHandles.isMhSigPoly(methodCp);
    }
    public int dynSiteIndex(int cpIndex)
    {
        return Indy.dynSiteIndex(cpIndex);
    }
    public boolean isGetCallerClass(int methodCp)
    {
        return Loader.isGetCallerClass(methodCp);
    }
    public boolean isArrayClone(int methodCp)
    {
        return Loader.isArrayClone(methodCp);
    }
    public boolean isObjectPublicMethod(int methodCp)
    {
        return Loader.isObjectPublicMethod(methodCp);
    }
    public boolean isDesiredAssertionStatus(int methodCp)
    {
        return Loader.isDesiredAssertionStatus(methodCp);
    }
    public int monitorOp(int methodCp)
    {
        return Loader.monitorOp(methodCp);
    }
    /** Give an unboxed array a guest class creates the run-time class VM code's get (frames/GC arc S6c): without it
     *  an {@code ObjectReferenceArray} stays a {@code long[]} the precise trace never reads. */
    public void tagUnboxedArray(CodeBuffer cb, int arrReg, int methodCp)
    {
        long tib = ArrayTypes.unboxedArrayTib(Loader.unboxedKind(methodCp));
        if (tib == 0L)
        {
            return;                                     // AddressArray: a long[] is its run-time class
        }
        emitData(cb, 16, tib);                          // x16 = the baked array TIB (scratch)
        cb.emit(A64Enc.strx(16, arrReg, ObjectModel.TIB_OFFSET));
    }

    public void tagArray(CodeBuffer cb, int arrReg, int operand, boolean isRef)
    {
        long tib = (isRef ? ArrayTypes.refArrayTibForClass(operand) : ArrayTypes.primArrayTib(operand)).toLong();
        if (tib == 0L)
        {
            return;                                     // no array Type (Object not loaded): leave it raw
        }
        emitData(cb, 16, tib);                          // x16 = array TIB (scratch)
        cb.emit(A64Enc.strx(16, arrReg, ObjectModel.TIB_OFFSET));   // arr.@0 = array TIB (was the raw element size)
    }
    public void staticField(CodeBuffer cb, int reg, int fieldCp)
    {
        long addr = Statics.staticAddr(fieldCp);
        if (addr == 0L)                                 // cross-class static in a not-yet-loaded class:
        {                                               // record the movz/movk for patchRelocs
            Relocator.recordStaticReloc(JitFixups.current != null ? JitFixups.relSite(cb.wordCount())
                                                                  : cb.base() + (long) cb.wordCount() * 4L, reg, fieldCp);
        }
        emitAddr(cb, reg, addr);
    }
    /**
     * JVMS 5.5 at the active use -- emitted ONLY where the compiler can see the target is not yet
     * initialized, which is both sufficient and cheap because INITIALIZATION IS MONOTONE: a class that is
     * initialized now can never become uninitialized, so skipping the guard there is provably safe rather
     * than merely likely. In steady state (a method compiled after the classes it touches are up) this emits
     * nothing at all, which is what keeps it off the per-item cost this project has stripped twice.
     *
     * <p>The decision is MEMOISED FOR THE COMPILE (Loader.initGuardNeeded). It has to be: both passes run
     * inside one compile(), and the size pass DRY-RUN COMPILES, so a demand-load between them could flip a
     * live state check and make the two passes emit different word counts.
     */
    public void initGuard(CodeBuffer cb, int refCp)
    {
        emitInitGuard(cb, DynamicLinker.initTargetNameAddr(refCp).toLong());   // a field's DECLARING class (JVMS 5.5)
    }

    /** {@link #initGuard} for {@code new}, whose operand is a CONSTANT_Class rather than a {@code *ref}. */
    public void initGuardClass(CodeBuffer cb, int classCp)
    {
        emitInitGuard(cb, Loader.classNameAddr(classCp).toLong());
    }

    public boolean needsInitGuard(int refCp)
    {
        return ClassInitializer.initGuardNeeded(DynamicLinker.initTargetNameAddr(refCp));   // the SAME class initGuard emits
    }

    public boolean needsInitGuardClass(int classCp)
    {
        return ClassInitializer.initGuardNeeded(Loader.classNameAddr(classCp));
    }

    /** x0 = the class-name Utf8 address, then the helper. Shared so the two seams cannot drift apart. */
    private void emitInitGuard(CodeBuffer cb, long clsU)
    {
        if (clsU == 0L)
        {
            return;                                     // no resolvable name: the late paths still cover it
        }
        ClassInitializer.logInitGuard(Magic.bytes("  IG-emit "), Address.fromLong(clsU));
        emitAddr(cb, 0, clsU);
        callHelper(cb, Symbols.ENSURE_INIT);
    }

    public void string(CodeBuffer cb, int reg, int stringCp)
    {
        // Intern the literal now and bake in its address: a mini java/lang/String OBJECT if String is
        // loaded (so String methods work on literals), else a raw byte[] (unchanged for String-free
        // guests). The size pass compiles at base 0 too, so a spare copy leaks per string — harmless
        // under the bump allocator.
        emitObject(cb, reg, Loader.internStringObj(stringCp));
    }
    // The JIT compiles real java.base-shaped code, which relies on the VM throwing NPE/AIOOBE on a bad
    // deref/index — and the mini exception hierarchy is loaded here, so we can allocate the object.
    public boolean implicitChecks()
    {
        return true;
    }
    // Declared here, not left to the interface's default: baked code dispatched to the default through an empty
    // slot (MEASURED 2026-12-16: a branch to 0x7FFFC from Baseline.compileBody).
    public boolean runtimeChecks()
    {
        return true;
    }
    public boolean typeChecks()
    {
        return true;
    }
    public boolean fastAlloc()
    {
        return AllocStub.enabled();
    }
    public void codePc(CodeBuffer cb, int reg, int targetWord)
    {
        if (JitFixups.current != null)
        {
            JitFixups.current.pc(cb.wordCount(), reg, targetWord);   // the method's own pc: known at install
            emitAddr(cb, reg, 0L);
            return;
        }
        emitAddr(cb, reg, cb.pcAt(targetWord));          // JIT compiles at the final base -> resolve now
    }

    /** Fixed 2-word load of a &lt;4 GiB address into {@code reg} (MOVZ low16 + MOVK bits16..31). Records nothing: for
     *  an address that keeps nothing alive -- in the image, in code, or INSIDE a block something else holds (a static's
     *  slot, a name in a class-file blob, an inline-cache word). */
    private static void emitAddr(CodeBuffer cb, int reg, long addr)
    {
        cb.emit(A64Enc.movz(reg, (int) (addr & 0xFFFFL), 0));
        cb.emit(A64Enc.movk(reg, (int) ((addr >>> 16) & 0xFFFFL), 1));
    }

    /** {@link #emitAddr} of an OBJECT's address, recorded as a code root: the pair hides it from any data scan. */
    private static void emitObject(CodeBuffer cb, int reg, long addr)
    {
        Loader.noteCodeRoot(addr, false);
        emitAddr(cb, reg, addr);
    }

    /** {@link #emitAddr} of a DATA REFERENCE (an allocData payload: a TIB, a Type), recorded as a code root. */
    private static void emitData(CodeBuffer cb, int reg, long addr)
    {
        Loader.noteCodeRoot(addr, true);
        emitAddr(cb, reg, addr);
    }

    // ----- symbol queries: resolve to a number from the loaded-class tables -----
    public int fieldOffset(int fieldCp)
    {
        return FieldRegistry.fieldOffsetOf(fieldCp);
    }
    public boolean isVolatileField(int fieldCp, boolean isStatic)
    {
        return FieldRegistry.fieldIsVolatile(fieldCp, isStatic);
    }
    public boolean defaultDispatch(int methodCp)
    {
        return InterfaceInvocation.defaultDispatch(methodCp);
    }
    public void defaultIfaceType(CodeBuffer cb, int reg, int methodCp)
    {
        emitData(cb, reg, InterfaceInvocation.defaultIfaceTypeOf(methodCp));
    }
    public int defaultIfaceSlot(int methodCp)
    {
        return InterfaceInvocation.defaultIfaceSlotOf(methodCp);
    }
    public int objectSize(int classCp)
    {
        return Loader.objectSizeOf(classCp);
    }
    public void helperInto(CodeBuffer cb, int reg, int helper)
    {
        emitAddr(cb, reg, helperAddr(helper));
    }

    public void virtualSite(CodeBuffer cb, int methodCp)
    {
        int idx = VirtualDispatch.virtualSiteIndex(methodCp);
        cb.emit(A64Enc.movz(17, idx & 0xFFFF, 0));               // x17 = site index; the trampoline reads it
        cb.emit(A64Enc.movk(17, (idx >> 16) & 0xFFFF, 1));       // fixed width: sizing must not depend on idx
    }

    public boolean hasVirtualSiteMemos()
    {
        return true;
    }

    public void virtualSiteMemo(CodeBuffer cb, int reg, int methodCp, boolean body)
    {
        emitAddr(cb, reg, VirtualDispatch.siteMemoAddr(VirtualDispatch.virtualSiteIndex(methodCp), body));
    }

    public int vtableSlot(int methodCp)
    {
        return VtableLayout.vtableSlotOf(methodCp);
    }
    public int interfaceSlot(int ifaceMethodCp)
    {
        return InterfaceInvocation.ifSlotOf(ifaceMethodCp);
    }
    public boolean isIntrinsicCall(int methodCp)
    {
        return Loader.isMagicOwner(methodCp) || Loader.unboxedKind(methodCp) != compiler.Unboxed.NONE;
    }
    public int mathIntrinsicId(int methodCp)
    {
        return Loader.mathIntrinsicId(methodCp);
    }
    public boolean intrinsicEmitsCall(int methodCp)
    {
        // The memory/bytes intrinsics emit no BL/BLR; the scheduler ops (spawn/sem*/sleep/newSem/report)
        // lower to a BL to a VM helper, so a caller using them must be treated as non-leaf.
        //
        // CALL_N BELONGS HERE AND WAS MISSING, and the consequence is not a missed optimisation. It emits a
        // BLR, so a method whose ONLY call is Magic.callN was compiled as a LEAF: it saved no LR -- the BLR
        // overwrites x30, so its own `ret` returns into the middle of itself -- and got NO operand spill
        // area, which is where lowerIntrinsic's spill must write. Latent rather than live: `magicId` maps
        // callN for guest code, and nothing under guestsrc/ or demo/ calls it today (MEASURED, not assumed).
        // gc/call0/call2 are deliberately absent because `magicId` does not map them at all in this world.
        if (Loader.unboxedKind(methodCp) != compiler.Unboxed.NONE)
        {
            return false;                               // magic.Address etc.: instructions only, never a call
        }
        int id = Loader.magicId(methodCp);
        return id == Intrinsics.CALL_N
            || id == Intrinsics.SPAWN || id == Intrinsics.SEM_WAIT || id == Intrinsics.SEM_POST
            || id == Intrinsics.SLEEP_MS || id == Intrinsics.NEW_SEM || id == Intrinsics.REPORT
            || id == Intrinsics.PRINT_STR
            || id == Intrinsics.MON_WAIT || id == Intrinsics.MON_NOTIFY
            || id == Intrinsics.MON_NOTALL || id == Intrinsics.THREAD_JOIN
            || id == Intrinsics.STACK_TRACE || id == Intrinsics.ALL_THREADS
            || id == Intrinsics.HOLDS_LOCK || id == Intrinsics.INTR || id == Intrinsics.IS_INTR
            || id == Intrinsics.WAS_INTR || id == Intrinsics.IS_ALIVE
            || id == Intrinsics.JOIN_TIMED || id == Intrinsics.PARK || id == Intrinsics.UNPARK
            || id == Intrinsics.SET_PRIO || id == Intrinsics.GET_PRIO;
    }
    public int intrinsicId(int methodCp)
    {
        int id = Loader.unboxedKind(methodCp) != compiler.Unboxed.NONE ? Loader.unboxedOp(methodCp)
                : Loader.magicId(methodCp);
        if (id < 0)
        {
            fail(Symbols.FAIL_INTRINSIC_ID, methodCp, 0);   // an unrecognised magic op: halt
        }
        return id;
    }
    public boolean isSkippableInit(int methodCp)
    {
        // A real same-class / loaded ctor is a call; anything else (Object.<init>,
        // an unloaded root) is the super() we skip.
        return !Loader.isRealSpecial(methodCp);
    }

    // ----- invokedynamic (string concat) -----
    public boolean isConcatIndy(int idx)
    {
        return Indy.isStringConcat(idx);
    }
    public int concatRecipeOff(int idx)
    {
        return Indy.concatRecipeOff(idx);
    }

    // ----- invokedynamic (lambda) -----
    public boolean isLambdaIndy(int idx)
    {
        return Indy.isLambdaIndy(idx);
    }
    public int lambdaSize(int idx)
    {
        return LambdaFactory.lambdaSize(idx);
    }
    public int lambdaSamArgc(int idx)
    {
        return LambdaFactory.lambdaSamArgc(idx);
    }
    public void lambdaTib(CodeBuffer cb, int reg, int idx)
    {
        long tib = LambdaFactory.buildLambdaTib(idx);              // synthesise the lambda class now; bake its TIB
        if (LAMBDA_WATCH)
        {
            Uart.write(Magic.bytes("  LAMBDA idx="));
            VM.printDec(idx);
            Uart.write(Magic.bytes(" nc="));
            VM.printDec(LambdaFactory.lambdaCaptureCount(idx));
            Uart.write(Magic.bytes(" samArgc="));
            VM.printDec(LambdaFactory.lambdaSamArgcOf(idx));
            Uart.write(Magic.bytes(" size="));
            VM.printDec(LambdaFactory.lambdaSize(idx));
            Uart.write(Magic.bytes(" kind="));
            VM.printDec(LambdaFactory.lambdaImplKindOf(idx));
            Uart.write(Magic.bytes(" impl="));
            LambdaFactory.printLambdaImplName(idx);            // WHICH lambda -- idx alone cannot say, see the helper
            Uart.putc(0x0A);
        }
        emitData(cb, reg, tib);
    }

    /** Compile-time trace of every lambda site: capture count, SAM argc, allocated size, impl kind. */
    private static final boolean LAMBDA_WATCH = false;
    public boolean isTypeSwitchIndy(int idx)
    {
        return Indy.isTypeSwitchIndy(idx);
    }
    public int typeSwitchLabelCount(int idx)
    {
        return Indy.typeSwitchLabelCount(idx);
    }
    public int typeSwitchLabelClass(int idx, int k)
    {
        return Indy.typeSwitchLabelClass(idx, k);
    }
    public int typeSwitchSelectorKind(int idx)
    {
        return Indy.typeSwitchSelectorKind(idx);
    }
    public int typeSwitchPrimitiveLabel(int idx, int k)
    {
        return Indy.typeSwitchPrimitiveLabel(idx, k);
    }
    public void typeSwitchLabelType(CodeBuffer cb, int reg, int idx, int k)
    {
        int c = Indy.typeSwitchLabelClass(idx, k);
        if (c >= 0)
        {
            type(cb, reg, c);
        }
        else
        {
            emitData(cb, reg, Indy.typeSwitchWrapperType(idx, k));
        }
    }
    public boolean isRecordIndy(int idx)
    {
        return Indy.isRecordIndy(idx);
    }
    public int recordKind(int idx)
    {
        return Indy.recordIndyKind(idx);
    }

    public void recordCall(CodeBuffer cb, int kind)
    {
        emitBl(cb, kind == 1 ? VM.recordHashAddr : kind == 2 ? VM.recordEqualsAddr : VM.recordToStringAddr);
    }

    public void recordTrap(CodeBuffer cb)
    {
        emitBl(cb, VM.denylistTrapAddr);   // unsupported record ObjectMethods method — halt loudly if ever called
    }

    /**
     * Nothing to emit: {@code VMConcat.scEnd} returns the finished String in x0. This used to wrap a byte[] here,
     * setting the TIB and {@code value} but never {@code coder}, so every concat result was LATIN1 whatever it held.
     */
    public void concatResult(CodeBuffer cb)
    {
    }

    /**
     * A compile failure on metal: name it over the UART and throw {@code InternalError} out of the compile.
     * It used to spin here for ever with the loader lock held, so one method the compiler could not compile
     * stopped every later compile on the board (measured on the Pi 2026-12-21, opcode 0xA8). The compile
     * entries back the half-built compile out ({@link Loader#compileFailed}).
     */
    public void fail(int reason, int a, int b)
    {
        throw VM.jitFail(reason, a, b);
    }

    /** BL from the current position in {@code cb} to an absolute {@code target}. */
    private static void emitBl(CodeBuffer cb, long target)
    {
        if (JitFixups.current != null)
        {
            JitFixups.current.bl(cb.wordCount(), target);   // displaced at install, where the call will sit
            cb.emit(A64Enc.bl(0));
            return;
        }
        long here = cb.base() + (long) cb.wordCount() * 4;
        long d = target - here;                         // A64 bl reaches +-128 MiB (26-bit word offset)
        if (d > 0x07FFFFFFL || d < -0x08000000L)
        {
            throw VM.jitFail(Symbols.FAIL_BL_RANGE, (int) (here >> 12), (int) (target >> 12));
        }
        int words = (int) (d >> 2);
        cb.emit(A64Enc.bl(words));
    }

    /** Writer-stashed address of the runtime helper with the given {@link Symbols} id. */
    private static long helperAddr(int helper)
    {
        if (helper == Symbols.VIRTUAL_RESOLVE)
        {
            return VirtualDispatch.virtualTramp().toLong();      // built on first use, like the link trampoline
        }
        if (helper == Symbols.MH_INVOKE)
        {
            return MethodHandles.mhTramp().toLong();           // the same, for MethodHandle signature-polymorphic calls
        }
        if (helper == Symbols.INDY_INVOKE)
        {
            return Indy.indyTramp().toLong();         // ... and for invokedynamic the JIT does not lower itself
        }
        if (helper == Symbols.LDC_CONST)
        {
            return VM.ldcConstAddr;
        }
        if (helper == Symbols.ENSURE_INIT)
        {
            return VM.ensureInitAddr;
        }
        if (helper == Symbols.HEAP_ALLOC)
        {
            return VM.heapAlloc;
        }
        if (helper == Symbols.HEAP_ALLOC_ARRAY)
        {
            return VM.allocArray;
        }
        if (helper == Symbols.GC_COLLECT)
        {
            return VM.gcCollect;
        }
        if (helper == Symbols.INSTANCE_OF)
        {
            return VM.instanceOfAddr;
        }
        if (helper == Symbols.CHECK_CAST)
        {
            return VM.checkCastAddr;
        }
        if (helper == Symbols.SPAWN)
        {
            return VM.startThreadAddr;
        }
        if (helper == Symbols.MON_WAIT)
        {
            return VM.objWaitAddr;
        }
        if (helper == Symbols.MON_NOTIFY)
        {
            return VM.objNotifyAddr;
        }
        if (helper == Symbols.MON_NOTALL)
        {
            return VM.objNotifyAllAddr;
        }
        if (helper == Symbols.THREAD_JOIN)
        {
            return VM.threadJoinAddr;
        }
        if (helper == Symbols.MON_ENTER)
        {
            return VM.monEnterAddr;
        }
        if (helper == Symbols.MON_EXIT)
        {
            return VM.monExitAddr;
        }
        if (helper == Symbols.HOLDS_LOCK)
        {
            return VM.holdsLockAddr;
        }
        if (helper == Symbols.INTERRUPT)
        {
            return VM.interruptAddr;
        }
        if (helper == Symbols.IS_INTERRUPTED)
        {
            return VM.isInterruptedAddr;
        }
        if (helper == Symbols.CHECK_INTR)
        {
            return VM.checkIntrAddr;
        }
        if (helper == Symbols.IS_ALIVE)
        {
            return VM.isAliveAddr;
        }
        if (helper == Symbols.JOIN_TIMED)
        {
            return VM.joinTimedAddr;
        }
        if (helper == Symbols.PARK)
        {
            return VM.parkAddr;
        }
        if (helper == Symbols.UNPARK)
        {
            return VM.unparkAddr;
        }
        if (helper == Symbols.SET_PRIO)
        {
            return VM.setPrioAddr;
        }
        if (helper == Symbols.GET_PRIO)
        {
            return VM.getPrioAddr;
        }
        if (helper == Symbols.STACK_TRACE)
        {
            return VM.threadStackTraceAddr;
        }
        if (helper == Symbols.ALL_THREADS)
        {
            return VM.allThreadsAddr;
        }
        if (helper == Symbols.SEM_WAIT)
        {
            return VM.semWaitAddr;
        }
        if (helper == Symbols.SEM_POST)
        {
            return VM.semPostAddr;
        }
        if (helper == Symbols.SLEEP_MS)
        {
            return VM.sleepAddr;
        }
        if (helper == Symbols.NEW_SEM)
        {
            return VM.newSemAddr;
        }
        if (helper == Symbols.REPORT)
        {
            return VM.philReportAddr;
        }
        if (helper == Symbols.SC_START)
        {
            return VM.scStartAddr;
        }
        if (helper == Symbols.SC_CHAR)
        {
            return VM.scCharAddr;
        }
        if (helper == Symbols.SC_INT)
        {
            return VM.scIntAddr;
        }
        if (helper == Symbols.SC_END)
        {
            return VM.scEndAddr;
        }
        if (helper == Symbols.PRINT_STR)
        {
            return VM.printStrAddr;
        }
        if (helper == Symbols.SC_STR)
        {
            return VM.scStrAddr;
        }
        if (helper == Symbols.SC_LONG)
        {
            return VM.scLongAddr;
        }
        if (helper == Symbols.SC_BOOL)
        {
            return VM.scBoolAddr;
        }
        if (helper == Symbols.SC_DOUBLE)
        {
            return VM.scDoubleAddr;
        }
        if (helper == Symbols.SC_FLOAT)
        {
            return VM.scFloatAddr;
        }
        if (helper == Symbols.NEW_NPE)
        {
            return VM.newNpeAddr;
        }
        if (helper == Symbols.GET_CLASS)
        {
            return VM.getClassAddr;
        }
        if (helper == Symbols.CALLER_CLASS)
        {
            return VM.classAtPcAddr;
        }
        if (helper == Symbols.WATCH_RET)
        {
            return VM.watchRetAddr;
        }
        if (helper == Symbols.WATCH_ARG)
        {
            return VM.watchArgAddr;
        }
        if (helper == Symbols.WATCH_RECV)
        {
            return VM.watchRecvAddr;
        }
        if (helper == Symbols.WATCH_X21)
        {
            return VM.watchX21Addr;
        }
        if (helper == Symbols.ARRAY_CLONE)
        {
            return VM.arrayCloneAddr;
        }
        if (helper == Symbols.NEW_AIOOBE)
        {
            return VM.newAioobeAddr;
        }
        if (helper == Symbols.NEW_AIOOBE_IDX)
        {
            return VM.newAioobeIndexAddr;
        }
        if (helper == Symbols.CAPTURE_TRACE)
        {
            return VM.captureTraceAddr;
        }
        if (helper == Symbols.NEW_ARITH)
        {
            return VM.newArithAddr;
        }
        if (helper == Symbols.STOP_POLL)
        {
            return VM.stopPollAddr;
        }
        if (helper == Symbols.DEOPT_VALUE)
        {
            return VM.deoptValueAddr;
        }
        if (helper == Symbols.DEOPT_TRAP)
        {
            return Deopt.stub;
        }
        if (helper == Symbols.ALLOC_FAST)
        {
            return AllocStub.stub();
        }
        if (helper == Symbols.ALLOC_FAST_ARRAY)
        {
            return AllocStub.arrayStub();
        }
        if (helper == Symbols.ALLOC_FAST_OLD)
        {
            return AllocStub.oldStub();
        }
        if (helper == Symbols.OPT_HOT)
        {
            return VM.optHotAddr;
        }
        if (helper == Symbols.OPT_OSR)
        {
            return VM.osrBackEdgeAddr;
        }
        if (helper == Symbols.SOE_ENTRY)
        {
            return VM.soeEntryAddr;
        }
        if (helper == Symbols.THROW_NPE)
        {
            return VM.throwNpeAddr;
        }
        if (helper == Symbols.THROW_AIOOBE)
        {
            return VM.throwAioobeAddr;
        }
        if (helper == Symbols.THROW_AIOOBE_IDX)
        {
            return VM.throwAioobeIndexAddr;
        }
        if (helper == Symbols.HEAP_ALLOC_OLD)
        {
            return VM.allocOldAddr;
        }
        if (helper == Symbols.YIELDPOINT)
        {
            return VM.yieldpointAddr;
        }
        if (helper == Symbols.NEW_ASE)
        {
            return VM.newAseAddr;
        }
        if (helper == Symbols.NEW_NASE)
        {
            return VM.newNaseAddr;
        }
        if (helper == Symbols.DREM)
        {
            return VM.dremAddr;
        }
        if (helper == Symbols.MULTI_NEW_ARRAY)
        {
            return VM.multiNewArrayAddr;
        }
        if (helper == Symbols.MON_ENTER_SYNC)
        {
            return VM.monEnterSyncAddr;
        }
        if (helper == Symbols.MON_EXIT_SYNC)
        {
            return VM.monExitSyncAddr;
        }
        if (helper == Symbols.NEW_CCE)
        {
            return VM.newCceAddr;
        }
        if (helper == Symbols.CAST_OK)
        {
            return VM.castOkAddr;
        }
        if (helper == Symbols.ARRAY_STORE_OK)
        {
            return VM.arrayStoreOkAddr;
        }
        if (helper == Symbols.NEW_UNRESOLVED)
        {
            return VM.newUnresolvedAddr;
        }
        return VM.unwindAddr;                       // UNWIND
    }

    /** The on-metal JIT records throw-site backtraces so printStackTrace() has frames for any throw. */
    @Override
    public boolean stopPolls()
    {
        return Closure.compilingStoppable();
    }

    public long stopCellAddr()
    {
        return Heap.STOP_CELL;
    }

    /** O4-2: the counter cell of the body {@code Loader.compileMethod} is compiling (0 = none); set per compile. */
    long counterCell;

    public long counterCell()
    {
        return counterCell;
    }

    public long profileRow(int bci)
    {
        return ReceiverProfile.rowFor(counterCell, bci);   // O4-4a
    }

    public long yieldCellAddr()
    {
        return Heap.YIELD_CELL;
    }

    public long deoptCountdownCell()
    {
        return Deopt.period > 0 ? Deopt.cell : 0L;
    }

    public boolean osrOn()
    {
        return Osr.on && VM.osrBackEdgeAddr != 0L;
    }

    public boolean deoptGuards()
    {
        return Deopt.guards && Deopt.stub != 0L;
    }

    public boolean captureTraces()
    {
        return true;
    }
}
