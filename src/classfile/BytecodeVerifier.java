/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-19
 */
package classfile;

/**
 * The type-checking bytecode verifier of JVMS 4.10.1: one pass over a method's instructions, with the frame at
 * every branch target and handler taken from the method's {@code StackMapTable} instead of being inferred.
 *
 * <p>This is what HotSpot's {@code ClassVerifier} (the "split verifier") does for classfile version 50 and up.
 * At each instruction the current frame (the type of every local and operand-stack slot) is checked against
 * what the instruction needs and then changed the way the instruction changes it. Where the table declares a
 * frame, the current frame must be assignable to it and the declared frame replaces it; a branch must be
 * assignable to the frame declared at its target; every instruction in a try range must be assignable, with the
 * caught exception alone on the stack, to the frame declared at the handler.
 *
 * <p>One instance verifies one class; its buffers are reused across that class's methods. The class is given as
 * raw bytes with the constant-pool offsets {@link ClassReader#constantPool} filled, the form both the writer and
 * the loader already hold. No {@code String} is used, so the same code runs on the metal.
 *
 * <p>A class older than version 50 has no {@code StackMapTable}, so it is verified by type inference instead
 * (JVMS 4.10.2, what HotSpot's old verifier does): the same per-instruction checks, but the frame at every
 * branch target and handler is computed, as the merge of the frames of every path that reaches it, and the
 * method is walked again from each such point until no frame changes. Two reference types merge to their
 * nearest common superclass, with an interface counted as {@code Object}; anything else that differs merges to
 * an unusable slot in a local and is an error on the stack. Assignability there follows the old verifier too,
 * which differs from the type checker's in one place: an array of primitives counts as an {@code Object} with
 * one dimension fewer, so an {@code int[]} may be the receiver of any interface method. Code no path reaches is not type-checked. A
 * version 50 class that fails the type checker is verified again by inference, as HotSpot does.
 *
 * <p>The protected check (4.10.1.8): a field read or written, a method called or a constructor run through a
 * reference to a protected member of a superclass in another package must be on an object of this class. The
 * class-level rules that HotSpot's class parser applies are checked first, by {@link #checkClass}, since
 * nothing else here does: the supertypes are of the right kind, accessible, not final and, when sealed,
 * permit this class, and no method overrides a final one. HotSpot throws
 * {@code IncompatibleClassChangeError} for those ({@code IllegalAccessError} for {@link #E_SUPER_ACCESS}),
 * not {@code VerifyError}.
 *
 * <p>Subroutines ({@code jsr}, {@code ret}) are verified by inference only, the way HotSpot's old verifier
 * does: see {@link #doRet}. The type checker refuses them, as JVMS 4.10.1 does. The compilers do not compile
 * a subroutine, so the loader sets {@link #refuseSubroutines} and a sound one is refused on the metal all the
 * same; what this buys there is only that an unsound one is refused for its own fault.
 *
 * <p>Limits: inference keeps one frame per branch target, and refuses a method whose
 * frames would need more than {@link #MAX_INFER_SLOTS} slots ({@link #E_TOO_LARGE}). It also refuses a method
 * in which one frame has to be walked from more than {@link #MAX_INFER_PASSES} times ({@link #E_TOO_SLOW}),
 * which HotSpot does not: its old verifier walks such a method to the end, however long that takes.
 */
public final class BytecodeVerifier
{
    public static final int OK = 0;
    public static final int E_OLD_CLASS = 1;          // no longer returned: an old class is verified by inference
    public static final int E_NO_CODE = 2;            // a method that must have code has none
    public static final int E_CODE_ON_ABSTRACT = 3;   // a native or abstract method has code
    public static final int E_CODE_LEN = 4;           // code length 0 or past 65535, or a table runs off the class
    public static final int E_BAD_OPCODE = 5;
    public static final int E_TRUNCATED = 6;          // an instruction runs past the end of the code
    public static final int E_JSR = 7;                // jsr, jsr_w or ret outside inference; in it, a subroutine
                                                      // that calls itself, returns to a jsr another ret returns
                                                      // to, or returns from a subroutine it is not in
    public static final int E_CP_INDEX = 8;           // a constant-pool index out of range or of the wrong kind
    public static final int E_STACK_OVERFLOW = 9;
    public static final int E_STACK_UNDERFLOW = 10;
    public static final int E_BAD_TYPE = 11;          // errA is the type found, errB the type wanted
    public static final int E_LOCAL_INDEX = 12;
    public static final int E_BRANCH_TARGET = 13;     // a target with no declared frame, or outside the code
    public static final int E_FRAME_MISMATCH = 14;    // the current frame is not assignable to a declared frame
    public static final int E_FALL_OFF_END = 15;
    public static final int E_NO_FRAME_AFTER_GOTO = 16;
    public static final int E_BAD_FRAME = 17;         // a malformed StackMapTable
    public static final int E_HANDLER = 18;           // a malformed exception table
    public static final int E_RETURN = 19;            // a return instruction of the wrong kind for the method
    public static final int E_INIT = 20;              // a wrong use of <init>, or of an uninitialized object
    public static final int E_DESCRIPTOR = 21;
    public static final int E_MISSING_CLASS = 22;     // errA is the type whose class could not be found
    public static final int E_SWITCH = 23;
    public static final int E_UNINIT_RETURN = 24;     // a constructor returns before calling another constructor
    public static final int E_ARGS_LOCALS = 25;       // the arguments do not fit max_locals
    public static final int E_INVOKE = 26;            // a malformed invoke instruction
    public static final int E_NEWARRAY = 27;
    public static final int E_FRAME_ORDER = 28;       // a declared frame that is not at an instruction
    public static final int E_TOO_LARGE = 29;         // inference: more frame slots than MAX_INFER_SLOTS
    public static final int E_PROTECTED = 31;         // a protected member of a superclass in another package, used
                                                      // on an object that is not this class's (errA its type)
    public static final int E_FINAL_CLASS = 32;       // the superclass is final (errA)
    public static final int E_FINAL_METHOD = 33;      // errMethod overrides a final method of errA
    public static final int E_SUPER_INTERFACE = 34;   // the superclass (errA) is an interface
    public static final int E_NOT_INTERFACE = 35;     // a superinterface (errA) is a class
    public static final int E_SEALED = 36;            // errA is sealed and does not permit this class
    public static final int E_SUPER_ACCESS = 37;      // errA, a superclass or superinterface, is not accessible
    public static final int E_TOO_SLOW = 30;          // inference: a frame walked more than MAX_INFER_PASSES times

    /** The most slots (locals plus stack, summed over every branch target) inference will keep for one method. */
    public static final int MAX_INFER_SLOTS = 1 << 22;
    /**
     * Inference may walk from one frame this many times ({@link #E_TOO_SLOW} past it), which bounds its work
     * to that many passes over the method. Measured 2026-12-20, {@link #statMaxPasses}: no method of JDK 26,
     * of this build or of junit.jar needs more than 3.
     */
    public static final int MAX_INFER_PASSES = 64;

    public static final int T_TOP = 0;
    public static final int T_INT = 1;
    public static final int T_FLOAT = 2;
    public static final int T_LONG = 3;
    public static final int T_DOUBLE = 4;
    public static final int T_LONG2 = 5;              // the second slot of a long
    public static final int T_DOUBLE2 = 6;
    public static final int T_NULL = 7;
    public static final int T_UNINIT_THIS = 8;
    private static final int T_VOID = 9;              // a method descriptor's return only
    private static final int T_REFERENCE = 10;        // "any reference", as the wanted type in an error only
    /** An object type is {@code T_OBJ} plus the index of its name; an uninitialized object made by the
     *  {@code new} at {@code pc} is {@code -(pc + 1)}. */
    public static final int T_OBJ = 16;
    /** Inference only: the return address a {@code jsr} to {@code target} pushes is {@code T_RET - target}. */
    private static final int T_RET = -0x20000;

    private static final int ACC_PUBLIC = 0x0001;
    private static final int ACC_PRIVATE = 0x0002;
    private static final int ACC_PROTECTED = 0x0004;
    private static final int ACC_STATIC = 0x0008;
    private static final int ACC_FINAL = 0x0010;
    private static final int ACC_NATIVE = 0x0100;
    private static final int ACC_INTERFACE = 0x0200;
    private static final int ACC_ABSTRACT = 0x0400;

    private static final int N_OBJECT = 0;
    private static final int N_STRING = 1;
    private static final int N_CLASS = 2;
    private static final int N_THROWABLE = 3;
    private static final int N_METHOD_HANDLE = 4;
    private static final int N_METHOD_TYPE = 5;
    private static final int N_CLONEABLE = 6;
    private static final int N_SERIALIZABLE = 7;
    private static final int N_OBJECT_ARRAY = 8;
    private static final int N_PRIM_ARRAY = 9;        // [Z [C [F [D [B [S [I [J, in newarray's atype order

    private static final byte MARK_INSN = 1;
    private static final byte MARK_NEW = 2;
    private static final byte MARK_LEADER = 4;        // inference only: a frame is kept here

    public int errCode;
    public int errPc;
    public int errA;
    public int errB;
    /** Offset of the {@code method_info} {@link #verifyClass} stopped at. */
    public int errMethod;
    public long statMethods;
    public long statInsns;
    /** Methods verified by inference, and the blocks walked for them (each walk from a frame that changed). */
    public long statInferred;
    public long statBlocks;
    /** The most times inference walked from one frame. */
    public long statMaxPasses;
    /** True when {@link #verifyClass} verified the class by inference. */
    public boolean inferred;
    /** Refuse ({@link #E_JSR}) a method that uses a subroutine even when it verifies: for a VM whose compilers
     *  do not compile one. */
    public boolean refuseSubroutines;
    /** Verify by inference whatever the version: for tests, which can then run it over any class. */
    public boolean forceInfer;

    private final byte[] cls;
    private final int[] cpOff;
    private final int[] cpTag;
    private final int cpCount;
    private final int afterCp;
    private final VerifyHierarchy hier;
    private final int major;
    private final byte[] nameInit;
    private final byte[] nameCode;
    private final byte[] nameStackMap;

    // Interned type names: pool holds the bytes; name k is pool[nmOff[k] .. nmOff[k] + nmLen[k]).
    private byte[] pool;
    private int poolUsed;
    private int[] nmOff;
    private int[] nmLen;
    private int[] nmHash;
    private int nmCount;
    private int[] nmTab;                              // open addressing, name index + 1
    private final int[] cpType;                       // the type of the Class entry at an index, 0 until asked
    private byte[] tmp;

    private final int thisType;
    private final int superType;                      // 0 for java/lang/Object
    private final boolean thisIsInterface;

    private final int[] asgFrom;
    private final int[] asgTo;
    private final byte[] asgAns;

    // The method being verified.
    private int code0;
    private int codeLen;
    private int maxStack;
    private int maxLocals;
    private int exOff;
    private int exCount;
    private boolean isInit;
    private int retType;
    private byte[] mark;

    private int[] loc;
    private int[] stk;
    private int sp;
    private boolean thisUninit;

    // Inference. The frames below are then the computed ones, one per leader, each maxLocals + maxStack wide.
    private boolean infer;
    private boolean dry;                              // stepping for the frame-independent checks only
    private boolean noReturn;                         // a constructor's handler reached from inside its super() call
    private boolean[] frSet;
    private boolean[] frDirty;
    private boolean[] frNoRet;
    private int[] frWalks;                               // times inference walked from the frame
    // Subroutines (jsr/ret), as HotSpot's old verifier models them. A frame carries the subroutines it is
    // inside, outermost first, each with the set of locals read or written since its jsr: on ret those locals
    // are taken from the ret's frame and every other from the frame at the jsr.
    private int nJsr;                                 // jsr instructions in the method: the deepest nesting
    private int subWords;                             // ints in one set of locals
    private int subN;                                 // the current frame's subroutines
    private int[] subEntry;
    private int[] subBits;
    private int[] frSubN;
    private int[] frSubEntry;                         // frame f's are at f * nJsr
    private int[] frSubBits;                          // and at f * nJsr * subWords
    private int[] frRet;                              // for the frame at a jsr: the pc of the ret that returns to it, or -1
    private int[] keepLoc;
    private int initKind;                             // set by initialize(): 1 a new object, 2 this
    private int[] chain;
    private final int[] joinA;
    private final int[] joinB;
    private final int[] joinAns;

    // Declared frames, by rising pc: frame f's locals are fd[frBase[f] .. + frLocN[f]), its stack follows.
    private int nFrames;
    private int[] frPc;
    private int[] frBase;
    private int[] frLocN;
    private int[] frStkN;
    private boolean[] frFlag;
    private int[] fd;
    private int fdUsed;

    private final int[] argT;
    private int argN;
    private int descType;

    // The protected check (JVMS 4.10.1.8) and the final rules.
    private final byte[] protAns;                     // by Fieldref/Methodref index: 0 not asked, 1 no, 2 protected
    private int[] supers;                             // this class's superclasses, nearest first
    private int nSupers = -1;                         // -1 until asked
    private int memberHolder;                         // the class findMember found the member in

