/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-07-22
 */
package vm;

import asm.A64Enc;
import asm.CodeBuffer;
import classfile.ClassReader;
import compiler.Intrinsics;
import compiler.Symbols;
import magic.Magic;
import objectmodel.ObjectModel;

/**
 * The metal writer's {@link Symbols} seam (PLAN.md §M5.5c step 3) — the on-metal twin of
 * {@code compiler.WriterSymbols}. Where {@link MetalSymbols} (the JIT) resolves every
 * reference to a live address <em>now</em> and records nothing, AOT layout needs the
 * opposite: emit a fixed-width placeholder and <em>record the relocation site</em> so the
 * layout driver can patch it once addresses are assigned. Same {@code Baseline} core drives
 * both — only resolution differs.
 *
 * <p>Unlike {@link MetalSymbols}, this reads its cp references from the {@code (classBytes,
 * cpOff)} it is constructed with (via the shared {@link ClassReader}), not from Loader's
 * current-compilation globals — the writer compiles many classes without loading them.
 *
 * <p>This slice records call sites with their callee identity (offsets into
 * {@code classBytes}); address-load sites are reserved at the right width but their identity
 * resolution is fleshed out with the layout driver.
 */
final class MetalWriterSymbols implements Symbols
{
    private static final int MAX = 256;

    private final byte[] classBytes;
    private final int[] cpOff;

    private final int[] callSite = new int[MAX];    // word index of each recorded BL placeholder
    private final int[] callClassOff = new int[MAX];// callee's class-name Utf8 offset (in classBytes)
    private final int[] callNameOff = new int[MAX]; // callee's method-name Utf8 offset
    private final int[] callDescOff = new int[MAX]; // callee's descriptor Utf8 offset
    private int callN;

    private final int[] helperSite = new int[MAX];  // BL placeholders to synthesised helpers
    private final int[] helperId = new int[MAX];
    private int helperN;

    private final int[] addrSite = new int[MAX];    // 2-word address-load placeholders
    private final int[] addrReg = new int[MAX];
    private int addrN;

    private final int[] staticSite = new int[MAX];  // getstatic/putstatic address-load site
    private final int[] staticReg = new int[MAX];   // ... its destination register
    private final int[] staticClassOff = new int[MAX];  // owner class-name Utf8 offset (in classBytes)
    private final int[] staticNameOff = new int[MAX];   // field-name Utf8 offset
    private int staticN;

    private final int[] tibSite = new int[MAX];     // `new`: TIB address-load site
    private final int[] tibReg = new int[MAX];      // ... its destination register
    private final int[] tibClassOff = new int[MAX]; // ... the class-name Utf8 offset
    private int tibN;

    private final int[] typeSite = new int[MAX];    // instanceof/checkcast: Type address-load site
    private final int[] typeReg = new int[MAX];
    private final int[] typeClassOff = new int[MAX];
    private int typeN;

    private final int[] strSite = new int[MAX];     // ldc-string: interned byte[] address-load site
    private final int[] strReg = new int[MAX];
    private final int[] strUtf8Off = new int[MAX];  // ... the literal's Utf8 body offset (in classBytes)
    private int strN;

    private final int[] ifSite = new int[MAX];      // invokeinterface: interface-Type address-load site
    private final int[] ifReg = new int[MAX];
    private final int[] ifClassOff = new int[MAX];  // ... the interface's class-name Utf8 offset
    private int ifN;


    private final int[] pcSite = new int[MAX];      // athrow-unwind: self-PC address-load site
    private final int[] pcReg = new int[MAX];
    private final int[] pcTarget = new int[MAX];    // ... the word index within this method it names
    private int pcN;

    private boolean failed;

    MetalWriterSymbols(byte[] classBytes, int[] cpOff)
    {
        this.classBytes = classBytes;
        this.cpOff = cpOff;
    }

    // ----- emit: a fixed-width placeholder + a recorded site (vs MetalSymbols' resolve) -----

