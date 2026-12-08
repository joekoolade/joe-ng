/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-26
 */
package writer;

import classfile.ClassFile;
import classfile.ClassReader;
import compiler.Baseline;
import compiler.BaselineCompiler;
import compiler.BaselineCompiler.CompiledMethod;
import compiler.opt.A64Select;
import compiler.opt.OptCompiler;
import compiler.opt.SsaBuilder;
import util.Vec;

import java.util.HashSet;
import java.util.Set;

/**
 * The writer's side of the optimizing tier (PLAN.md "The optimizing compiler"): which methods it is asked to
 * compile, and the counts the build prints. A method is selected by {@code --opt all}, by a {@code --opt} list
 * entry (an exact key {@code owner.name+desc}, {@code owner.*} for a class's methods, {@code pkg/**} for a package
 * tree), or by carrying {@code @magic.Optimize}. Each selected method's IR is built and verified; from O1-2b the
 * AArch64 back end generates code for the ones it covers, which is installed in place of Baseline's.
 */
final class OptTier
{
    /** The {@code --opt} spec, or null when the flag was not given. */
    static String spec;

    /** A differential check, installed by a test (writer.OptDiff): both tiers' code for each installed method. */
    interface Diff
    {
        void compare(String key, ClassFile cf, ClassFile.Method m, CompiledMethod baseline, CompiledMethod opt,
                     OptCompiler oc, long base);
    }

    static Diff diff;

    private static final compiler.opt.Checks CHECKS = new compiler.opt.HostChecks();   // every image opt method

    private static final Set<String> seen = new HashSet<>();
    private static int accepted;
    private static int rejected;
    /** Interrupt code left on Baseline: magic.Uninterruptible classes and the device ISRs. */
    private static int interruptSkipped;
    /** O2-1: machine instructions DeadCode dropped, and reloads ReloadReuse rewrote, over the installed methods. */
    private static long deadRemoved;
    private static long reloadsReused;
    private static long homesShared;
    private static int malformed;
    private static final int[] byReason = new int[SsaBuilder.REASONS];
    private static final int REPORT_LIMIT = 20;
    private static int installed;
    private static int backMalformed;
    private static int symbolFailures;
    private static final int[] byBack = new int[A64Select.REASONS];
    /** JOENG_OPT_NOEMIT: build and verify only (O1-1's behaviour), install nothing -- a bisection switch. */
    private static final boolean NO_EMIT = System.getenv("JOENG_OPT_NOEMIT") != null;
    /** JOENG_OPT_LIST: name every method whose opt code is installed. */
    private static final boolean LIST = System.getenv("JOENG_OPT_LIST") != null;

    private OptTier()
    {
    }