    public BytecodeVerifier(byte[] cls, int[] cpOff, int[] cpTag, int cpCount, int afterCp, VerifyHierarchy hier)
    {
        this.cls = cls;
        this.cpOff = cpOff;
        this.cpTag = cpTag;
        this.cpCount = cpCount;
        this.afterCp = afterCp;
        this.hier = hier;
        this.major = ClassReader.u2(cls, 6);
        this.nameInit = hier.wellKnown(VerifyHierarchy.W_INIT);
        this.nameCode = hier.wellKnown(VerifyHierarchy.W_CODE);
        this.nameStackMap = hier.wellKnown(VerifyHierarchy.W_STACK_MAP_TABLE);
        pool = new byte[1024];
        nmOff = new int[64];
        nmLen = new int[64];
        nmHash = new int[64];
        nmTab = new int[256];
        cpType = new int[cpCount];
        tmp = new byte[64];
        asgFrom = new int[64];
        asgTo = new int[64];
        asgAns = new byte[64];
        joinA = new int[64];
        joinB = new int[64];
        joinAns = new int[64];
        chain = new int[16];
        protAns = new byte[cpCount];
        supers = new int[8];
        frSet = new boolean[16];
        frDirty = new boolean[16];
        frNoRet = new boolean[16];
        frWalks = new int[16];
        frSubN = new int[16];
        frRet = new int[16];
        subEntry = new int[4];
        subBits = new int[4];
        frSubEntry = new int[4];
        frSubBits = new int[4];
        keepLoc = new int[16];
        argT = new int[256];
        mark = new byte[256];
        loc = new int[16];
        stk = new int[16];
        frPc = new int[16];
        frBase = new int[16];
        frLocN = new int[16];
        frStkN = new int[16];
        frFlag = new boolean[16];
        fd = new int[256];
        for (int w = 0; w <= VerifyHierarchy.W_OBJECT_ARRAY; w++)
        {
            byte[] n = hier.wellKnown(w);
            intern(n, 0, n.length);
        }
        internPrimArray('Z');
        internPrimArray('C');
        internPrimArray('F');
        internPrimArray('D');
        internPrimArray('B');
        internPrimArray('S');
        internPrimArray('I');
        internPrimArray('J');
        int thisIdx = ClassReader.u2(cls, afterCp + 2);
        int superIdx = ClassReader.u2(cls, afterCp + 4);
        thisType = classType(thisIdx);
        superType = superIdx == 0 ? 0 : classType(superIdx);
        thisIsInterface = (ClassReader.u2(cls, afterCp) & ACC_INTERFACE) != 0;
    }

    private void internPrimArray(char c)
    {
        tmp[0] = (byte) '[';
        tmp[1] = (byte) c;
        intern(tmp, 0, 2);
    }

    /** Verify every method. {@link #OK}, or the first error with {@link #errMethod} and {@link #errPc} set. */
    public int verifyClass()
    {
        if (errCode != OK)
        {
            return errCode;                              // this_class or super_class is not a Class entry
        }
        infer = major < 50 || forceInfer;
        inferred = infer;
        clearAnswers();
        smFormat = false;
        if (checkClass() != OK)
        {
            return errCode;
        }
        if (verifyMethods() != OK && major == 50 && !infer && !smFormat && errCode != E_MISSING_CLASS)
        {
            // A version 50 class may have no usable StackMapTable: HotSpot fails over to inference for it,
            // though not from a table it cannot read (smFormat) nor from a class it could not load.
            infer = true;
            inferred = true;
            clearAnswers();                              // the two verifiers answer "assignable" differently
            verifyMethods();
        }
        return errCode;
    }

    private void clearAnswers()
    {
        for (int i = 0; i < asgFrom.length; i++)
        {
            asgFrom[i] = 0;
            asgTo[i] = 0;
            joinA[i] = 0;
            joinB[i] = 0;
        }
        for (int i = 0; i < protAns.length; i++)
        {
            protAns[i] = 0;                              // the two verifiers differ on a reference to this class
        }
    }

    // ----- the protected check and the final rules -----

    /** This class's superclasses, nearest first; the chain stops at one whose class cannot be found. */
    private void findSupers()
    {
        nSupers = 0;
        int t = superType;
        while (t > 0 && nSupers < 4096)
        {
            if (nSupers == supers.length)
            {
                int[] ns = new int[nSupers * 2];
                copyInts(supers, ns, nSupers);
                supers = ns;
            }
            supers[nSupers] = t;
            nSupers += 1;
            int k = t - T_OBJ;
            int n = hier.superName(pool, nmOff[k], nmLen[k], tmp);
            if (n < -1)
            {
                tmp = new byte[-n - 2 + 64];
                n = hier.superName(pool, nmOff[k], nmLen[k], tmp);
            }
            if (n <= 0)
            {
                return;
            }
            byte[] name = tmp;
            t = T_OBJ + intern(name, 0, n);
        }
    }

    private boolean samePackage(int a, int b)
    {
        int ao = nmOff[a - T_OBJ];
        int bo = nmOff[b - T_OBJ];
        int al = nmLen[a - T_OBJ];
        int bl = nmLen[b - T_OBJ];
        while (al > 0 && pool[ao + al - 1] != '/')
        {
            al -= 1;
        }
        while (bl > 0 && pool[bo + bl - 1] != '/')
        {
            bl -= 1;
        }
        if (al != bl)
        {
            return false;
        }
        for (int i = 0; i < al; i++)
        {
            if (pool[ao + i] != pool[bo + i])
            {
                return false;
            }
        }
        return true;
    }

    /** The access flags of the member this class declares with the name and descriptor Utf8s at these offsets
     *  of its own bytes, or -1. */
    private int ownMember(int nameOff, int descOff, boolean method)
    {
        int p = method ? ClassReader.methodsStart(cls, afterCp) : ClassReader.fieldsStart(cls, afterCp);
        int n = ClassReader.u2(cls, p);
        p += 2;
        for (int i = 0; i < n; i++)
        {
            int ni = ClassReader.u2(cls, p + 2);
            int di = ClassReader.u2(cls, p + 4);
            if (isUtf8(ni) && isUtf8(di) && ClassReader.utf8Eq(cls, cpOff[ni], cls, nameOff)
                    && ClassReader.utf8Eq(cls, cpOff[di], cls, descOff))
            {
                return ClassReader.u2(cls, p);
            }
            p = ClassReader.skipAttributes(cls, p + 6);
        }
        return -1;
    }

    /** What the class {@code t} declares for a name and descriptor of this class's own bytes: its access flags,
     *  or -1 for nothing (and for a class that cannot be found: loading it is where that is reported). */
    private int declared(int t, int nameOff, int descOff, boolean method)
    {
        if (t == thisType)
        {
            return ownMember(nameOff, descOff, method);
        }
        int k = t - T_OBJ;
        int f = hier.memberFlags(pool, nmOff[k], nmLen[k], cls, nameOff + 2, ClassReader.u2(cls, nameOff),
                cls, descOff + 2, ClassReader.u2(cls, descOff), method);
        return f < 0 ? -1 : f;
    }

    /**
     * True when the Fieldref or Methodref at {@code idx} names a protected member of one of this class's
     * superclasses in another package: the one case in which the object it is used on must be this class's
     * (JVMS 4.10.1.8). The member is looked for in the class the reference names and then up its superclasses,
     * as HotSpot looks. The type checker counts this class itself among "its superclasses" there and the old
     * verifier does not, so inference does not either.
     */
    private boolean protectedRef(int idx, int owner, int nameOff, int descOff, boolean method)
    {
        if (protAns[idx] != 0)
        {
            return protAns[idx] == 2;
        }
        if (nSupers < 0)
        {
            findSupers();
        }
        int at = owner == thisType && !infer ? 0 : -1;   // where in this, supers[0], supers[1].. the owner is
        for (int i = 0; at < 0 && i < nSupers; i++)
        {
            if (supers[i] == owner)
            {
                at = i + 1;
            }
        }
        boolean ans = false;
        while (at >= 0 && at <= nSupers)
        {
            int t = at == 0 ? thisType : supers[at - 1];
            int f = declared(t, nameOff, descOff, method);
            if (f >= 0)
            {
                ans = (f & ACC_PROTECTED) != 0 && !samePackage(t, thisType);
                break;
            }
            at += 1;
        }
        protAns[idx] = (byte) (ans ? 2 : 1);
        return ans;
    }

    /** The protected check on {@code obj}, the object a field is read from or written to or a method is called
     *  on. An array's {@code clone()} is exempt: arrays behave as if they declared it public. */
    private void checkProtected(int idx, int owner, int nameOff, int descOff, boolean method, int obj)
    {
        if (dry || errCode != OK || !protectedRef(idx, owner, nameOff, descOff, method))
        {
            return;
        }
        if (method && owner == T_OBJ + VerifyHierarchy.W_OBJECT && isArray(obj) && isClone(nameOff))
        {
            return;
        }
        if (!isAssignable(obj, thisType))
        {
            errA = obj;
            fail(E_PROTECTED);
        }
    }

    private boolean isClone(int nameOff)
    {
        return ClassReader.u2(cls, nameOff) == 5 && cls[nameOff + 2] == 'c' && cls[nameOff + 3] == 'l'
                && cls[nameOff + 4] == 'o' && cls[nameOff + 5] == 'n' && cls[nameOff + 6] == 'e';
    }

    /**
     * The class-level rules HotSpot's class parser applies whether or not it verifies, in its order: every
     * superinterface is an interface; the superclass is not one, is not final, permits this class if it is
     * sealed, and is public or in this class's package; each superinterface likewise permits this class and
     * is accessible; no method overrides a final method it could see. Private, static and {@code <init>}
     * methods override nothing; a final method that is private or static, or package-private in another
     * package, is not overridden. A class that cannot be found is skipped: loading it reports that.
     *
     * <p>Modules are not looked at: HotSpot also wants a sealed class and its subclass in one module, and a
     * superclass's package exported to this class's module.
     */
    public int checkClass()
    {
        if (errCode != OK)
        {
            return errCode;
        }
        errMethod = 0;
        boolean pub = (ClassReader.u2(cls, afterCp) & ACC_PUBLIC) != 0;
        int ifs = afterCp + 6;
        int nIfs = ClassReader.u2(cls, ifs);
        for (int i = 0; i < nIfs; i++)
        {
            int t = classType(ClassReader.u2(cls, ifs + 2 + 2 * i));
            if (errCode != OK)
            {
                return errCode;
            }
            int k = t - T_OBJ;
            int f = hier.classFlags(pool, nmOff[k], nmLen[k]);
            if (f >= 0 && (f & ACC_INTERFACE) == 0)
            {
                errA = t;
                return fail(E_NOT_INTERFACE);
            }
        }
        if (superType != 0)
        {
            int sk = superType - T_OBJ;
            int cf = hier.classFlags(pool, nmOff[sk], nmLen[sk]);
            if (cf >= 0)
            {
                errA = superType;
                if ((cf & ACC_INTERFACE) != 0)
                {
                    return fail(E_SUPER_INTERFACE);
                }
                if ((cf & ACC_FINAL) != 0)
                {
                    return fail(E_FINAL_CLASS);
                }
                if (!permitted(superType, pub))
                {
                    return fail(E_SEALED);
                }
                if ((cf & ACC_PUBLIC) == 0 && !samePackage(superType, thisType))
                {
                    return fail(E_SUPER_ACCESS);
                }
            }
        }
        for (int i = nIfs - 1; i >= 0; i--)
        {
            int t = classType(ClassReader.u2(cls, ifs + 2 + 2 * i));
            int k = t - T_OBJ;
            int f = hier.classFlags(pool, nmOff[k], nmLen[k]);
            if (f >= 0)
            {
                errA = t;
                if (!permitted(t, pub))
                {
                    return fail(E_SEALED);
                }
                if ((f & ACC_PUBLIC) == 0 && !samePackage(t, thisType))
                {
                    return fail(E_SUPER_ACCESS);
                }
            }
        }
        if (superType == 0)
        {
            return OK;
        }
        if (nSupers < 0)
        {
            findSupers();
        }
        // One superclass at a time: on the metal, asking about the class last asked about is the cheap question.
        for (int s = 0; s < nSupers; s++)
        {
            int p = ClassReader.methodsStart(cls, afterCp);
            int n = ClassReader.u2(cls, p);
            p += 2;
            for (int i = 0; i < n; i++)
            {
                int access = ClassReader.u2(cls, p);
                int ni = ClassReader.u2(cls, p + 2);
                int di = ClassReader.u2(cls, p + 4);
                if ((access & (ACC_PRIVATE | ACC_STATIC)) == 0 && isUtf8(ni) && isUtf8(di)
                        && !ClassReader.utf8IsAscii(cls, cpOff[ni], nameInit))
                {
                    int f = declared(supers[s], cpOff[ni], cpOff[di], true);
                    if (f >= 0 && (f & ACC_FINAL) != 0 && (f & (ACC_PRIVATE | ACC_STATIC)) == 0
                            && ((f & (ACC_PUBLIC | ACC_PROTECTED)) != 0 || samePackage(supers[s], thisType)))
                    {
                        errA = supers[s];
                        errMethod = p;
                        return fail(E_FINAL_METHOD);
                    }
                }
                p = ClassReader.skipAttributes(cls, p + 6);
            }
        }
        return OK;
    }

    /** False when the sealed class or interface {@code t} does not permit this class: it does not list it, or
     *  this class is not public and is in another package. */
    private boolean permitted(int t, boolean pub)
    {
        int k = t - T_OBJ;
        int tk = thisType - T_OBJ;
        int r = hier.permits(pool, nmOff[k], nmLen[k], pool, nmOff[tk], nmLen[tk]);
        if (r <= 0)
        {
            return true;                                 // not sealed
        }
        return r == 1 && (pub || samePackage(t, thisType));
    }

