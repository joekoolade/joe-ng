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
package vm;

import board.Uart;
import classfile.BytecodeVerifier;
import classfile.VerifyHierarchy;
import magic.Address;
import magic.DataReference;
import magic.Magic;

/**
 * Bytecode verification on the metal: a class is verified, whole, before the first of its methods is compiled.
 *
 * <p>Which classes: the ones that arrive at run time -- from the classpath jar, {@code defineClass}, an upload to
 * {@code /run} -- whose bytes are a heap blob. The classes in the image's own directory were put there by the
 * build and are trusted, the way HotSpot trusts the boot class path ({@code BytecodeVerificationLocal} is off
 * by default) and verifies everything else. {@code /etc/init verify=all} verifies those too, and
 * {@code verify=0} turns the bytecode verifier off.
 *
 * <p>How: a class of version 50 or later by the type checker over its {@code StackMapTable}; an older class,
 * which has none, by type inference (and a version 50 class again by inference when the type checker refuses
 * it), as HotSpot does. See {@link BytecodeVerifier}. The rules HotSpot's class parser applies to every class
 * ({@link BytecodeVerifier#checkClass}: supertypes of the right kind, accessible, not final, permitting this
 * class if sealed; no final method overridden) are applied here to every class that arrives at run time,
 * with {@code verify=0} too. The image's own classes are checked on the host instead, by {@code make test}.
 *
 * <p>Where: {@link #check} runs at each of the loader's compile entries, just after the class's context is
 * restored and before any compile state is set, under the loader lock. A failure throws {@code VerifyError}
 * from there, so no method of a refused class is ever compiled.
 *
 * <p>The verifier asks about other classes by name; this answers from the registry for a class that is loaded
 * and from the raw classfile bytes for one that is not, without loading anything and without touching the
 * loader's current context.
 */
final class ClassVerify implements VerifyHierarchy
{
    static final int MODE_OFF = 0;
    static final int MODE_LOADED = 1;
    static final int MODE_ALL = 2;
    static int mode = MODE_LOADED;
    static boolean log;

    static long statClasses;        // classes verified and accepted
    static long statMethods;
    static long statInsns;
    static long statTicks;          // CNTPCT ticks spent verifying
    static long statInferred;       // classes verified by type inference (older than version 50, or failed over)
    static long statRejected;

    private static final ClassVerify INSTANCE = new ClassVerify();

    /**
     * Verify the class whose context is current ({@link Loader#gView}) unless it already was. {@code reg} is its
     * registry index, or -1 to have it found by its blob. Throws {@code VerifyError}.
     */
    static void check(int reg)
    {
        ClassFileView v = Loader.gView;
        if (reg < 0 || !ClassRegistry.clTab[reg].base.EQ(v.base))
        {
            reg = ClassRegistry.classRegByBlob(v.base.toAddress());   // the verdict is recorded on the class verified
        }
        RVMClass c = reg >= 0 ? ClassRegistry.clTab[reg] : null;
        if (c != null && c.verified)
        {
            return;
        }
        if (mode != MODE_ALL && !VMGc.inHeap(v.base.toLong()))
        {
            if (c != null)
            {
                c.verified = true;                       // the image's own directory: trusted
            }
            return;
        }
        lastLen = -1;                                    // nothing is remembered from one class to the next
        long t0 = Magic.readCNTPCT_EL0();
        BytecodeVerifier bv = new BytecodeVerifier(v.bytes, v.cp, v.cpTag, v.cpCount, v.afterCp, INSTANCE);
        // The compilers do not compile jsr/ret, and reaching one in a compile stops the VM with the loader lock
        // held (measured on the Pi 2026-12-21: "JIT unsupported ... a=0xA8", then no answer). So a class that
        // uses a subroutine is refused here even when the subroutine is sound.
        bv.refuseSubroutines = true;
        // verify=0 turns off the bytecode verifier, not the class-level rules: HotSpot's class parser applies
        // those whatever -Xverify says.
        int r = mode == MODE_OFF ? bv.checkClass() : bv.verifyClass();
        long ticks = Magic.readCNTPCT_EL0() - t0;
        statTicks += ticks;
        statMethods += bv.statMethods;
        statInsns += bv.statInsns;
        if (r == BytecodeVerifier.OK)
        {
            statClasses += 1L;
            if (bv.inferred)
            {
                statInferred += 1L;
            }
        }
        if (log)                                         // a refusal's detail is in the VerifyError's message
        {
            Uart.write(Magic.bytes(r != BytecodeVerifier.OK ? "verify: REFUSED "
                    : (bv.inferred ? "verify: ok (inferred) " : "verify: ok ")));
            Loader.printNameAt(v.base.toAddress(), v.thisNameOff);
            Uart.write(Magic.bytes(" methods "));
            VM.printDec((int) bv.statMethods);
            Uart.write(Magic.bytes(" us "));
            VM.printDec((int) (ticks * 1000000L / Magic.readCNTFRQ_EL0()));
            if (r != BytecodeVerifier.OK)
            {
                Uart.write(Magic.bytes(" error "));
                VM.printDec(r);
                Uart.write(Magic.bytes(" pc "));
                VM.printDec(bv.errPc);
                Uart.write(Magic.bytes(" a "));
                VM.printDec(bv.errA);
                Uart.write(Magic.bytes(" b "));
                VM.printDec(bv.errB);
                if (bv.errMethod != 0)                   // 0: an error of the class, not of one method
                {
                    Uart.write(Magic.bytes(" in "));
                    Loader.printNameAt(v.base.toAddress(), v.cp[ClassBytes.u2(v.base.plus(bv.errMethod + 2))]);
                    Loader.printNameAt(v.base.toAddress(), v.cp[ClassBytes.u2(v.base.plus(bv.errMethod + 4))]);
                }
            }
            Uart.putc(0x0A);
        }
        if (r == BytecodeVerifier.OK)
        {
            if (c != null)
            {
                c.verified = true;
            }
            return;
        }
        statRejected += 1L;
        throw refused(v, bv, r);
    }

