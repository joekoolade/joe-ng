/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-07-18
 */
package compiler;

import asm.CodeBuffer;
import classfile.ClassFile;
import util.Vec;

/**
 * The writer-side driver over the shared {@link Baseline} core: it parses methods
 * with the JDK {@link ClassFile}, drives {@link WriterSymbols} (which records the
 * relocation sites), and packages each result as a {@link CompiledMethod} for
 * {@link writer.ImageBuilder}. All ClassFile-bound resolution lives here or in
 * WriterSymbols; the code generation lives in the core.
 */
public final class BaselineCompiler
{
    /** Resolves an owner class name (e.g. "vm/Cell") to its parsed classfile. */
    public interface ClassResolver extends ClassFile.Resolver
    {
    }

    /**
     * The six per-method relocation lists, bundled so {@link CompiledMethod} stays a
     * small-arity constructor (Baseline's operand stack is 7 registers, so a 9-arg
     * {@code new} overflows — §M5.5b). A mutable no-arg holder rather than a record: the
     * lists start empty and are filled in place, so building one costs no operand slots.
     */
    public static final class Relocations
    {
        private final Vec<CallSite> callSites = new Vec<>();
        private final Vec<TibRef> tibRefs = new Vec<>();
        private final Vec<StrRef> strRefs = new Vec<>();
        private final Vec<StrRef> stringObjs = new Vec<>();       // ldc String -> baked String OBJECT (M8 bake)
        private final Vec<StaticRef> staticRefs = new Vec<>();
        private final Vec<TypeRef> typeRefs = new Vec<>();
        private final Vec<TypeRef> interfaceRefs = new Vec<>();   // interface Type address loads

        public Vec<CallSite> callSites() { return callSites; }
        public Vec<TibRef> tibRefs() { return tibRefs; }
        public Vec<StrRef> strRefs() { return strRefs; }
        public Vec<StrRef> stringObjs() { return stringObjs; }
        public Vec<StaticRef> staticRefs() { return staticRefs; }
        public Vec<TypeRef> typeRefs() { return typeRefs; }
        public Vec<TypeRef> interfaceRefs() { return interfaceRefs; }

        public boolean isEmpty()
        {
            return callSites.isEmpty() && tibRefs.isEmpty() && strRefs.isEmpty() && stringObjs.isEmpty()
                   && staticRefs.isEmpty() && typeRefs.isEmpty() && interfaceRefs.isEmpty();
        }
    }

    /** A single compiled method: its words, relocation fixups, and unwind metadata. */
    public record CompiledMethod(int[] words, Relocations relocs, int frameSize, int gcMapWord,
                                 Vec<HandlerRange> handlers, int[] bcToWord) {}
    /** A try/catch region as word indices, for the writer's machine-PC handler table. */
    public record HandlerRange(int startWord, int endWord, int handlerWord, String catchClass) {}
    /** A {@code BL} site: word index within the method, and the callee key. */
    public record CallSite(int wordIndex, String calleeKey) {}
    /** A reserved TIB-pointer address load ({@code new}) awaiting the class's TIB address. */
    public record TibRef(int wordIndex, int reg, String className) {}
    /** A reserved address load for an interned string literal ({@code ldc}); text is its raw bytes. */
    public record StrRef(int wordIndex, int reg, byte[] text) {}
    /** A reserved address load for a static field ({@code getstatic}/{@code putstatic}). */
    public record StaticRef(int wordIndex, int reg, String fieldKey) {}
    /** A reserved address load for a class's Type ({@code instanceof}/{@code checkcast}). */
    public record TypeRef(int wordIndex, int reg, String className) {}

    private final ClassFile cf;
    private final WriterSymbols syms;   // the writer's Symbols impl; also holds the relocation records
    private final Baseline core;        // the shared, ClassFile-free code generator

    public BaselineCompiler(ClassFile cf)
    {
        this(cf, null);
    }
    public BaselineCompiler(ClassFile cf, ClassResolver resolver)
    {
        this.cf = cf;
        this.syms = new WriterSymbols(cf, resolver);
        this.core = new Baseline(cf.bytes(), cf.cpOff(), cf.cpTag(), syms);
    }