    private int verifyMethods()
    {
        int p = ClassReader.methodsStart(cls, afterCp);
        int n = ClassReader.u2(cls, p);
        p += 2;
        for (int i = 0; i < n; i++)
        {
            if (verifyMethod(p) != OK)
            {
                errMethod = p;
                return errCode;
            }
            p = ClassReader.skipAttributes(cls, p + 6);
        }
        return OK;
    }

    /** Verify the method whose {@code method_info} is at {@code m}. */
    public int verifyMethod(int m)
    {
        errCode = OK;
        errPc = -1;
        errA = 0;
        errB = 0;
        int access = ClassReader.u2(cls, m);
        int nameIdx = ClassReader.u2(cls, m + 2);
        int descIdx = ClassReader.u2(cls, m + 4);
        if (!isUtf8(nameIdx) || !isUtf8(descIdx))
        {
            return fail(E_CP_INDEX);
        }
        int codeBody = attrBody(m + 6, nameCode);
        if (errCode != OK)
        {
            return errCode;
        }
        if ((access & (ACC_NATIVE | ACC_ABSTRACT)) != 0)
        {
            return codeBody >= 0 ? fail(E_CODE_ON_ABSTRACT) : OK;
        }
        if (codeBody < 0)
        {
            return fail(E_NO_CODE);
        }
        statMethods += 1;
        if (codeBody + 8 > cls.length)
        {
            return fail(E_CODE_LEN);
        }
        maxStack = ClassReader.u2(cls, codeBody);
        maxLocals = ClassReader.u2(cls, codeBody + 2);
        codeLen = ClassReader.u4(cls, codeBody + 4);
        code0 = codeBody + 8;
        if (codeLen <= 0 || codeLen > 65535 || code0 + codeLen + 2 > cls.length)
        {
            return fail(E_CODE_LEN);
        }
        exOff = code0 + codeLen;
        exCount = ClassReader.u2(cls, exOff);
        exOff += 2;
        int attrs = exOff + 8 * exCount;
        if (attrs + 2 > cls.length)
        {
            return fail(E_CODE_LEN);
        }
        // The Code attribute's own attributes must end exactly where the Code attribute says it ends.
        int codeEnd = codeBody + ClassReader.u4(cls, codeBody - 4);
        int ap = attrs + 2;
        for (int i = ClassReader.u2(cls, attrs); i > 0; i--)
        {
            if (ap + 6 > codeEnd || ap + 6 > cls.length || !isUtf8(ClassReader.u2(cls, ap)))
            {
                return fail(E_CODE_LEN);
            }
            int alen = ClassReader.u4(cls, ap + 2);
            if (alen < 0 || alen > codeEnd - ap - 6)
            {
                return fail(E_CODE_LEN);
            }
            ap += 6 + alen;
        }
        if (ap != codeEnd)
        {
            return fail(E_CODE_LEN);
        }
        isInit = ClassReader.utf8IsAscii(cls, cpOff[nameIdx], nameInit);
        if (loc.length < maxLocals)
        {
            loc = new int[maxLocals];
        }
        if (stk.length < maxStack)
        {
            stk = new int[maxStack];
        }
        if (mark.length < codeLen)
        {
            mark = new byte[codeLen];
        }
        if (!markInstructions())
        {
            return errCode;
        }
        if (!seedEntry(cpOff[descIdx], (access & ACC_STATIC) != 0))
        {
            return errCode;
        }
        if (infer)
        {
            statInferred += 1;
            if (!findLeaders() || !checkHandlers())
            {
                return errCode;
            }
            seedEntry(cpOff[descIdx], (access & ACC_STATIC) != 0);   // the dry pass wrote locals
            runInfer();
            if (errCode == OK && nJsr != 0 && refuseSubroutines)
            {
                errPc = 0;
                fail(E_JSR);
            }
            return errCode;
        }
        int smBody = attrBody(attrs, nameStackMap);
        if (errCode != OK)
        {
            return errCode;
        }
        if (!decodeFrames(smBody))
        {
            return errCode;
        }
        if (!checkHandlers())
        {
            return errCode;
        }
        // decodeFrames walked the declared locals forward from the entry frame in loc: seed it again.
        seedEntry(cpOff[descIdx], (access & ACC_STATIC) != 0);
        run();
        return errCode;
    }

    // ----- errors -----

    private int fail(int code)
    {
        if (dry && (code == E_STACK_OVERFLOW || code == E_STACK_UNDERFLOW || code == E_BAD_TYPE
                || code == E_FRAME_MISMATCH || code == E_RETURN || code == E_INIT || code == E_UNINIT_RETURN))
        {
            return errCode;                              // what only a reached instruction can get wrong
        }
        if (errCode == OK)
        {
            errCode = code;
        }
        return errCode;
    }

    private int failType(int found, int wanted)
    {
        if (errCode == OK && !dry)
        {
            errCode = E_BAD_TYPE;
            errA = found;
            errB = wanted;
        }
        return errCode;
    }

    // ----- the constant pool -----

    private boolean isUtf8(int idx)
    {
        return idx > 0 && idx < cpCount && cpTag[idx] == ClassReader.TAG_UTF8;
    }

    private boolean hasTag(int idx, int tag)
    {
        return idx > 0 && idx < cpCount && cpTag[idx] == tag;
    }

    /** Body offset of the attribute named {@code name} in the table whose count is at {@code countPos}, or -1. */
    private int attrBody(int countPos, byte[] name)
    {
        if (countPos + 2 > cls.length)
        {
            fail(E_CODE_LEN);
            return -1;
        }
        int n = ClassReader.u2(cls, countPos);
        int p = countPos + 2;
        for (int i = 0; i < n; i++)
        {
            if (p + 6 > cls.length)
            {
                fail(E_CODE_LEN);
                return -1;
            }
            int nameIdx = ClassReader.u2(cls, p);
            int len = ClassReader.u4(cls, p + 2);
            if (!isUtf8(nameIdx) || len < 0 || p + 6 + len > cls.length)
            {
                fail(E_CP_INDEX);
                return -1;
            }
            if (ClassReader.utf8IsAscii(cls, cpOff[nameIdx], name))
            {
                return p + 6;
            }
            p += 6 + len;
        }
        return -1;
    }

    /** The type named by the Class entry at {@code idx}; fails with {@link #E_CP_INDEX} when it is not one. */
    private int classType(int idx)
    {
        if (!hasTag(idx, ClassReader.TAG_CLASS))
        {
            fail(E_CP_INDEX);
            return T_TOP;
        }
        int t = cpType[idx];
        if (t != 0)
        {
            return t;
        }
        int nameIdx = ClassReader.u2(cls, cpOff[idx]);
        if (!isUtf8(nameIdx))
        {
            fail(E_CP_INDEX);
            return T_TOP;
        }
        int off = cpOff[nameIdx];
        int len = ClassReader.u2(cls, off);
        if (len == 0)
        {
            fail(E_CP_INDEX);
            return T_TOP;
        }
        t = T_OBJ + intern(cls, off + 2, len);
        cpType[idx] = t;
        return t;
    }

    /** Offset of the NameAndType's name Utf8 for the ref, Dynamic or InvokeDynamic entry at {@code idx}, or -1.
     *  The descriptor's is left in {@link #descType}. */
    private int natName(int idx)
    {
        int nat = ClassReader.u2(cls, cpOff[idx] + 2);
        if (!hasTag(nat, 12))
        {
            fail(E_CP_INDEX);
            return -1;
        }
        int nameIdx = ClassReader.u2(cls, cpOff[nat]);
        int descIdx = ClassReader.u2(cls, cpOff[nat] + 2);
        if (!isUtf8(nameIdx) || !isUtf8(descIdx))
        {
            fail(E_CP_INDEX);
            return -1;
        }
        descType = cpOff[descIdx];
        return cpOff[nameIdx];
    }

    // ----- type names -----

    private int intern(byte[] b, int off, int len)
    {
        int h = 0;
        for (int i = 0; i < len; i++)
        {
            h = h * 31 + b[off + i];
        }
        int mask = nmTab.length - 1;
        int slot = h & mask;
        while (nmTab[slot] != 0)
        {
            int k = nmTab[slot] - 1;
            if (nmHash[k] == h && nmLen[k] == len && sameBytes(b, off, nmOff[k], len))
            {
                return k;
            }
            slot = (slot + 1) & mask;
        }
        if (poolUsed + len > pool.length)
        {
            byte[] np = new byte[(poolUsed + len) * 2];
            copyBytes(pool, 0, np, 0, poolUsed);
            pool = np;
        }
        if (nmCount == nmOff.length)
        {
            growNames();
            mask = nmTab.length - 1;
            slot = h & mask;
            while (nmTab[slot] != 0)
            {
                slot = (slot + 1) & mask;
            }
        }
        for (int i = 0; i < len; i++)
        {
            pool[poolUsed + i] = b[off + i];
        }
        int k = nmCount;
        nmOff[k] = poolUsed;
        nmLen[k] = len;
        nmHash[k] = h;
        poolUsed += len;
        nmCount += 1;
        nmTab[slot] = k + 1;
        return k;
    }

    // Plain loops, not System.arraycopy: this runs inside the loader on the metal, which calls no library code.
    private static void copyBytes(byte[] src, int srcOff, byte[] dst, int dstOff, int n)
    {
        for (int i = 0; i < n; i++)
        {
            dst[dstOff + i] = src[srcOff + i];
        }
    }

    private static void copyInts(int[] src, int[] dst, int n)
    {
        for (int i = 0; i < n; i++)
        {
            dst[i] = src[i];
        }
    }

    private boolean sameBytes(byte[] b, int off, int poolOff, int len)
    {
        for (int i = 0; i < len; i++)
        {
            if (b[off + i] != pool[poolOff + i])
            {
                return false;
            }
        }
        return true;
    }

    private void growNames()
    {
        int n = nmOff.length * 2;
        int[] no = new int[n];
        int[] nl = new int[n];
        int[] nh = new int[n];
        copyInts(nmOff, no, nmCount);
        copyInts(nmLen, nl, nmCount);
        copyInts(nmHash, nh, nmCount);
        nmOff = no;
        nmLen = nl;
        nmHash = nh;
        nmTab = new int[n * 4];
        int mask = nmTab.length - 1;
        for (int k = 0; k < nmCount; k++)
        {
            int slot = nmHash[k] & mask;
            while (nmTab[slot] != 0)
            {
                slot = (slot + 1) & mask;
            }
            nmTab[slot] = k + 1;
        }
    }

    private boolean isArray(int t)
    {
        return t >= T_OBJ && pool[nmOff[t - T_OBJ]] == '[';
    }

    /** The element type of an array type; {@link #T_TOP} when its elements are primitive. */
    private int componentOf(int t)
    {
        int k = t - T_OBJ;
        int off = nmOff[k];
        int len = nmLen[k];
        byte c = pool[off + 1];
        if (c == '[')
        {
            return T_OBJ + internPool(off + 1, len - 1);
        }
        if (c == 'L')
        {
            return T_OBJ + internPool(off + 2, len - 3);
        }
        return T_TOP;
    }

    /** Intern a range of the pool itself: copied out first, since interning can replace the pool. */
    private int internPool(int off, int len)
    {
        if (tmp.length < len + 3)
        {
            tmp = new byte[(len + 3) * 2];
        }
        copyBytes(pool, off, tmp, 0, len);
        return intern(tmp, 0, len);
    }

    /** The type "array of {@code t}"; fails when that would have more than 255 dimensions. */
    private int arrayOf(int t)
    {
        int k = t - T_OBJ;
        int off = nmOff[k];
        int len = nmLen[k];
        if (tmp.length < len + 3)
        {
            tmp = new byte[(len + 3) * 2];
        }
        tmp[0] = (byte) '[';
        if (pool[off] == '[')
        {
            int dims = 0;
            while (dims < len && pool[off + dims] == '[')
            {
                dims += 1;
            }
            if (dims >= 255)
            {
                fail(E_NEWARRAY);
                return T_TOP;
            }
            copyBytes(pool, off, tmp, 1, len);
            return T_OBJ + intern(tmp, 0, len + 1);
        }
        tmp[1] = (byte) 'L';
        copyBytes(pool, off, tmp, 2, len);
        tmp[len + 2] = (byte) ';';
        return T_OBJ + intern(tmp, 0, len + 3);
    }

    // ----- descriptors -----

    /** Parse one field type at {@code p} (ending before {@code end}) into {@link #descType}; the offset past
     *  it, or -1. */
    private int descNext(int p, int end)
    {
        if (p >= end)
        {
            fail(E_DESCRIPTOR);
            return -1;
        }
        int c = cls[p];
        if (c == 'I' || c == 'Z' || c == 'B' || c == 'C' || c == 'S')
        {
            descType = T_INT;
            return p + 1;
        }
        if (c == 'J')
        {
            descType = T_LONG;
            return p + 1;
        }
        if (c == 'F')
        {
            descType = T_FLOAT;
            return p + 1;
        }
        if (c == 'D')
        {
            descType = T_DOUBLE;
            return p + 1;
        }
        if (c == 'L')
        {
            int q = p + 1;
            while (q < end && cls[q] != ';')
            {
                q += 1;
            }
            if (q >= end || q == p + 1)
            {
                fail(E_DESCRIPTOR);
                return -1;
            }
            descType = T_OBJ + intern(cls, p + 1, q - p - 1);
            return q + 1;
        }
        if (c == '[')
        {
            int q = p;
            while (q < end && cls[q] == '[')
            {
                q += 1;
            }
            if (q >= end || q - p > 255)
            {
                fail(E_DESCRIPTOR);
                return -1;
            }
            int b = cls[q];
            if (b == 'L')
            {
                int s = q + 1;
                while (q < end && cls[q] != ';')
                {
                    q += 1;
                }
                if (q >= end || q == s)
                {
                    fail(E_DESCRIPTOR);
                    return -1;
                }
            }
            else if (b != 'I' && b != 'Z' && b != 'B' && b != 'C' && b != 'S' && b != 'J' && b != 'F' && b != 'D')
            {
                fail(E_DESCRIPTOR);
                return -1;
            }
            descType = T_OBJ + intern(cls, p, q + 1 - p);
            return q + 1;
        }
        fail(E_DESCRIPTOR);
        return -1;
    }