    public void call(CodeBuffer cb, int methodCp)
    {
        callSite[callN] = cb.emit(A64Enc.bl(0));
        callClassOff[callN] = ClassReader.refClassNameOff(classBytes, cpOff, methodCp);
        callNameOff[callN] = ClassReader.refNameOff(classBytes, cpOff, methodCp);
        callDescOff[callN] = ClassReader.refDescOff(classBytes, cpOff, methodCp);
        callN += 1;
    }
    public void callHelper(CodeBuffer cb, int helper)
    {
        helperSite[helperN] = cb.emit(A64Enc.bl(0));
        helperId[helperN] = helper;
        helperN += 1;
    }
    public void tib(CodeBuffer cb, int reg, int classCp)
    {
        tibSite[tibN] = cb.reserveAddr(reg);
        tibReg[tibN] = reg;
        tibClassOff[tibN] = ClassReader.classNameOff(classBytes, cpOff, classCp);
        tibN += 1;
    }
    public void type(CodeBuffer cb, int reg, int classCp)
    {
        typeSite[typeN] = cb.reserveAddr(reg);
        typeReg[typeN] = reg;
        typeClassOff[typeN] = ClassReader.classNameOff(classBytes, cpOff, classCp);
        typeN += 1;
    }
    public void interfaceType(CodeBuffer cb, int reg, int ifaceMethodCp)
    {
        ifSite[ifN] = cb.reserveAddr(reg);
        ifReg[ifN] = reg;
        ifClassOff[ifN] = ClassReader.refClassNameOff(classBytes, cpOff, ifaceMethodCp);
        ifN += 1;
    }
    /** No-op: only writer-compiled VM code creates unboxed reference arrays (see {@code Symbols.tagUnboxedArray}). */
    public void tagUnboxedArray(CodeBuffer cb, int arrReg, int methodCp)
    {
    }

    public void tagArray(CodeBuffer cb, int arrReg, int operand, boolean isRef)
    {
        // Metal writer (self-build, deprecated): no runtime array Types; arrays stay raw.
    }
    public void classLiteral(CodeBuffer cb, int reg, int classCp)
    {
        throw new UnsupportedOperationException("ldc class-literal not compiled by the metal writer");
    }
    public boolean isWatchedField(int fieldCp)
    {
        return false;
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
        return false;
    }

    public boolean isGetClass(int methodCp)
    {
        return false;
    }
    public boolean isMhSigPoly(int methodCp)
    {
        return false;
    }
    public int dynSiteIndex(int cpIndex)
    {
        fail(Symbols.FAIL_OPCODE, 0xBA, 7);
        return 0;
    }
    public void staticField(CodeBuffer cb, int reg, int fieldCp)
    {
        staticSite[staticN] = cb.reserveAddr(reg);
        staticReg[staticN] = reg;
        staticClassOff[staticN] = ClassReader.refClassNameOff(classBytes, cpOff, fieldCp);
        staticNameOff[staticN] = ClassReader.refNameOff(classBytes, cpOff, fieldCp);
        staticN += 1;
    }
    public void string(CodeBuffer cb, int reg, int stringCp)
    {
        strSite[strN] = cb.reserveAddr(reg);
        strReg[strN] = reg;
        strUtf8Off[strN] = ClassReader.stringUtf8Off(classBytes, cpOff, stringCp);
        strN += 1;
    }
    public void codePc(CodeBuffer cb, int reg, int targetWord)
    {
        pcSite[pcN] = cb.reserveAddr(reg);
        pcReg[pcN] = reg;
        pcTarget[pcN] = targetWord;
        pcN += 1;
    }

    // Image code (compiled by the writer) stays check-free: trusted VM/board code doesn't rely on implicit
    // exceptions, and adding checks would perturb the byte-for-byte self-hosting fixpoint.
    public boolean implicitChecks()
    {
        return false;
    }
    public boolean runtimeChecks()
    {
        return false;
    }
    public boolean typeChecks()
    {
        return false;
    }

    /** Reserve a 2-word address-load placeholder (MOVZ+MOVK width), record its site. */
    private void reserve(CodeBuffer cb, int reg)
    {
        addrSite[addrN] = cb.reserveAddr(reg);
        addrReg[addrN] = reg;
        addrN += 1;
    }

    // ----- queries: resolve from classBytes; the writer's identity work lands with layout -----