    /**
     * {@code VerifyError("a.b.C.method(desc) at pc N: verifier error K")}. A class-level rule broken is an
     * {@code IncompatibleClassChangeError}, or an {@code IllegalAccessError} for a supertype that is not
     * accessible, as HotSpot throws for them; only a final method overridden has a method to name.
     */
    private static Error refused(ClassFileView v, BytecodeVerifier bv, int r)
    {
        Address base = v.base.toAddress();
        Address nameU = base.plus(v.thisNameOff);
        int kind = THROW_VERIFY;
        if (r == BytecodeVerifier.E_FINAL_CLASS || r == BytecodeVerifier.E_FINAL_METHOD
                || r == BytecodeVerifier.E_SUPER_INTERFACE || r == BytecodeVerifier.E_NOT_INTERFACE
                || r == BytecodeVerifier.E_SEALED)
        {
            kind = THROW_ICCE;
        }
        else if (r == BytecodeVerifier.E_SUPER_ACCESS)
        {
            kind = THROW_ACCESS;
        }
        if (bv.errMethod == 0)
        {
            byte[] w = Magic.bytes(": verifier error ");
            byte[] m = new byte[ClassBytes.u2(nameU) + w.length + 11];
            int q = Loader.putDotted(m, 0, nameU);
            q = RuntimeEntrypoints.putAsciiAt(m, q, w);
            q = putDec(m, q, r);
            return thrown(kind, m, q);
        }
        Address mNameU = base.plus(v.cp[ClassBytes.u2(base.plus(bv.errMethod + 2))]);
        Address mDescU = base.plus(v.cp[ClassBytes.u2(base.plus(bv.errMethod + 4))]);
        byte[] at = Magic.bytes(" at pc ");
        byte[] why = Magic.bytes(": verifier error ");
        byte[] msg = new byte[ClassBytes.u2(nameU) + 1 + ClassBytes.u2(mNameU) + ClassBytes.u2(mDescU)
                + at.length + 11 + why.length + 11];
        int p = Loader.putDotted(msg, 0, nameU);
        msg[p] = (byte) '.';
        p = Loader.putUtf8(msg, p + 1, mNameU);
        p = Loader.putUtf8(msg, p, mDescU);
        p = RuntimeEntrypoints.putAsciiAt(msg, p, at);
        p = putDec(msg, p, bv.errPc);
        p = RuntimeEntrypoints.putAsciiAt(msg, p, why);
        p = putDec(msg, p, r);
        return thrown(kind, msg, p);
    }

    private static final int THROW_VERIFY = 0;
    private static final int THROW_ICCE = 1;
    private static final int THROW_ACCESS = 2;

    private static Error thrown(int kind, byte[] msg, int p)
    {
        byte[] cut = new byte[p];
        int i = 0;
        while (i < p)
        {
            cut[i] = msg[i];
            i += 1;
        }
        byte[] cls = Magic.bytes("java/lang/VerifyError");
        if (kind == THROW_ICCE)
        {
            cls = Magic.bytes("java/lang/IncompatibleClassChangeError");
        }
        else if (kind == THROW_ACCESS)
        {
            cls = Magic.bytes("java/lang/IllegalAccessError");
        }
        return (Error) Magic.fromAddr(RuntimeEntrypoints.newExcWithMessage(cls, cut));
    }