    /** The type of the field descriptor whose Utf8 is at {@code descOff}. */
    private int fieldDesc(int descOff)
    {
        int p = descOff + 2;
        int end = p + ClassReader.u2(cls, descOff);
        if (descNext(p, end) != end)
        {
            fail(E_DESCRIPTOR);
            return T_TOP;
        }
        return descType;
    }

    /** Parse the method descriptor at {@code descOff}: parameters into {@link #argT}/{@link #argN}, the return
     *  type the result. */
    private int methodDesc(int descOff)
    {
        int p = descOff + 2;
        int end = p + ClassReader.u2(cls, descOff);
        argN = 0;
        if (p >= end || cls[p] != '(')
        {
            fail(E_DESCRIPTOR);
            return T_TOP;
        }
        p += 1;
        while (p < end && cls[p] != ')')
        {
            p = descNext(p, end);
            if (p < 0)
            {
                return T_TOP;
            }
            if (argN == 255)
            {
                fail(E_DESCRIPTOR);
                return T_TOP;
            }
            argT[argN] = descType;
            argN += 1;
        }
        if (p >= end)
        {
            fail(E_DESCRIPTOR);
            return T_TOP;
        }
        p += 1;
        if (p + 1 == end && cls[p] == 'V')
        {
            return T_VOID;
        }
        if (descNext(p, end) != end)
        {
            fail(E_DESCRIPTOR);
            return T_TOP;
        }
        return descType;
    }

    // ----- assignability (JVMS 4.10.1.2) -----

    private boolean isAssignable(int from, int to)
    {
        if (from == to || to == T_TOP || dry)
        {
            return true;
        }
        if (to < T_OBJ)
        {
            return false;                                // a primitive, null or an uninitialized type: itself only
        }
        if (from == T_NULL)
        {
            return true;
        }
        if (from < T_OBJ)
        {
            return false;
        }
        if (to == T_OBJ + N_OBJECT)
        {
            return true;
        }
        int slot = (from * 31 + to) & 63;
        if (asgFrom[slot] == from && asgTo[slot] == to)
        {
            return asgAns[slot] != 0;
        }
        boolean ans = infer ? merge(from, to, true) == to : objectAssignable(from, to);
        if (errCode == OK)
        {
            asgFrom[slot] = from;
            asgTo[slot] = to;
            asgAns[slot] = (byte) (ans ? 1 : 0);
        }
        return ans;
    }

    private boolean objectAssignable(int from, int to)
    {
        boolean fromArray = isArray(from);
        if (isArray(to))
        {
            if (!fromArray)
            {
                return false;
            }
            int fc = componentOf(from);
            int tc = componentOf(to);
            if (fc == T_TOP || tc == T_TOP)
            {
                return false;                            // a primitive array is assignable to itself only
            }
            return isAssignable(fc, tc);
        }
        if (fromArray)
        {
            return to == T_OBJ + N_CLONEABLE || to == T_OBJ + N_SERIALIZABLE;
        }
        int iface = isInterfaceType(to);
        if (iface < 0)
        {
            errA = to;
            fail(E_MISSING_CLASS);
            return false;
        }
        if (iface == 1)
        {
            return true;                                 // an interface is checked like Object; invokeinterface
        }                                                // and checkcast test the object at run time
        int sub = from;
        if (sub == thisType)
        {
            if (superType == 0)
            {
                return false;
            }
            sub = superType;
            if (sub == to)
            {
                return true;
            }
        }
        int fk = sub - T_OBJ;
        int tk = to - T_OBJ;
        int r = hier.isSubclass(pool, nmOff[fk], nmLen[fk], pool, nmOff[tk], nmLen[tk]);
        if (r < 0)
        {
            errA = from;
            fail(E_MISSING_CLASS);
            return false;
        }
        return r == 1;
    }

    private int isInterfaceType(int t)
    {
        if (t == thisType)
        {
            return thisIsInterface ? 1 : 0;
        }
        int k = t - T_OBJ;
        return hier.isInterface(pool, nmOff[k], nmLen[k]);
    }

    private static boolean isRetAddr(int t)
    {
        return t <= T_RET;
    }

    private static boolean isReference(int t)
    {
        return t >= T_OBJ || (t < 0 && t > T_RET) || t == T_NULL || t == T_UNINIT_THIS;
    }

    // ----- instruction boundaries -----

    private int s2(int pc)
    {
        return (short) ClassReader.u2(cls, code0 + pc);
    }

    private int s4(int pc)
    {
        return ClassReader.u4(cls, code0 + pc);
    }

    private int op(int pc)
    {
        return cls[code0 + pc] & 0xFF;
    }

    /** Length of the instruction at {@code pc}, or -1 with an error set. */
    private int insnLen(int pc)
    {
        int o = op(pc);
        int len;
        if (o == 170 || o == 171)
        {
            int p = (pc + 4) & ~3;
            if (p + 8 > codeLen)
            {
                fail(E_TRUNCATED);
                return -1;
            }
            long n;
            if (o == 170)
            {
                if (p + 12 > codeLen)
                {
                    fail(E_TRUNCATED);
                    return -1;
                }
                long low = s4(p + 4);
                long high = s4(p + 8);
                if (low > high)
                {
                    fail(E_SWITCH);
                    return -1;
                }
                n = high - low + 1;
                p += 12;
            }
            else
            {
                n = s4(p + 4);
                if (n < 0)
                {
                    fail(E_SWITCH);
                    return -1;
                }
                n *= 2;
                p += 8;
            }
            if (n > 65536 || p + n * 4 > codeLen)
            {
                fail(E_TRUNCATED);
                return -1;
            }
            return p + (int) n * 4 - pc;
        }
        if (o == 196)
        {
            if (pc + 1 >= codeLen)
            {
                fail(E_TRUNCATED);
                return -1;
            }
            int w = op(pc + 1);
            if (w == 132)
            {
                len = 6;
            }
            else if ((w >= 21 && w <= 25) || (w >= 54 && w <= 58))
            {
                len = 4;
            }
            else if (w == 169 && infer)
            {
                len = 4;
            }
            else
            {
                fail(w == 169 ? E_JSR : E_BAD_OPCODE);
                return -1;
            }
        }
        else if (o == 168 || o == 169 || o == 201)
        {
            if (!infer)
            {
                fail(E_JSR);                             // the type checker has no subroutines (JVMS 4.10.1)
                return -1;
            }
            len = o == 168 ? 3 : (o == 169 ? 2 : 5);
        }
        else if (o > 201)
        {
            fail(E_BAD_OPCODE);
            return -1;
        }
        else if (o == 16 || o == 18 || (o >= 21 && o <= 25) || (o >= 54 && o <= 58) || o == 188)
        {
            len = 2;
        }
        else if (o == 17 || o == 19 || o == 20 || o == 132 || (o >= 153 && o <= 167) || (o >= 178 && o <= 184)
                || o == 187 || o == 189 || o == 192 || o == 193 || o == 198 || o == 199)
        {
            len = 3;
        }
        else if (o == 197)
        {
            len = 4;
        }
        else if (o == 185 || o == 186 || o == 200)
        {
            len = 5;
        }
        else
        {
            len = 1;
        }
        if (pc + len > codeLen)
        {
            fail(E_TRUNCATED);
            return -1;
        }
        return len;
    }

    private boolean markInstructions()
    {
        for (int i = 0; i < codeLen; i++)
        {
            mark[i] = 0;
        }
        int pc = 0;
        while (pc < codeLen)
        {
            int len = insnLen(pc);
            if (len < 0)
            {
                errPc = pc;
                return false;
            }
            mark[pc] = op(pc) == 187 ? MARK_NEW : MARK_INSN;
            pc += len;
        }
        return true;
    }

    // ----- the entry frame -----

    private boolean seedEntry(int descOff, boolean isStatic)
    {
        retType = methodDesc(descOff);
        if (errCode != OK)
        {
            return false;
        }
        for (int i = 0; i < maxLocals; i++)
        {
            loc[i] = T_TOP;
        }
        int n = 0;
        thisUninit = false;
        if (!isStatic)
        {
            if (maxLocals < 1)
            {
                fail(E_ARGS_LOCALS);
                return false;
            }
            if (isInit && thisType != T_OBJ + N_OBJECT)
            {
                loc[0] = T_UNINIT_THIS;
                thisUninit = true;
            }
            else
            {
                loc[0] = thisType;
            }
            n = 1;
        }
        for (int a = 0; a < argN; a++)
        {
            int t = argT[a];
            int size = t == T_LONG || t == T_DOUBLE ? 2 : 1;
            if (n + size > maxLocals)
            {
                fail(E_ARGS_LOCALS);
                return false;
            }
            loc[n] = t;
            if (size == 2)
            {
                loc[n + 1] = t == T_LONG ? T_LONG2 : T_DOUBLE2;
            }
            n += size;
        }
        sp = 0;
        entryLocals = n;
        if (isInit && retType != T_VOID)
        {
            fail(E_DESCRIPTOR);
            return false;
        }
        return true;
    }

    private int entryLocals;

    // ----- the StackMapTable (JVMS 4.7.4) -----

    private int smP;
    private int smEnd;

    /** True when the type checker stopped at a StackMapTable that cannot be read at all (a truncated or
     *  over-long table, an unknown frame or type tag, a class index that is not a class). HotSpot raises that as
     *  a {@code ClassFormatError} on the spot and does not fail over to inference; every other fault in a table
     *  it records and fails over from. The decoder below keeps HotSpot's order of checks so the two agree on
     *  which fault comes first (measured against HotSpot 26 by mutation). */
    private boolean smFormat;
    /** A recorded fault in the frame being read: reading goes on to the end of the current list of types,
     *  where a format fault can still pre-empt it. */
    private boolean smSoft;

    private void failFormat()
    {
        if (errCode == OK)
        {
            smFormat = true;
        }
        fail(E_BAD_FRAME);
    }

    /** End of a list of types: stop here on a recorded fault. */
    private boolean smStop()
    {
        if (errCode == OK && smSoft)
        {
            fail(E_BAD_FRAME);
        }
        return errCode != OK;
    }

    private int smU1()
    {
        if (smP + 1 > smEnd)
        {
            failFormat();
            return 0;
        }
        int v = cls[smP] & 0xFF;
        smP += 1;
        return v;
    }

    private int smU2()
    {
        if (smP + 2 > smEnd)
        {
            failFormat();
            return 0;
        }
        int v = ClassReader.u2(cls, smP);
        smP += 2;
        return v;
    }

    /** Read one verification_type_info. */
    private int smType()
    {
        int tag = smU1();
        if (tag <= 6)
        {
            // Top Integer Float Double Long Null UninitializedThis
            if (tag == 3)
            {
                return T_DOUBLE;
            }
            if (tag == 4)
            {
                return T_LONG;
            }
            if (tag == 5)
            {
                return T_NULL;
            }
            if (tag == 6)
            {
                return T_UNINIT_THIS;
            }
            return tag;                                  // 0 top, 1 int, 2 float: the same numbers
        }
        if (tag == 7)
        {
            int t = classType(smU2());
            if (errCode != OK)
            {
                smFormat = true;
            }
            return t;
        }
        if (tag == 8)
        {
            int at = smU2();
            if (errCode != OK)
            {
                return T_TOP;
            }
            if (at >= codeLen || mark[at] != MARK_NEW)
            {
                smSoft = true;
                return T_TOP;
            }
            return -(at + 1);
        }
        failFormat();
        return T_TOP;
    }

    /** Append {@code count} declared locals to the working locals in {@link #loc}; the new slot count, or -1. */
    private int smLocals(int n, int count)
    {
        for (int i = 0; i < count; i++)
        {
            int t = smType();
            if (errCode != OK)
            {
                return -1;
            }
            int size = t == T_LONG || t == T_DOUBLE ? 2 : 1;
            if (n + size > maxLocals)
            {
                smSoft = true;                           // too many: found when the whole list has been read
            }
            else
            {
                loc[n] = t;
                if (size == 2)
                {
                    loc[n + 1] = t == T_LONG ? T_LONG2 : T_DOUBLE2;
                }
            }
            n += size;
        }
        return smStop() ? -1 : n;
    }

    /** Read {@code count} declared stack items into {@link #stk}; the slot count, or -1. */
    private int smStack(int count)
    {
        int n = 0;
        for (int i = 0; i < count; i++)
        {
            int t = smType();
            if (errCode != OK)
            {
                return -1;
            }
            int size = t == T_LONG || t == T_DOUBLE ? 2 : 1;
            if (n + size > maxStack)
            {
                smSoft = true;
            }
            else
            {
                stk[n] = t;
                if (size == 2)
                {
                    stk[n + 1] = t == T_LONG ? T_LONG2 : T_DOUBLE2;
                }
            }
            n += size;
        }
        return smStop() ? -1 : n;
    }