    /**
     * Give the compiled code yieldpoints (frames/GC arc S3); off by default. The image writer turns them on; a
     * self-contained fixture (CompilerTest, the spin image) leaves them off, since a poll is a helper call.
     */
    public BaselineCompiler yieldPolls(boolean on)
    {
        syms.setYieldPolls(on);
        return this;
    }

    /** The writer's {@link Symbols} for {@code cf}, for the optimizing tier's back end (it asks only pure queries --
     *  field offsets, volatility -- so it shares Baseline's answers without sharing its relocation records). */
    public static Symbols writerSymbols(ClassFile cf, ClassResolver resolver)
    {
        WriterSymbols s = new WriterSymbols(cf, resolver);
        s.setYieldPolls(true);                           // as the image writer's Baseline compiles (ImageBuilder)
        return s;
    }

    /**
     * O3-2a: symbols for {@code cf}'s constant pool that record their relocations into {@code into}'s, so an
     * inlined callee's instructions resolve against ITS pool and land in the caller's relocation lists.
     */
    public static Symbols writerSymbols(ClassFile cf, ClassResolver resolver, Symbols into)
    {
        WriterSymbols s = new WriterSymbols(cf, resolver, ((WriterSymbols) into).relocations());
        s.setYieldPolls(true);
        return s;
    }

    /** The relocation records a {@link #writerSymbols} instance collected (call sites, for now). */
    public static Relocations relocationsOf(Symbols s)
    {
        return ((WriterSymbols) s).relocations();
    }

    /** Method key used for call resolution: {@code owner.name+descriptor}. */
    public static String key(String owner, String name, String desc)
    {
        return owner + "." + name + desc;
    }

    /** Compile one method at absolute {@code base}; {@code isEntry} => no frame. */
    public CompiledMethod compileMethod(ClassFile.Method method, long base, boolean isEntry)
    {
        if (method.code == null)
        {
            throw new IllegalStateException("method has no Code: " + method.name);
        }
        ClassFile.ExceptionEntry[] ex = method.exceptions;
        int n = ex.length;
        int[] es = new int[n], ee = new int[n], eh = new int[n], ec = new int[n];
        for (int i = 0; i < n; i++)
        {
            es[i] = ex[i].startPc();
            ee[i] = ex[i].endPc();
            eh[i] = ex[i].handlerPc();
            ec[i] = ex[i].catchType();
        }
        core.setExceptionTable(es, ee, eh, ec, n);
        int[] words = core.compileBody(method.code, method.descOff, method.isStatic, method.isSynchronized,
                                       method.maxLocals, base, isEntry);

        // Zip the core's machine-PC handler ranges with their catch classes.
        Vec<HandlerRange> handlers = new Vec<>();
        for (int i = 0; i < core.handlerCount(); i++)
        {
            String catchClass = ec[i] == 0 ? null : cf.classAt(ec[i]);
            handlers.add(new HandlerRange(core.handlerStartWord(i), core.handlerEndWord(i),
                                          core.handlerWord(i), catchClass));
        }
        // gcMapWord: where the body's reference map (RefMaps) starts, after its last instruction; 0 = none.
        return new CompiledMethod(words, syms.relocations(), core.frameSize(),
                core.gcMapWord(), handlers, core.bcToWord());
    }

    /** Whether the last {@link #compileMethod} body compiled in deep-stack mode (see {@link Baseline#deepStack}). */
    public boolean lastDeepStack()
    {
        return core.deepStack();
    }

    /** Back-compat single-method compile with no real calls (spin/fixtures). */
    public void compile(ClassFile.Method method, CodeBuffer cb)
    {
        CompiledMethod cm = compileMethod(method, cb.base(), false);
        if (!cm.relocs().isEmpty())
        {
            throw new IllegalStateException("compile(Method,CodeBuffer) is for self-contained methods; use ImageBuilder");
        }
        for (int w : cm.words)
        {
            cb.emit(w);
        }
    }
}