    public int fieldOffset(int fieldCp)
    {
        byte[] owner = utf8Copy(ClassReader.refClassNameOff(classBytes, cpOff, fieldCp));
        byte[] field = utf8Copy(ClassReader.refNameOff(classBytes, cpOff, fieldCp));
        return MetalClassModel.instanceFieldOffset(owner, field);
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
        byte[] cls = utf8Copy(ClassReader.classNameOff(classBytes, cpOff, classCp));
        return ObjectModel.scalarSize(MetalClassModel.instanceFieldCount(cls));
    }
    /** Never reached: the writer compiles a closed world, so every vtable slot resolves. */
    public void virtualSite(CodeBuffer cb, int methodCp)
    {
        fail(Symbols.FAIL_ARG_COUNT, methodCp, 0);
    }

    public int vtableSlot(int methodCp)
    {
        byte[] recv = utf8Copy(ClassReader.refClassNameOff(classBytes, cpOff, methodCp));
        byte[] name = utf8Copy(ClassReader.refNameOff(classBytes, cpOff, methodCp));
        byte[] desc = utf8Copy(ClassReader.refDescOff(classBytes, cpOff, methodCp));
        return MetalClassModel.vtableSlot(recv, name, desc);
    }
    public int interfaceSlot(int ifaceMethodCp)
    {
        byte[] iface = utf8Copy(ClassReader.refClassNameOff(classBytes, cpOff, ifaceMethodCp));
        byte[] name = utf8Copy(ClassReader.refNameOff(classBytes, cpOff, ifaceMethodCp));
        byte[] desc = utf8Copy(ClassReader.refDescOff(classBytes, cpOff, ifaceMethodCp));
        return MetalClassModel.interfaceMethodSlot(iface, name, desc);
    }
    public boolean isIntrinsicCall(int methodCp)
    {
        return utf8Is(ClassReader.refClassNameOff(classBytes, cpOff, methodCp), Magic.bytes("magic/Magic"));
    }
    public int mathIntrinsicId(int methodCp)
    {
        // As compiler.WriterSymbols, so the metal writer lowers these exactly as the seed does.
        int owner = ClassReader.refClassNameOff(classBytes, cpOff, methodCp);
        if ((utf8Is(owner, Magic.bytes("java/lang/Math")) || utf8Is(owner, Magic.bytes("java/lang/StrictMath")))
                && utf8Is(ClassReader.refNameOff(classBytes, cpOff, methodCp), Magic.bytes("sqrt"))
                && utf8Is(ClassReader.refDescOff(classBytes, cpOff, methodCp), Magic.bytes("(D)D")))
        {
            return Intrinsics.FSQRT;
        }
        if (!utf8Is(ClassReader.refClassNameOff(classBytes, cpOff, methodCp), Magic.bytes("java/lang/Math"))
                || !utf8Is(ClassReader.refDescOff(classBytes, cpOff, methodCp), Magic.bytes("(JJ)J")))
        {
            return -1;
        }
        int n = ClassReader.refNameOff(classBytes, cpOff, methodCp);
        if (utf8Is(n, Magic.bytes("multiplyHigh")))
        {
            return Intrinsics.SMULH;
        }
        if (utf8Is(n, Magic.bytes("unsignedMultiplyHigh")))
        {
            return Intrinsics.UMULH;
        }
        return -1;
    }
    public boolean intrinsicEmitsCall(int methodCp)
    {
        int n = ClassReader.refNameOff(classBytes, cpOff, methodCp);   // gc/call0/call2 emit a BL/BLR
        return utf8Is(n, Magic.bytes("gc")) || utf8Is(n, Magic.bytes("call0")) || utf8Is(n, Magic.bytes("call2"))
            || utf8Is(n, Magic.bytes("call3"));
    }
    public int intrinsicId(int methodCp)
    {
        // The full magic/Magic intrinsic set, mapped exactly as compiler.WriterSymbols does, so the
        // metal writer sizes and lowers every method (boot/run/Heap.alloc/...) byte-for-byte like the
        // seed. Names are unique, so a name match suffices (no descriptor disambiguation needed).
        int n = ClassReader.refNameOff(classBytes, cpOff, methodCp);
        if (utf8Is(n, Magic.bytes("wfe"))) { return Intrinsics.WFE; }
        if (utf8Is(n, Magic.bytes("isb"))) { return Intrinsics.ISB; }
        if (utf8Is(n, Magic.bytes("svc"))) { return Intrinsics.SVC; }
        if (utf8Is(n, Magic.bytes("sev"))) { return Intrinsics.SEV; }
        if (utf8Is(n, Magic.bytes("dsb"))) { return Intrinsics.DSB; }
        if (utf8Is(n, Magic.bytes("gc"))) { return Intrinsics.GC; }
        if (utf8Is(n, Magic.bytes("call0"))) { return Intrinsics.CALL0; }
        if (utf8Is(n, Magic.bytes("call2"))) { return Intrinsics.CALL2; }
        if (utf8Is(n, Magic.bytes("call3"))) { return Intrinsics.CALL3; }
        if (utf8Is(n, Magic.bytes("eret"))) { return Intrinsics.ERET; }
        if (utf8Is(n, Magic.bytes("dropToEL1"))) { return Intrinsics.DROP_TO_EL1; }
        if (utf8Is(n, Magic.bytes("writeHCR_EL2"))) { return Intrinsics.WRITE_HCR_EL2; }
        if (utf8Is(n, Magic.bytes("writeCPTR_EL2"))) { return Intrinsics.WRITE_CPTR_EL2; }
        if (utf8Is(n, Magic.bytes("writeCNTHCTL_EL2"))) { return Intrinsics.WRITE_CNTHCTL_EL2; }
        if (utf8Is(n, Magic.bytes("writeCNTVOFF_EL2"))) { return Intrinsics.WRITE_CNTVOFF_EL2; }
        if (utf8Is(n, Magic.bytes("writeSCTLR_EL1"))) { return Intrinsics.WRITE_SCTLR_EL1; }
        if (utf8Is(n, Magic.bytes("writeMAIR_EL1"))) { return Intrinsics.WRITE_MAIR_EL1; }
        if (utf8Is(n, Magic.bytes("writeTCR_EL1"))) { return Intrinsics.WRITE_TCR_EL1; }
        if (utf8Is(n, Magic.bytes("writeTTBR0_EL1"))) { return Intrinsics.WRITE_TTBR0_EL1; }
        if (utf8Is(n, Magic.bytes("tlbiAll"))) { return Intrinsics.TLBI_ALL; }
        if (utf8Is(n, Magic.bytes("spinLock"))) { return Intrinsics.SPIN_LOCK; }
        if (utf8Is(n, Magic.bytes("spinUnlock"))) { return Intrinsics.SPIN_UNLOCK; }
        if (utf8Is(n, Magic.bytes("writeSPSR_EL2"))) { return Intrinsics.WRITE_SPSR_EL2; }
        if (utf8Is(n, Magic.bytes("writeELR_EL2"))) { return Intrinsics.WRITE_ELR_EL2; }
        if (utf8Is(n, Magic.bytes("writeCPACR_EL1"))) { return Intrinsics.WRITE_CPACR_EL1; }
        if (utf8Is(n, Magic.bytes("writeSP"))) { return Intrinsics.WRITE_SP; }
        if (utf8Is(n, Magic.bytes("readSP"))) { return Intrinsics.READ_SP; }
        if (utf8Is(n, Magic.bytes("readLR"))) { return Intrinsics.READ_LR; }
        if (utf8Is(n, Magic.bytes("readX0"))) { return Intrinsics.READ_X0; }
        if (utf8Is(n, Magic.bytes("readX16"))) { return Intrinsics.READ_X16; }
        if (utf8Is(n, Magic.bytes("resume"))) { return Intrinsics.RESUME; }
        if (utf8Is(n, Magic.bytes("saveCalleeSaved"))) { return Intrinsics.SAVE_CALLEE_SAVED; }
        if (utf8Is(n, Magic.bytes("store32"))) { return Intrinsics.STORE32; }
        if (utf8Is(n, Magic.bytes("store8"))) { return Intrinsics.STORE8; }
        if (utf8Is(n, Magic.bytes("store64"))) { return Intrinsics.STORE64; }
        if (utf8Is(n, Magic.bytes("load32"))) { return Intrinsics.LOAD32; }
        if (utf8Is(n, Magic.bytes("load8"))) { return Intrinsics.LOAD8; }
        if (utf8Is(n, Magic.bytes("load64"))) { return Intrinsics.LOAD64; }
        if (utf8Is(n, Magic.bytes("bytes"))) { return Intrinsics.BYTES; }
        if (utf8Is(n, Magic.bytes("dcCVAU"))) { return Intrinsics.DC_CVAU; }
        if (utf8Is(n, Magic.bytes("dcCVAC"))) { return Intrinsics.DC_CVAC; }
        if (utf8Is(n, Magic.bytes("copyWords"))) { return Intrinsics.COPY_WORDS; }
        if (utf8Is(n, Magic.bytes("logRef"))) { return Intrinsics.LOG_REF; }
        if (utf8Is(n, Magic.bytes("logSlot"))) { return Intrinsics.LOG_SLOT; }
        if (utf8Is(n, Magic.bytes("icIALLU"))) { return Intrinsics.IC_IALLU; }
        if (utf8Is(n, Magic.bytes("icIVAU"))) { return Intrinsics.IC_IVAU; }
        if (utf8Is(n, Magic.bytes("writeVBAR_EL1"))) { return Intrinsics.WRITE_VBAR_EL1; }
        if (utf8Is(n, Magic.bytes("readESR_EL1"))) { return Intrinsics.READ_ESR_EL1; }
        if (utf8Is(n, Magic.bytes("readELR_EL1"))) { return Intrinsics.READ_ELR_EL1; }
        if (utf8Is(n, Magic.bytes("readFAR_EL1"))) { return Intrinsics.READ_FAR_EL1; }
        if (utf8Is(n, Magic.bytes("readTPIDR_EL1"))) { return Intrinsics.READ_TPIDR_EL1; }
        if (utf8Is(n, Magic.bytes("writeTPIDR_EL1"))) { return Intrinsics.WRITE_TPIDR_EL1; }
        if (utf8Is(n, Magic.bytes("readTPIDR_EL0"))) { return Intrinsics.READ_TPIDR_EL0; }
        if (utf8Is(n, Magic.bytes("writeTPIDR_EL0"))) { return Intrinsics.WRITE_TPIDR_EL0; }
        if (utf8Is(n, Magic.bytes("readCurrentEL"))) { return Intrinsics.READ_CURRENT_EL; }
        if (utf8Is(n, Magic.bytes("readMPIDR"))) { return Intrinsics.READ_MPIDR; }
        if (utf8Is(n, Magic.bytes("mpidr"))) { return Intrinsics.READ_MPIDR; }
        if (utf8Is(n, Magic.bytes("readCNTFRQ_EL0"))) { return Intrinsics.READ_CNTFRQ_EL0; }
        if (utf8Is(n, Magic.bytes("readCNTPCT_EL0"))) { return Intrinsics.READ_CNTPCT_EL0; }
        if (utf8Is(n, Magic.bytes("writeCNTP_TVAL_EL0"))) { return Intrinsics.WRITE_CNTP_TVAL_EL0; }
        if (utf8Is(n, Magic.bytes("writeCNTP_CTL_EL0"))) { return Intrinsics.WRITE_CNTP_CTL_EL0; }
        if (utf8Is(n, Magic.bytes("enableIrq"))) { return Intrinsics.ENABLE_IRQ; }
        if (utf8Is(n, Magic.bytes("readDaif"))) { return Intrinsics.READ_DAIF; }
        if (utf8Is(n, Magic.bytes("disableIrq"))) { return Intrinsics.DISABLE_IRQ; }
        if (utf8Is(n, Magic.bytes("readCNTP_CTL_EL0"))) { return Intrinsics.READ_CNTP_CTL_EL0; }
        fail(Symbols.FAIL_INTRINSIC_ID, methodCp, 0);   // an unrecognised magic op: halt (seed throws)
        return 0;
    }
    public boolean isSkippableInit(int methodCp)
    {
        // The super()/root-class <init> (e.g. Object.<init>) emits no call; a real
        // same-image ctor (Cell.<init>) is a normal call to place.
        return MetalClassModel.isRoot(utf8Copy(ClassReader.refClassNameOff(classBytes, cpOff, methodCp)));
    }
    public void fail(int reason, int a, int b)
    {
        failed = true;   // record, don't hang: the marker asserts a clean compile
    }