    /** Decode every declared frame into {@link #fd}. The working locals start as the entry frame's. */
    private boolean decodeFrames(int smBody)
    {
        nFrames = 0;
        fdUsed = 0;
        if (smBody < 0)
        {
            return true;
        }
        smP = smBody;
        smEnd = smBody + ClassReader.u4(cls, smBody - 4);
        int count = smU2();
        if (errCode != OK)
        {
            return false;
        }
        if (count == 0)
        {
            return true;                                 // HotSpot reads nothing more of a table declaring none
        }
        if (frPc.length < count)
        {
            frPc = new int[count];
            frBase = new int[count];
            frLocN = new int[count];
            frStkN = new int[count];
            frFlag = new boolean[count];
        }
        int locN = entryLocals;
        int pc = -1;
        smSoft = false;
        // Frames are read until the attribute ends, as HotSpot reads them; the declared count is checked
        // against what was there.
        for (int f = 0; smP != smEnd; f++)
        {
            if (f >= count)
            {
                failFormat();
                return false;
            }
            int type = smU1();
            int stkN = 0;
            int delta;
            if (type < 64)
            {
                delta = type;
            }
            else if (type < 128)
            {
                delta = type - 64;
                stkN = smStack(1);
            }
            else if (type < 247)
            {
                failFormat();
                return false;
            }
            else if (type == 247)
            {
                delta = smU2();
                stkN = smStack(1);
            }
            else if (type <= 250)
            {
                delta = smU2();
                for (int k = 251 - type; k > 0; k--)
                {
                    if (locN <= 0)
                    {
                        fail(E_BAD_FRAME);               // more locals chopped than there are
                        return false;
                    }
                    int top = loc[locN - 1];
                    locN -= top == T_LONG2 || top == T_DOUBLE2 ? 2 : 1;
                }
            }
            else if (type == 251)
            {
                delta = smU2();
            }
            else if (type <= 254)
            {
                delta = smU2();
                locN = smLocals(locN, type - 251);
            }
            else
            {
                delta = smU2();
                locN = smLocals(0, smU2());
                if (errCode == OK)
                {
                    stkN = smStack(smU2());
                }
            }
            if (errCode != OK)
            {
                return false;
            }
            pc += delta + 1;
            if (pc >= codeLen || mark[pc] == 0)
            {
                errPc = pc;
                fail(E_FRAME_ORDER);
                return false;
            }
            if (fdUsed + locN + stkN > fd.length)
            {
                int[] nf = new int[(fdUsed + locN + stkN) * 2];
                copyInts(fd, nf, fdUsed);
                fd = nf;
            }
            boolean flag = false;
            for (int i = 0; i < locN; i++)
            {
                fd[fdUsed + i] = loc[i];
                if (loc[i] == T_UNINIT_THIS)
                {
                    flag = true;
                }
            }
            for (int i = 0; i < stkN; i++)
            {
                fd[fdUsed + locN + i] = stk[i];
                if (stk[i] == T_UNINIT_THIS)
                {
                    flag = true;
                }
            }
            frPc[f] = pc;
            frBase[f] = fdUsed;
            frLocN[f] = locN;
            frStkN[f] = stkN;
            frFlag[f] = flag;
            fdUsed += locN + stkN;
            nFrames = f + 1;
        }
        if (nFrames != count)
        {
            failFormat();
            return false;
        }
        return true;
    }

    /** Index of the frame declared at {@code pc}, or -1. */
    private int frameAt(int pc)
    {
        int lo = 0;
        int hi = nFrames - 1;
        while (lo <= hi)
        {
            int mid = (lo + hi) >>> 1;
            int v = frPc[mid];
            if (v == pc)
            {
                return mid;
            }
            if (v < pc)
            {
                lo = mid + 1;
            }
            else
            {
                hi = mid - 1;
            }
        }
        return -1;
    }

    private boolean localsAssignable(int f)
    {
        if (thisUninit && !frFlag[f])
        {
            return false;
        }
        int base = frBase[f];
        int n = frLocN[f];
        for (int i = 0; i < n; i++)
        {
            if (!isAssignable(loc[i], fd[base + i]))
            {
                return false;
            }
        }
        return true;
    }

    /** The current frame must be assignable to frame {@code f}. */
    private void checkFrame(int f)
    {
        if (sp != frStkN[f] || !localsAssignable(f))
        {
            fail(E_FRAME_MISMATCH);
            return;
        }
        int base = frBase[f] + frLocN[f];
        for (int i = 0; i < sp; i++)
        {
            if (!isAssignable(stk[i], fd[base + i]))
            {
                fail(E_FRAME_MISMATCH);
                return;
            }
        }
    }

    private void loadFrame(int f)
    {
        int base = frBase[f];
        int n = frLocN[f];
        for (int i = 0; i < maxLocals; i++)
        {
            loc[i] = i < n ? fd[base + i] : T_TOP;
        }
        sp = frStkN[f];
        for (int i = 0; i < sp; i++)
        {
            stk[i] = fd[base + n + i];
        }
        thisUninit = frFlag[f];
        noReturn = infer && frNoRet[f];
        if (nJsr != 0)
        {
            subN = frSubN[f];
            for (int i = 0; i < subN; i++)
            {
                subEntry[i] = frSubEntry[f * nJsr + i];
                for (int w = 0; w < subWords; w++)
                {
                    subBits[i * subWords + w] = frSubBits[(f * nJsr + i) * subWords + w];
                }
            }
        }
    }

    private void branch(int target)
    {
        if (errCode != OK)
        {
            return;
        }
        if (target < 0 || target >= codeLen)
        {
            fail(E_BRANCH_TARGET);
            return;
        }
        if (dry)
        {
            setLeader(target);
            return;
        }
        int f = frameAt(target);
        if (f < 0)
        {
            fail(E_BRANCH_TARGET);
            return;
        }
        if (infer)
        {
            mergeInto(f, 0);
            return;
        }
        checkFrame(f);
    }

    // ----- inference (JVMS 4.10.2) -----

    private void setLeader(int pc)
    {
        if (pc < 0 || pc >= codeLen || mark[pc] == 0)
        {
            fail(E_BRANCH_TARGET);
            return;
        }
        mark[pc] |= MARK_LEADER;
    }

    /**
     * Mark every place a frame must be kept (the entry, each branch and switch target, each handler) and lay
     * the frames out, all unset. This steps every instruction once with {@link #dry} set, reached or not, so
     * what an instruction can get wrong whatever the frame -- a branch target, a constant-pool entry of the
     * wrong kind, a local past max_locals -- is refused in code no path reaches too, as HotSpot's old verifier
     * refuses it.
     */
    private boolean findLeaders()
    {
        mark[0] |= MARK_LEADER;
        int pc = 0;
        sp = 0;
        nJsr = 0;
        subN = 0;
        dry = true;
        while (pc < codeLen)
        {
            step(pc);
            if (errCode != OK)
            {
                dry = false;
                errPc = pc;
                return false;
            }
            pc += insnLen(pc);
        }
        dry = false;
        for (int k = 0; k < exCount; k++)
        {
            int handler = ClassReader.u2(cls, exOff + k * 8 + 4);
            if (handler < codeLen && mark[handler] != 0)
            {
                mark[handler] |= MARK_LEADER;            // a bad handler is refused by checkHandlers
            }
        }
        int n = 0;
        for (int i = 0; i < codeLen; i++)
        {
            if ((mark[i] & MARK_LEADER) != 0)
            {
                n += 1;
            }
        }
        int width = maxLocals + maxStack;
        subWords = (maxLocals + 31) >> 5;
        if ((long) n * width + (long) n * nJsr * (subWords + 1) > MAX_INFER_SLOTS)
        {
            errPc = 0;
            fail(E_TOO_LARGE);
            return false;
        }
        if (frPc.length < n)
        {
            frPc = new int[n];
            frBase = new int[n];
            frLocN = new int[n];
            frStkN = new int[n];
            frFlag = new boolean[n];
        }
        if (frSet.length < n)
        {
            frSet = new boolean[n];
            frDirty = new boolean[n];
            frNoRet = new boolean[n];
            frWalks = new int[n];
            frSubN = new int[n];
            frRet = new int[n];
        }
        if (nJsr != 0)
        {
            if (subEntry.length < nJsr + 1)
            {
                subEntry = new int[nJsr + 1];
            }
            if (subBits.length < (nJsr + 1) * subWords)
            {
                subBits = new int[(nJsr + 1) * subWords];
            }
            if (frSubEntry.length < n * nJsr)
            {
                frSubEntry = new int[n * nJsr];
            }
            if (frSubBits.length < n * nJsr * subWords)
            {
                frSubBits = new int[n * nJsr * subWords];
            }
            if (keepLoc.length < maxLocals)
            {
                keepLoc = new int[maxLocals];
            }
        }
        if (fd.length < n * width)
        {
            fd = new int[n * width];
        }
        nFrames = n;
        int f = 0;
        for (int i = 0; i < codeLen; i++)
        {
            if ((mark[i] & MARK_LEADER) != 0)
            {
                frPc[f] = i;
                frBase[f] = f * width;
                frLocN[f] = maxLocals;
                frStkN[f] = 0;
                frFlag[f] = false;
                frSet[f] = false;
                frDirty[f] = false;
                frNoRet[f] = false;
                frWalks[f] = 0;
                frSubN[f] = 0;
                frRet[f] = -1;
                f += 1;
            }
        }
        return true;
    }

    /**
     * Merge the current frame into frame {@code f}, and mark it to be walked again when that changed it. With
     * {@code caught} non-zero the merge is into a handler: the locals only, the stack being that one exception.
     */
    private void mergeInto(int f, int caught)
    {
        int base = frBase[f];
        if (!frSet[f])
        {
            for (int i = 0; i < maxLocals; i++)
            {
                fd[base + i] = loc[i];
            }
            if (caught != 0)
            {
                fd[base + maxLocals] = caught;
                frStkN[f] = 1;
            }
            else
            {
                for (int i = 0; i < sp; i++)
                {
                    fd[base + maxLocals + i] = stk[i];
                }
                frStkN[f] = sp;
            }
            frFlag[f] = thisUninit;
            frNoRet[f] = noReturn;
            frSet[f] = true;
            frDirty[f] = true;
            if (nJsr != 0)
            {
                frSubN[f] = subN;
                for (int i = 0; i < subN; i++)
                {
                    frSubEntry[f * nJsr + i] = subEntry[i];
                    for (int w = 0; w < subWords; w++)
                    {
                        frSubBits[(f * nJsr + i) * subWords + w] = subBits[i * subWords + w];
                    }
                }
            }
            return;
        }
        boolean changed = false;
        int depth = caught != 0 ? 1 : sp;
        if (depth != frStkN[f])
        {
            fail(E_FRAME_MISMATCH);                      // also a handler that ordinary flow reaches
            return;
        }
        {
            for (int i = 0; i < depth; i++)
            {
                int a = fd[base + maxLocals + i];
                int b = caught != 0 ? caught : stk[i];
                if (a != b)
                {
                    int m = join(a, b);
                    if (errCode != OK)
                    {
                        return;
                    }
                    if (m == T_TOP)
                    {
                        fail(E_FRAME_MISMATCH);          // two stack values with no common type
                        return;
                    }
                    if (m != a)
                    {
                        fd[base + maxLocals + i] = m;
                        changed = true;
                    }
                }
            }
        }
        for (int i = 0; i < maxLocals; i++)
        {
            int a = fd[base + i];
            int b = loc[i];
            if (a != b)
            {
                int m = join(a, b);
                if (errCode != OK)
                {
                    return;
                }
                if (m != a)
                {
                    fd[base + i] = m;
                    changed = true;
                }
            }
        }
        if (thisUninit && !frFlag[f])
        {
            frFlag[f] = true;
            changed = true;
        }
        if (noReturn && !frNoRet[f])
        {
            frNoRet[f] = true;
            changed = true;
        }
        if (nJsr != 0 && frSubN[f] != 0 && mergeSubs(f))
        {
            changed = true;
        }
        if (changed)
        {
            frDirty[f] = true;
        }
    }

    /**
     * Merge the current subroutines into frame {@code f}'s: what is left is the subroutines both are inside,
     * in order (a-b-d merged with a-c-d gives a-d), each with the locals either touched. True when that
     * changed the frame. A frame inside no subroutine stays so, as in the old verifier.
     */
    private boolean mergeSubs(int f)
    {
        int at = f * nJsr;
        int n = frSubN[f];
        int kept = 0;
        int last = -1;
        boolean changed = false;
        for (int i = 0; i < n; i++)
        {
            int entry = frSubEntry[at + i];
            for (int j = last + 1; j < subN; j++)
            {
                if (subEntry[j] == entry)
                {
                    frSubEntry[at + kept] = entry;
                    for (int w = 0; w < subWords; w++)
                    {
                        int old = frSubBits[(at + i) * subWords + w];
                        int both = old | subBits[j * subWords + w];
                        if (both != old)
                        {
                            changed = true;
                        }
                        frSubBits[(at + kept) * subWords + w] = both;
                    }
                    kept += 1;
                    last = j;
                    break;
                }
            }
        }
        if (kept != n)
        {
            frSubN[f] = kept;
            changed = true;
        }
        return changed;
    }

    /** Record that local {@code i} was read or written, in every subroutine the current frame is inside. */
    private void touch(int i)
    {
        for (int k = 0; k < subN; k++)
        {
            subBits[k * subWords + (i >> 5)] |= 1 << (i & 31);
        }
    }