    private static int putDec(byte[] out, int p, int v)
    {
        if (v < 0)
        {
            out[p] = (byte) '-';
            p += 1;
            v = -v;
        }
        int digits = 1;
        int t = v;
        while (t >= 10)
        {
            t /= 10;
            digits += 1;
        }
        int q = p + digits;
        while (q > p)
        {
            q -= 1;
            out[q] = (byte) ('0' + v % 10);
            v /= 10;
        }
        return p + digits;
    }

    // ----- VerifyHierarchy -----

    public byte[] wellKnown(int which)
    {
        if (which == W_OBJECT)
        {
            return Magic.bytes("java/lang/Object");
        }
        if (which == W_STRING)
        {
            return Magic.bytes("java/lang/String");
        }
        if (which == W_CLASS)
        {
            return Magic.bytes("java/lang/Class");
        }
        if (which == W_THROWABLE)
        {
            return Magic.bytes("java/lang/Throwable");
        }
        if (which == W_METHOD_HANDLE)
        {
            return Magic.bytes("java/lang/invoke/MethodHandle");
        }
        if (which == W_METHOD_TYPE)
        {
            return Magic.bytes("java/lang/invoke/MethodType");
        }
        if (which == W_CLONEABLE)
        {
            return Magic.bytes("java/lang/Cloneable");
        }
        if (which == W_SERIALIZABLE)
        {
            return Magic.bytes("java/io/Serializable");
        }
        if (which == W_OBJECT_ARRAY)
        {
            return Magic.bytes("[Ljava/lang/Object;");
        }
        if (which == W_INIT)
        {
            return Magic.bytes("<init>");
        }
        if (which == W_CODE)
        {
            return Magic.bytes("Code");
        }
        return Magic.bytes("StackMapTable");
    }

    public int isInterface(byte[] name, int off, int len)
    {
        DataReference u = nameBlock(name, off, len);
        int reg = ClassRegistry.classRegByNameAt(u.toAddress(), NAME_AT);
        if (reg >= 0)
        {
            return ClassRegistry.clTab[reg].isIface ? 1 : 0;
        }
        Address blob = VM.dirBytes(u.toAddress().plus(NAME_AT + 2L), len);
        if (blob.isZero())
        {
            return -1;
        }
        return (ClassBytes.u2(cpBody(blob, ClassBytes.u2(blob.plus(8L)))) & 0x0200) != 0 ? 1 : 0;
    }

    public int isSubclass(byte[] sub, int subOff, int subLen, byte[] sup, int supOff, int supLen)
    {
        byte[] want = new byte[supLen];
        int i = 0;
        while (i < supLen)
        {
            want[i] = sup[supOff + i];
            i += 1;
        }
        // The class being looked at is named by the Utf8 at base + off: first the copy of `sub`, then each
        // superclass's name inside the classfile that names it.
        Address base = nameBlock(sub, subOff, subLen).toAddress();
        int off = NAME_AT;
        int guard = 0;
        while (guard < 4096)
        {
            if (Utf8.utf8IsAtBase(base, off, want))
            {
                return 1;
            }
            int reg = ClassRegistry.classRegByNameAt(base, off);
            if (reg >= 0)
            {
                RVMClass c = ClassRegistry.clTab[reg];
                if (c.superNameOff == 0)
                {
                    return 0;
                }
                base = c.base.toAddress();
                off = c.superNameOff;
            }
            else
            {
                Address blob = VM.dirBytes(base.plus(off + 2L), ClassBytes.u2(base.plus(off)));
                if (blob.isZero())
                {
                    return -1;
                }
                int so = superNameOff(blob);
                if (so == 0)
                {
                    return 0;
                }
                base = blob;
                off = so;
            }
            guard += 1;
        }
        return -1;                                       // a superclass chain that never ends
    }

    public int superName(byte[] name, int off, int len, byte[] dst)
    {
        Address base = nameBlock(name, off, len).toAddress();
        int so;
        int reg = ClassRegistry.classRegByNameAt(base, NAME_AT);
        if (reg >= 0)
        {
            RVMClass c = ClassRegistry.clTab[reg];
            base = c.base.toAddress();
            so = c.superNameOff;
        }
        else
        {
            base = VM.dirBytes(base.plus(NAME_AT + 2L), len);
            if (base.isZero())
            {
                return -1;
            }
            so = superNameOff(base);
        }
        if (so == 0)
        {
            return 0;
        }
        int n = ClassBytes.u2(base.plus(so));
        if (n > dst.length)
        {
            return -2 - n;
        }
        int i = 0;
        while (i < n)
        {
            dst[i] = (byte) ClassBytes.u1(base.plus(so + 2L + i));
            i += 1;
        }
        return n;
    }

