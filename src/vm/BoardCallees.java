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

import compiler.Symbols;
import compiler.opt.A64Select;
import compiler.opt.CalleeBodies;
import compiler.opt.MFunc;
import compiler.opt.OptCompiler;
import magic.Address;

/**
 * The board's {@link CalleeBodies} (O4-3a): what the optimizing tier may inline into a board compile. SAME-CLASS
 * callees only -- they resolve through the caller's own constant pool and the board's one {@link Symbols}, which
 * reads the loader's single class context; a callee in another class needs a context of its own (O4-3b). The rules
 * are the writer's ({@code writer.OptTier.Leaves}):
 * <ul>
 * <li>a direct call (invokestatic, invokespecial) of a method declared in this class, or an invokevirtual that
 *     BINDS statically -- the method is declared here and is private or final, or the class is final -- so no class
 *     loaded later can override it;</li>
 * <li>not the caller itself, at most {@link #INLINE_MAX} bytecode bytes, no handlers, not synchronized;</li>
 * <li>no class-initialization rule to keep: the callee's class is the caller's, initialized since its code runs;</li>
 * <li>a callee that calls is inlined too, except a constructor: a Throwable's constructor frames are dropped from
 *     a captured trace by frame, and an inlined one would leave its element in the caller's frame (the writer
 *     checks for a Throwable; the board declines every calling {@code <init>} rather than walk the hierarchy).</li>
 * </ul>
 * A site's callee identity ({@link MFunc#callee}) is {@code int[]{nameOff, codeOff}} in the current class blob.
 */
final class BoardCallees implements CalleeBodies
{
    /** The largest callee inlined, in bytecode bytes: HotSpot's {@code MaxInlineSize}, as the writer's. */
    static final int INLINE_MAX = 35;

    static int inlined;           // callee bodies offered and taken
    static int inlinedVirtual;    // ... of them, invokevirtuals that bind statically

    private final long callerCode;
    private final Symbols syms;

    BoardCallees(long callerCode, Symbols syms)
    {
        this.callerCode = callerCode;
        this.syms = syms;
    }

    public MFunc leafBody(int cp, boolean hasReceiver)
    {
        FoundMethod f = Loader.calleeOf(cp);
        if (f == null || f.code == callerCode || (f.isStatic != 0) == hasReceiver)
        {
            return null;
        }
        return body(f, Loader.mrefNameOff(cp));
    }

    public MFunc virtualBody(int cp)
    {
        FoundMethod f = Loader.calleeOf(cp);
        if (f == null || f.code == callerCode || f.isStatic != 0)
        {
            return null;
        }
        int nameOff = Loader.mrefNameOff(cp);
        if (Loader.gView.base.toAddress().plus(nameOff + 2).loadUnsignedByte() == 0x3C)
        {
            return null;                                // <init>: never a virtual call
        }
        boolean finalClass = (Loader.gView.accessFlags & 0x0010) != 0;
        if ((f.access & 0x0012) == 0 && !finalClass)
        {
            return null;                                // neither private nor final: a subclass may override it
        }
        MFunc g = body(f, nameOff);
        if (g != null)
        {
            inlinedVirtual += 1;
        }
        return g;
    }

    /** {@code f}'s body, selected, when it may be inlined at all; else null. */
    private MFunc body(FoundMethod f, int nameOff)
    {
        int len = ClassBytes.codeLength(f.code);
        if (len > INLINE_MAX || f.isSync != 0 || ClassBytes.u2(f.code + len) != 0)
        {
            return null;                                // too big, a monitor, or handlers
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
            g = sel.select();
            if (g == null)
            {
                return null;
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
        int[] id = new int[2];
        id[0] = nameOff;
        id[1] = off;
        g.callee = id;
        inlined += 1;
        return g;
    }
}