    /** An uninitialized object does not pass into or out of a subroutine: before a jsr or a ret, every one
     *  made by a {@code new} becomes unusable, in the frame its handlers see as well. */
    private void dropUninit()
    {
        for (int i = 0; i < maxLocals; i++)
        {
            if (loc[i] < 0 && !isRetAddr(loc[i]))
            {
                loc[i] = T_TOP;
            }
        }
        for (int i = 0; i < sp; i++)
        {
            if (stk[i] < 0 && !isRetAddr(stk[i]))
            {
                stk[i] = T_TOP;
            }
        }
    }

    /** {@code jsr} at {@code pc}: push the return address and enter the subroutine at {@code target}. */
    private void doJsr(int pc, int target, int len)
    {
        if (dry)
        {
            nJsr += 1;
            setLeader(pc);                               // the frame here is what a ret restores from
            branch(target);
            if (pc + len < codeLen)
            {
                setLeader(pc + len);
            }
            return;
        }
        for (int i = 0; i < subN; i++)
        {
            if (subEntry[i] == target)
            {
                fail(E_JSR);                             // a subroutine calling itself
                return;
            }
        }
        int f = frameAt(pc);
        if (frRet[f] >= 0)
        {
            int r = frameAt(frRet[f]);
            if (frSet[r])
            {
                frDirty[r] = true;                       // its ret restores from this frame, which may have changed
            }
        }
        push(T_RET - target);
        subEntry[subN] = target;
        for (int w = 0; w < subWords; w++)
        {
            subBits[subN * subWords + w] = 0;
        }
        subN += 1;
        branch(target);
    }

    /** {@code ret} at {@code pc} through local {@code i}: continue after every jsr to the subroutine. */
    private void doRet(int pc, int i)
    {
        if (i >= maxLocals)
        {
            fail(E_LOCAL_INDEX);
            return;
        }
        if (dry)
        {
            setLeader(pc);                               // a jsr walked later sends this ret round again
            return;
        }
        if (!isRetAddr(loc[i]))
        {
            failType(loc[i], T_TOP);
            return;
        }
        int called = T_RET - loc[i];
        touch(i);
        for (int j = 0; j < codeLen && errCode == OK; j++)
        {
            if (mark[j] == 0)
            {
                continue;
            }
            int o = op(j);
            if (!((o == 168 && j + s2(j + 1) == called) || (o == 201 && j + s4(j + 1) == called)))
            {
                continue;
            }
            int next = j + (o == 168 ? 3 : 5);
            if (next >= codeLen)
            {
                fail(E_FALL_OFF_END);
                return;
            }
            int jf = frameAt(j);
            if (frRet[jf] != pc)
            {
                if (frRet[jf] >= 0)
                {
                    fail(E_JSR);                         // two rets returning to one jsr
                    return;
                }
                frRet[jf] = pc;
            }
            if (!frSet[jf])
            {
                continue;                                // not reached yet: walking it sends this ret round again
            }
            int k = subN - 1;
            while (k >= 0 && subEntry[k] != called)
            {
                k -= 1;
            }
            if (k < 0)
            {
                fail(E_JSR);                             // a return from a subroutine this is not inside
                return;
            }
            int n = subN;
            int jb = frBase[jf];
            for (int v = 0; v < maxLocals; v++)
            {
                keepLoc[v] = loc[v];
                if ((subBits[k * subWords + (v >> 5)] & (1 << (v & 31))) == 0)
                {
                    loc[v] = fd[jb + v];
                }
            }
            subN = k;
            mergeInto(frameAt(next), 0);
            subN = n;
            for (int v = 0; v < maxLocals; v++)
            {
                loc[v] = keepLoc[v];
            }
        }
    }

    /** Merge the current locals into every handler covering {@code pc}. */
    private void mergeHandlers(int pc)
    {
        for (int k = 0; k < exCount && errCode == OK; k++)
        {
            int e = exOff + k * 8;
            if (pc >= ClassReader.u2(cls, e) && pc < ClassReader.u2(cls, e + 2))
            {
                int catchIdx = ClassReader.u2(cls, e + 6);
                int caught = catchIdx == 0 ? T_OBJ + N_THROWABLE : classType(catchIdx);
                if (errCode == OK)
                {
                    mergeInto(frameAt(ClassReader.u2(cls, e + 4)), caught);
                }
            }
        }
    }

    /** Walk from every frame that changed until none does. */
    private void runInfer()
    {
        noReturn = false;
        mergeInto(0, 0);                                 // the entry frame, from seedEntry
        int f = 0;
        int clean = 0;                                   // frames in a row found unchanged
        while (clean < nFrames)
        {
            if (!frDirty[f])
            {
                clean += 1;
                f = f + 1 == nFrames ? 0 : f + 1;
                continue;
            }
            clean = 0;
            frDirty[f] = false;
            statBlocks += 1;
            frWalks[f] += 1;
            if (frWalks[f] > statMaxPasses)
            {
                statMaxPasses = frWalks[f];
            }
            if (frWalks[f] > MAX_INFER_PASSES)
            {
                errPc = frPc[f];
                fail(E_TOO_SLOW);
                return;
            }
            loadFrame(f);
            int pc = frPc[f];
            for (;;)
            {
                if (nJsr != 0)
                {
                    int o = op(pc);
                    if (o == 168 || o == 169 || o == 201 || (o == 196 && op(pc + 1) == 169))
                    {
                        dropUninit();
                    }
                }
                if (exCount != 0)
                {
                    mergeHandlers(pc);
                }
                initKind = 0;
                boolean jumped = errCode == OK && step(pc);
                statInsns += 1;
                if (errCode == OK && initKind != 0 && exCount != 0)
                {
                    // A constructor call can throw after it has initialized the object, so a handler sees the
                    // frame after it as well; one reached out of this()/super() must not return normally.
                    boolean was = noReturn;
                    if (initKind == 2)
                    {
                        noReturn = true;
                    }
                    mergeHandlers(pc);
                    noReturn = was;
                }
                if (errCode != OK)
                {
                    errPc = pc;
                    return;
                }
                pc += insnLen(pc);
                if (jumped)
                {
                    break;
                }
                if (pc >= codeLen)
                {
                    errPc = codeLen;
                    fail(E_FALL_OFF_END);
                    return;
                }
                if ((mark[pc] & MARK_LEADER) != 0)
                {
                    mergeInto(frameAt(pc), 0);
                    if (errCode != OK)
                    {
                        errPc = pc;
                        return;
                    }
                    break;
                }
            }
            f = f + 1 == nFrames ? 0 : f + 1;
        }
    }

    /** The type two different types merge to; {@link #T_TOP} when they have nothing in common. */
    private int join(int a, int b)
    {
        if (a == b)
        {
            return a;
        }
        if ((a < T_OBJ && a != T_NULL) || (b < T_OBJ && b != T_NULL))
        {
            return T_TOP;                                // a primitive or an uninitialized object: itself only
        }
        if (a == T_NULL)
        {
            return b;
        }
        if (b == T_NULL)
        {
            return a;
        }
        if (a == T_OBJ + N_OBJECT || b == T_OBJ + N_OBJECT)
        {
            return T_OBJ + N_OBJECT;
        }
        int slot = (a * 31 + b) & 63;
        if (joinA[slot] == a && joinB[slot] == b)
        {
            return joinAns[slot];
        }
        int m = merge(a, b, false);
        if (errCode == OK)
        {
            joinA[slot] = a;
            joinB[slot] = b;
            joinAns[slot] = m;
        }
        return m;
    }

    private int dimsOf(int t)
    {
        int k = t - T_OBJ;
        int d = 0;
        while (d < nmLen[k] && pool[nmOff[k] + d] == '[')
        {
            d += 1;
        }
        return d;
    }

    /** The element class of {@code t}, which has {@code dims} array dimensions; Object when the elements are
     *  primitive (the caller then counts one dimension fewer). */
    private int strippedBase(int t, int dims)
    {
        int k = t - T_OBJ;
        int off = nmOff[k];
        int len = nmLen[k];
        if (dims == 0)
        {
            return t;
        }
        if (pool[off + dims] == 'L')
        {
            return T_OBJ + internPool(off + dims + 1, len - dims - 2);
        }
        return T_OBJ + N_OBJECT;
    }

    private int arrayOfDims(int base, int dims)
    {
        int t = base;
        for (int d = 0; d < dims && errCode == OK; d++)
        {
            t = arrayOf(t);
        }
        return t;
    }

    /**
     * What two different reference types (objects, arrays; not null) merge to, by the rules of HotSpot's old
     * verifier: the nearest common superclass, an interface counting as Object, an array of primitives as an
     * Object of one dimension fewer. With {@code assign}, the question is instead whether {@code value} may be
     * used where {@code target} is wanted: the answer is {@code target} exactly when it may. {@link #T_TOP}
     * with an error set when a class cannot be found.
     */
    private int merge(int value, int target, boolean assign)
    {
        if (value == target)
        {
            return value;
        }
        int object = T_OBJ + N_OBJECT;
        if (target == object)
        {
            return target;
        }
        if (value == object)
        {
            if (assign && !isArray(target))
            {
                int it = isInterfaceType(target);
                if (it < 0)
                {
                    errA = target;
                    fail(E_MISSING_CLASS);
                    return T_TOP;
                }
                if (it == 1)
                {
                    return target;
                }
            }
            return value;
        }
        if (isArray(value) || isArray(target))
        {
            return mergeArrays(value, target, assign);
        }
        return mergeClasses(value, target, assign);
    }

    private int mergeArrays(int value, int target, boolean assign)
    {
        int cloneable = T_OBJ + N_CLONEABLE;
        int serializable = T_OBJ + N_SERIALIZABLE;
        if (target == cloneable || target == serializable)
        {
            return target;
        }
        if (value == cloneable || value == serializable)
        {
            return value;
        }
        int dv = dimsOf(value);
        int dt = dimsOf(target);
        int baseV = strippedBase(value, dv);
        int baseT = strippedBase(target, dt);
        if (dv > 0 && pool[nmOff[value - T_OBJ] + dv] != 'L')
        {
            dv -= 1;                                     // an array of primitives: Object, one dimension fewer
        }
        if (dt > 0 && pool[nmOff[target - T_OBJ] + dt] != 'L')
        {
            dt -= 1;
        }
        if (dv == dt)
        {
            int m = merge(baseV, baseT, assign);
            if (errCode != OK)
            {
                return T_TOP;
            }
            return arrayOfDims(m, dv);
        }
        int small = dv < dt ? baseV : baseT;
        int dims = dv < dt ? dv : dt;
        if (small == cloneable || small == serializable)
        {
            return arrayOfDims(small, dims);
        }
        return arrayOfDims(T_OBJ + N_OBJECT, dims);
    }

    /** The superclass of a class type; 0 for Object's, -1 with an error set when the class cannot be found. */
    private int superOf(int t)
    {
        if (t == thisType)
        {
            return superType;
        }
        int k = t - T_OBJ;
        int n = hier.superName(pool, nmOff[k], nmLen[k], tmp);
        if (n < -1)
        {
            tmp = new byte[-n - 2 + 64];
            n = hier.superName(pool, nmOff[k], nmLen[k], tmp);
        }
        if (n < 0)
        {
            errA = t;
            fail(E_MISSING_CLASS);
            return -1;
        }
        if (n == 0)
        {
            return 0;
        }
        byte[] name = tmp;                               // intern may replace tmp, never while reading its input
        return T_OBJ + intern(name, 0, n);
    }

    /** Two different classes, neither Object nor an array. */
    private int mergeClasses(int value, int target, boolean assign)
    {
        int it = isInterfaceType(target);
        if (it < 0)
        {
            errA = target;
            fail(E_MISSING_CLASS);
            return T_TOP;
        }
        if (it == 1)
        {
            return assign ? target : T_OBJ + N_OBJECT;
        }
        int iv = isInterfaceType(value);
        if (iv < 0)
        {
            errA = value;
            fail(E_MISSING_CLASS);
            return T_TOP;
        }
        if (iv == 1)
        {
            return T_OBJ + N_OBJECT;
        }
        // value's superclass chain, value first.
        int n = 0;
        int t = value;
        while (t > 0)
        {
            if (n == chain.length)
            {
                int[] g = new int[n * 2];
                copyInts(chain, g, n);
                chain = g;
            }
            chain[n] = t;
            n += 1;
            if (n > 4096)
            {
                errA = value;
                fail(E_MISSING_CLASS);                   // a superclass chain that never ends
                return T_TOP;
            }
            if (assign && t == target)
            {
                return target;
            }
            t = superOf(t);
        }
        if (t < 0)
        {
            return T_TOP;
        }
        if (assign)
        {
            return T_OBJ + N_OBJECT;
        }
        t = target;
        int steps = 0;
        while (t > 0)
        {
            for (int i = 0; i < n; i++)
            {
                if (chain[i] == t)
                {
                    return t;
                }
            }
            steps += 1;
            if (steps > 4096)
            {
                errA = target;
                fail(E_MISSING_CLASS);
                return T_TOP;
            }
            t = superOf(t);
        }
        if (t < 0)
        {
            return T_TOP;
        }
        return T_OBJ + N_OBJECT;
    }

    // ----- the exception table -----