    public int classFlags(byte[] name, int off, int len)
    {
        Address blob = blobOf(name, off, len);
        if (blob.isZero())
        {
            return -1;
        }
        return ClassBytes.u2(blob.plus((long) lastAfter));
    }

    public int permits(byte[] sup, int supOff, int supLen, byte[] sub, int subOff, int subLen)
    {
        Address blob = blobOf(sup, supOff, supLen);
        if (blob.isZero())
        {
            return -1;
        }
        if (ClassBytes.u2(blob.plus(6L)) < 61)
        {
            return 0;                                    // the attribute means nothing before version 61
        }
        Address p = blob.plus(lastAfter + 6L);           // access_flags, this_class, super_class
        p = p.plus(2L + ClassBytes.u2(p) * 2L);          // interfaces
        p = skipMembers(skipMembers(p));                 // fields, methods
        byte[] attr = Magic.bytes("PermittedSubclasses");
        int n = ClassBytes.u2(p);
        p = p.plus(2L);
        int i = 0;
        while (i < n)
        {
            if (utf8Is(utf8At(blob, ClassBytes.u2(p)), attr, 0, attr.length))
            {
                int count = ClassBytes.u2(p.plus(6L));
                int k = 0;
                while (k < count)
                {
                    Address ce = utf8At(blob, ClassBytes.u2(p.plus(8L + 2L * k)));   // the Class entry's body
                    if (utf8Is(utf8At(blob, ClassBytes.u2(ce)), sub, subOff, subLen))
                    {
                        return 1;
                    }
                    k += 1;
                }
                return count == 0 ? 0 : 2;
            }
            p = p.plus(6L + ClassBytes.u4(p.plus(2L)));
            i += 1;
        }
        return 0;
    }

    public int memberFlags(byte[] cls, int clsOff, int clsLen, byte[] name, int nameOff, int nameLen,
            byte[] desc, int descOff, int descLen, boolean method)
    {
        Address blob = blobOf(cls, clsOff, clsLen);
        if (blob.isZero())
        {
            return -2;
        }
        Address p = blob.plus(lastAfter + 6L);           // access_flags, this_class, super_class
        p = p.plus(2L + ClassBytes.u2(p) * 2L);          // interfaces
        if (method)
        {
            p = skipMembers(p);
        }
        int n = ClassBytes.u2(p);
        p = p.plus(2L);
        int i = 0;
        while (i < n)
        {
            if (utf8Is(utf8At(blob, ClassBytes.u2(p.plus(2L))), name, nameOff, nameLen)
                    && utf8Is(utf8At(blob, ClassBytes.u2(p.plus(4L))), desc, descOff, descLen))
            {
                return ClassBytes.u2(p);
            }
            p = skipAttributes(p.plus(6L));
            i += 1;
        }
        return -1;
    }

    // The class the last question was about. The final-method rule asks about one superclass once for each
    // method of the class under verification, and finding a class by name costs a raw block and two scans.
    private static byte[] lastName = new byte[64];
    private static int lastLen = -1;
    private static Address lastBlob;
    private static int[] lastCp;                         // its constant-pool offsets when the loader has parsed it
    private static int lastAfter;                        // offset of its access_flags

    /** The classfile of the named class, with {@link #lastCp} and {@link #lastAfter} set for it; zero when it
     *  cannot be found. */
    private static Address blobOf(byte[] name, int off, int len)
    {
        if (len == lastLen)
        {
            int k = 0;
            while (k < len && lastName[k] == name[off + k])
            {
                k += 1;
            }
            if (k == len)
            {
                return lastBlob;
            }
        }
        DataReference u = nameBlock(name, off, len);
        int reg = ClassRegistry.classRegByNameAt(u.toAddress(), NAME_AT);
        Address blob;
        if (reg >= 0)
        {
            blob = ClassRegistry.clTab[reg].base.toAddress();
        }
        else
        {
            blob = VM.dirBytes(u.toAddress().plus(NAME_AT + 2L), len);
        }
        if (blob.isZero())
        {
            return blob;
        }
        int n = Loader.pcN;
        int ci = 0;
        while (ci < n && Loader.pcBase.get(ci).NE(blob))
        {
            ci += 1;
        }
        if (ci < n)
        {
            Magic.dsb();                                 // the count was read before the entry (parseConstPool)
            ClassFileView v = Loader.pcTab[ci];
            lastCp = v.cp;
            lastAfter = v.afterCp;
        }
        else
        {
            lastCp = null;
            lastAfter = (int) (cpBody(blob, ClassBytes.u2(blob.plus(8L))).toLong() - blob.toLong());
        }
        if (lastName.length < len)
        {
            lastName = new byte[len * 2];
        }
        int i = 0;
        while (i < len)
        {
            lastName[i] = name[off + i];
            i += 1;
        }
        lastLen = len;
        lastBlob = blob;
        return blob;
    }