    // invokedynamic never occurs in the image's own classes, so the metal writer never lowers it either.
    public boolean isConcatIndy(int idx) { return false; }
    public int concatRecipeOff(int idx) { return -1; }
    public void concatResult(CodeBuffer cb) { failed = true; }
    public boolean isLambdaIndy(int idx) { return false; }
    public int lambdaSize(int idx) { return 0; }
    public int lambdaSamArgc(int idx) { return 0; }
    public void lambdaTib(CodeBuffer cb, int reg, int idx) { failed = true; }
    public boolean isRecordIndy(int idx) { return false; }
    public void recordTrap(CodeBuffer cb) { failed = true; }

    // ----- accessors for the marker / (later) the layout driver -----

    int callCount()
    {
        return callN;
    }
    int callSiteWord(int i)
    {
        return callSite[i];
    }
    int callClassOff(int i)
    {
        return callClassOff[i];
    }
    int callNameOff(int i)
    {
        return callNameOff[i];
    }
    int callDescOff(int i)
    {
        return callDescOff[i];
    }
    int staticCount()
    {
        return staticN;
    }
    int staticSiteWord(int i)
    {
        return staticSite[i];
    }
    int staticReg(int i)
    {
        return staticReg[i];
    }
    int staticClassOff(int i)
    {
        return staticClassOff[i];
    }
    int staticNameOff(int i)
    {
        return staticNameOff[i];
    }
    int tibCount()
    {
        return tibN;
    }
    int tibSiteWord(int i)
    {
        return tibSite[i];
    }
    int tibReg(int i)
    {
        return tibReg[i];
    }
    int tibClassOff(int i)
    {
        return tibClassOff[i];
    }
    int typeCount()
    {
        return typeN;
    }
    int typeSiteWord(int i)
    {
        return typeSite[i];
    }
    int typeReg(int i)
    {
        return typeReg[i];
    }
    int typeClassOff(int i)
    {
        return typeClassOff[i];
    }
    int strCount()
    {
        return strN;
    }
    int strSiteWord(int i)
    {
        return strSite[i];
    }
    int strReg(int i)
    {
        return strReg[i];
    }
    int strUtf8Off(int i)
    {
        return strUtf8Off[i];
    }
    int ifCount()
    {
        return ifN;
    }
    int ifSiteWord(int i)
    {
        return ifSite[i];
    }
    int ifReg(int i)
    {
        return ifReg[i];
    }
    int ifClassOff(int i)
    {
        return ifClassOff[i];
    }
    int pcCount()
    {
        return pcN;
    }
    int pcSiteWord(int i)
    {
        return pcSite[i];
    }
    int pcReg(int i)
    {
        return pcReg[i];
    }
    int pcTarget(int i)
    {
        return pcTarget[i];
    }
    int helperCount()
    {
        return helperN;
    }
    int helperSiteWord(int i)
    {
        return helperSite[i];
    }
    int helperId(int i)
    {
        return helperId[i];
    }
    boolean callNameIs(int i, byte[] want)
    {
        return utf8Is(callNameOff[i], want);
    }
    boolean failed()
    {
        return failed;
    }

    /** Copy the Utf8 entry at {@code classBytes[off]} onto a fresh heap byte array. */
    private byte[] utf8Copy(int off)
    {
        int len = ClassReader.u2(classBytes, off);
        byte[] out = new byte[len];
        int j = 0;
        while (j < len)
        {
            out[j] = (byte) ClassReader.u1(classBytes, off + 2 + j);
            j += 1;
        }
        return out;
    }

    /** Whether the Utf8 entry at {@code classBytes[off]} equals the plain bytes {@code want}. */
    private boolean utf8Is(int off, byte[] want)
    {
        int len = ClassReader.u2(classBytes, off);
        if (len != want.length)
        {
            return false;
        }
        int j = 0;
        while (j < len)
        {
            if (ClassReader.u1(classBytes, off + 2 + j) != (want[j] & 0xFF))
            {
                return false;
            }
            j += 1;
        }
        return true;
    }
}