    private boolean checkHandlers()
    {
        for (int k = 0; k < exCount; k++)
        {
            int e = exOff + k * 8;
            int start = ClassReader.u2(cls, e);
            int end = ClassReader.u2(cls, e + 2);
            int handler = ClassReader.u2(cls, e + 4);
            int catchIdx = ClassReader.u2(cls, e + 6);
            if (start >= end || end > codeLen || mark[start] == 0 || (end < codeLen && mark[end] == 0)
                    || handler >= codeLen || mark[handler] == 0)
            {
                errPc = start;
                fail(E_HANDLER);
                return false;
            }
            int f = frameAt(handler);
            if (f < 0 || (!infer && frStkN[f] != 1))
            {
                errPc = handler;
                fail(E_HANDLER);
                return false;
            }
            int caught = catchIdx == 0 ? T_OBJ + N_THROWABLE : classType(catchIdx);
            if (errCode != OK)
            {
                return false;
            }
            if (!isAssignable(caught, T_OBJ + N_THROWABLE)
                    || (!infer && !isAssignable(caught, fd[frBase[f] + frLocN[f]])))
            {
                errPc = handler;
                fail(E_HANDLER);
                return false;
            }
        }
        return true;
    }

    /** Every handler covering {@code pc} must accept the current locals. */
    private void checkCovering(int pc)
    {
        for (int k = 0; k < exCount; k++)
        {
            int e = exOff + k * 8;
            if (pc >= ClassReader.u2(cls, e) && pc < ClassReader.u2(cls, e + 2))
            {
                int f = frameAt(ClassReader.u2(cls, e + 4));
                if (!localsAssignable(f))
                {
                    fail(E_FRAME_MISMATCH);
                    return;
                }
            }
        }
    }

    // ----- the operand stack and the locals -----

    private void push(int t)
    {
        if (dry)
        {
            return;
        }
        if (sp >= maxStack)
        {
            fail(E_STACK_OVERFLOW);
            return;
        }
        stk[sp] = t;
        sp += 1;
    }

    private void pushType(int t)
    {
        push(t);
        if (t == T_LONG)
        {
            push(T_LONG2);
        }
        else if (t == T_DOUBLE)
        {
            push(T_DOUBLE2);
        }
    }

    private int pop()
    {
        if (dry)
        {
            return T_TOP;
        }
        if (sp == 0)
        {
            fail(E_STACK_UNDERFLOW);
            return T_TOP;
        }
        sp -= 1;
        return stk[sp];
    }

    /** Pop a value that must be assignable to {@code t}. */
    private void popType(int t)
    {
        if (t == T_LONG || t == T_DOUBLE)
        {
            int hi = pop();
            int lo = pop();
            if (errCode == OK && (lo != t || hi != (t == T_LONG ? T_LONG2 : T_DOUBLE2)))
            {
                failType(lo, t);
            }
            return;
        }
        int v = pop();
        if (errCode == OK && !isAssignable(v, t))
        {
            failType(v, t);
        }
    }

    /** Pop any reference, initialized or not. */
    private int popReference()
    {
        int v = pop();
        if (errCode == OK && !isReference(v))
        {
            failType(v, T_REFERENCE);
        }
        return v;
    }

    /** Pop an initialized reference: null or an object. */
    private int popObject()
    {
        int v = pop();
        if (errCode == OK && v != T_NULL && v < T_OBJ)
        {
            failType(v, T_OBJ + N_OBJECT);
        }
        return v;
    }

    private static boolean isCat1(int t)
    {
        return t != T_LONG && t != T_DOUBLE && t != T_LONG2 && t != T_DOUBLE2;
    }

    /** True when two neighbouring slots ({@code a} below {@code b}) are two category-1 values or one
     *  category-2 value: what dup2 and pop2 may take together. */
    private static boolean isPair(int a, int b)
    {
        return (isCat1(a) && isCat1(b)) || (a == T_LONG && b == T_LONG2) || (a == T_DOUBLE && b == T_DOUBLE2);
    }

    private void setLocal(int i, int t)
    {
        int old = loc[i];
        if ((old == T_LONG2 || old == T_DOUBLE2) && i > 0)
        {
            loc[i - 1] = T_TOP;
        }
        if ((old == T_LONG || old == T_DOUBLE) && i + 1 < maxLocals)
        {
            loc[i + 1] = T_TOP;
        }
        loc[i] = t;
    }

    private void load(int i, int t)
    {
        int size = t == T_LONG || t == T_DOUBLE ? 2 : 1;
        if (i + size > maxLocals)
        {
            fail(E_LOCAL_INDEX);
            return;
        }
        int v = loc[i];
        touch(i);
        if (size == 2)
        {
            touch(i + 1);
        }
        if (t == T_REFERENCE)
        {
            if (!isReference(v))
            {
                failType(v, t);                          // a return address too: it can only be stored and ret'ed
                return;
            }
            push(v);
            return;
        }
        if (v != t || (size == 2 && loc[i + 1] != (t == T_LONG ? T_LONG2 : T_DOUBLE2)))
        {
            failType(v, t);
            return;
        }
        pushType(t);
    }

    private void store(int i, int t)
    {
        int size = t == T_LONG || t == T_DOUBLE ? 2 : 1;
        if (i + size > maxLocals)
        {
            fail(E_LOCAL_INDEX);
            return;
        }
        touch(i);
        if (size == 2)
        {
            touch(i + 1);
        }
        if (t == T_REFERENCE)
        {
            int v = pop();
            if (errCode == OK && !isReference(v) && !isRetAddr(v))
            {
                failType(v, T_REFERENCE);                // astore takes a return address as well
            }
            if (errCode == OK)
            {
                setLocal(i, v);
            }
            return;
        }
        popType(t);
        if (errCode != OK)
        {
            return;
        }
        setLocal(i, t);
        if (size == 2)
        {
            setLocal(i + 1, t == T_LONG ? T_LONG2 : T_DOUBLE2);
        }
    }

    /** The load/store kind for the five-opcode groups (i l f d a). */
    private static int kindOf(int k)
    {
        if (k == 0)
        {
            return T_INT;
        }
        if (k == 1)
        {
            return T_LONG;
        }
        if (k == 2)
        {
            return T_FLOAT;
        }
        if (k == 3)
        {
            return T_DOUBLE;
        }
        return T_REFERENCE;
    }

    // ----- the instructions -----

    private void run()
    {
        int pc = 0;
        int next = 0;                                    // the next declared frame not yet passed
        boolean jumped = false;                          // the last instruction does not fall through
        while (pc < codeLen)
        {
            if (next < nFrames && frPc[next] == pc)
            {
                if (!jumped)
                {
                    checkFrame(next);
                }
                if (errCode != OK)
                {
                    errPc = pc;
                    return;
                }
                loadFrame(next);
                next += 1;
            }
            else if (jumped)
            {
                errPc = pc;
                fail(E_NO_FRAME_AFTER_GOTO);
                return;
            }
            if (exCount != 0)
            {
                checkCovering(pc);
            }
            jumped = step(pc);
            statInsns += 1;
            if (errCode != OK)
            {
                errPc = pc;
                return;
            }
            pc += insnLen(pc);
        }
        if (!jumped)
        {
            errPc = codeLen;
            fail(E_FALL_OFF_END);
        }
    }

    /** Check and apply the instruction at {@code pc}. True when control does not fall through to the next. */
    private boolean step(int pc)
    {
        int o = op(pc);
        if (o == 0)
        {
            return false;
        }
        if (dry && ((o >= 46 && o <= 53) || (o >= 79 && o <= 131) || (o >= 133 && o <= 152)))
        {
            return false;                                // array, stack and arithmetic instructions: types only
        }
        if (o <= 20)
        {
            constant(pc, o);
            return false;
        }
        if (o <= 25)
        {
            load(op(pc + 1), kindOf(o - 21));
            return false;
        }
        if (o <= 45)
        {
            load((o - 26) & 3, kindOf((o - 26) >> 2));
            return false;
        }
        if (o <= 53)
        {
            arrayLoad(o);
            return false;
        }
        if (o <= 58)
        {
            store(op(pc + 1), kindOf(o - 54));
            return false;
        }
        if (o <= 78)
        {
            store((o - 59) & 3, kindOf((o - 59) >> 2));
            return false;
        }
        if (o <= 86)
        {
            arrayStore(o);
            return false;
        }
        if (o <= 95)
        {
            stackOp(o);
            return false;
        }
        if (o <= 131)
        {
            arithmetic(o);
            return false;
        }
        if (o == 132)
        {
            iinc(op(pc + 1));
            return false;
        }
        if (o <= 147)
        {
            convert(o);
            return false;
        }
        if (o <= 152)
        {
            int t = o == 148 ? T_LONG : (o <= 150 ? T_FLOAT : T_DOUBLE);
            popType(t);
            popType(t);
            push(T_INT);
            return false;
        }
        if (o <= 158)
        {
            popType(T_INT);
            branch(pc + s2(pc + 1));
            return false;
        }
        if (o <= 164)
        {
            popType(T_INT);
            popType(T_INT);
            branch(pc + s2(pc + 1));
            return false;
        }
        if (o <= 166)
        {
            // The old verifier lets an uninitialized object be stored, loaded and tested for null, nothing else.
            if (infer)
            {
                popObject();
                popObject();
            }
            else
            {
                popReference();
                popReference();
            }
            branch(pc + s2(pc + 1));
            return false;
        }
        if (o == 167)
        {
            branch(pc + s2(pc + 1));
            return true;
        }
        if (o == 168)
        {
            doJsr(pc, pc + s2(pc + 1), 3);
            return true;
        }
        if (o == 169)
        {
            doRet(pc, op(pc + 1));
            return true;
        }
        if (o == 201)
        {
            doJsr(pc, pc + s4(pc + 1), 5);
            return true;
        }
        if (o == 170 || o == 171)
        {
            doSwitch(pc, o);
            return true;
        }
        if (o <= 177)
        {
            doReturn(o);
            return true;
        }
        if (o <= 181)
        {
            field(pc, o);
            return false;
        }
        if (o <= 186)
        {
            invoke(pc, o);
            return false;
        }
        if (o == 187)
        {
            doNew(pc);
            return false;
        }
        if (o == 188)
        {
            int atype = op(pc + 1);
            if (atype < 4 || atype > 11)
            {
                fail(E_NEWARRAY);
                return false;
            }
            popType(T_INT);
            push(T_OBJ + N_PRIM_ARRAY + atype - 4);
            return false;
        }
        if (o == 189)
        {
            int t = classType(ClassReader.u2(cls, code0 + pc + 1));
            popType(T_INT);
            if (errCode == OK)
            {
                push(arrayOf(t));
            }
            return false;
        }
        if (o == 190)
        {
            int a = popObject();
            if (errCode == OK && a != T_NULL && !isArray(a))
            {
                failType(a, T_OBJ + N_OBJECT_ARRAY);
            }
            push(T_INT);
            return false;
        }
        if (o == 191)
        {
            popType(T_OBJ + N_THROWABLE);
            return true;
        }
        if (o == 192 || o == 193)
        {
            int t = classType(ClassReader.u2(cls, code0 + pc + 1));
            popObject();
            push(o == 192 ? t : T_INT);
            return false;
        }
        if (o == 194 || o == 195)
        {
            if (infer)
            {
                popObject();
            }
            else
            {
                popReference();
            }
            return false;
        }
        if (o == 196)
        {
            int w = op(pc + 1);
            int i = ClassReader.u2(cls, code0 + pc + 2);
            if (w == 169)
            {
                doRet(pc, i);
                return true;
            }
            if (w == 132)
            {
                iinc(i);
            }
            else if (w <= 25)
            {
                load(i, kindOf(w - 21));
            }
            else
            {
                store(i, kindOf(w - 54));
            }
            return false;
        }
        if (o == 197)
        {
            int t = classType(ClassReader.u2(cls, code0 + pc + 1));
            int dims = op(pc + 3);
            if (errCode != OK)
            {
                return false;
            }
            int k = t - T_OBJ;
            int have = 0;
            while (have < nmLen[k] && pool[nmOff[k] + have] == '[')
            {
                have += 1;
            }
            if (dims < 1 || dims > have)
            {
                fail(E_NEWARRAY);
                return false;
            }
            for (int d = 0; d < dims; d++)
            {
                popType(T_INT);
            }
            push(t);
            return false;
        }
        if (o == 198 || o == 199)
        {
            popReference();
            branch(pc + s2(pc + 1));
            return false;
        }
        // 200 goto_w: every other opcode was handled above or refused when the instructions were marked.
        branch(pc + s4(pc + 1));
        return true;
    }

    private void constant(int pc, int o)
    {
        if (o == 1)
        {
            push(T_NULL);
        }
        else if (o <= 8 || o == 16 || o == 17)
        {
            push(T_INT);
        }
        else if (o <= 10)
        {
            pushType(T_LONG);
        }
        else if (o <= 13)
        {
            push(T_FLOAT);
        }
        else if (o <= 15)
        {
            pushType(T_DOUBLE);
        }
        else
        {
            int idx = o == 18 ? op(pc + 1) : ClassReader.u2(cls, code0 + pc + 1);
            if (idx <= 0 || idx >= cpCount)
            {
                fail(E_CP_INDEX);
                return;
            }
            int tag = cpTag[idx];
            int t;
            if (tag == 3)
            {
                t = T_INT;
            }
            else if (tag == 4)
            {
                t = T_FLOAT;
            }
            else if (tag == 5)
            {
                t = T_LONG;
            }
            else if (tag == 6)
            {
                t = T_DOUBLE;
            }
            else if (tag == 8)
            {
                t = T_OBJ + N_STRING;
            }
            else if (tag == 7)
            {
                classType(idx);
                t = T_OBJ + N_CLASS;
            }
            else if (tag == 15)
            {
                t = T_OBJ + N_METHOD_HANDLE;
            }
            else if (tag == 16)
            {
                t = T_OBJ + N_METHOD_TYPE;
            }
            else if (tag == 17)
            {
                if (natName(idx) < 0)
                {
                    return;
                }
                t = fieldDesc(descType);
            }
            else
            {
                fail(E_CP_INDEX);
                return;
            }
            boolean wide = t == T_LONG || t == T_DOUBLE;
            if (wide != (o == 20))
            {
                fail(E_CP_INDEX);
                return;
            }
            pushType(t);
        }
    }