    private static Address utf8At(Address blob, int idx)
    {
        if (lastCp != null)
        {
            return blob.plus((long) lastCp[idx]);
        }
        return cpBody(blob, idx);
    }

    private static boolean utf8Is(Address utf8, byte[] b, int off, int len)
    {
        if (ClassBytes.u2(utf8) != len)
        {
            return false;
        }
        int i = 0;
        while (i < len)
        {
            if (ClassBytes.u1(utf8.plus(2L + i)) != (b[off + i] & 0xFF))
            {
                return false;
            }
            i += 1;
        }
        return true;
    }

    /** Skip a fields or methods table; {@code p} is at its count. */
    private static Address skipMembers(Address p)
    {
        int n = ClassBytes.u2(p);
        p = p.plus(2L);
        int i = 0;
        while (i < n)
        {
            p = skipAttributes(p.plus(6L));
            i += 1;
        }
        return p;
    }

    /** Skip an attribute table; {@code p} is at its count. */
    private static Address skipAttributes(Address p)
    {
        int n = ClassBytes.u2(p);
        p = p.plus(2L);
        int i = 0;
        while (i < n)
        {
            p = p.plus(6L + ClassBytes.u4(p.plus(2L)));
            i += 1;
        }
        return p;
    }

    /** Where {@link #nameBlock} puts the name in its block. NOT 0: the registry reads a name offset of 0 as "no
     *  name" and answers -1, which made every class defined at run time unfindable (measured on the Pi: the
     *  benchmark jar's {@code Run} was refused for a "missing" class that was registered). */
    private static final int NAME_AT = 8;

    /** A raw block holding the name as a Utf8 ({@code u2} length, then the bytes) at {@link #NAME_AT}, which is
     *  the form the registry and the class directory look names up in. A raw block does not move; a
     *  {@code byte[]} can. */
    private static DataReference nameBlock(byte[] name, int off, int len)
    {
        DataReference u = Heap.allocData(NAME_AT + len + 8);
        u.plus(NAME_AT).store((byte) (len >> 8));
        u.plus(NAME_AT + 1).store((byte) len);
        int i = 0;
        while (i < len)
        {
            u.plus(NAME_AT + 2 + i).store(name[off + i]);
            i += 1;
        }
        return u;
    }

    /** Address of the body of constant-pool entry {@code idx} of the classfile at {@code blob}; for
     *  {@code idx} = the pool's count, the address just past the pool (access_flags). */
    private static Address cpBody(Address blob, int idx)
    {
        int n = ClassBytes.u2(blob.plus(8L));
        Address p = blob.plus(10L);
        int i = 1;
        while (i < n)
        {
            int t = ClassBytes.u1(p);
            p = p.plus(1L);
            if (i == idx)
            {
                return p;
            }
            if (t == 1)
            {
                p = p.plus(2L + ClassBytes.u2(p));
            }
            else if (t == 5 || t == 6)
            {
                p = p.plus(8L);
                i += 1;
            }
            else if (t == 15)
            {
                p = p.plus(3L);
            }
            else if (t == 7 || t == 8 || t == 16 || t == 19 || t == 20)
            {
                p = p.plus(2L);
            }
            else
            {
                p = p.plus(4L);
            }
            i += 1;
        }
        return p;
    }

    /** Offset in {@code blob} of its superclass's name Utf8, or 0 for {@code java/lang/Object}. */
    private static int superNameOff(Address blob)
    {
        int n = ClassBytes.u2(blob.plus(8L));
        int superIdx = ClassBytes.u2(cpBody(blob, n).plus(4L));
        if (superIdx == 0)
        {
            return 0;
        }
        int nameIdx = ClassBytes.u2(cpBody(blob, superIdx));
        return (int) (cpBody(blob, nameIdx).toLong() - blob.toLong());
    }
}