    static boolean selected(String key, ClassFile.Method m)
    {
        if (m.optimize || collector(key))
        {
            return true;
        }
        if (spec == null)
        {
            return false;
        }
        for (String part : spec.split(","))
        {
            if (matches(part.trim(), key))
            {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(String pat, String key)
    {
        if (pat.equals("all"))
        {
            return true;
        }
        int dot = key.indexOf('.');
        String owner = dot < 0 ? key : key.substring(0, dot);
        if (pat.endsWith("/**"))
        {
            return owner.startsWith(pat.substring(0, pat.length() - 2));
        }
        if (pat.endsWith(".*"))
        {
            return owner.equals(pat.substring(0, pat.length() - 2));
        }
        return key.equals(pat);
    }

    /**
     * Opt-compile {@code m} at {@code base}: build and verify the IR, then (O1-2b) generate AArch64 code. Answers
     * the code to install, or null to fall back to Baseline. Counted once per key -- the writer compiles a method
     * more than once (a sizing pass, then at its address) and the code is position-independent, so every call
     * gives the same answer.
     */
    /** The writer's class resolver, kept for writer.OptDiff's extra (test-only) methods. */
    static BaselineCompiler.ClassResolver lastResolver;

    static CompiledMethod compile(String key, ClassFile cf, ClassFile.Method m, long base, boolean isEntry,
                                  BaselineCompiler.ClassResolver resolver)
    {
        if (m.code == null)
        {
            return null;
        }
        boolean first = seen.add(key);
        lastResolver = resolver;
        INLINE_TABLES.remove(key);                           // replaced below when this compile installs
        PC_BCI.remove(key);
        INLINED_CALLEES.remove(key);
        if ((uninterruptible(cf) && !collector(key)) || m.name.equals("onIrq"))
        {
            // Interrupt code stays on Baseline: a magic.Uninterruptible class is the interrupt path or the
            // scheduler, which run with IRQs masked or switch the stack under them, and onIrq is a device driver's
            // ISR (Cyw43, VirtioNet), run from VMScheduler.schedule through the board's irqDevice.
            // MEASURED on the Pi: the opt Bcm2711Platform.irqAck (code equivalent to Baseline's) left an interrupt
            // active on core 0 (GICC_RPR=0), so its timer and the WiFi SPI were never delivered again and bring-up
            // hung; the cause inside it is not known. The COLLECTOR is the exception (see COLLECTOR).
            if (first)
            {
                interruptSkipped += 1;
            }
            return null;
        }
        ClassFile.ExceptionEntry[] ex = m.exceptions;
        int n = ex.length;
        int[] es = new int[n];
        int[] ee = new int[n];
        int[] eh = new int[n];
        int[] ec = new int[n];
        for (int i = 0; i < n; i++)
        {
            es[i] = ex[i].startPc();
            ee[i] = ex[i].endPc();
            eh[i] = ex[i].handlerPc();
            ec[i] = ex[i].catchType();
        }
        OptCompiler oc = new OptCompiler();
        oc.checks = CHECKS;
        int r;
        try
        {
            r = oc.compile(cf.bytes(), cf.cpOff(), cf.cpTag(), m.code, m.descOff, m.isStatic, m.isSynchronized,
                           m.maxLocals, es, ee, eh, ec, n);
            if (first)
            {
                countFront(key, oc, r);
            }
            if (r == OptCompiler.ACCEPTED && !isEntry && !NO_EMIT)
            {
                compiler.Symbols syms = BaselineCompiler.writerSymbols(cf, resolver);
                int gen;
                try
                {
                    oc.inliner = INLINE ? new Leaves(cf, resolver, key, syms) : null;
                    gen = oc.generateA64(syms, uninterruptible(cf), base, m.code.length);
                }
                catch (RuntimeException e)
                {
                    // A writer symbol query threw (a class the writer cannot resolve): Baseline's compile of this
                    // method throws the same way, and compileOrStub then bakes a resolve stub. Decline, and let it.
                    if (first)
                    {
                        symbolFailures += 1;
                        if (System.getenv("JOENG_OPT_REJECTS") != null)
                        {
                            System.out.println("  opt: declined " + key + ": " + e.getMessage());
                        }
                    }
                    return null;
                }
                if (first)
                {
                    countBack(key, oc, gen);
                    if (gen == OptCompiler.ACCEPTED)
                    {
                        deadRemoved += oc.removed;
                        reloadsReused += oc.reused;
                        homesShared += oc.homesShared;
                    }
                    if (gen == OptCompiler.REJECTED && oc.backReason() == A64Select.R_INTRINSIC
                        && System.getenv("JOENG_OPT_BLOCKERS") != null)
                    {
                        noteIntrinsics(oc, syms);
                    }
                }
                Vec<BaselineCompiler.HandlerRange> handlers = new Vec<>();
                if (gen == OptCompiler.ACCEPTED)
                {
                    for (int i = 0; i < oc.handlerCount(); i++)
                    {
                        int ct = ec[oc.handlerEntry(i)];
                        handlers.add(new BaselineCompiler.HandlerRange(oc.handlerStartWord(i), oc.handlerEndWord(i),
                                     oc.handlerWord(i), ct == 0 ? null : cf.classAt(ct)));
                    }
                }
                if (gen == OptCompiler.ACCEPTED && first && diff != null)
                {
                    CompiledMethod bl = new BaselineCompiler(cf, resolver).yieldPolls(true)
                            .compileMethod(m, base, false);
                    diff.compare(key, cf, m, bl, new CompiledMethod(oc.words(), BaselineCompiler.relocationsOf(syms),
                                 oc.frameSize(), oc.gcMapWord(), handlers, oc.bcToWord()), oc, base);
                }
                if (gen == OptCompiler.ACCEPTED)
                {
                    if (first)
                    {
                        installed += 1;
                        if (LIST)
                        {
                            System.out.println("  opt: installed " + key + " (" + oc.words().length + " words)");
                        }
                    }
                    PC_BCI.put(key, oc.pcBci());
                    // O3-3: an inlined DISPATCH adds nothing: a dispatch never named its target to the worklist
                    // (vtable slots do), so the image's method set stays what it was
                    Leaves lv = oc.inliner instanceof Leaves l ? l : null;
                    java.util.ArrayList<String> ikv = new java.util.ArrayList<>();
                    for (int i = 0; i < oc.inlinedCps.length; i++)
                    {
                        int icp = oc.inlinedCps[i];
                        if (lv != null && lv.virtualCps.contains(icp) && !lv.directCps.contains(icp))
                        {
                            continue;
                        }
                        ClassFile.MemberRef mr = cf.memberRef(oc.inlinedCps[i]);
                        ikv.add(mr.owner() + "." + mr.name() + mr.descriptor());
                    }
                    String[] ik = new String[ikv.size()];
                    for (int i = 0; i < ik.length; i++)
                    {
                        ik[i] = ikv.get(i);
                    }
                    INLINED_CALLEES.put(key, ik);
                    InlineTable it = inlineTable(cf, m, oc);
                    if (it != null)
                    {
                        INLINE_TABLES.put(key, it);
                        if (first && System.getenv("JOENG_OPT_INLINES") != null)
                        {
                            for (int s = 0; s < it.name().length; s++)
                            {
                                System.out.println("  opt: inline " + key + " <- " + it.name()[s] + " (line "
                                                   + it.callLine()[s] + ", parent " + it.parent()[s] + ")");
                            }
                        }
                    }
                    return new CompiledMethod(oc.words(), BaselineCompiler.relocationsOf(syms), oc.frameSize(),
                                              oc.gcMapWord(), handlers, oc.bcToWord());
                }
            }
        }
        catch (RuntimeException e)
        {
            if (first)
            {
                malformed += 1;
                if (malformed <= REPORT_LIMIT)
                {
                    System.out.println("  opt: CRASH " + key + ": " + e);
                    e.printStackTrace(System.out);
                }
            }
            return null;
        }
        return null;
    }

    private static void countFront(String key, OptCompiler oc, int r)
    {
        if (r == OptCompiler.ACCEPTED)
        {
            accepted += 1;
        }
        else if (r == OptCompiler.REJECTED)
        {
            rejected += 1;
            byReason[oc.reason()] += 1;
            if (System.getenv("JOENG_OPT_REJECTS") != null)
            {
                System.out.println("  opt: rejected " + key + " @" + oc.reasonBci() + ": "
                                   + SsaBuilder.reasonName(oc.reason()));
            }
        }
        else
        {
            malformed += 1;
            if (malformed <= REPORT_LIMIT)
            {
                System.out.println("  opt: MALFORMED " + key + ": " + oc.error());
                if (System.getenv("JOENG_OPT_DUMP") != null)
                {
                    System.out.print(oc.graph().dump());
                }
            }
        }
    }

    /** JOENG_OPT_BLOCKERS: per intrinsic id, the methods declined for intrinsics that use it (-1 = a special call that
     *  is not a Magic/unboxed intrinsic: Math.multiplyHigh, getCallerClass, a MethodHandle call). */
    private static final java.util.TreeMap<Integer, Integer> intrinsicUse = new java.util.TreeMap<>();

    private static void noteIntrinsics(OptCompiler oc, compiler.Symbols syms)
    {
        java.util.HashSet<Integer> ids = new java.util.HashSet<>();
        compiler.opt.Graph g = oc.graph();
        for (int b = 0; b < g.nBlocks; b++)
        {
            compiler.opt.Block blk = g.blocks[b];
            for (int i = 0; i < blk.nCode; i++)
            {
                compiler.opt.Instr x = blk.code[i];
                if (x.op == compiler.opt.Op.INVOKE && x.aux2 != 0xBA)
                {
                    int cp = (int) x.aux;
                    if (syms.isIntrinsicCall(cp))
                    {
                        ids.add(syms.intrinsicId(cp));
                    }
                    else if (syms.mathIntrinsicId(cp) >= 0 || syms.isGetCallerClass(cp))
                    {
                        ids.add(-1);
                    }
                }
            }
        }
        for (int id : ids)
        {
            intrinsicUse.merge(id, 1, Integer::sum);
        }
    }

    private static void countBack(String key, OptCompiler oc, int gen)
    {
        if (gen == OptCompiler.REJECTED)
        {
            byBack[oc.backReason()] += 1;
        }
        else if (gen == OptCompiler.MALFORMED)
        {
            backMalformed += 1;
            if (backMalformed <= REPORT_LIMIT)
            {
                System.out.println("  opt: BAD ALLOCATION " + key + ": " + oc.error());
            }
        }
    }

    /** O3-1: inline leaf callees (on by default; JOENG_OPT_INLINE=0 turns it off for an A/B). */
    static final boolean INLINE = !"0".equals(System.getenv("JOENG_OPT_INLINE"));
    /** The largest callee inlined, in bytecode bytes (HotSpot's MaxInlineSize). */
    static final int INLINE_MAX = 35;
    private static long inlinedCalls;
    /** O3-3: of {@link #inlinedCalls}, invokevirtuals that bind statically. */
    private static long inlinedVirtual;
    /** O3-3: inline invokevirtuals that bind statically; {@code JOENG_OPT_INLINE_VIRTUAL=0} turns it off. */
    static final boolean INLINE_VIRTUAL = !"0".equals(System.getenv("JOENG_OPT_INLINE_VIRTUAL"));

    /**
     * O3-3: whether a method is in the image anyway -- compiled, not a trap stub (the writer sets it; null: no
     * image, every callee qualifies). A dispatch target is reached by no call relocation: a java.base vtable slot
     * nothing calls directly bakes as a stub, and inlining its body would pull ITS callees and statics in (one
     * such body baked ReferenceQueue.NULL_QUEUE, which the static snapshot cannot read). As Graal native-image
     * inlines only within the reachable set it has already computed, a virtual callee inlines only when the
     * image holds it -- so inlining changes the image's contents in neither direction.
     */
    static java.util.function.Predicate<String> inImage;

    /** O3-3: each (caller, cp)'s answer, from the caller's first compile: every later pass must agree with it
     *  (the sizing pass and the one at the address), whatever was compiled in between. */
    private static final java.util.HashMap<String, Boolean> VIRTUAL_DECIDED = new java.util.HashMap<>();
    /** O3-2c: also inline callees that CALL (on by default; JOENG_OPT_INLINE_CALLS=0 turns it off for an A/B). */
    static final boolean INLINE_CALLS = !"0".equals(System.getenv("JOENG_OPT_INLINE_CALLS"));
    private static long inlinedNonLeaf;
    /** Bisecting aids for non-leaf inlining: caller-key prefixes (comma list), and a caller-key hash range lo-hi
     *  over (hashCode & 0xFFFF). Unset: every caller. */
    private static final String CALLS_KEYS = System.getenv("JOENG_OPT_INLINE_CALLS_KEYS");
    private static final String CALLS_HASH = System.getenv("JOENG_OPT_INLINE_CALLS_HASH");

    static boolean callerSelected(String key)
    {
        if (CALLS_KEYS != null)
        {
            boolean any = false;
            for (String p : CALLS_KEYS.split(","))
            {
                if (key.startsWith(p))
                {
                    any = true;
                }
            }
            if (!any)
            {
                return false;
            }
        }
        if (CALLS_HASH != null)
        {
            int dash = CALLS_HASH.indexOf('-');
            int lo = Integer.parseInt(CALLS_HASH.substring(0, dash));
            int hi = Integer.parseInt(CALLS_HASH.substring(dash + 1));
            int h = key.hashCode() & 0xFFFF;
            return h >= lo && h < hi;
        }
        return true;
    }

    /**
     * O3-2b, per installed method key: its inline table, or absent when nothing was inlined. Each compile of a key
     * replaces its entry, so it describes the words the writer installed last (as the line table does).
     */
    static final java.util.HashMap<String, InlineTable> INLINE_TABLES = new java.util.HashMap<>();
    /**
     * Per installed opt method key: its {word, bci} map in code order, which its line table is built from.
     * bcToWord cannot give it: it is in bci order, and an opt layout puts blocks out of bci order (a switch's
     * cases), so its monotone filter dropped entries and a pc took an earlier case's line (List.of: 1165 for 1171).
     */
    static final java.util.HashMap<String, int[]> PC_BCI = new java.util.HashMap<>();
    /** O3-2c, per installed opt method key: the keys of the calls it inlined, which the writer still compiles. */
    static final java.util.HashMap<String, String[]> INLINED_CALLEES = new java.util.HashMap<>();

    /** An inlined callee's identity: a class and one of its methods (MFunc.callee). */
    record Callee(ClassFile cf, ClassFile.Method m)
    {
        String symbol()
        {
            return cf.thisClassName() + "." + m.name;
        }

        String source()
        {
            String s = cf.sourceFile();
            return s == null ? "" : s;
        }
    }

    /**
     * O3-2b: the writer's form of an opt method's inline metadata, its source lines resolved. Per site: the callee's
     * {@code owner/Class.method} and source file, its parent site (-1: the method itself) and the line of the call
     * in that parent. Per range: words [start, end), the innermost site they came from, and the line there.
     */
    record InlineTable(String[] name, String[] source, int[] parent, int[] callLine,
                       int[] start, int[] end, int[] site, int[] line)
    {
    }

    private static final byte[] LNT = "LineNumberTable".getBytes();

    /** The source line of {@code bci} in {@code m}, or -1 (no table). */
    static int lineOf(ClassFile cf, ClassFile.Method m, int bci)
    {
        if (m.code == null || m.codeBodyOff < 0 || bci < 0)
        {
            return -1;
        }
        int lnt = classfile.ClassReader.lineNumberTableOff(cf.bytes(), cf.cpOff(), m.codeBodyOff, LNT);
        return lnt < 0 ? -1 : classfile.ClassReader.lineForBci(cf.bytes(), lnt, bci);
    }

    /** The table for what {@code oc} just emitted for {@code m}, or null when it inlined nothing. */
    static InlineTable inlineTable(ClassFile cf, ClassFile.Method m, compiler.opt.OptCompiler oc)
    {
        compiler.opt.OptCompiler.InlineRanges r = oc.inline();
        if (r == null || r.nSites == 0)
        {
            return null;
        }
        int ns = r.nSites;
        String[] name = new String[ns];
        String[] source = new String[ns];
        int[] parent = new int[ns];
        int[] callLine = new int[ns];
        for (int s = 0; s < ns; s++)
        {
            Callee c = (Callee) r.siteCallee[s];
            name[s] = c.symbol();
            source[s] = c.source();
            parent[s] = r.siteParent[s];
            callLine[s] = parent[s] < 0 ? lineOf(cf, m, r.siteCallBci[s])
                                        : lineOf(((Callee) r.siteCallee[parent[s]]).cf(),
                                                 ((Callee) r.siteCallee[parent[s]]).m(), r.siteCallBci[s]);
        }
        int n = r.n;
        int[] start = new int[n];
        int[] end = new int[n];
        int[] site = new int[n];
        int[] line = new int[n];
        for (int k = 0; k < n; k++)
        {
            Callee c = (Callee) r.siteCallee[r.site[k]];
            start[k] = r.start[k];
            end[k] = r.end[k];
            site[k] = r.site[k];
            line[k] = lineOf(c.cf(), c.m(), r.bci[k]);
        }
        return new InlineTable(name, source, parent, callLine, start, end, site, line);
    }

    /**
     * The writer's {@link compiler.opt.CalleeBodies}: resolve a direct call's Methodref, and offer the callee's
     * selected body when it is a LEAF that inlining cannot change the meaning of:
     * <ul>
     * <li>the method is DECLARED in the named class -- static for invokestatic; for invokespecial, which is
     *     non-virtual by definition, whatever is declared there -- and has code, no handlers, no monitor, at most
     *     {@link #INLINE_MAX} bytes;</li>
     * <li>class initialization is not skipped: the callee is in the caller's class (initialized: its code is
     *     running), or no class in its superclass chain has a {@code <clinit>} (invokestatic, and a lazily compiled
     *     callee's first call, would run one);</li>
     * <li>it is not interrupt code (a magic.Uninterruptible class, an onIrq ISR: they stay Baseline);</li>
     * <li>it selects as a leaf. A callee from another class resolves its constant-pool operands through its own
     *     class's symbols (MInstr.pool, O3-2a), which record into the caller's relocations.</li>
     * </ul>
     */
    private static final class Leaves implements compiler.opt.CalleeBodies
    {
        private final ClassFile cf;
        private final BaselineCompiler.ClassResolver resolver;
        private final String callerKey;
        private final compiler.Symbols callerSyms;

        Leaves(ClassFile cf, BaselineCompiler.ClassResolver resolver, String callerKey, compiler.Symbols callerSyms)
        {
            this.cf = cf;
            this.resolver = resolver;
            this.callerKey = callerKey;
            this.callerSyms = callerSyms;
        }

        public compiler.opt.MFunc leafBody(int cp, boolean hasReceiver)
        {
            ClassFile.MemberRef r;
            try
            {
                r = cf.memberRef(cp);
            }
            catch (RuntimeException e)
            {
                return null;
            }
            boolean same = r.owner().equals(cf.thisClassName());
            ClassFile ccf = same ? cf : resolver.resolve(r.owner());
            if (ccf == null || r.name().equals("<clinit>") || (r.name() + r.descriptor()).equals(callerKey.substring(callerKey.indexOf('.') + 1)) && same)
            {
                return null;                                 // unresolvable, or the caller itself (recursion)
            }
            ClassFile.Method m = null;
            for (ClassFile.Method c : ccf.methods())
            {
                if (c.name.equals(r.name()) && c.descriptor.equals(r.descriptor()))
                {
                    m = c;
                }
            }
            if (m == null || m.isStatic == hasReceiver || (!same && clinitInChain(ccf)))
            {
                return null;
            }
            compiler.opt.MFunc g = body(ccf, m, same);
            if (g != null)
            {
                directCps.add(cp);
            }
            return g;
        }

        /** The Methodref cps {@link #leafBody} offered. */
        final java.util.HashSet<Integer> directCps = new java.util.HashSet<>();

        /** O3-3: the Methodref cps {@link #virtualBody} offered (their callees stay dispatched: see OptTier). */
        final java.util.HashSet<Integer> virtualCps = new java.util.HashSet<>();

        /**
         * O3-3: an invokevirtual that binds statically. Lookup (JVMS 5.4.3.3) walks the named class and its
         * superclasses; the method it finds is the one every receiver runs when it is private (JVMS 6.5: selected
         * as resolved), final (no subclass overrides it), or the named class is final (the receiver's class IS that
         * class). An interface default it would fall through to, an abstract method or an interface owner: no.
         * No class-initialization rule: a receiver exists, so its class has been initialized (JVMS 5.5), and an
         * invokevirtual initializes nothing.
         */
        public compiler.opt.MFunc virtualBody(int cp)
        {
            if (!INLINE_VIRTUAL)
            {
                return null;
            }
            ClassFile.MemberRef r;
            try
            {
                r = cf.memberRef(cp);
            }
            catch (RuntimeException e)
            {
                return null;
            }
            ClassFile named = r.owner().equals(cf.thisClassName()) ? cf : resolver.resolve(r.owner());
            if (named == null || named.isInterface() || r.name().startsWith("<"))
            {
                return null;
            }
            ClassFile k = named;
            ClassFile.Method m = null;
            int guard = 0;
            while (k != null && m == null && guard < 32)
            {
                for (ClassFile.Method c : k.methods())
                {
                    if (c.name.equals(r.name()) && c.descriptor.equals(r.descriptor()) && !c.isStatic)
                    {
                        m = c;
                    }
                }
                if (m == null)
                {
                    String sup = k.superClassName();
                    k = sup == null ? null : resolver.resolve(sup);
                }
                guard += 1;
            }
            if (m == null || !(m.isFinal || named.isFinal() || (m.isPrivate && k == named)))
            {
                return null;
            }
            boolean same = k.thisClassName().equals(cf.thisClassName());
            if (same && (r.name() + r.descriptor()).equals(callerKey.substring(callerKey.indexOf('.') + 1)))
            {
                return null;                                 // the caller itself (recursion)
            }
            String decided = callerKey + "#" + cp;
            Boolean ok = VIRTUAL_DECIDED.get(decided);
            if (ok == null)
            {
                ok = inImage == null || inImage.test(k.thisClassName() + "." + m.name + m.descriptor);
                VIRTUAL_DECIDED.put(decided, ok);
            }
            if (!ok)
            {
                return null;
            }
            compiler.opt.MFunc g = body(k, m, same);
            if (g != null)
            {
                virtualCps.add(cp);
                inlinedVirtual += 1;
            }
            return g;
        }

        /** {@code m} of {@code ccf}, selected, when it may be inlined at all (size, handlers, monitor, interrupt
         *  code, and a callee that calls only under {@link #callsOk}). */
        private compiler.opt.MFunc body(ClassFile ccf, ClassFile.Method m, boolean same)
        {
            if (m.code == null || m.code.length > INLINE_MAX || m.exceptions.length > 0 || m.isSynchronized
                || m.name.equals("onIrq")
                || (uninterruptible(ccf) && !(collector(ccf.thisClassName()) && collector(cf.thisClassName()))))
            {
                return null;
            }
            OptCompiler oc = new OptCompiler();
            oc.checks = CHECKS;
            int[] none = new int[0];
            if (oc.compile(ccf.bytes(), ccf.cpOff(), ccf.cpTag(), m.code, m.descOff, m.isStatic, false, m.maxLocals,
                           none, none, none, none, 0) != OptCompiler.ACCEPTED)
            {
                return null;
            }
            // O3-2a: a callee from another class resolves through ITS pool, recording into the caller's relocations
            compiler.Symbols csyms = same ? callerSyms : BaselineCompiler.writerSymbols(ccf, resolver, callerSyms);
            // The body runs in the CALLER's context, so the caller's mode governs it: inlined into the collector
            // (Uninterruptible) it takes no yieldpoint at its loop headers. Selected with false, every loop of a body
            // inlined into Nursery/VMGc/PreciseTrace polled -- a task switch possible mid-collection, with the world
            // stopped. Found by OptDiff (RELOCATIONS: opt called VMScheduler.yieldpoint, Baseline did not).
            compiler.opt.A64Select sel = new compiler.opt.A64Select(oc.graph(), csyms, uninterruptible(cf));
            sel.noStackCheck = true;                         // an inlined body: the caller's prologue checks
            compiler.opt.MFunc g;
            try
            {
                g = sel.select();
            }
            catch (RuntimeException e)
            {
                return null;
            }
            if (g == null || (sel.nonLeaf && !(INLINE_CALLS && callsOk(ccf, m))))
            {
                return null;
            }
            g.callee = new Callee(ccf, m);
            if (!same)
            {
                setPool(g, csyms);
            }
            inlinedCalls += 1;
            if (sel.nonLeaf)
            {
                inlinedNonLeaf += 1;
            }
            return g;
        }

        /**
         * O3-2b: whether a callee that calls may be inlined. Not a Throwable's constructor: a trace's capture
         * drops the exception's constructor FRAMES (Loader's frame classifier), and an inlined one would leave
         * its element in the caller's frame. (A callee that reads its own frame -- sp, the link register,
         * getCallerClass -- never gets here: the opt tier rejects those intrinsics.)
         */
        private boolean callsOk(ClassFile c, ClassFile.Method m)
        {
            return !(m.name.equals("<init>") && isThrowable(c)) && callerSelected(callerKey);
        }

        private boolean isThrowable(ClassFile c)
        {
            ClassFile k = c;
            int guard = 0;
            while (k != null && guard < 32)
            {
                if (k.thisClassName().equals("java/lang/Throwable"))
                {
                    return true;
                }
                String sup = k.superClassName();
                if (sup == null)
                {
                    return false;
                }
                k = resolver.resolve(sup);
                guard += 1;
            }
            return true;                                     // unresolvable: assume it is
        }

        private boolean clinitInChain(ClassFile c)
        {
            ClassFile k = c;
            int guard = 0;
            while (k != null && guard < 32)
            {
                for (ClassFile.Method x : k.methods())
                {
                    if (x.name.equals("<clinit>"))
                    {
                        return true;
                    }
                }
                String sup = k.superClassName();
                if (sup == null || sup.equals("java/lang/Object"))
                {
                    return false;
                }
                k = resolver.resolve(sup);
                guard += 1;
            }
            return true;                                     // an unresolvable super: assume it initializes
        }

        /** Mark every instruction of a cross-class body to resolve through that class's symbols. */
        private static void setPool(compiler.opt.MFunc g, compiler.Symbols pool)
        {
            for (int b = 0; b < g.nBlocks; b++)
            {
                compiler.opt.MBlock blk = g.blocks[b];
                for (int i = 0; i < blk.n; i++)
                {
                    if (blk.code[i].pool == null)
                    {
                        blk.code[i].pool = pool;
                    }
                }
            }
        }
    }

    /**
     * The COLLECTOR is opt-compiled in every image, with or without {@code --opt} (2026-12-05). Its classes are
     * {@code magic.Uninterruptible}, and the rule above kept all such code on Baseline after one interrupt-path
     * failure (irqAck) -- but nothing about the opt tier is unsafe for it: A64Select's uninterruptible mode leaves
     * out the yield polls, the stack check and the trap-based checks exactly as Baseline does. MEASURED (AWFY Havlak,
     * 10 iterations, solo on the Pi): 47.6 -> 41.3 s, minor phases 12.5 -> 9.3 s, full-collection pauses 9.4 ->
     * 7.0 s; it is half GC, and Baseline made every slot scanned a call. A collector body is inlined only into
     * another collector method, so its uninterruptible code never lands in an interruptible caller.
     *
     * <p>{@code vm/RawCopy} joins it (2026-12-07): the raw array copy behind {@code System.arraycopy}, uninterruptible
     * only so no collection can fall between its address arithmetic and its stores -- not interrupt code. On Baseline
     * its same-type fast path ({@code primFast}, {@code copyBytes}) was the top of AWFY Json's one-byte
     * {@code String.substring} copies on the Pi suite profile.
     */
    private static final String[] COLLECTOR = { "vm/Nursery", "vm/VMGc", "vm/PreciseTrace", "vm/RawCopy" };

    /** Whether {@code keyOrOwner} (a method key {@code owner.name+desc}, or a class name) is the collector's. */
    static boolean collector(String keyOrOwner)
    {
        int dot = keyOrOwner.indexOf('.');
        String owner = dot < 0 ? keyOrOwner : keyOrOwner.substring(0, dot);
        for (String c : COLLECTOR)
        {
            if (c.equals(owner))
            {
                return true;
            }
        }
        return false;
    }

    /** As Baseline decides it: the class implements {@code magic.Uninterruptible} directly (no yieldpoints). */
    private static boolean uninterruptible(ClassFile cf)
    {
        int afterCp = ClassReader.afterCp(cf.bytes(), cf.cpOff(), cf.cpTag());
        return ClassReader.implementsDirectly(cf.bytes(), cf.cpOff(), afterCp, Baseline.UNINTERRUPTIBLE_HASH);
    }

    /** The build's summary line, when the tier was asked for anything. */
    static void report()
    {
        if (seen.isEmpty())
        {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("opt: built=").append(accepted + malformed).append(" verified=").append(accepted)
          .append(" malformed=").append(malformed).append(" rejected=").append(rejected)
          .append(" installed=").append(installed).append(" badAlloc=").append(backMalformed)
          .append(" symbolQueryFailed=").append(symbolFailures)
          .append(" interrupt=").append(interruptSkipped)
          .append(" deadCode=").append(deadRemoved).append(" reloadsReused=").append(reloadsReused)
          .append(" homesShared=").append(homesShared)
          .append(" inlined=").append(inlinedCalls).append(" nonLeaf=").append(inlinedNonLeaf)
          .append(" virtual=").append(inlinedVirtual);
        for (int i = 1; i < byReason.length; i++)
        {
            if (byReason[i] > 0)
            {
                sb.append(" [").append(SsaBuilder.reasonName(i)).append('=').append(byReason[i]).append(']');
            }
        }
        sb.append(" | back end declined:");
        for (int i = 1; i < byBack.length; i++)
        {
            if (byBack[i] > 0)
            {
                sb.append(" [").append(A64Select.reasonName(i)).append('=').append(byBack[i]).append(']');
            }
        }
        System.out.println(sb);
        if (System.getenv("JOENG_OPT_BLOCKERS") != null)
        {
            StringBuilder bl = new StringBuilder("opt: first blocking op:");
            for (int i = 0; i < A64Select.BLOCKED_BY.length; i++)
            {
                if (A64Select.BLOCKED_BY[i] > 0)
                {
                    bl.append(' ').append(compiler.opt.Op.name(i)).append('=').append(A64Select.BLOCKED_BY[i]);
                }
            }
            System.out.println(bl);
            StringBuilder iu = new StringBuilder("opt: intrinsic ids in methods declined for intrinsics (id=methods):");
            for (var e : intrinsicUse.entrySet())
            {
                iu.append(' ').append(e.getKey()).append('=').append(e.getValue());
            }
            System.out.println(iu);
        }
    }
}