    private void arrayLoad(int o)
    {
        popType(T_INT);
        int a = popObject();
        if (errCode != OK)
        {
            return;
        }
        if (o == 50)
        {
            if (a == T_NULL)
            {
                push(T_NULL);
                return;
            }
            int c = isArray(a) ? componentOf(a) : T_TOP;
            if (c == T_TOP)
            {
                failType(a, T_OBJ + N_OBJECT_ARRAY);
                return;
            }
            push(c);
            return;
        }
        checkPrimArray(a, o - 46);
        pushType(elementType(o - 46));
    }

    private void arrayStore(int o)
    {
        if (o == 83)
        {
            popObject();
            popType(T_INT);
            popType(T_OBJ + N_OBJECT_ARRAY);
            return;
        }
        popType(elementType(o - 79));
        popType(T_INT);
        int a = popObject();
        if (errCode == OK)
        {
            checkPrimArray(a, o - 79);
        }
    }

    /** The value type of the array-load group member {@code k}: i l f d a b c s. */
    private static int elementType(int k)
    {
        if (k == 1)
        {
            return T_LONG;
        }
        if (k == 2)
        {
            return T_FLOAT;
        }
        if (k == 3)
        {
            return T_DOUBLE;
        }
        return T_INT;
    }

    private void checkPrimArray(int a, int k)
    {
        if (a == T_NULL)
        {
            return;
        }
        // N_PRIM_ARRAY order: Z C F D B S I J
        int base = T_OBJ + N_PRIM_ARRAY;
        boolean ok;
        if (k == 0)
        {
            ok = a == base + 6;
        }
        else if (k == 1)
        {
            ok = a == base + 7;
        }
        else if (k == 2)
        {
            ok = a == base + 2;
        }
        else if (k == 3)
        {
            ok = a == base + 3;
        }
        else if (k == 5)
        {
            ok = a == base + 4 || a == base;             // baload and bastore serve byte[] and boolean[]
        }
        else if (k == 6)
        {
            ok = a == base + 1;
        }
        else
        {
            ok = a == base + 5;
        }
        if (!ok)
        {
            failType(a, base);
        }
    }

    private void stackOp(int o)
    {
        if (o == 87)
        {
            int v = pop();
            if (errCode == OK && !isCat1(v))
            {
                failType(v, T_TOP);
            }
            return;
        }
        if (o == 88)
        {
            int b = pop();
            int a = pop();
            if (errCode == OK && !isPair(a, b))
            {
                failType(b, T_TOP);
            }
            return;
        }
        // The dup family and swap: take the top slots off, check how they group, put them back rearranged.
        int take = o == 89 ? 1 : (o == 90 || o == 92 || o == 95 ? 2 : (o == 91 || o == 93 ? 3 : 4));
        if (sp < take)
        {
            fail(E_STACK_UNDERFLOW);
            return;
        }
        int d = take > 3 ? stk[sp - 4] : T_TOP;
        int c = take > 2 ? stk[sp - 3] : T_TOP;
        int b = take > 1 ? stk[sp - 2] : T_TOP;
        int a = stk[sp - 1];
        boolean ok;
        sp -= take;
        if (o == 89)
        {
            ok = isCat1(a);
            push(a);
            push(a);
        }
        else if (o == 90)
        {
            ok = isCat1(a) && isCat1(b);
            push(a);
            push(b);
            push(a);
        }
        else if (o == 91)
        {
            ok = isCat1(a) && isPair(c, b);
            push(a);
            push(c);
            push(b);
            push(a);
        }
        else if (o == 92)
        {
            ok = isPair(b, a);
            push(b);
            push(a);
            push(b);
            push(a);
        }
        else if (o == 93)
        {
            ok = isPair(b, a) && isCat1(c);
            push(b);
            push(a);
            push(c);
            push(b);
            push(a);
        }
        else if (o == 94)
        {
            ok = isPair(b, a) && isPair(d, c);
            push(b);
            push(a);
            push(d);
            push(c);
            push(b);
            push(a);
        }
        else
        {
            ok = isCat1(a) && isCat1(b);
            push(a);
            push(b);
        }
        if (!ok)
        {
            failType(a, T_TOP);
        }
    }

    private void arithmetic(int o)
    {
        int t;
        if (o <= 119)
        {
            // add sub mul div rem neg, each as i l f d
            t = kindOf((o - 96) & 3);
            if (o < 116)
            {
                popType(t);
            }
            popType(t);
            pushType(t);
            return;
        }
        t = (o & 1) == 0 ? T_INT : T_LONG;
        if (o <= 125)
        {
            popType(T_INT);                              // a shift count is an int for both
        }
        else
        {
            popType(t);
        }
        popType(t);
        pushType(t);
    }

    private void iinc(int i)
    {
        if (i >= maxLocals)
        {
            fail(E_LOCAL_INDEX);
            return;
        }
        touch(i);
        if (loc[i] != T_INT)
        {
            failType(loc[i], T_INT);
        }
    }

    private void convert(int o)
    {
        int from;
        int to;
        if (o <= 135)
        {
            from = T_INT;
            to = o == 133 ? T_LONG : (o == 134 ? T_FLOAT : T_DOUBLE);
        }
        else if (o <= 138)
        {
            from = T_LONG;
            to = o == 136 ? T_INT : (o == 137 ? T_FLOAT : T_DOUBLE);
        }
        else if (o <= 141)
        {
            from = T_FLOAT;
            to = o == 139 ? T_INT : (o == 140 ? T_LONG : T_DOUBLE);
        }
        else if (o <= 144)
        {
            from = T_DOUBLE;
            to = o == 142 ? T_INT : (o == 143 ? T_LONG : T_FLOAT);
        }
        else
        {
            from = T_INT;
            to = T_INT;
        }
        popType(from);
        pushType(to);
    }

    private void doSwitch(int pc, int o)
    {
        popType(T_INT);
        int p = (pc + 4) & ~3;
        branch(pc + s4(p));
        if (o == 170)
        {
            int n = s4(p + 8) - s4(p + 4) + 1;
            for (int i = 0; i < n && errCode == OK; i++)
            {
                branch(pc + s4(p + 12 + i * 4));
            }
            return;
        }
        int n = s4(p + 4);
        for (int i = 0; i < n && errCode == OK; i++)
        {
            if (i > 0 && s4(p + 8 + i * 8) <= s4(p + i * 8))
            {
                fail(E_SWITCH);
                return;
            }
            branch(pc + s4(p + 12 + i * 8));
        }
    }

    private void doReturn(int o)
    {
        if (o == 177)
        {
            if (retType != T_VOID)
            {
                fail(E_RETURN);
                return;
            }
            if (thisUninit || noReturn)
            {
                fail(E_UNINIT_RETURN);
            }
            return;
        }
        int t = o == 176 ? T_REFERENCE : kindOf(o - 172);
        if (t == T_REFERENCE)
        {
            if (retType < T_OBJ)
            {
                fail(E_RETURN);
                return;
            }
            popType(retType);
            return;
        }
        if (retType != t)
        {
            fail(E_RETURN);
            return;
        }
        popType(t);
    }

    private void field(int pc, int o)
    {
        int idx = ClassReader.u2(cls, code0 + pc + 1);
        if (!hasTag(idx, 9))
        {
            fail(E_CP_INDEX);
            return;
        }
        int owner = classType(ClassReader.u2(cls, cpOff[idx]));
        int nameOff = natName(idx);
        if (nameOff < 0 || errCode != OK)
        {
            return;
        }
        int descOff = descType;
        int t = fieldDesc(descType);
        if (errCode != OK)
        {
            return;
        }
        if (o == 178)
        {
            pushType(t);
        }
        else if (o == 179)
        {
            popType(t);
        }
        else if (o == 180)
        {
            int obj = pop();
            if (errCode == OK && !isAssignable(obj, owner))
            {
                failType(obj, owner);
            }
            checkProtected(idx, owner, nameOff, descOff, false, obj);
            pushType(t);
        }
        else
        {
            popType(t);
            int obj = pop();
            if (errCode != OK)
            {
                return;
            }
            if (obj == T_UNINIT_THIS && isInit && owner == thisType)
            {
                return;                                  // a constructor may set its own class's fields early
            }
            if (!isAssignable(obj, owner))
            {
                failType(obj, owner);
            }
            checkProtected(idx, owner, nameOff, descOff, false, obj);
        }
    }

    private void invoke(int pc, int o)
    {
        int idx = ClassReader.u2(cls, code0 + pc + 1);
        if (idx <= 0 || idx >= cpCount)
        {
            fail(E_CP_INDEX);
            return;
        }
        int tag = cpTag[idx];
        boolean tagOk;
        if (o == 182)
        {
            tagOk = tag == 10;
        }
        else if (o == 185)
        {
            tagOk = tag == 11;
        }
        else if (o == 186)
        {
            tagOk = tag == 18;
        }
        else
        {
            tagOk = tag == 10 || (tag == 11 && major >= 52);
        }
        if (!tagOk)
        {
            fail(E_CP_INDEX);
            return;
        }
        int owner = o == 186 ? T_TOP : classType(ClassReader.u2(cls, cpOff[idx]));
        int nameOff = natName(idx);
        if (nameOff < 0 || errCode != OK)
        {
            return;
        }
        int descOff = descType;
        int ret = methodDesc(descType);
        if (errCode != OK)
        {
            return;
        }
        boolean init = false;
        if (ClassReader.u2(cls, nameOff) > 0 && cls[nameOff + 2] == '<')
        {
            init = ClassReader.utf8IsAscii(cls, nameOff, nameInit);
            if (!init || o != 183 || ret != T_VOID)
            {
                fail(E_INVOKE);                          // <clinit> is never called; <init> only by invokespecial
                return;
            }
        }
        int slots = 1;
        for (int a = argN - 1; a >= 0; a--)
        {
            int t = argT[a];
            slots += t == T_LONG || t == T_DOUBLE ? 2 : 1;
            popType(t);
        }
        if (errCode != OK)
        {
            return;
        }
        if (o == 185 && (op(pc + 3) != slots || op(pc + 4) != 0))
        {
            fail(E_INVOKE);
            return;
        }
        if (o == 186 && ClassReader.u2(cls, code0 + pc + 3) != 0)
        {
            fail(E_INVOKE);
            return;
        }
        if (init)
        {
            initialize(owner, idx, nameOff, descOff);
        }
        else if (o == 182)
        {
            int obj = pop();
            if (errCode == OK && !isAssignable(obj, owner))
            {
                failType(obj, owner);
            }
            checkProtected(idx, owner, nameOff, descOff, true, obj);
        }
        else if (o == 185)
        {
            popType(owner);
        }
        else if (o == 183)
        {
            // The receiver is this class's, and the method is this class's or one of its supertypes'.
            popType(thisType);
            if (errCode == OK && !isAssignable(thisType, owner))
            {
                failType(thisType, owner);
            }
        }
        if (errCode == OK && ret != T_VOID)
        {
            pushType(ret);
        }
    }

    /** {@code invokespecial <init>} on the class {@code owner}: the receiver stops being uninitialized. */
    private void initialize(int owner, int idx, int nameOff, int descOff)
    {
        int obj = pop();
        if (errCode != OK)
        {
            return;
        }
        int made;
        if (obj == T_UNINIT_THIS)
        {
            if (!isInit || (owner != thisType && owner != superType))
            {
                fail(E_INIT);
                return;
            }
            made = thisType;
            thisUninit = false;
            initKind = 2;
        }
        else if (obj < 0)
        {
            int at = -obj - 1;
            made = classType(ClassReader.u2(cls, code0 + at + 1));
            if (made != owner)
            {
                fail(E_INIT);
                return;
            }
            // A protected constructor of a superclass in another package makes an object of this class only.
            // The old verifier asks whether the still-uninitialized object is this class's, which it never is.
            if (!dry && errCode == OK && protectedRef(idx, owner, nameOff, descOff, true)
                    && (infer || !isAssignable(made, thisType)))
            {
                errA = made;
                fail(E_PROTECTED);
                return;
            }
            initKind = 1;
        }
        else
        {
            fail(E_INIT);
            return;
        }
        for (int i = 0; i < maxLocals; i++)
        {
            if (loc[i] == obj)
            {
                loc[i] = made;
                touch(i);
            }
        }
        for (int i = 0; i < sp; i++)
        {
            if (stk[i] == obj)
            {
                stk[i] = made;
            }
        }
    }

    private void doNew(int pc)
    {
        int t = classType(ClassReader.u2(cls, code0 + pc + 1));
        if (errCode != OK)
        {
            return;
        }
        if (isArray(t))
        {
            fail(E_CP_INDEX);
            return;
        }
        int made = -(pc + 1);
        for (int i = 0; i < sp; i++)
        {
            if (stk[i] == made)
            {
                fail(E_INIT);                            // an earlier object from this same new is still held
                return;
            }
        }
        for (int i = 0; i < maxLocals; i++)
        {
            if (loc[i] == made)
            {
                loc[i] = T_TOP;
                touch(i);
            }
        }
        push(made);
    }
}
