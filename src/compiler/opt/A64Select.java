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
package compiler.opt;

import compiler.Symbols;
import objectmodel.ObjectModel;

/**
 * AArch64 instruction selection: the IR into machine IR, ONE machine instruction per A64 instruction (or per fixed
 * sequence that reads every operand before it writes its result), so the allocator's "uses read before defs are
 * written" holds of the code as emitted.
 *
 * <p>It produces exactly what Baseline computes in the writer, where {@code implicitChecks()} is off: no null,
 * bounds or divide-by-zero tests (a zero divisor answers 0 from {@code sdiv}, as Baseline's does), ints kept
 * sign-extended in their 64-bit registers, every field an 8-byte slot, a volatile load followed by
 * {@code dmb ish}.
 *
 * <p>Covered (O1-2b, O1-3a): ints, longs, references and the word types; arithmetic, shifts, compares, branches,
 * switches, field and array loads; DIRECT calls (invokestatic, invokespecial) through the same {@link Symbols}
 * seam as Baseline, with yieldpoints where Baseline puts them (the prologue of a method that calls or loops, and
 * every loop header, unless the class is {@code Uninterruptible}). Since: dispatch (O1-3b), statics, stores and the
 * barrier (O1-4a), allocation and type checks (O1-4b), the call-free intrinsics (O1-6a).
 *
 * <p>O1-5, exceptions. A method with a handler mirrors every bytecode local in a HOME frame slot -- one per local and
 * GC kind, so a reference home only ever holds a reference, and the null the prologue stores before anything can
 * collect: the GC map types the reference homes at every site with no flow analysis. A handler block is entered with
 * nothing but the exception in x9 ({@link #EXC_REG}, where {@code Magic.resume} leaves it) and loads its locals from
 * the homes. {@code athrow} is Baseline's throwStored; the machine-PC handler ranges are the runs of blocks a try
 * range covers, per exception-table entry in table order. {@code monitorenter}/{@code monitorexit} are the
 * helper calls Baseline makes (the writer has no such helper, so a method with a synchronized block is declined as
 * Baseline's compile of it fails); a synchronized METHOD takes no monitor in the writer, as in Baseline. Not yet:
 * the calling and system intrinsics, invokedynamic and default-method dispatch, floats.
 */
public final class A64Select
{
    // A64 machine opcodes (the target's own; >= 0)
    public static final int LIMM = 0;        // defs[0] = imm
    public static final int ADD = 1;         // x-form d = a op b
    public static final int SUB = 2;
    public static final int MUL = 3;
    public static final int SDIV = 4;
    public static final int AND = 5;
    public static final int ORR = 6;
    public static final int EOR = 7;
    public static final int LSLV = 8;
    public static final int LSRV = 9;
    public static final int ASRV = 10;
    public static final int MSUB = 11;       // d = uses[2] - uses[0] * uses[1]
    public static final int NEG = 12;
    public static final int SXTW = 13;
    public static final int SXTB = 14;
    public static final int SXTH = 15;
    public static final int UXTH = 16;
    public static final int UXTW = 17;
    public static final int ANDLOW = 18;     // d = a & ((1 << imm) - 1)
    public static final int LCMP = 19;       // d = -1/0/1
    public static final int ADDI = 20;       // d = a + imm
    public static final int ADDLSL = 21;     // d = a + (b << imm)
    public static final int LDRX = 22;       // d = [a + imm]; aux 1 = volatile (dmb ish after)
    public static final int LDRSB = 23;      // d = [a]
    public static final int LDRH = 24;
    public static final int LDRSH = 25;
    public static final int LDRSW = 26;
    public static final int PARAMS = 27;     // defs = the arguments (pinned to x0..)
    public static final int BCMP = 28;       // term: compare uses[0] with uses[1] (or 0), b.cond aux
    public static final int CBZ = 29;        // term: uses[0] == 0
    public static final int CBNZ = 30;
    public static final int SWITCH = 31;     // term: keys; targets[0] = default
    public static final int RET = 32;        // term: uses[0] in x0, or nothing
    public static final int CALL = 33;       // a direct call: aux = Methodref cp, imm 1 = has a receiver; args pinned
                                             //   to x0.., the result to x0, destroys every caller-saved register
    public static final int YIELD = 34;      // a yieldpoint: poll the request word, call the helper when it is set
    public static final int VCALL = 35;      // vtable dispatch: imm = the vtable slot; as CALL otherwise
    public static final int ICALL = 36;      // itable dispatch: aux = InterfaceMethodref cp, imm = the itable slot
    public static final int HCALL = 37;      // a VM helper call: aux = the Symbols helper id; imm THIN_ENTER or
                                             //   THIN_EXIT: the thin lock's fast path first, the call only if it fails
    public static final long THIN_ENTER = 1L;
    public static final long THIN_EXIT = 2L;
    public static final int STATICADDR = 38; // defs[0] = the address of the static at Fieldref aux (relocated)
    public static final int STRX = 39;       // [uses[0] + imm] = uses[1]
    public static final int STRB = 40;       // [uses[0]] = uses[1], one byte
    public static final int STRH = 41;
    public static final int STRW = 42;
    public static final int DMB = 43;        // dmb ish (a volatile access's fence)
    public static final int BARRIER = 44;    // the write barrier: uses = object (or slot address), value -- both
                                             //   copies that die here, since the barrier overwrites them; aux 1 = slot log
    public static final int LDCSTR = 45;     // defs[0] = the String literal at cp aux (relocated)
    public static final int LDCCLASS = 46;   // defs[0] = the class literal at cp aux (relocated)
    public static final int CSET = 47;       // defs[0] = (uses[0] cmp uses[1] (or #0)) ? 1 : 0, condition aux
    public static final int UBNOT = 48;      // defs[0] = ~uses[0]
    public static final int LDRB = 49;       // defs[0] = [uses[0]], one byte zero-extended
    public static final int SMULH = 50;      // defs[0] = high 64 bits of uses[0] * uses[1], signed
    public static final int UMULH = 51;      // ... unsigned
    public static final int FENCE = 52;      // aux 0 = dsb sy, 1 = isb, 2 = wfe, 3 = sev, 4 = ic iallu, 5 = tlbi vmalle1
    public static final int MRS = 53;        // defs[0] = the system register aux
    public static final int TIBSTORE = 54;   // header.tib of uses[0] = the TIB of class cp aux (relocated, via x16)
    public static final int TAGARRAY = 55;   // the array uses[0] gets its array Type: aux = atype or element cp,
                                             //   imm 1 = a reference array (Symbols.tagArray)
    public static final int TAGUNBOXED = 56; // ... retyped for an unboxed array's owner (Symbols.tagUnboxedArray)
    public static final int TYPEADDR = 57;   // defs[0] = the Type of class cp aux (relocated)
    public static final int DESCADDR = 58;   // defs[0] = the {u2 len}{bytes} descriptor of array class cp aux
    public static final int HSTORE = 59;     // home slot aux = uses[0] (a bytecode local's store, O1-5)
    public static final int HLOAD = 60;      // defs[0] = home slot aux (a handler's local)
    public static final int CATCHX = 61;     // defs[0] = the exception, in x9 where the unwinder delivers it
    public static final int DELIVER = 62;    // term: branch to the handler targets[0] with uses[0] in x9
    public static final int CODEPC = 63;     // defs[0] = the absolute pc of this instruction (the throw site)
    public static final int SPVAL = 64;      // defs[0] = sp
    public static final int HALT = 65;       // term: wfe forever (after an unwind, which never returns)
    public static final int MSR = 66;        // the system register aux = uses[0]
    public static final int CACHEOP = 67;    // a cache maintenance op by address uses[0]: aux 0 dc cvau, 1 dc cvac,
                                             //   2 ic ivau, 3 dc civac, 4 prfm pldl1keep
    public static final int FPOP = 69;       // a float/double bytecode aux, on floating-point registers (useClass):
                                             //   arithmetic, neg, the compares, the conversions; uses/defs hold bits
    public static final int CSSAVE = 70;
    public static final int VTARGET = 71;    // O4-1a: defs[0] = the vtable slot imm of uses[0]'s TIB (the code word)
    public static final int ITARGET = 72;    // ... the itable slot imm of interface cp aux for uses[0], 0 if absent
    public static final int PATCHPT = 74;    // O4-5 term: a patch point -- a NOP falling into targets[1] (the inlined
                                             //   arm); aux = the dependency it stands for. Invalidating the
                                             //   dependency rewrites the NOP as B targets[0] (the dispatch arm)
    public static final int CALLR = 73;      // a dispatch through the target in the LAST use (0: resolve late, as
                                             //   Baseline's null slot -- virtualSite + VIRTUAL_RESOLVE); aux = cp     // emitter-only: store the used callee-saved registers (a save edge, O2-3)
    public static final int TRAP = 75;       // O5-2 term: deoptimize -- BL the trap stub; uses = the bytecode state's
                                             //   values, read wherever they are (MInstr.state says which is which)
    public static final int SOEXIT = 76;     // term: the stack check's exit -- pop the frame, branch to SOE_ENTRY
    public static final int COPYW = 78;      // Magic.copyWords: uses = dst, src, bytes -- copies that die here, since
                                             //   the loop advances and counts them down (Baseline.emitCopyWords)
    public static final int FSQRT = 77;      // defs[0] = the double square root of uses[0], both floating point
    public static final int COPYB = 81;      // System.arraycopy's inline byte copy: uses = dst, src, bytes (> 0 or 0),
                                             //   forward, a byte at a time -- copies that die here, as COPYW's
    public static final int LAMBDATIB = 80;  // header.tib of uses[0] = the synthetic lambda class's TIB of indy cp aux (via x16)
    public static final int ALLOCF = 79;     // defs[0] = a nursery block, or 0: BL the vm/AllocStub entry aux
                                             //   (Symbols.ALLOC_FAST: uses = the size; ALLOC_FAST_ARRAY: the length,
                                             //   the element size) -- no call into Java, no map, a narrow clobber set
    public static final int TBIT = 83;       // term: test bit aux of uses[0] -- imm 1: to targets[0] if set (tbnz),
                                             // imm 0: if clear (tbz); else targets[1]
    public static final int LOGI = 82;       // defs[0] = uses[0] AND/ORR/EOR (aux 0/1/2) a logical immediate: imm = the
                                             // N:immr:imms field (A64Enc.logicalImm)
    public static final int FTOG = 84;       // defs[0] (integer) = the bits of uses[0] (floating point): fmov x, d
    public static final int GTOF = 85;       // defs[0] (floating point) = the bits of uses[0] (integer): fmov d, x
    public static final int CSEL = 86;       // defs[0] = (compare, as BCMP: the uses before the last two, or the first
                                             //   with imm) holds condition aux ? uses[n-2] : uses[n-1]; the values
                                             //   and the def are of one class, either (csel or fcsel). IfConvert's.
    public static final int FBCMP = 87;      // term: fcmp uses[0], uses[1] (floating point; imm 1 = floats), b.cond aux
    /** On a {@link #CSEL}'s aux, above the condition: its compare is an fcmp of doubles, or of floats. */
    public static final int SEL_DCMP = 0x100;
    public static final int SEL_FCMP = 0x200;
    public static final int RCALL = 68;      // a Magic raw call (call0/2/3/N): aux = the intrinsic id, imm = the
                                             //   Methodref cp; uses = args then the target, all pinned

    /** Where a handler finds its exception: Baseline's operand slot 0, which {@code Magic.resume} loads. */
    public static final int EXC_REG = 9;

    public static final int OK = 0;
    public static final int R_CALL = 1;
    public static final int R_HANDLER = 2;
    public static final int R_FLOAT = 3;
    public static final int R_LOOP = 4;
    public static final int R_ARGS = 5;
    public static final int R_SYNC = 6;
    public static final int R_OP = 7;
    public static final int R_DISPATCH = 8;
    public static final int R_INTRINSIC = 9;
    public static final int R_UNRESOLVED = 10;
    public static final int REASONS = 11;
    private static final String[] REASON_NAMES = {
        "ok", "allocates, throws or stores a reference", "has a handler", "float/double",
        "loop without yieldpoints", "more than 16 arguments", "synchronized", "op not selected yet",
        "invokedynamic or default-method dispatch", "intrinsic or special call", "virtual call with no slot",
    };

    private static final int MAX_ARGS = 16;
    private static final int MAX_MULTI_DIMS = 4;             // Baseline's: the counts ride in x2..x5

    private final Graph g;
    /** Null checks of `this` left out, over every selection (cumulative; OptCompiler takes a compile's delta). */
    public static int thisChecksSkipped;
    /** An instance method's receiver register (its PARAM 0), or -1: never null, so never null-checked. */
    private int thisV = -1;
    private final Symbols syms;
    private final boolean uninterruptible;
    private MFunc f;
    private int[] vreg;           // IR instruction id -> virtual register
    private MBlock[] mblock;      // IR block rpo -> machine block
    private MBlock cur;
    private boolean[] loopPolls;     // Baseline's loop headers (a backward branch's target), when polls are on
    private int[] homeSlot;          // by 3 * local + GC kind - 1: the home spill slot, or -1
    public int reason;
    /** The method makes a call or polls: it saves the link register and gets a GC map. */
    public boolean nonLeaf;
    private boolean polls;
    /** O4-1a: the on-board JIT's implicit checks ({@link Symbols#implicitChecks}), Baseline's metal sequences --
     *  null, bounds, divide, casts, array stores and sizes, dispatch targets. The writer's image code has none. */
    private boolean checks;

    /** The JVMS runtime checks ({@link Symbols#runtimeChecks}): the board always, the image writer per class. */
    private boolean rtChecks;
    /** The array-store check and the throwing checkcast ({@link Symbols#typeChecks}). */
    private boolean typeChecks;
    /** ... and its stop polls at loop headers (a stoppable /run program), and throw-site trace capture. */
    private boolean stopPolls;
    private boolean captureTraces;
    /** An instance-synchronized method on the board: the implicit monitor (Baseline's emitSyncEnter/Exit). */
    private boolean sync;
    private int syncHome = -1;       // ... the home slot that holds its monitor when the thin lock is inline
    /** O5-2: the {@code optdeopt=N} countdown cell (0: off), and whether this method may trap at all. */
    private long deoptCell;
    private boolean deoptOk;
    /** O5-2 D2: a dispatch's speculative inline may deoptimize on its failing arm (the board, a method that may trap). */
    private boolean guardTraps;
    /** O5-2 D2: the state the next CALLR takes ({@link MInstr#callState}), and its value registers; null: none. */
    private MState callState;
    private int[] callStateUses;
    /** O5-2 D2: the dispatches given a state, checked with the traps. */
    private MInstr[] stateCalls = new MInstr[4];
    private int nStateCalls;
    /** O5-2: set for a body selected to be INLINED: no traps, since a trap there would resume the callee's bytecode
     *  in the caller's frame (the single-frame rule: an inlined body never deoptimizes). */
    public boolean noTraps;
    /** A body selected to be INLINED takes no stack check: its exit would pop the CALLER's frame mid-body, and the
     *  caller's own prologue has checked. */
    public boolean noStackCheck;
    /** No prologue yieldpoint: an INLINED body, whose caller polled at its own entry. Loops keep theirs, and what it
     *  calls out of line polls in its own prologue, so the time to a safepoint stays bounded (HotSpot also leaves no
     *  poll at an inlined method's entry). */
    public boolean noEntryPoll;
    /** O5-2: the traps this selection made, and how many it dropped (a state value with no code of its own). */
    private MInstr[] traps = new MInstr[4];
    private MBlock[] trapBlocks = new MBlock[4];
    private MBlock[] trapConts = new MBlock[4];
    private int nTraps;
    public int trapsDropped;

    public A64Select(Graph g, Symbols syms, boolean uninterruptible)
    {
        this.g = g;
        this.syms = syms;
        this.uninterruptible = uninterruptible;
    }

    public static String reasonName(int r)
    {
        return REASON_NAMES[r];
    }

    /** The machine IR, or null with {@link #reason} set. */
    public MFunc select()
    {
        reason = screen();
        if (reason != OK)
        {
            return null;
        }
        f = new MFunc();
        vreg = new int[g.instrCount()];
        mblock = new MBlock[g.nBlocks];
        for (int b = 0; b < g.nBlocks; b++)
        {
            mblock[b] = f.newBlock();
        }
        for (int b = 0; b < g.nBlocks; b++)
        {
            Block blk = g.blocks[b];
            MBlock mb = mblock[b];
            mb.preds = new MBlock[blk.nPreds + 1];
            mb.nPreds = blk.nPreds;
            for (int i = 0; i < blk.nPreds; i++)
            {
                mb.preds[i] = mblock[blk.preds[i].rpo];       // the IR's order, which the phis' operands follow
            }
            mb.succs = new MBlock[blk.nSuccs + 1];
            mb.nSuccs = blk.nSuccs;
            for (int i = 0; i < blk.nSuccs; i++)
            {
                mb.succs[i] = mblock[blk.succs[i].rpo];
            }
            mb.handler = blk.isHandler;
            mb.cover = cover(blk);
            for (int i = 0; i < blk.nPhis; i++)
            {
                vreg[blk.phis[i].id] = valueVreg(blk.phis[i].kind);
            }
            for (int i = 0; i < blk.nCode; i++)
            {
                if (blk.code[i].kind != Kind.V)
                {
                    vreg[blk.code[i].id] = valueVreg(blk.code[i].kind);
                }
            }
        }
        countFusedCompares();
        homeSlot = new int[3 * g.maxLocals];
        for (int i = 0; i < homeSlot.length; i++)
        {
            homeSlot[i] = -1;
        }
        for (int b = 0; b < g.nBlocks && reason == OK; b++)
        {
            Block blk = g.blocks[b];
            cur = mblock[b];
            for (int i = 0; i < blk.nPhis; i++)
            {
                Instr p = blk.phis[i];
                int[] in = new int[p.in.length];
                for (int k = 0; k < in.length; k++)
                {
                    in[k] = vreg[p.in[k].id];
                }
                cur.add(new MInstr(MInstr.PHI, new int[] { vreg[p.id] }, in));
            }
            if (b == 0)
            {
                params(blk);
                if (checks && nonLeaf && !uninterruptible && !noStackCheck)
                {
                    stackCheck();                            // Baseline's emitStackCheck, before the monitor
                }
                if (polls && nonLeaf && !noEntryPoll)
                {
                    yieldPoint(-1);                          // the prologue yieldpoint, as Baseline's
                }
                if (sync)
                {
                    syncEnter(blk);
                }
            }
            else if (loopPolls != null && blk.startBci >= 0 && loopPolls[blk.startBci] && blk.entryDepth == 0)
            {
                if (stopPolls)
                {
                    stopPoll(blk);                           // Baseline's order: the stop poll, then the yieldpoint
                }
                if (polls)
                {
                    yieldPoint(blk.startBci);                // a loop's yieldpoint, where Baseline puts one
                }
            }
            for (int i = 0; i < blk.nCode && reason == OK; i++)
            {
                Instr x = blk.code[i];
                if (x.op != Op.PARAM)
                {
                    one(x);
                }
            }
        }
        if (nTraps > 0 || nStateCalls > 0)
        {
            checkTraps();
        }
        f.nHomes = f.nSlots;
        f.handlerOf = new MBlock[g.exCount];
        for (int e = 0; e < g.exCount; e++)
        {
            f.handlerOf[e] = handlerOf(e);
        }
        return reason == OK ? f : null;
    }

    /** Which exception-table entries cover {@code blk}'s bytecode (null: none). A block never straddles a try
     *  range's boundary (Cfg), so containment decides it. */
    private boolean[] cover(Block blk)
    {
        if (blk.startBci < 0 || g.exCount == 0)
        {
            return null;
        }
        boolean[] c = null;
        for (int e = 0; e < g.exCount; e++)
        {
            if (blk.startBci >= g.exStart[e] && blk.endBci <= g.exEnd[e])
            {
                if (c == null)
                {
                    c = new boolean[g.exCount];
                }
                c[e] = true;
            }
        }
        return c;
    }

    /** The home slot of bytecode local {@code local} for values of {@code kind}: one per local and GC kind, so a
     *  reference home only ever holds a reference (or the null the prologue stores) and the GC map can type it at
     *  every site without knowing which store reached it. */
    private int home(int local, int kind)
    {
        byte gc = MFunc.GC_RAW;                              // an int, a long or a raw word (W)
        if (kind == Kind.A || kind == Kind.O)
        {
            gc = MFunc.GC_REF;
        }
        else if (kind == Kind.R)
        {
            gc = MFunc.GC_DREF;
        }
        int k = 3 * local + gc - 1;
        if (homeSlot[k] < 0)
        {
            homeSlot[k] = f.newSlot(-1);
            byte[] t = new byte[f.nSlots];
            for (int i = 0; i < f.homeGc.length; i++)
            {
                t[i] = f.homeGc[i];
            }
            t[f.nSlots - 1] = gc;
            f.homeGc = t;
        }
        return homeSlot[k];
    }

    /** The handler block entered for exception-table entry {@code e}. */
    private MBlock handlerOf(int e)
    {
        for (int b = 0; b < g.nBlocks; b++)
        {
            if (g.blocks[b].isHandler && g.blocks[b].startBci == g.exHandler[e])
            {
                return mblock[b];
            }
        }
        return null;
    }

    /**
     * athrow, as Baseline's throwStored in the writer (no trace capture there): each covering entry in table order
     * -- a catch-all branches to its handler, a typed one asks {@code instanceOf} and branches on a match -- and when
     * none matched, {@code unwind(exc, pc, sp)}, which never returns. Every block it opens covers what the throwing
     * block covers, so the unwind's pc is in the same handler ranges.
     */
    private void athrow(Instr x)
    {
        int exc = v(x.in[0]);
        nullCheck(exc, x);                                   // athrow of null throws an NPE (Baseline's metal check)
        throwValue(exc, x.bci);
    }

    /**
     * Throw {@code exc} from {@code pos}, as Baseline's throwStored: on the board record the throw site's trace first
     * (CAPTURE_TRACE, so a handler in this method still sees frames), then every handler covering {@code pos} in
     * order -- a catch-all takes it, a typed one when {@code instanceOf} says so -- and otherwise unwind to the
     * caller. Ends the current block; nothing falls through.
     */
    private void throwValue(int exc, int pos)
    {
        if (captureTraces)
        {
            int tp = temp();
            emit(CODEPC, tp, null, pos);
            int ts = temp();
            emit(SPVAL, ts, null, pos);
            callInstr(HCALL, -1, new int[] { exc, tp, ts }, Symbols.CAPTURE_TRACE, 0, pos);
        }
        for (int e = 0; e < g.exCount; e++)
        {
            if (g.exStart[e] > pos || pos >= g.exEnd[e])
            {
                continue;
            }
            MBlock h = handlerOf(e);
            if (h == null)
            {
                reason = R_OP;
                return;
            }
            if (g.exCatch[e] == 0)
            {
                deliver(exc, h, pos);
                return;
            }
            int ty = temp();
            MInstr ta = emit(TYPEADDR, ty, null, pos);
            ta.aux = g.exCatch[e];
            int c = temp();
            callInstr(HCALL, c, new int[] { exc, ty }, Symbols.INSTANCE_OF, 0, pos);
            MBlock hit = subBlock(cur);
            MBlock miss = subBlock(hit);
            MInstr br = emit(CBZ, -1, new int[] { c }, pos);
            br.term = true;
            br.targets = new MBlock[] { miss, hit };
            cur.link(miss);
            cur.link(hit);
            cur = hit;
            deliver(exc, h, pos);
            cur = miss;
        }
        int pc = temp();
        emit(CODEPC, pc, null, pos);
        int sp = temp();
        emit(SPVAL, sp, null, pos);
        callInstr(HCALL, -1, new int[] { exc, pc, sp }, Symbols.UNWIND, 0, pos);
        MInstr halt = emit(HALT, -1, null, pos);
        halt.term = true;
    }

    /** A block laid out right after {@code after}, covering what it covers. */
    private MBlock subBlock(MBlock after)
    {
        MBlock b = f.newBlockAfter(after);
        b.cover = after.cover;
        return b;
    }

    /** Branch to handler {@code h} with the exception where the unwinder would leave it. */
    private void deliver(int exc, MBlock h, int pos)
    {
        MInstr d = emit(DELIVER, -1, new int[] { exc }, pos);
        d.fixedUses = new int[] { EXC_REG };
        d.term = true;
        d.targets = new MBlock[] { h };
        cur.link(h);
    }

    // ----- O4-1a: the board's implicit checks, as Baseline's metal sequences ------------------------------------

    /**
     * End the current block with {@code br}, a branch TAKEN when the check passes, and follow it with the throw block,
     * laid out as Baseline's (a never-taken fall into it): {@code helper} allocates the exception from {@code args}
     * (pinned to x0..) and it is thrown from {@code pos} as an athrow there would be. The code after the check goes
     * on in a new block that takes over the current block's successors.
     */
    private void guard(MInstr br, int helper, int[] args, int pos)
    {
        MBlock from = cur;
        MBlock thr = subBlock(from);
        MBlock ok = subBlock(thr);
        moveSuccs(from, ok);
        br.term = true;
        br.targets = new MBlock[] { ok, thr };
        from.link(ok);
        from.link(thr);
        cur = thr;
        throwNew(helper, args, pos);
        cur = ok;
    }

    /**
     * Invokevirtuals bound as direct calls because the named class is final and declares the method
     * ({@link Symbols#exactVirtual}), over every compile (a statistic). MEASURED why: Json's readValue kept 40
     * {@code String.equals} dispatches -- a vtable load, Baseline's target guard and its throw block, a lazy-link
     * fallback, ~25 words each -- because String is an image class the board's inliner cannot take the body of.
     */
    public static int devirtualized;

    /** Throw blocks that took a shared throw path, over every compile (a statistic). */
    public static int sharedThrows;

    /**
     * End the current block by throwing the exception {@code helper} allocates from {@code args}. When no handler of
     * this method covers {@code pos}, and the exception has a shared throw path ({@link Symbols#THROW_NPE},
     * {@link Symbols#THROW_AIOOBE}), the block is that one call: the helper throws from the call site, where the
     * unwinder's pre-walk and search see exactly what {@link #throwValue}'s unwind would (an inlined body's block
     * keeps its cover, so the caller's handlers still apply). Otherwise allocate here and {@link #throwValue}.
     * MEASURED why: 83 throw blocks were ~1100 of Json readValue's 2346 words (2026-12-06), at ~14 words each.
     */
    private void throwNew(int helper, int[] args, int pos)
    {
        int shared = helper == Symbols.NEW_NPE ? Symbols.THROW_NPE
                   : helper == Symbols.NEW_AIOOBE ? Symbols.THROW_AIOOBE
                   : helper == Symbols.NEW_AIOOBE_IDX ? Symbols.THROW_AIOOBE_IDX : -1;
        if (shared >= 0 && !coveredHere(pos))
        {
            sharedThrows += 1;
            callInstr(HCALL, -1, args, shared, 0, pos);
            MInstr halt = emit(HALT, -1, null, pos);
            halt.term = true;
            return;
        }
        int exc = valueVreg(Kind.A);
        callInstr(HCALL, exc, args, helper, 0, pos);
        throwValue(exc, pos);
    }

    /** Whether an exception-table entry of the method being selected covers bci {@code pos}. */
    private boolean coveredHere(int pos)
    {
        for (int e = 0; e < g.exCount; e++)
        {
            if (g.exStart[e] <= pos && pos < g.exEnd[e])
            {
                return true;
            }
        }
        return false;
    }

    /** {@code to} (laid out after {@code from}) takes over {@code from}'s successors, keeping each successor's
     *  predecessor index, which its phis' operands follow (as the Inliner's continuation does). */
    private static void moveSuccs(MBlock from, MBlock to)
    {
        for (int k = 0; k < from.nSuccs; k++)
        {
            MBlock s = from.succs[k];
            to.link(s);
            for (int p = 0; p < s.nPreds; p++)
            {
                if (s.preds[p] == from)
                {
                    s.preds[p] = to;
                    s.nPreds -= 1;                           // link() appended a second entry: drop it
                    break;
                }
            }
        }
        from.nSuccs = 0;
    }

    /**
     * O5-1: the machine leaves page 0 unmapped, so a load or store through null at an offset below
     * {@link #NULL_PAGE} faults. Set by the VM once it has unmapped the page; the writer leaves it off.
     */
    public static boolean nullPage;

    /** O5-1: the bytes from address 0 that fault ({@code VM}'s unmapped page). */
    public static final int NULL_PAGE = 4096;

    /** O5-1: a {@code CBZ}'s aux: a null check the emitter may leave to the access right after it. */
    public static final int IMPLICIT_NULL = 1;

    /**
     * Baseline's nullCheck: a null {@code ref} throws NullPointerException. O5-1: with {@link #nullPage} the check is
     * a {@code CBZ} to an out-of-line throw block, marked {@link #IMPLICIT_NULL}; when the access it guards comes
     * next, the emitter drops it and records the access's PC with the throw block's (HotSpot's implicit exception
     * table), and a fault there resumes in that block.
     */
    private void nullCheck(int ref, Instr x)
    {
        if (!rtChecks || (ref == thisV && thisV >= 0))
        {
            if (rtChecks)
            {
                thisChecksSkipped += 1;
            }
            return;                                          // `this` is never null: the caller checked it
        }
        if (nullPage)
        {
            MInstr br = emit(CBZ, -1, new int[] { ref }, x);
            br.aux = IMPLICIT_NULL;
            coldGuard(br, Symbols.NEW_NPE, new int[0], x.bci);
            return;
        }
        MInstr br = emit(CBNZ, -1, new int[] { ref }, x);
        guard(br, Symbols.NEW_NPE, new int[0], x.bci);
    }

    /**
     * O5-1: {@link #guard}, with {@code br} TAKEN when the check FAILS and the throw block appended to the layout,
     * so the code that goes on follows the check directly -- where a dropped implicit check leaves its access.
     */
    private void coldGuard(MInstr br, int helper, int[] args, int pos)
    {
        MBlock from = cur;
        MBlock ok = subBlock(from);
        MBlock thr = f.newBlock();
        thr.cover = from.cover;
        moveSuccs(from, ok);
        br.term = true;
        br.targets = new MBlock[] { thr, ok };
        from.link(ok);
        from.link(thr);
        cur = thr;
        throwNew(helper, args, pos);
        cur = ok;
    }

    // ----- O5-2: deoptimization traps ----------------------------------------------------------------------------

    /** Whether the method takes a monitor in its bytecode (a trap there would leave Baseline a lock it never took). */
    private boolean hasMonitors()
    {
        for (int b = 0; b < g.nBlocks; b++)
        {
            Block blk = g.blocks[b];
            for (int i = 0; i < blk.nCode; i++)
            {
                if (blk.code[i].op == Op.MONITORENTER || blk.code[i].op == Op.MONITOREXIT)
                {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * {@code optdeopt=N} (HotSpot's DeoptimizeALot): before invoke {@code x}, count the shared cell down and trap
     * when it reaches zero, to re-execute the invoke in a Baseline body -- so every call site's state is exercised.
     * The trap block is appended to the layout, as a cold throw block is; Deopt.trap sets the cell back to N.
     */
    private void deoptCountdown(Instr x)
    {
        int[][] uses = new int[1][];
        MState st = mstate(x.state, uses);
        if (st == null)
        {
            return;
        }
        int a = temp();
        MInstr l = emit(LIMM, a, null, x);
        l.imm = deoptCell;
        int t = temp();
        MInstr ld = emit(LDRX, t, new int[] { a }, x);
        ld.imm = 0L;
        int one = temp();
        MInstr c1 = emit(LIMM, one, null, x);
        c1.imm = 1L;
        int t2 = temp();
        emit(SUB, t2, new int[] { t, one }, x);
        MInstr sx = emit(STRX, -1, new int[] { a, t2 }, x);
        sx.imm = 0L;
        MInstr br = emit(CBZ, -1, new int[] { t2 }, x);
        MBlock from = cur;
        MBlock ok = subBlock(from);
        MBlock trp = f.newBlock();
        moveSuccs(from, ok);
        br.term = true;
        br.targets = new MBlock[] { trp, ok };
        from.link(ok);
        from.link(trp);
        cur = trp;
        MInstr tr = emit(TRAP, -1, uses[0], x);
        tr.term = true;
        tr.state = st;
        tr.imm = MState.STRESS;
        nonLeaf = true;                                      // the trap is a BL: the frame saves its link register
        if (nTraps == traps.length)
        {
            MInstr[] gt = new MInstr[nTraps * 2];
            MBlock[] gb = new MBlock[nTraps * 2];
            MBlock[] gc = new MBlock[nTraps * 2];
            for (int i = 0; i < nTraps; i++)
            {
                gt[i] = traps[i];
                gb[i] = trapBlocks[i];
                gc[i] = trapConts[i];
            }
            traps = gt;
            trapBlocks = gb;
            trapConts = gc;
        }
        traps[nTraps] = tr;
        trapBlocks[nTraps] = trp;
        trapConts[nTraps] = ok;
        nTraps += 1;
        cur = ok;
    }

    /** {@code s} as a trap's state, its distinct value registers in {@code uses[0]}; null when a value has a kind a
     *  Baseline frame cannot be given back (an unboxed Address, Word or data reference). */
    private MState mstate(FrameState s, int[][] uses)
    {
        if (s == null)
        {
            return null;
        }
        int nl = s.locals.length;
        int ns = s.stack.length;
        MState st = new MState(s.bci, nl, ns);
        int[] u = new int[nl + ns];
        int nu = 0;
        for (int j = 0; j < nl + ns; j++)
        {
            Instr v = Instr.resolve(j < nl ? s.locals[j] : s.stack[j - nl]);
            if (v == null || v.removed)
            {
                continue;
            }
            int k = v.kind;
            byte dk;
            if (k == Kind.I)
            {
                dk = compiler.Baseline.DEOPT_I;
            }
            else if (k == Kind.J)
            {
                dk = compiler.Baseline.DEOPT_J;
            }
            else if (k == Kind.F)
            {
                dk = compiler.Baseline.DEOPT_F;
            }
            else if (k == Kind.D)
            {
                dk = compiler.Baseline.DEOPT_D;
            }
            else if (k == Kind.A)
            {
                dk = compiler.Baseline.DEOPT_A;
            }
            else if (k == Kind.W || k == Kind.O || k == Kind.R)
            {
                return null;
            }
            else
            {
                continue;                                    // undefined here (TOP), or a long's second slot
            }
            int vr = vreg[v.id];
            int at = -1;
            for (int i = 0; i < nu; i++)
            {
                if (u[i] == vr)
                {
                    at = i;
                }
            }
            if (at < 0)
            {
                at = nu;
                u[nu] = vr;
                nu += 1;
            }
            st.kind[j] = dk;
            st.useIdx[j] = at;
        }
        int[] r = new int[nu];
        for (int i = 0; i < nu; i++)
        {
            r[i] = u[i];
        }
        uses[0] = r;
        return st;
    }

    /**
     * A trap's value must have been computed by code: a value the selection folded away (a compare that became a
     * branch's condition) has a register nothing defines. Such a trap is dropped -- its block jumps on to the
     * invoke -- which only ever costs a stress run one trap site.
     */
    private void checkTraps()
    {
        boolean[] defined = new boolean[f.nV];
        for (int b = 0; b < f.nBlocks; b++)
        {
            MBlock blk = f.blocks[b];
            for (int i = 0; i < blk.n; i++)
            {
                int[] d = blk.code[i].defs;
                for (int k = 0; k < d.length; k++)
                {
                    defined[d[k]] = true;
                }
            }
        }
        for (int t = 0; t < nTraps; t++)
        {
            int[] u = traps[t].uses;
            boolean ok = true;
            for (int k = 0; k < u.length; k++)
            {
                if (!defined[u[k]])
                {
                    ok = false;
                }
            }
            if (!ok)
            {
                MBlock trp = trapBlocks[t];
                trp.remove(trp.n - 1);
                trp.add(MInstr.jump(trapConts[t]));
                trp.link(trapConts[t]);
                trapsDropped += 1;
            }
        }
        for (int t = 0; t < nStateCalls; t++)
        {
            int[] u = stateCalls[t].stateUses;
            for (int k = 0; k < u.length; k++)
            {
                if (!defined[u[k]])
                {
                    stateCalls[t].callState = null;              // D2: no trap here, the dispatch stays its other arm
                    stateCalls[t].stateUses = null;
                }
            }
        }
    }

    /** Baseline's boundsCheck: null, then an index not below the length (unsigned, so a negative one too) throws
     *  ArrayIndexOutOfBoundsException naming both. */
    private void boundsCheck(int arr, int index, Instr x)
    {
        if (!rtChecks)
        {
            return;
        }
        nullCheck(arr, x);
        int len = temp();
        MInstr l = emit(LDRX, len, new int[] { arr }, x);
        l.imm = ObjectModel.ARRAY_LENGTH_OFFSET;
        MInstr br = emit(BCMP, -1, new int[] { index, len }, x);
        br.aux = asm.A64Enc.LO;
        guard(br, Symbols.NEW_AIOOBE_IDX, new int[] { index, len }, x.bci);
    }

    /** Baseline's divisorCheck: an integer divide or remainder by zero throws ArithmeticException. */
    private void divisorCheck(int div, Instr x)
    {
        if (!rtChecks)
        {
            return;
        }
        MInstr br = emit(CBNZ, -1, new int[] { div }, x);
        guard(br, Symbols.NEW_ARITH, new int[0], x.bci);
    }

    /** Baseline's negativeSizeCheck: the length canonicalised (a W-register result arrives zero-extended), and a
     *  negative one throws NegativeArraySizeException. Answers the canonical length for the allocation. */
    private int sizeCheck(int len, Instr x)
    {
        if (!rtChecks)
        {
            return len;
        }
        int c = temp();
        emit(SXTW, c, new int[] { len }, x);
        MInstr br = emit(BCMP, -1, new int[] { c }, x);
        br.imm = 0;
        br.aux = asm.A64Enc.GE;
        guard(br, Symbols.NEW_NASE, new int[] { c, c }, x.bci);
        return c;
    }

    /**
     * Baseline's arrayStoreCheck (aastore, before the null and bounds checks): a value the array's element type
     * cannot hold throws ArrayStoreException. Answered inline as Baseline does -- a null value, a null array (the
     * store's own null check throws), a raw or primitive array, an {@code Object[]} (its element Type's display[0] is
     * itself), a value whose Type IS the element Type, or a subclass of it by the superclass display -- and
     * everything else asks {@code VM.arrayStoreOk}, which also owns every failure.
     */
    private void storeCheck(int arr, int val, Instr x)
    {
        if (!typeChecks)
        {
            return;
        }
        MBlock from = cur;
        MBlock arrB = subBlock(from);
        MBlock tibB = subBlock(arrB);
        MBlock elemB = subBlock(tibB);
        MBlock objB = subBlock(elemB);
        MBlock rootB = subBlock(objB);
        MBlock vtibB = subBlock(rootB);
        MBlock vtypeB = subBlock(vtibB);
        MBlock dispB = subBlock(vtypeB);
        MBlock slow = subBlock(dispB);
        MBlock okB = subBlock(slow);
        moveSuccs(from, okB);
        condTo(CBZ, new int[] { val }, 0, 0L, from, okB, arrB, x);           // null is stored anywhere
        cur = arrB;
        condTo(CBZ, new int[] { arr }, 0, 0L, arrB, okB, tibB, x);           // null array: the store throws NPE
        cur = tibB;
        int tib = load(arr, ObjectModel.TIB_OFFSET, x);
        condTo(BCMP, new int[] { tib }, asm.A64Enc.LS, ObjectModel.MAX_RAW_ARRAY_TIB, tibB, okB, elemB, x);
        cur = elemB;
        int at = load(tib, 0, x);                            // the array's Type
        int el = load(at, ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET, x);
        condTo(CBZ, new int[] { el }, 0, 0L, elemB, okB, objB, x);           // no element Type: arrayStoreOk's 1
        cur = objB;
        int edisp = load(el, ObjectModel.TYPE_DISPLAY_OFFSET, x);
        condTo(CBZ, new int[] { edisp }, 0, 0L, objB, slow, rootB, x);       // an interface element
        cur = rootB;
        int root = load(edisp, 0, x);
        condTo(BCMP, new int[] { root, el }, asm.A64Enc.EQ, 0L, rootB, okB, vtibB, x);   // Object[] holds anything
        cur = vtibB;
        int vtib = load(val, ObjectModel.TIB_OFFSET, x);
        condTo(BCMP, new int[] { vtib }, asm.A64Enc.LS, ObjectModel.MAX_RAW_ARRAY_TIB, vtibB, slow, vtypeB, x);
        cur = vtypeB;
        int own = load(vtib, 0, x);
        condTo(BCMP, new int[] { own, el }, asm.A64Enc.EQ, 0L, vtypeB, okB, dispB, x);   // exactly the element Type
        int ent = displayTest(dispB, own, el, slow, slow, x);
        condTo(BCMP, new int[] { ent, el }, asm.A64Enc.EQ, 0L, cur, okB, slow, x);
        cur = slow;
        int ok = temp();
        callInstr(HCALL, ok, new int[] { arr, val }, Symbols.ARRAY_STORE_OK, 0, x);
        MInstr br = emit(CBNZ, -1, new int[] { ok }, x);
        guard(br, Symbols.NEW_ASE, new int[] { val, val }, x.bci);
        jumpTo(okB, x);
        cur = okB;
    }

    /**
     * Baseline's metal checkcast: null, an object whose own Type IS the target, or one whose superclass display names
     * it (displayTest), holds without a call (the fast path -- a raw array, whose TIB word is at most MAX_RAW_ARRAY_TIB, has no Type and asks); otherwise
     * {@code VM.castOk} decides, and a failure throws ClassCastException(object, target) here, where the unwinder sees
     * this method's pc (a helper cannot throw for its caller). The result is the object.
     */
    private void checkCast(Instr x, int d)
    {
        int obj = v(x.in[0]);
        if (castProven(x))
        {
            elideCast(x, d, obj);
            return;
        }
        int ty = temp();
        MInstr ta = emit(TYPEADDR, ty, null, x);
        ta.aux = (int) x.aux;
        boolean exact = syms.exactClass((int) x.aux);
        MBlock from = cur;
        MBlock tibB = subBlock(from);
        MBlock typeB = subBlock(tibB);
        MBlock resB = exact ? null : subBlock(typeB);
        MBlock dispB = exact ? null : subBlock(resB);
        MBlock slow = exact ? null : subBlock(dispB);
        MBlock thr = subBlock(exact ? typeB : slow);
        MBlock hold = subBlock(thr);
        moveSuccs(from, hold);
        if (exact)
        {
            // A final class: the exact Type holds, anything else (a raw array included) is a ClassCastException
            exactTests += 1;
            condTo(CBZ, new int[] { obj }, 0, 0L, from, hold, tibB, x);      // null casts to anything
            cur = tibB;
            int tib = load(obj, ObjectModel.TIB_OFFSET, x);
            condTo(BCMP, new int[] { tib }, asm.A64Enc.LS, ObjectModel.MAX_RAW_ARRAY_TIB, tibB, thr, typeB, x);
            cur = typeB;
            int own = load(tib, 0, x);
            condTo(BCMP, new int[] { own, ty }, asm.A64Enc.EQ, 0L, typeB, hold, thr, x);
            cur = thr;
            int exc = valueVreg(Kind.A);
            callInstr(HCALL, exc, new int[] { obj, ty }, Symbols.NEW_CCE, 0, x);
            throwValue(exc, x.bci);
            cur = hold;
            MInstr m = MInstr.move(d, obj);
            m.bci = x.bci;
            cur.add(m);
            return;
        }
        MInstr isNull = emit(CBZ, -1, new int[] { obj }, x);  // null casts to anything
        isNull.term = true;
        isNull.targets = new MBlock[] { hold, tibB };
        from.link(hold);
        from.link(tibB);
        cur = tibB;
        int tib = temp();
        MInstr lt = emit(LDRX, tib, new int[] { obj }, x);
        lt.imm = ObjectModel.TIB_OFFSET;
        MInstr raw = emit(BCMP, -1, new int[] { tib }, x);
        raw.imm = ObjectModel.MAX_RAW_ARRAY_TIB;
        raw.aux = asm.A64Enc.LS;                             // a raw array: no Type to compare
        raw.term = true;
        raw.targets = new MBlock[] { slow, typeB };
        tibB.link(slow);
        tibB.link(typeB);
        cur = typeB;
        int own = temp();
        MInstr lo = emit(LDRX, own, new int[] { tib }, x);
        lo.imm = 0;                                          // TIB -> Type
        condTo(BCMP, new int[] { own, ty }, asm.A64Enc.EQ, 0L, typeB, hold, resB, x);   // the exact Type holds
        cur = resB;
        condTo(CBZ, new int[] { ty }, 0, 0L, resB, slow, dispB, x);          // unresolved: castOk trusts the verifier
        int ent = displayTest(dispB, own, ty, slow, slow, hold, slow, x);  // ... or a subclass by the display
        condTo(BCMP, new int[] { ent, ty }, asm.A64Enc.EQ, 0L, cur, hold, slow, x);
        cur = slow;
        int ok = temp();
        callInstr(HCALL, ok, new int[] { obj, ty }, Symbols.CAST_OK, 0, x);
        MInstr br = emit(CBNZ, -1, new int[] { ok }, x);
        br.term = true;
        br.targets = new MBlock[] { hold, thr };
        slow.link(hold);
        slow.link(thr);
        cur = thr;
        int ty2 = temp();
        MInstr tb = emit(TYPEADDR, ty2, null, x);            // the target again, as Baseline (the call clobbered it)
        tb.aux = (int) x.aux;
        int exc = valueVreg(Kind.A);
        callInstr(HCALL, exc, new int[] { obj, ty2 }, Symbols.NEW_CCE, 0, x);
        throwValue(exc, x.bci);
        cur = hold;
        MInstr m = MInstr.move(d, obj);
        m.bci = x.bci;
        cur.add(m);
    }

    /**
     * Baseline's image-writer checkcast ({@code Baseline.imageCheckCast}): null, the exact Type or a subclass by the
     * display leave the object; anything else calls {@link Symbols#CHECK_CAST}, which returns it (or halts). Two arms
     * define {@code d}, as {@link #instanceOf}'s do.
     */
    private void imageCheckCast(Instr x, int d)
    {
        int obj = v(x.in[0]);
        if (castProven(x))
        {
            elideCast(x, d, obj);
            return;
        }
        int ty = temp();
        MInstr ta = emit(TYPEADDR, ty, null, x);
        ta.aux = (int) x.aux;
        if (syms.exactClass((int) x.aux))
        {
            // A final class: the exact Type holds without a call; anything else asks CHECK_CAST, which halts
            exactTests += 1;
            MBlock from = cur;
            MBlock tibB = subBlock(from);
            MBlock typeB = subBlock(tibB);
            MBlock hold = subBlock(typeB);
            MBlock slow = subBlock(hold);
            MBlock join = subBlock(slow);
            moveSuccs(from, join);
            condTo(CBZ, new int[] { obj }, 0, 0L, from, hold, tibB, x);
            cur = tibB;
            int tib = load(obj, ObjectModel.TIB_OFFSET, x);
            condTo(BCMP, new int[] { tib }, asm.A64Enc.LS, ObjectModel.MAX_RAW_ARRAY_TIB, tibB, slow, typeB, x);
            cur = typeB;
            int own = load(tib, 0, x);
            condTo(BCMP, new int[] { own, ty }, asm.A64Enc.EQ, 0L, typeB, hold, slow, x);
            cur = hold;
            MInstr m = MInstr.move(d, obj);
            m.bci = x.bci;
            cur.add(m);
            jumpTo(join, x);
            cur = slow;
            callInstr(HCALL, d, new int[] { obj, ty }, Symbols.CHECK_CAST, 0, x);
            jumpTo(join, x);
            cur = join;
            return;
        }
        MBlock from = cur;
        MBlock tibB = subBlock(from);
        MBlock typeB = subBlock(tibB);
        MBlock resB = subBlock(typeB);
        MBlock dispB = subBlock(resB);
        MBlock hold = subBlock(dispB);
        MBlock slow = subBlock(hold);
        MBlock join = subBlock(slow);
        moveSuccs(from, join);
        condTo(CBZ, new int[] { obj }, 0, 0L, from, hold, tibB, x);          // null casts to anything
        cur = tibB;
        int tib = load(obj, ObjectModel.TIB_OFFSET, x);
        condTo(BCMP, new int[] { tib }, asm.A64Enc.LS, ObjectModel.MAX_RAW_ARRAY_TIB, tibB, slow, typeB, x);
        cur = typeB;
        int own = load(tib, 0, x);                           // TIB -> Type
        condTo(BCMP, new int[] { own, ty }, asm.A64Enc.EQ, 0L, typeB, hold, resB, x);   // the exact Type holds
        cur = resB;
        condTo(CBZ, new int[] { ty }, 0, 0L, resB, slow, dispB, x);          // unresolved: the helper trusts it
        int ent = displayTest(dispB, own, ty, slow, slow, hold, slow, x);
        condTo(BCMP, new int[] { ent, ty }, asm.A64Enc.EQ, 0L, cur, hold, slow, x);
        cur = hold;
        MInstr m = MInstr.move(d, obj);
        m.bci = x.bci;
        cur.add(m);
        jumpTo(join, x);
        cur = slow;
        callInstr(HCALL, d, new int[] { obj, ty }, Symbols.CHECK_CAST, 0, x);
        jumpTo(join, x);
        cur = join;
    }

    /**
     * Baseline's inline {@code instanceof} (see {@code Baseline.instanceOf}): null is 0, the object's own Type IS the
     * target is 1, and for a target and a non-array object that both carry a superclass display the answer is
     * {@code depth >= target.depth && display[target.depth] == target}; a raw array, an unresolved target, an
     * interface target, an array object or a Type with no display asks {@link Symbols#INSTANCE_OF}. The four arms
     * each define {@code d} and jump to the join, as Inliner's guarded arms define one call's result twice.
     */
    private void instanceOf(Instr x, int d)
    {
        int obj = v(x.in[0]);
        int ty = temp();
        MInstr ta = emit(TYPEADDR, ty, null, x);
        ta.aux = (int) x.aux;
        if (syms.exactClass((int) x.aux))
        {
            exactInstanceOf(x, d, obj, ty);
            return;
        }
        MBlock from = cur;
        MBlock resB = subBlock(from);                        // the target resolved?
        MBlock tibB = subBlock(resB);
        MBlock typeB = subBlock(tibB);
        MBlock dispB = subBlock(typeB);
        MBlock zero = subBlock(dispB);
        MBlock one = subBlock(zero);
        MBlock slow = subBlock(one);
        MBlock join = subBlock(slow);
        moveSuccs(from, join);
        condTo(CBZ, new int[] { obj }, 0, 0L, from, zero, resB, x);          // null: 0
        cur = resB;
        condTo(CBZ, new int[] { ty }, 0, 0L, resB, slow, tibB, x);           // unresolved target (Type 0)
        cur = tibB;
        int tib = load(obj, ObjectModel.TIB_OFFSET, x);
        condTo(BCMP, new int[] { tib }, asm.A64Enc.LS, ObjectModel.MAX_RAW_ARRAY_TIB, tibB, slow, typeB, x);
        cur = typeB;
        int own = load(tib, 0, x);                           // the object's Type
        condTo(BCMP, new int[] { own, ty }, asm.A64Enc.EQ, 0L, typeB, one, dispB, x);
        int ent = displayTest(dispB, own, ty, slow, zero, one, zero, x);
        MInstr cs = emit(CSET, d, new int[] { ent, ty }, x);
        cs.aux = asm.A64Enc.EQ;
        jumpTo(join, x);
        cur = zero;
        MInstr z = emit(LIMM, d, null, x);
        z.imm = 0L;
        jumpTo(join, x);
        cur = one;
        MInstr o = emit(LIMM, d, null, x);
        o.imm = 1L;
        jumpTo(join, x);
        cur = slow;
        callInstr(HCALL, d, new int[] { obj, ty }, Symbols.INSTANCE_OF, 0, x);
        jumpTo(join, x);
        cur = join;
    }

    /** Type tests against a final class lowered to one Type compare, over every compile (a statistic). */
    public static int exactTests;

    /** Checkcasts dropped because a passing instanceof of the same value and class dominates them (a statistic). */
    public static int castsElided;

    /**
     * {@code instanceof} a final class ({@link compiler.Symbols#exactClass}): every instance carries exactly the
     * target's Type, so the answer is {@code obj != null && Type(obj) == ty} -- no display walk and no helper call.
     * A raw array (TIB word at most MAX_RAW_ARRAY_TIB, no Type to load) is never an instance. HotSpot tests a final
     * class's klass pointer alone the same way. Measured why: the display test and its slow call made every inlined
     * {@code String.equals} ~30 words, and Json's hot code outgrew the L1 I-cache (vm/Pmu, 2026-12-06).
     */
    private void exactInstanceOf(Instr x, int d, int obj, int ty)
    {
        exactTests += 1;
        MBlock from = cur;
        MBlock tibB = subBlock(from);
        MBlock typeB = subBlock(tibB);
        MBlock zero = subBlock(typeB);
        MBlock join = subBlock(zero);
        moveSuccs(from, join);
        condTo(CBZ, new int[] { obj }, 0, 0L, from, zero, tibB, x);          // null: 0
        cur = tibB;
        int tib = load(obj, ObjectModel.TIB_OFFSET, x);
        condTo(BCMP, new int[] { tib }, asm.A64Enc.LS, ObjectModel.MAX_RAW_ARRAY_TIB, tibB, zero, typeB, x);
        cur = typeB;
        int own = load(tib, 0, x);                           // the object's Type
        MInstr cs = emit(CSET, d, new int[] { own, ty }, x);
        cs.aux = asm.A64Enc.EQ;
        jumpTo(join, x);
        cur = zero;
        MInstr z = emit(LIMM, d, null, x);
        z.imm = 0L;
        jumpTo(join, x);
        cur = join;
    }

    /**
     * Whether the checkcast {@code x} can only be reached after {@code instanceof} of the same value against the same
     * constant-pool class answered true -- javac's {@code o instanceof T t} pattern, which every inlined
     * {@code String.equals(Object)} carries. Walks single-predecessor blocks up from {@code x}'s block (each one's
     * only way in is its predecessor, which therefore dominates it) to an {@code IF} on that {@code instanceof}
     * reached by its non-zero edge. A true instanceof also means non-null, so the cast holds and leaves the value.
     */
    private void elideCast(Instr x, int d, int obj)
    {
        castsElided += 1;
        MInstr m = MInstr.move(d, obj);
        m.bci = x.bci;
        cur.add(m);
    }

    private static boolean castProven(Instr x)
    {
        Instr obj = x.in[0];
        Block b = x.block;
        int steps = 0;
        while (b != null && steps < 8 && b.nPreds == 1 && !b.isHandler && b.nExcPreds == 0)
        {
            Block p = b.preds[0];
            Instr t = p.terminator();
            if (t != null && t.op == Op.IF && t.in.length == 1 && t.targets != null && t.targets.length == 2
                    && t.targets[0] != t.targets[1])
            {
                Instr io = t.in[0];
                if (io.op == Op.INSTANCEOF && io.in[0] == obj && io.aux == x.aux && io.block == p)
                {
                    int edge = t.targets[0] == b ? 0 : (t.targets[1] == b ? 1 : -1);
                    // ifeq (0x99) is taken when the test is 0, ifne (0x9A) when it is 1; fall-through is the other
                    boolean holds = (t.aux2 == 0x99 && edge == 1) || (t.aux2 == 0x9A && edge == 0);
                    return holds;
                }
            }
            b = p;
            steps += 1;
        }
        return false;
    }

    /**
     * VM.typeAssignable's superclass display test (Baseline's displayTest), from block {@code first} on, with
     * {@code own} the object's Type and {@code ty} the non-zero target: a target with no display (an interface), an
     * object Type with none, or an ARRAY object (covariance) goes to {@code slow}; an object shallower than the
     * target to {@code shallow}. Answers {@code display[target.depth]}, loaded in the last block, which is left as
     * {@code cur} for the caller to end (it equals {@code ty} iff the object is an instance).
     */
    private int displayTest(MBlock first, int own, int ty, MBlock slow, MBlock shallow, Instr x)
    {
        return displayTest(first, own, ty, slow, shallow, null, null, x);
    }

    /**
     * {@link #displayTest}, and for an INTERFACE target (no display) the implements-bitmap test
     * ({@link #ifaceTest}) instead of the slow path when {@code ifacePass} is given: to {@code ifacePass} when the
     * object's Type implements it, to {@code ifaceFail} when its bitmap says it does not.
     */
    private int displayTest(MBlock first, int own, int ty, MBlock slow, MBlock shallow, MBlock ifacePass,
                            MBlock ifaceFail, Instr x)
    {
        MBlock odispB = subBlock(first);
        MBlock arrB = subBlock(odispB);
        MBlock depthB = subBlock(arrB);
        MBlock last = subBlock(depthB);
        MBlock ifaceB = ifacePass == null ? slow : subBlock(last);
        cur = first;
        int tdisp = load(ty, ObjectModel.TYPE_DISPLAY_OFFSET, x);
        condTo(CBZ, new int[] { tdisp }, 0, 0L, first, ifaceB, odispB, x);   // an interface target
        if (ifacePass != null)
        {
            cur = ifaceB;
            ifaceTest(ifaceB, own, ty, slow, ifacePass, ifaceFail, x);
        }
        cur = odispB;
        int odisp = load(own, ObjectModel.TYPE_DISPLAY_OFFSET, x);
        condTo(CBZ, new int[] { odisp }, 0, 0L, odispB, slow, arrB, x);      // a Type with no display
        cur = arrB;
        int word = load(own, ObjectModel.TYPE_INSTANCE_SIZE_OFFSET, x);
        int sh = temp();
        MInstr k = emit(LIMM, sh, null, x);
        k.imm = 16L;
        int hi = temp();
        emit(LSRV, hi, new int[] { word, sh }, x);
        int tag = temp();
        MInstr lo = emit(ANDLOW, tag, new int[] { hi }, x);
        lo.imm = 16L;                                        // bits 31..16 of the instanceSize word
        int want = temp();
        MInstr w = emit(LIMM, want, null, x);
        w.imm = ObjectModel.ARRAY_TYPE_TAG >>> 16;
        condTo(BCMP, new int[] { tag, want }, asm.A64Enc.EQ, 0L, arrB, slow, depthB, x);   // an array object
        cur = depthB;
        int tdep = load(ty, ObjectModel.TYPE_DEPTH_OFFSET, x);
        int odep = load(own, ObjectModel.TYPE_DEPTH_OFFSET, x);
        condTo(BCMP, new int[] { odep, tdep }, asm.A64Enc.LT, 0L, depthB, shallow, last, x);
        cur = last;
        int at = temp();
        MInstr a = emit(ADDLSL, at, new int[] { odisp, tdep }, x);
        a.imm = 3L;
        return load(at, 0, x);                               // display[target.depth]
    }

    /** Interface type tests answered by the implements bitmap inline instead of a helper call (a statistic). */
    public static int ifaceTests;

    /**
     * VM.typeAssignable's O(1) interface path, inline (CD's {@code checkcast Comparable} before every
     * {@code compareTo} was ~1.4% of the Pi suite's busy samples in VM.castOk/typeAssignable, 2026-12-07): the target
     * is an interface (depth -1) with a global ID 1..127 (TYPE_IMPLEMENTS_OFFSET holds it), the object's Type is no
     * array Type (every array is a Cloneable and a Serializable, which its bitmap does not say -- the helper knows)
     * and its doesImplement bitmap is computed (bit 0); then bit {@code id} of the two-word bitmap is the answer.
     * Anything else goes to {@code slow}. Ends every block it makes; {@code cur} is undefined after.
     */
    private void ifaceTest(MBlock first, int own, int ty, MBlock slow, MBlock pass, MBlock fail, Instr x)
    {
        ifaceTests += 1;
        MBlock idB = subBlock(first);
        MBlock arrB = subBlock(idB);
        MBlock bmB = subBlock(arrB);
        MBlock selB = subBlock(bmB);
        MBlock hiB = subBlock(selB);
        MBlock loB = subBlock(hiB);
        MBlock bitB = subBlock(loB);
        cur = first;
        int tdep = load(ty, ObjectModel.TYPE_DEPTH_OFFSET, x);
        int m1 = temp();
        MInstr k = emit(LIMM, m1, null, x);
        k.imm = -1L;
        condTo(BCMP, new int[] { tdep, m1 }, asm.A64Enc.NE, 0L, first, slow, idB, x);   // not an interface
        cur = idB;
        int id = load(ty, ObjectModel.TYPE_IMPLEMENTS_OFFSET, x);
        int one = temp();
        MInstr ko = emit(LIMM, one, null, x);
        ko.imm = 1L;
        int idm = temp();
        emit(SUB, idm, new int[] { id, one }, x);
        condTo(BCMP, new int[] { idm }, asm.A64Enc.HS, 127L, idB, slow, arrB, x);      // unnumbered (0) or out of range
        cur = arrB;
        int word = load(own, ObjectModel.TYPE_INSTANCE_SIZE_OFFSET, x);
        int sh = temp();
        MInstr ks = emit(LIMM, sh, null, x);
        ks.imm = 16L;
        int hi = temp();
        emit(LSRV, hi, new int[] { word, sh }, x);
        int tag = temp();
        MInstr lo = emit(ANDLOW, tag, new int[] { hi }, x);
        lo.imm = 16L;
        int want = temp();
        MInstr w = emit(LIMM, want, null, x);
        w.imm = ObjectModel.ARRAY_TYPE_TAG >>> 16;
        condTo(BCMP, new int[] { tag, want }, asm.A64Enc.EQ, 0L, arrB, slow, bmB, x);   // an array object
        cur = bmB;
        int b0 = load(own, ObjectModel.TYPE_IMPLEMENTS_OFFSET, x);
        int mark = temp();
        MInstr mk = emit(ANDLOW, mark, new int[] { b0 }, x);
        mk.imm = 1L;
        condTo(CBZ, new int[] { mark }, 0, 0L, bmB, slow, selB, x);                    // no computed bitmap
        cur = selB;
        condTo(BCMP, new int[] { id }, asm.A64Enc.LO, 64L, selB, loB, hiB, x);
        // Either arm leaves the bitmap word holding bit id in `bits`; lsrv shifts by id mod 64, so the same
        // register indexes both.
        int bits = temp();
        cur = hiB;
        MInstr ldHi = emit(LDRX, bits, new int[] { own }, x);
        ldHi.imm = ObjectModel.TYPE_IMPLEMENTS_OFFSET + 8;
        jumpTo(bitB, x);
        cur = loB;
        MInstr mv = MInstr.move(bits, b0);
        mv.bci = x.bci;
        cur.add(mv);
        jumpTo(bitB, x);
        cur = bitB;
        int sv = temp();
        emit(LSRV, sv, new int[] { bits, id }, x);
        int bit = temp();
        MInstr bb = emit(ANDLOW, bit, new int[] { sv }, x);
        bb.imm = 1L;
        condTo(CBNZ, new int[] { bit }, 0, 0L, bitB, pass, fail, x);
    }

    /** End the current block with a jump to {@code to} -- an arm of a lowering that rejoins (as Inliner's arms do,
     *  each arm defining the same result). */
    private void jumpTo(MBlock to, Instr x)
    {
        MInstr j = MInstr.jump(to);
        j.bci = x.bci;
        cur.add(j);
        cur.link(to);
    }

    /** {@code [base + off]} into a new temp. */
    private int load(int base, int off, Instr x)
    {
        int r = temp();
        MInstr l = emit(LDRX, r, new int[] { base }, x);
        l.imm = off;
        return r;
    }

    /** End block {@code b} with the conditional terminator {@code op} (aux the condition, imm a compare constant):
     *  taken to {@code yes}, else {@code no}. */
    private void condTo(int op, int[] uses, int cond, long imm, MBlock b, MBlock yes, MBlock no, Instr x)
    {
        MInstr t = emit(op, -1, uses, x);
        t.aux = cond;
        t.imm = imm;
        t.term = true;
        t.targets = new MBlock[] { yes, no };
        b.link(yes);
        b.link(no);
    }

    /**
     * Baseline's emitStopPoll, at a loop header: when a stop is pending anywhere, {@code VM.stopPoll} answers this
     * task's stop error (or 0), and a non-zero one is thrown from the header's bci.
     */
    private void stopPoll(Block blk)
    {
        int pos = blk.startBci;
        int cell = temp();
        MInstr k = emit(LIMM, cell, null, pos);
        k.imm = syms.stopCellAddr();
        int w = temp();
        MInstr l = emit(LDRX, w, new int[] { cell }, pos);
        l.imm = 0;
        MBlock from = cur;
        MBlock slow = subBlock(from);
        MBlock ok = subBlock(slow);
        moveSuccs(from, ok);
        MInstr br = emit(CBZ, -1, new int[] { w }, pos);
        br.term = true;
        br.targets = new MBlock[] { ok, slow };
        from.link(ok);
        from.link(slow);
        cur = slow;
        int err = valueVreg(Kind.A);
        callInstr(HCALL, err, new int[0], Symbols.STOP_POLL, 0, pos);
        // Like a yieldpoint, this call is rare and sits in a loop header: the emitter saves and reloads the
        // floating-point registers round it (A64Emit.fpAroundPoll), so it clobbers none of them. Left as an
        // ordinary call it put every double live round the loop in the frame -- MEASURED (SciMark 2.0a through
        // /run, virt): Sparse 709 against 811 for the same program run as main, which has no stop poll.
        MInstr poll = cur.code[cur.n - 1];
        poll.clobbers = new long[] { poll.clobbers[RegFile.INT], 0L };
        MBlock thr = subBlock(slow);
        MInstr keep = emit(CBZ, -1, new int[] { err }, pos);
        keep.term = true;
        keep.targets = new MBlock[] { ok, thr };
        slow.link(ok);
        slow.link(thr);
        cur = thr;
        throwValue(err, pos);
        cur = ok;
    }

    /** Baseline's emitSyncEnter for an instance method: take {@code this}'s monitor, keyed by this frame's sp (the
     *  unwinder releases it there if an exception leaves the method). Before bci 0, so no handler covers it. */
    private void syncEnter(Block entry)
    {
        int recv = -1;
        for (int i = 0; i < entry.nCode; i++)
        {
            if (entry.code[i].op == Op.PARAM && entry.code[i].aux == 0)
            {
                recv = vreg[entry.code[i].id];
            }
        }
        if (!compiler.ThinLock.storesLocal0(g.code))
        {
            // The thin lock inline and no per-call record (Baseline's syncInline): the monitor goes in local 0's
            // reference home once it is held -- null until then -- where the unwinder finds it (VM.syncMonitorAt).
            syncHome = home(0, Kind.A);
            callInstr(HCALL, -1, new int[] { recv }, Symbols.MON_ENTER, THIN_ENTER, -1);
            MInstr m = emit(HSTORE, -1, new int[] { recv }, -1);
            m.aux = syncHome;
            return;
        }
        int sp = temp();
        emit(SPVAL, sp, null, -1);
        callInstr(HCALL, -1, new int[] { recv, sp }, Symbols.MON_ENTER_SYNC, 0, -1);
    }

    /** The home slot holding a synchronized method's monitor when its thin lock is inline, or -1. */
    public int syncHome()
    {
        return syncHome;
    }

    /** Everything this increment does not select, decided before any machine IR exists. */
    private int screen()
    {
        checks = syms.implicitChecks();
        rtChecks = syms.runtimeChecks();
        typeChecks = syms.typeChecks();
        stopPolls = checks && syms.stopPolls() && syms.stopCellAddr() != 0L;
        captureTraces = syms.captureTraces();
        polls = syms.yieldCellAddr() != 0L && !uninterruptible;
        loopPolls = polls || stopPolls ? baselineLoopHeaders(g.code) : null;
        if (loopPolls != null && anyTrue(loopPolls))
        {
            nonLeaf = true;                                  // a loop's yieldpoint (or stop poll) is a call
        }
        if (baselineNonLeaf(g.code))
        {
            nonLeaf = true;                                  // Baseline's leaf decision, so the polls and LR match
        }
        boolean trapsOk = checks && !uninterruptible && !g.isSynchronized && !noTraps && !hasMonitors();
        deoptCell = trapsOk ? syms.deoptCountdownCell() : 0L;
        deoptOk = deoptCell != 0L;
        guardTraps = trapsOk && syms.deoptGuards();
        if (g.isSynchronized && checks)
        {
            if (g.isStatic)
            {
                return R_SYNC;                               // the class's own monitor: not yet (Baseline takes it)
            }
            sync = true;                                     // the implicit monitor is metal-JIT only, as Baseline's
            nonLeaf = true;
        }
        int args = 0;
        for (int b = 0; b < g.nBlocks; b++)
        {
            Block blk = g.blocks[b];

            for (int i = 0; i < blk.nPhis; i++)
            {
                if (!intLike(blk.phis[i].kind))
                {
                    return R_FLOAT;
                }
            }
            for (int i = 0; i < blk.nCode; i++)
            {
                Instr x = blk.code[i];
                if (x.kind != Kind.V && !intLike(x.kind))
                {
                    return R_FLOAT;
                }
                if (x.op == Op.PARAM)
                {
                    args += 1;
                }
                int r = screenOp(x);
                if (r != OK)
                {
                    return r;
                }
                if (x.op == Op.THROW || x.op == Op.MONITORENTER || x.op == Op.MONITOREXIT
                    || (x.op == Op.REM && (x.kind == Kind.F || x.kind == Kind.D)))
                {
                    nonLeaf = true;                          // helper calls
                }
                if (x.op == Op.INVOKE)
                {
                    r = screenCall(x);
                    if (r != OK)
                    {
                        return r;
                    }
                }
                if ((x.op == Op.GETSTATIC || x.op == Op.PUTSTATIC) && syms.needsInitGuard((int) x.aux))
                {
                    return R_INTRINSIC;                      // an init-guard helper call before it (Locale only)
                }
                if (x.op == Op.NEW && syms.needsInitGuardClass((int) x.aux))
                {
                    return R_INTRINSIC;
                }
                if (x.op == Op.NEW || x.op == Op.NEWARRAY || x.op == Op.ANEWARRAY || x.op == Op.MULTIANEWARRAY
                    || x.op == Op.CHECKCAST || x.op == Op.INSTANCEOF)
                {
                    nonLeaf = true;                          // each is a helper call
                }
                if (x.op == Op.LDC)
                {
                    int tag = g.cpTag[(int) x.aux];
                    if (tag != 7 && tag != 8)
                    {
                        return R_OP;                         // MethodHandle / MethodType / dynamic: later
                    }
                }
            }
        }
        return args > MAX_ARGS ? R_ARGS : OK;
    }

    /** A value the integer registers hold: floats and doubles too, as their bits (Baseline's representation). */
    private static boolean intLike(int k)
    {
        return k == Kind.I || k == Kind.J || k == Kind.F || k == Kind.D || Kind.refLike(k);
    }

    /** A direct call (invokestatic, invokespecial) through the {@link Symbols} seam, as Baseline's lowerCall; the
     *  others -- dispatch, intrinsics, the special lowerings -- are later increments. */
    private int screenCall(Instr x)
    {
        int cp = (int) x.aux;
        if (x.aux2 == 0xBA)
        {
            if (syms.isLambdaIndy(cp))
            {
                nonLeaf = true;                              // a lambda: an allocation (lambda below)
                return OK;
            }
            return R_DISPATCH;                               // concat, records, switches, other bootstraps
        }
        if (x.aux2 != 0xB7 && syms.isIntrinsicCall(cp))
        {
            if (!supportedIntrinsic(syms.intrinsicId(cp)))
            {
                return R_INTRINSIC;
            }
            if (syms.intrinsicEmitsCall(cp) || rawCall(syms.intrinsicId(cp)))
            {
                nonLeaf = true;                              // AddressArray.create allocates: a call, as Baseline sees it
            }
            return OK;
        }
        if (x.aux2 == 0xB8 && syms.mathIntrinsicId(cp) >= 0)
        {
            return OK;
        }
        if (x.in.length > MAX_ARGS)
        {
            return R_ARGS;
        }
        if (x.aux2 == 0xB6 || x.aux2 == 0xB9)
        {
            return screenDispatch(x, cp);
        }
        if (syms.isIntrinsicCall(cp) || syms.mathIntrinsicId(cp) >= 0 || syms.isGetCallerClass(cp)
            || syms.isMhSigPoly(cp) || syms.isWatchedCall(cp) || syms.isWatchedCallArgs(cp))
        {
            return R_INTRINSIC;
        }
        if (x.aux2 == 0xB8 && syms.needsInitGuard(cp))
        {
            return R_INTRINSIC;                              // an init-guard helper call before it (Locale only)
        }
        if (x.in.length > MAX_ARGS)
        {
            return R_ARGS;
        }
        if (x.aux2 == 0xB7 && syms.isSkippableInit(cp))
        {
            return OK;                                       // super() into a root class: no call at all
        }
        nonLeaf = true;
        return OK;
    }

    /** invokevirtual / invokeinterface: Baseline's dispatch shapes, in the writer's world (no guards). */
    private int screenDispatch(Instr x, int cp)
    {
        if (syms.isIntrinsicCall(cp) || syms.isMhSigPoly(cp) || syms.isWatchedCall(cp) || syms.isWatchedCallArgs(cp)
            || syms.isWatchedRecv(cp))
        {
            return R_INTRINSIC;
        }
        nonLeaf = true;
        if (x.aux2 == 0xB9 && !syms.isObjectPublicMethod(cp))
        {
            return checks && syms.interfaceSlot(cp) < 0 ? R_UNRESOLVED : OK;   // itable dispatch (board: late = later)
        }
        if (syms.isGetClass(cp) || syms.isArrayClone(cp) || syms.monitorOp(cp) != 0)
        {
            return OK;                                       // a helper call
        }
        if (syms.isDesiredAssertionStatus(cp))
        {
            return OK;                                       // folds to false
        }
        if (syms.defaultDispatch(cp))
        {
            return R_DISPATCH;
        }
        return syms.vtableSlot(cp) < 0 ? R_UNRESOLVED : OK;
    }

    /** Debug (JOENG_OPT_BLOCKERS): every op that blocks the back end, counted by name across the build. */
    public static final int[] BLOCKED_BY = new int[Op.COUNT];

    private static int screenOp(Instr x)
    {
        int r = screenOp0(x);
        if (r != OK)
        {
            BLOCKED_BY[x.op] += 1;
        }
        return r;
    }

    private static int screenOp0(Instr x)
    {
        int op = x.op;
        if (op == Op.MULTIANEWARRAY && x.in.length > MAX_MULTI_DIMS)
        {
            return R_OP;                                     // as Baseline, which refuses it at compile time
        }
        if (op == Op.LDC && x.kind != Kind.A)
        {
            return R_OP;                                     // a dynamic constant of a primitive type
        }
        return OK;
    }

    // ----- emission into machine IR -------------------------------------------------------------------------

    private void params(Block entry)
    {
        int n = 0;
        for (int i = 0; i < entry.nCode; i++)
        {
            if (entry.code[i].op == Op.PARAM)
            {
                n += 1;
            }
        }
        int[] defs = new int[n];
        int[] pins = new int[n];
        for (int i = 0; i < entry.nCode; i++)
        {
            Instr x = entry.code[i];
            if (x.op == Op.PARAM)
            {
                defs[(int) x.aux] = vreg[x.id];
                pins[(int) x.aux] = (int) x.aux;               // argument k arrives in xk (Baseline's convention)
                if (x.aux == 0 && !g.isStatic)
                {
                    thisV = vreg[x.id];
                }
            }
        }
        MInstr p = new MInstr(PARAMS, defs, null);
        p.fixedDefs = pins;
        cur.add(p);
    }

    private MInstr emit(int op, int d, int[] uses, Instr from)
    {
        return emit(op, d, uses, from.bci);
    }

    private MInstr emit(int op, int d, int[] uses, int bci)
    {
        MInstr m = new MInstr(op, d < 0 ? null : new int[] { d }, uses);
        m.bci = bci;
        cur.add(m);
        return m;
    }

    private int temp()
    {
        return f.newVreg(RegFile.INT);
    }

    private int v(Instr x)
    {
        return vreg[x.id];
    }

    private void one(Instr x)
    {
        int op = x.op;
        int d = x.kind == Kind.V ? -1 : v(x);
        boolean isInt = x.kind == Kind.I;
        if (op == Op.CONST || op == Op.NULL)
        {
            MInstr m = emit(LIMM, d, null, x);
            m.imm = op == Op.NULL ? 0L : x.aux;
        }
        else if (op == Op.DEOPT_VALUE)
        {
            // O5-2 D3: an OSR prologue's captured value, from the task's deopt holder (Deopt.value); a float's bits
            // come back zero-extended and an int's sign-extended, which is how this tier holds them
            int k = temp();
            MInstr li = emit(LIMM, k, null, x);
            li.imm = x.aux;
            callInstr(HCALL, d, new int[] { k }, Symbols.DEOPT_VALUE, 0, x);
            nonLeaf = true;
        }
        else if ((op == Op.ADD || op == Op.SUB || op == Op.MUL || op == Op.DIV || op == Op.NEG)
                 && (x.kind == Kind.F || x.kind == Kind.D))
        {
            int base = op == Op.ADD ? 0x62 : (op == Op.SUB ? 0x66 : (op == Op.MUL ? 0x6A : (op == Op.DIV ? 0x6E : 0x76)));
            int[] in = op == Op.NEG ? new int[] { v(x.in[0]) } : new int[] { v(x.in[0]), v(x.in[1]) };
            MInstr m = emit(FPOP, d, in, x);
            m.aux = base + (x.kind == Kind.D ? 1 : 0);
        }
        else if (op == Op.REM && (x.kind == Kind.F || x.kind == Kind.D))
        {
            frem(x, d);
        }
        else if ((op == Op.ADD || op == Op.SUB) && (isInt || x.kind == Kind.J) && addImm(x.in[1]))
        {
            MInstr m = emit(ADDI, isInt ? temp() : d, new int[] { v(x.in[0]) }, x);   // the immediate form (O2-1)
            m.imm = op == Op.ADD ? x.in[1].aux : -x.in[1].aux;
            if (isInt)
            {
                emit(SXTW, d, new int[] { m.defs[0] }, x);
            }
        }
        else if (op == Op.ADD || op == Op.SUB || op == Op.MUL || op == Op.DIV)
        {
            int mop = op == Op.ADD ? ADD : (op == Op.SUB ? SUB : (op == Op.MUL ? MUL : SDIV));
            int[] in = { v(x.in[0]), v(x.in[1]) };
            if (op == Op.DIV)
            {
                divisorCheck(in[1], x);
            }
            if (isInt)
            {
                int t = temp();
                emit(mop, t, in, x);
                emit(SXTW, d, new int[] { t }, x);         // re-canonicalize (idiv: INT_MIN / -1 wraps)
            }
            else
            {
                emit(mop, d, in, x);
            }
        }
        else if (op == Op.REM)
        {
            int a = v(x.in[0]);
            int b = v(x.in[1]);
            divisorCheck(b, x);
            int q = temp();
            emit(SDIV, q, new int[] { a, b }, x);
            emit(MSUB, d, new int[] { q, b, a }, x);       // a - (a / b) * b: in range for ints, as Baseline's
        }
        else if (op == Op.NEG)
        {
            unaryCanon(NEG, d, v(x.in[0]), isInt, x);
        }
        else if ((op == Op.AND || op == Op.OR || op == Op.XOR) && logicalImm(x.in[1]) >= 0)
        {
            MInstr m = emit(LOGI, d, new int[] { v(x.in[0]) }, x);   // st & -8: one instruction, not a 4-word constant
            m.aux = op == Op.AND ? 0 : (op == Op.OR ? 1 : 2);
            m.imm = logicalImm(x.in[1]);
        }
        else if (op == Op.AND || op == Op.OR || op == Op.XOR)
        {
            int mop = op == Op.AND ? AND : (op == Op.OR ? ORR : EOR);
            emit(mop, d, new int[] { v(x.in[0]), v(x.in[1]) }, x);
        }
        else if (op == Op.SHL || op == Op.SHR || op == Op.USHR)
        {
            shift(x, d, isInt);
        }
        else if (op == Op.CMP && x.aux2 != 0x94)
        {
            MInstr m = emit(FPOP, d, new int[] { v(x.in[0]), v(x.in[1]) }, x);
            m.aux = x.aux2;                                  // fcmpl/fcmpg/dcmpl/dcmpg
        }
        else if (op == Op.CMP)
        {
            if (!cmpFused[x.id])
            {
                emit(LCMP, d, new int[] { v(x.in[0]), v(x.in[1]) }, x);   // else every use is a fused branch
            }
        }
        else if (op == Op.CONV)
        {
            conv(x, d);
        }
        else if (op == Op.GETFIELD)
        {
            int cp = (int) x.aux;
            nullCheck(v(x.in[0]), x);
            MInstr m = emit(LDRX, d, new int[] { v(x.in[0]) }, x);
            m.imm = syms.fieldOffset(cp);
            m.aux = syms.isVolatileField(cp, false) ? 1 : 0;
        }
        else if (op == Op.GETSTATIC)
        {
            int cp = (int) x.aux;
            int a = temp();
            MInstr sa = emit(STATICADDR, a, null, x);
            sa.aux = cp;
            MInstr m = emit(LDRX, d, new int[] { a }, x);
            m.imm = 0;
            m.aux = syms.isVolatileField(cp, true) ? 1 : 0;
        }
        else if (op == Op.PUTSTATIC)
        {
            int cp = (int) x.aux;
            int a = temp();
            MInstr sa = emit(STATICADDR, a, null, x);
            sa.aux = cp;
            store(STRX, a, v(x.in[0]), 0, syms.isVolatileField(cp, true), x);
            if (compiler.Baseline.fieldIsRef(g.cls, g.cpOff, cp))
            {
                barrier(a, v(x.in[0]), true, x);             // the CELL into the slot log (S7-4d''), as Baseline
            }
        }
        else if (op == Op.PUTFIELD)
        {
            int cp = (int) x.aux;
            int obj = v(x.in[0]);
            nullCheck(obj, x);
            store(STRX, obj, v(x.in[1]), syms.fieldOffset(cp), syms.isVolatileField(cp, false), x);
            if (compiler.Baseline.fieldIsRef(g.cls, g.cpOff, cp))
            {
                barrier(obj, v(x.in[1]), false, x);
            }
        }
        else if (op == Op.ASTORE)
        {
            arrayStore(x);
        }
        else if (op == Op.NEW)
        {
            int cp = (int) x.aux;
            int bytes = syms.objectSize(cp);
            int want = (bytes + 7) & -8;
            if (want < ObjectModel.HEADER_SIZE)
            {
                want = ObjectModel.HEADER_SIZE;
            }
            MBlock join = null;
            // Pretenuring (vm.Nursery's census): the class's flag word is tested at EACH allocation, so a Type the
            // census flags after this compile -- the usual order: hot code compiles in the first iteration, the
            // census decides a few minor phases later -- allocates old from then on. Set: Heap.allocOld.
            long flag = uninterruptible ? 0L : syms.pretenureFlag(cp);
            MBlock oldJoin = null;
            if (flag != 0L)
            {
                pretenuredNews += 1;
                MBlock from = cur;
                MBlock oldB = subBlock(from);
                MBlock youngB = subBlock(oldB);
                oldJoin = subBlock(youngB);
                moveSuccs(from, oldJoin);
                int fa = temp();
                MInstr fk = emit(LIMM, fa, null, x);
                fk.imm = flag;
                int fv = load(fa, 0, x);
                condTo(CBZ, new int[] { fv }, 0, 0L, from, youngB, oldB, x);
                cur = oldB;
                if (syms.fastAlloc() && want <= Symbols.ALLOC_FAST_MAX)
                {
                    // The tenured buffer's stub (vm.AllocStub's old entry): a bump like the nursery's; 0 sends the
                    // allocation to Heap.allocTenured, which refills the buffer.
                    int osz0 = temp();
                    MInstr ok0 = emit(LIMM, osz0, null, x);
                    ok0.imm = want;
                    fastAlloc(d, new int[] { osz0 }, Symbols.ALLOC_FAST_OLD, x);
                    MBlock oldSlow = subBlock(oldB);
                    condTo(CBNZ, new int[] { d }, 0, 0L, oldB, oldJoin, oldSlow, x);
                    cur = oldSlow;
                }
                int osz = temp();
                MInstr ok = emit(LIMM, osz, null, x);
                ok.imm = bytes;
                callInstr(HCALL, d, new int[] { osz }, Symbols.HEAP_ALLOC_OLD, 0, x);
                jumpTo(oldJoin, x);
                cur = youngB;
            }
            if (syms.fastAlloc() && !uninterruptible && want <= Symbols.ALLOC_FAST_MAX)
            {
                // The nursery fast path (Baseline.lowerNew's): d = the block, or 0, which takes the slow arm -- the
                // ordinary Heap.alloc call. Both arms define d, as instanceOf's arms do.
                fastNew(d, want, x);
                MBlock from = cur;
                MBlock slow = subBlock(from);
                join = subBlock(slow);
                moveSuccs(from, join);
                condTo(CBNZ, new int[] { d }, 0, 0L, from, join, slow, x);
                cur = slow;
            }
            int size = temp();
            MInstr k = emit(LIMM, size, null, x);
            k.imm = bytes;
            callInstr(HCALL, d, new int[] { size }, Symbols.HEAP_ALLOC, 0, x);
            if (join != null)
            {
                jumpTo(join, x);
                cur = join;
            }
            if (oldJoin != null)
            {
                jumpTo(oldJoin, x);
                cur = oldJoin;
            }
            MInstr t = emit(TIBSTORE, -1, new int[] { d }, x);
            t.aux = cp;
        }
        else if (op == Op.NEWARRAY || op == Op.ANEWARRAY)
        {
            boolean ref = op == Op.ANEWARRAY;
            int t = newArray(x, sizeCheck(v(x.in[0]), x), ref ? 8 : elemSize(x.aux2));
            MInstr tag = emit(TAGARRAY, -1, new int[] { t }, x);
            tag.aux = ref ? (int) x.aux : x.aux2;
            tag.imm = ref ? 1 : 0;
            MInstr m = MInstr.move(d, t);
            m.bci = x.bci;
            cur.add(m);
        }
        else if (op == Op.MULTIANEWARRAY)
        {
            int dims = x.in.length;
            int[] counts = new int[dims];
            for (int i = 0; i < dims; i++)
            {
                counts[i] = sizeCheck(v(x.in[i]), x);        // JVMS 6.5: every count, before anything is allocated
            }
            int[] args = new int[2 + MAX_MULTI_DIMS];        // vm/VM.multiNewArray(desc, dims, c0..c3)
            args[0] = temp();
            MInstr da = emit(DESCADDR, args[0], null, x);
            da.aux = (int) x.aux;
            args[1] = temp();
            MInstr dk = emit(LIMM, args[1], null, x);
            dk.imm = dims;
            for (int i = 0; i < MAX_MULTI_DIMS; i++)
            {
                if (i < dims)
                {
                    args[2 + i] = counts[i];
                }
                else
                {
                    args[2 + i] = temp();
                    MInstr z = emit(LIMM, args[2 + i], null, x);
                    z.imm = 0;
                }
            }
            callInstr(HCALL, d, args, Symbols.MULTI_NEW_ARRAY, 0, x);
        }
        else if (op == Op.CHECKCAST && typeChecks)
        {
            checkCast(x, d);
        }
        else if (op == Op.INSTANCEOF)
        {
            instanceOf(x, d);
        }
        else if (op == Op.CHECKCAST)
        {
            imageCheckCast(x, d);
        }
        else if (op == Op.LDC)
        {
            int tag = g.cpTag[(int) x.aux];
            MInstr m = emit(tag == 8 ? LDCSTR : LDCCLASS, d, null, x);
            m.aux = (int) x.aux;
        }
        else if (op == Op.ARRAYLENGTH)
        {
            nullCheck(v(x.in[0]), x);
            MInstr m = emit(LDRX, d, new int[] { v(x.in[0]) }, x);
            m.imm = ObjectModel.ARRAY_LENGTH_OFFSET;
        }
        else if (op == Op.ALOAD)
        {
            arrayLoad(x, d);
        }
        else if (op == Op.GOTO)
        {
            MInstr j = MInstr.jump(mblock[x.targets[0].rpo]);
            j.bci = x.bci;
            cur.add(j);
        }
        else if (op == Op.IF)
        {
            branch(x);
        }
        else if (op == Op.SWITCH)
        {
            MInstr m = emit(SWITCH, -1, new int[] { canonIn(x.in[0], x) }, x);
            m.term = true;
            m.keys = x.keys;
            m.targets = targets(x);
        }
        else if (op == Op.INVOKE)
        {
            call(x, d);
        }
        else if (op == Op.STORE_LOCAL)
        {
            MInstr m = emit(HSTORE, -1, new int[] { v(x.in[0]) }, x);
            m.aux = home((int) x.aux, x.in[0].kind);
        }
        else if (op == Op.LOAD_LOCAL)
        {
            MInstr m = emit(HLOAD, d, null, x);
            m.aux = home((int) x.aux, x.kind);
        }
        else if (op == Op.CATCH)
        {
            MInstr m = emit(CATCHX, d, null, x);
            m.fixedDefs = new int[] { EXC_REG };
        }
        else if (op == Op.THROW)
        {
            athrow(x);
        }
        else if (op == Op.MONITORENTER || op == Op.MONITOREXIT)
        {
            nullCheck(v(x.in[0]), x);
            callInstr(HCALL, -1, new int[] { v(x.in[0]) }, op == Op.MONITORENTER ? Symbols.MON_ENTER
                      : Symbols.MON_EXIT, op == Op.MONITORENTER ? THIN_ENTER : THIN_EXIT, x);
        }
        else if (op == Op.RETURN)
        {
            if (sync)
            {
                if (syncHome >= 0)
                {
                    // From the home, not the receiver's register: a return a handler reaches has no value of the
                    // try's left in a register (that is what the homes are for).
                    int mon = valueVreg(Kind.A);
                    MInstr hl = emit(HLOAD, mon, null, x);
                    hl.aux = syncHome;
                    callInstr(HCALL, -1, new int[] { mon }, Symbols.MON_EXIT, THIN_EXIT, x);
                }
                else
                {
                    callInstr(HCALL, -1, new int[0], Symbols.MON_EXIT_SYNC, 0, x);   // Baseline's emitSyncExit
                }
            }
            MInstr m;
            if (x.in.length == 0)
            {
                m = emit(RET, -1, null, x);
            }
            else
            {
                m = emit(RET, -1, new int[] { v(x.in[0]) }, x);
                m.fixedUses = new int[] { 0 };
            }
            m.term = true;
        }
        else
        {
            reason = R_OP;
        }
    }

    /** A register for an IR value, typed for the collector by its kind (an ObjectReference is a reference). */
    private int valueVreg(int kind)
    {
        // a float or a double lives in a floating-point register; FpLegal moves its bits where an instruction
        // wants them in an integer one
        int v = f.newVreg(kind == Kind.F || kind == Kind.D ? RegFile.FP : RegFile.INT);
        if (kind == Kind.A || kind == Kind.O)
        {
            f.vgc[v] = MFunc.GC_REF;
        }
        else if (kind == Kind.R)
        {
            f.vgc[v] = MFunc.GC_DREF;
        }
        return v;
    }

    private void call(Instr x, int d)
    {
        int cp = (int) x.aux;
        if (x.aux2 == 0xBA)
        {
            lambda(x, d, cp);
            return;
        }
        if (x.aux2 == 0xB7 && syms.isSkippableInit(cp))
        {
            return;
        }
        if (x.aux2 != 0xB7 && syms.isIntrinsicCall(cp))
        {
            if (cmpFused[x.id] || addrFolded[x.id])
            {
                return;                                      // every use is a fused branch (unboxedIf) or folded
            }                                                //   into a load's or store's offset (foldedAddr)
            MBlock fromBlk = cur;
            int from = cur.n;
            intrinsic(x, d, syms.intrinsicId(cp));
            for (int i = from; i < fromBlk.n; i++)
            {
                fromBlk.code[i].pinned = true;               // magic intrinsics are pinned (BACKLOG O-constraints)
            }
            for (int i = 0; cur != fromBlk && i < cur.n; i++)
            {
                cur.code[i].pinned = true;                   // ... and after a check's throw block (O4-1a)
            }
            return;
        }
        if (x.aux2 == 0xB8 && syms.mathIntrinsicId(cp) >= 0)
        {
            int mh = syms.mathIntrinsicId(cp);
            if (mh == compiler.Intrinsics.FSQRT)
            {
                emit(FSQRT, d, new int[] { v(x.in[0]) }, x);      // Math/StrictMath.sqrt(D)D, as Baseline
                return;
            }
            emit(mh == compiler.Intrinsics.SMULH ? SMULH : UMULH, d, new int[] { v(x.in[0]), v(x.in[1]) }, x);
            return;
        }
        MBlock copied = x.aux2 == 0xB8 && d < 0 && isArraycopy(cp) ? arraycopyInline(x) : null;
        if (deoptOk)
        {
            deoptCountdown(x);                               // O5-2 optdeopt=N: re-execute this invoke in Baseline
        }
        callState = null;
        callStateUses = null;
        if (guardTraps && (x.aux2 == 0xB6 || x.aux2 == 0xB9))
        {
            int[][] su = new int[1][];
            callState = mstate(x.state, su);                 // O5-2 D2: a failed speculation re-executes the invoke
            callStateUses = su[0];
        }
        if ((x.aux2 == 0xB6 && !syms.isDesiredAssertionStatus(cp)) || x.aux2 == 0xB9)
        {
            nullCheck(v(x.in[0]), x);                        // a call on a null receiver (Baseline's order: first)
        }
        if (x.aux2 == 0xB6 && literalEquals(x, d, cp))
        {
            return;
        }
        if (x.aux2 == 0xB6 || (x.aux2 == 0xB9 && syms.isObjectPublicMethod(cp)))
        {
            if (virtualSpecial(x, d, cp))
            {
                return;
            }
        }
        int n = x.in.length;
        int[] args = new int[n];
        int[] pins = new int[n];
        for (int i = 0; i < n; i++)
        {
            args[i] = v(x.in[i]);
            pins[i] = i;                                     // argument i in xi (receiver first)
        }
        int mop = CALL;
        long imm = x.aux2 == 0xB8 ? 0 : 1;
        if (x.aux2 == 0xB9 && !syms.isObjectPublicMethod(cp))
        {
            mop = ICALL;
            imm = syms.interfaceSlot(cp);
        }
        else if (x.aux2 == 0xB6 && syms.exactVirtual(cp))
        {
            devirtualized += 1;                              // a final class's own method: a direct call, as invokespecial
        }
        else if (x.aux2 == 0xB6 || x.aux2 == 0xB9)
        {
            mop = VCALL;
            imm = syms.vtableSlot(cp);
        }
        if (checks && (mop == VCALL || mop == ICALL))
        {
            dispatchChecked(x, d, args, cp, mop, imm);
            return;
        }
        callInstr(mop, d, args, cp, imm, x);
        if (copied != null)
        {
            jumpTo(copied, x);                               // the call was arraycopyInline's slow arm
            cur = copied;
        }
    }

    /** Sites whose System.arraycopy took {@link #arraycopyInline}'s inline byte copy. */
    public static int arraycopyInlined;

    /** The longest copy (bytes) the inline arm takes; a longer one calls the native, which copies a word at a time. */
    static final int ARRAYCOPY_INLINE_MAX = 32;

    /** {@code cp} names {@code java/lang/System.arraycopy(Object, int, Object, int, int)}. */
    private boolean isArraycopy(int cp)
    {
        return fnv(g.cls, classfile.ClassReader.refClassNameOff(g.cls, g.cpOff, cp)) == 0x234c426372655006L
               && fnv(g.cls, classfile.ClassReader.refNameOff(g.cls, g.cpOff, cp)) == 0x63fe1877cc6ad81bL
               && fnv(g.cls, classfile.ClassReader.refDescOff(g.cls, g.cpOff, cp)) == 0x89d6d97ed3ba0f03L;
    }

    /**
     * {@code System.arraycopy} of a short byte range between two DISTINCT arrays of the same one-byte primitive Type,
     * copied at the site: the checks of {@code vm.RawCopy.primFast} (both non-null, the same typed TIB, its Type the
     * untagged-flag array Type with element size 1 and no element Type, all three ints non-negative, both ranges in
     * bounds), then {@link #COPYB}. Anything else -- the same array (an overlap), another Type, more than
     * {@link #ARRAYCOPY_INLINE_MAX} bytes, a check that fails and must throw stock's exception -- takes the call
     * unchanged. Leaves {@code cur} at that slow arm and answers the join, which {@link #call} branches to after it.
     *
     * <p>MEASURED why (Pi, 2026-12-07): AWFY Json's {@code String.substring} of one character copies one byte through
     * {@code Arrays.copyOfRange}; the native, {@code primFast} and {@code copyBytes} were ~15% of Json's samples
     * even with RawCopy opt-compiled. HotSpot intrinsifies arraycopy the same way.
     */
    private MBlock arraycopyInline(Instr x)
    {
        arraycopyInlined += 1;
        int src = v(x.in[0]);
        int dst = v(x.in[2]);
        MBlock from = cur;
        MBlock dstB = subBlock(from);
        MBlock sameB = subBlock(dstB);
        MBlock tibB = subBlock(sameB);
        MBlock rawB = subBlock(tibB);
        MBlock typeB = subBlock(rawB);
        MBlock elemB = subBlock(typeB);
        MBlock signB = subBlock(elemB);
        MBlock maxB = subBlock(signB);
        MBlock srcB = subBlock(maxB);
        MBlock dstLenB = subBlock(srcB);
        MBlock copyB = subBlock(dstLenB);
        MBlock slow = subBlock(copyB);
        MBlock join = subBlock(slow);
        moveSuccs(from, join);
        condTo(CBZ, new int[] { src }, 0, 0L, from, slow, dstB, x);
        cur = dstB;
        condTo(CBZ, new int[] { dst }, 0, 0L, dstB, slow, sameB, x);
        cur = sameB;
        condTo(BCMP, new int[] { src, dst }, asm.A64Enc.EQ, 0L, sameB, slow, tibB, x);   // one array: may overlap
        cur = tibB;
        int tib = load(src, ObjectModel.TIB_OFFSET, x);
        int dtib = load(dst, ObjectModel.TIB_OFFSET, x);
        condTo(BCMP, new int[] { tib, dtib }, asm.A64Enc.NE, 0L, tibB, slow, rawB, x);
        cur = rawB;
        condTo(BCMP, new int[] { tib }, asm.A64Enc.LS, ObjectModel.MAX_RAW_ARRAY_TIB, rawB, slow, typeB, x);
        cur = typeB;
        int ty = load(tib, 0, x);
        int w = load(ty, 0, x);
        int tag = temp();
        MInstr kt = emit(LIMM, tag, null, x);
        kt.imm = ObjectModel.ARRAY_TYPE_TAG | 1L;           // an array Type, no flags, one-byte elements
        condTo(BCMP, new int[] { w, tag }, asm.A64Enc.NE, 0L, typeB, slow, elemB, x);
        cur = elemB;
        int el = load(ty, ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET, x);
        condTo(CBNZ, new int[] { el }, 0, 0L, elemB, slow, signB, x);
        cur = signB;
        int sp = temp();
        emit(SXTW, sp, new int[] { v(x.in[1]) }, x);
        int dp = temp();
        emit(SXTW, dp, new int[] { v(x.in[3]) }, x);
        int n = temp();
        emit(SXTW, n, new int[] { v(x.in[4]) }, x);
        int or1 = temp();
        emit(ORR, or1, new int[] { sp, dp }, x);
        int or2 = temp();
        emit(ORR, or2, new int[] { or1, n }, x);
        condTo(BCMP, new int[] { or2 }, asm.A64Enc.LT, 0L, signB, slow, maxB, x);
        cur = maxB;
        condTo(BCMP, new int[] { n }, asm.A64Enc.GT, ARRAYCOPY_INLINE_MAX, maxB, slow, srcB, x);
        cur = srcB;
        int sl = load(src, ObjectModel.ARRAY_LENGTH_OFFSET, x);
        int se = temp();
        emit(ADD, se, new int[] { sp, n }, x);
        condTo(BCMP, new int[] { se, sl }, asm.A64Enc.GT, 0L, srcB, slow, dstLenB, x);
        cur = dstLenB;
        int dl = load(dst, ObjectModel.ARRAY_LENGTH_OFFSET, x);
        int de = temp();
        emit(ADD, de, new int[] { dp, n }, x);
        condTo(BCMP, new int[] { de, dl }, asm.A64Enc.GT, 0L, dstLenB, slow, copyB, x);
        cur = copyB;
        int fa = temp();
        emit(ADD, fa, new int[] { src, sp }, x);
        int fb = temp();
        MInstr af = emit(ADDI, fb, new int[] { fa }, x);
        af.imm = ObjectModel.ARRAY_BASE_OFFSET;
        int ta = temp();
        emit(ADD, ta, new int[] { dst, dp }, x);
        int tb = temp();
        MInstr at = emit(ADDI, tb, new int[] { ta }, x);
        at.imm = ObjectModel.ARRAY_BASE_OFFSET;
        int cnt = temp();
        MInstr mv = MInstr.move(cnt, n);
        mv.bci = x.bci;
        cur.add(mv);
        emit(COPYB, -1, new int[] { tb, fb, cnt }, x);       // no safepoint inside: the raw addresses stay valid
        jumpTo(join, x);
        cur = slow;
        return join;
    }

    /**
     * The board's dispatch, as Baseline's with implicit checks: the target is loaded first (VTARGET, or ITARGET's
     * itable search, which answers 0 when the receiver's directory lacks the interface), then Baseline's
     * dispatchTargetGuard -- a word that is misaligned or at or above the code ceiling is not code, and throws
     * ArrayIndexOutOfBoundsException here -- and the call goes through the target (CALLR), whose 0 (a slot never
     * compiled, or the itable miss) is resolved late against the receiver, as Baseline's null-slot path does.
     */
    private void dispatchChecked(Instr x, int d, int[] args, int cp, int mop, long slot)
    {
        int t = temp();
        MInstr ld = emit(mop == VCALL ? VTARGET : ITARGET, t, new int[] { args[0] }, x);
        ld.aux = cp;
        ld.imm = slot;
        int lo = temp();
        MInstr a = emit(ANDLOW, lo, new int[] { t }, x);
        a.imm = 2;                                           // the low two bits: misaligned
        int sh = temp();
        MInstr k = emit(LIMM, sh, null, x);
        k.imm = 24;
        int hi = temp();
        emit(LSRV, hi, new int[] { t, sh }, x);
        int lim = temp();
        MInstr kl = emit(LIMM, lim, null, x);
        kl.imm = Symbols.CODE_TOP_BYTE_MAX + 1;
        int over = temp();
        MInstr c = emit(CSET, over, new int[] { hi, lim }, x);
        c.aux = asm.A64Enc.HS;                               // the top byte at or above the ceiling
        int bad = temp();
        emit(ORR, bad, new int[] { lo, over }, x);
        MInstr br = emit(CBZ, -1, new int[] { bad }, x);
        guard(br, Symbols.NEW_AIOOBE, new int[0], x.bci);
        int n = args.length;
        int[] uses = new int[n + 1];
        int[] pins = new int[n + 1];
        for (int i = 0; i < n; i++)
        {
            uses[i] = args[i];
            pins[i] = i;
        }
        uses[n] = t;
        pins[n] = -1;                                        // the target: any register the arguments leave
        MInstr m = emit(CALLR, d, uses, x);
        if (callState != null)
        {
            m.callState = callState;
            m.stateUses = callStateUses;
            if (nStateCalls == stateCalls.length)
            {
                MInstr[] gs = new MInstr[nStateCalls * 2];
                for (int i = 0; i < nStateCalls; i++)
                {
                    gs[i] = stateCalls[i];
                }
                stateCalls = gs;
            }
            stateCalls[nStateCalls] = m;
            nStateCalls += 1;
            callState = null;
            callStateUses = null;
        }
        m.fixedUses = pins;
        if (d >= 0)
        {
            m.fixedDefs = new int[] { 0 };
        }
        m.aux = cp;
        m.clobbers = callerSaved();
        m.targetGuard = br;                                  // Inliner drops it when the call is inlined away
    }

    private void callInstr(int mop, int d, int[] args, int aux, long imm, Instr x)
    {
        callInstr(mop, d, args, aux, imm, x.bci);
    }

    private void callInstr(int mop, int d, int[] args, int aux, long imm, int bci)
    {
        int[] pins = new int[args.length];
        for (int i = 0; i < args.length; i++)
        {
            pins[i] = i;                                     // argument i in xi (receiver first)
        }
        MInstr m = emit(mop, d, args, bci);
        m.fixedUses = pins;
        if (d >= 0)
        {
            m.fixedDefs = new int[] { 0 };
        }
        m.aux = aux;
        m.imm = imm;
        m.clobbers = callerSaved();
    }

    private static boolean anyTrue(boolean[] b)
    {
        for (int i = 0; i < b.length; i++)
        {
            if (b[i])
            {
                return true;
            }
        }
        return false;
    }

    /** As Baseline's loopHeaders: every target of a backward (or self) branch -- where it polls when the operand
     *  stack is empty. */
    private static boolean[] baselineLoopHeaders(byte[] code)
    {
        boolean[] h = new boolean[code.length];
        int pos = 0;
        while (pos < code.length)
        {
            int op = code[pos] & 0xFF;
            int target = -1;
            if ((op >= 0x99 && op <= 0xA7) || op == 0xC6 || op == 0xC7)
            {
                target = pos + (short) (((code[pos + 1] & 0xFF) << 8) | (code[pos + 2] & 0xFF));
            }
            else if (op == 0xC8)
            {
                target = pos + compiler.Baseline.s4(code, pos + 1);
            }
            if (target >= 0 && target <= pos && target < code.length)
            {
                h[target] = true;
            }
            int len = compiler.Baseline.opLen(op, code, pos);
            pos += len < 1 ? 1 : len;
        }
        return h;
    }

    /**
     * As Baseline's isNonLeaf in the writer (no implicit checks): whether its code for this bytecode calls -- over
     * ALL the bytecode, reachable or not, as Baseline scans it. A method that is non-leaf there saves LR and polls in
     * its prologue, so this tier must agree even where its own code makes no call (Math.multiplyHigh is one
     * instruction here, a call-shaped invokestatic there).
     */
    private boolean baselineNonLeaf(byte[] code)
    {
        int pos = 0;
        while (pos < code.length)
        {
            int op = code[pos] & 0xFF;
            int idx = pos + 2 < code.length ? ((code[pos + 1] & 0xFF) << 8) | (code[pos + 2] & 0xFF) : 0;
            boolean intrinsic = (op == 0xB6 || op == 0xB8) && syms.isIntrinsicCall(idx);
            if (intrinsic && syms.intrinsicId(idx) >= compiler.Intrinsics.AA_NEW
                && syms.intrinsicId(idx) <= compiler.Intrinsics.AA_LENGTH)
            {
                if (syms.intrinsicId(idx) == compiler.Intrinsics.AA_NEW || rtChecks)
                {
                    return true;                             // checks: a BL on the throw path (Baseline's rule)
                }
            }
            else if (op == 0xB6 && intrinsic && !syms.intrinsicEmitsCall(idx))
            {
                op = 0;                                      // an unboxed type's method: instructions
            }
            else if (op == 0xBB || op == 0xBC || op == 0xBD || op == 0xB6 || op == 0xB9 || op == 0xBA || op == 0xBF
                     || op == 0xC0 || op == 0xC1 || op == 0x72 || op == 0x73 || op == 0xC5)
            {
                return true;
            }
            else if ((op == 0xB2 || op == 0xB3) && syms.needsInitGuard(idx))
            {
                return true;
            }
            else if (op == 0x12 || op == 0x13 || op == 0x14)
            {
                int ci = op == 0x12 ? (code[pos + 1] & 0xFF) : idx;
                int tag = g.cpTag[ci];
                if (tag == 15 || tag == 16 || tag == 17)
                {
                    return true;
                }
            }
            else if (rtChecks && (op == 0xB4 || op == 0xB5 || op == 0xBE || (op >= 0x2E && op <= 0x35)
                                || (op >= 0x4F && op <= 0x56) || op == 0x6C || op == 0x6D || op == 0x70 || op == 0x71))
            {
                return true;                                 // checks: the throw path's helper call (Baseline's)
            }
            else if (op == 0xB8 && (!intrinsic || syms.intrinsicEmitsCall(idx)))
            {
                return true;
            }
            else if (op == 0xB7 && !syms.isSkippableInit(idx))
            {
                return true;
            }
            pos += compiler.Baseline.opLen(code[pos] & 0xFF, code, pos);
        }
        return false;
    }

    /** The intrinsics this tier lowers (O1-6a): those that are instructions on their operands -- no call, no
     *  allocation, no system state but the counter and the barriers. */
    static boolean supportedIntrinsic(int id)
    {
        if (id >= compiler.Intrinsics.UB_MOVE && id <= compiler.Intrinsics.UB_ST64_OFF)
        {
            return true;
        }
        return id == compiler.Intrinsics.AA_NEW || id == compiler.Intrinsics.AA_GET || id == compiler.Intrinsics.AA_SET
               || id == compiler.Intrinsics.AA_LENGTH || id == compiler.Intrinsics.LOAD8
               || id == compiler.Intrinsics.LOAD32 || id == compiler.Intrinsics.LOAD64
               || id == compiler.Intrinsics.STORE8 || id == compiler.Intrinsics.STORE32
               || id == compiler.Intrinsics.STORE64 || id == compiler.Intrinsics.BYTES
               || id == compiler.Intrinsics.ADDR_OF || id == compiler.Intrinsics.FROM_ADDR
               || id == compiler.Intrinsics.DSB || id == compiler.Intrinsics.ISB
               || id == compiler.Intrinsics.LOG_REF || id == compiler.Intrinsics.LOG_SLOT
               || id == compiler.Intrinsics.READ_CNTPCT_EL0 || id == compiler.Intrinsics.READ_CNTFRQ_EL0
               || id == compiler.Intrinsics.COPY_WORDS
               || fenceKind(id) >= 0 || readReg(id) >= 0 || writeReg(id) >= 0 || cacheKind(id) >= 0 || rawCall(id);
    }

    /** For {@link OptTarget#pure}: an instruction whose only effect is its defs. Not the relocated address loads
     *  (both tiers must carry the same relocations), the volatile loads, the system-register reads, or anything
     *  pinned. */
    static boolean pure(MInstr x)
    {
        if (x.pinned || x.defs.length == 0 || x.fixedDefs != null || x.clobbers != null)
        {
            return false;
        }
        int op = x.op;
        if (op == LDRX)
        {
            return x.aux != 1;                               // aux 1: a volatile load, fenced
        }
        return op == MInstr.MOVE || op == LIMM || (op >= ADD && op <= ADDLSL) || op == LDRSB || op == LDRH
               || op == LDRSH || op == LDRSW || op == LDRB || op == CSET || op == UBNOT || op == SMULH
               || op == UMULH || op == FPOP || op == FSQRT || op == FTOG || op == GTOF || op == HLOAD || op == LOGI
               || op == CSEL
               || op == VTARGET || op == ITARGET;               // a dispatch target no call or guard reads
    }

    /** The register class of {@code x}'s {@code k}-th use: floating point for the operands of the arithmetic, the
     *  compares, the conversions FROM a float or double and the square root; integer for everything else. A MOVE
     *  and a PHI take either ({@link FpLegal} does not ask). */
    static int useClass(MInstr x, int k)
    {
        if (x.op == FSQRT || x.op == FTOG || x.op == FBCMP)
        {
            return RegFile.FP;
        }
        if (x.op == CSEL && (x.aux & (SEL_DCMP | SEL_FCMP)) != 0)
        {
            return RegFile.FP;                               // its compare's operands (the values: eitherUse)
        }
        if (x.op == FPOP)
        {
            int c = x.aux;
            boolean fromInt = c == 0x86 || c == 0x87 || c == 0x89 || c == 0x8A;   // i2f i2d l2f l2d
            return fromInt ? RegFile.INT : RegFile.FP;
        }
        return RegFile.INT;
    }

    /** The register class of {@code x}'s {@code k}-th def; see {@link #useClass}. */
    static int defClass(MInstr x, int k)
    {
        if (x.op == FSQRT || x.op == GTOF)
        {
            return RegFile.FP;
        }
        if (x.op == FPOP)
        {
            int c = x.aux;
            boolean toInt = (c >= 0x95 && c <= 0x98) || c == 0x8B || c == 0x8C || c == 0x8E || c == 0x8F;
            return toInt ? RegFile.INT : RegFile.FP;        // a compare, f2i f2l d2i d2l
        }
        return RegFile.INT;
    }

    /** Whether {@code x}'s def may be of either class: a 64- or 32-bit load or a constant, which the emitter
     *  makes {@code ldr d}, {@code ldr s} or an {@code fmov} when the register is a floating-point one. */
    static boolean eitherDef(MInstr x)
    {
        return x.op == LDRX || x.op == LDRSW || x.op == LIMM || x.op == CSEL;
    }

    /** Whether {@code x}'s {@code k}-th use may be of either class: the VALUE of a 64- or 32-bit store. */
    static boolean eitherUse(MInstr x, int k)
    {
        return (k == 1 && (x.op == STRX || x.op == STRW)) || (x.op == CSEL && k >= x.uses.length - 2);
    }

    /** The no-operand instructions FENCE carries, as Baseline's lowerIntrinsic emits them (-1: not one). */
    static int fenceKind(int id)
    {
        if (id == compiler.Intrinsics.DSB)
        {
            return 0;
        }
        if (id == compiler.Intrinsics.ISB)
        {
            return 1;
        }
        if (id == compiler.Intrinsics.WFE)
        {
            return 2;
        }
        if (id == compiler.Intrinsics.SEV)
        {
            return 3;
        }
        if (id == compiler.Intrinsics.IC_IALLU)
        {
            return 4;
        }
        return id == compiler.Intrinsics.TLBI_ALL ? 5 : -1;
    }

    /** The system register a read intrinsic moves from (MRS), as Baseline's lowerIntrinsic; -1: not one. */
    static int readReg(int id)
    {
        if (id == compiler.Intrinsics.READ_CNTPCT_EL0)
        {
            return compiler.Target.counter();
        }
        if (id == compiler.Intrinsics.READ_CNTFRQ_EL0)
        {
            return asm.A64Enc.CNTFRQ_EL0;
        }
        if (id == compiler.Intrinsics.READ_MPIDR)
        {
            return asm.A64Enc.MPIDR_EL1;
        }
        if (id == compiler.Intrinsics.READ_CURRENT_EL)
        {
            return asm.A64Enc.CurrentEL;
        }
        if (id == compiler.Intrinsics.READ_ESR_EL1)
        {
            return asm.A64Enc.ESR_EL1;
        }
        if (id == compiler.Intrinsics.READ_ELR_EL1)
        {
            return asm.A64Enc.ELR_EL1;
        }
        if (id == compiler.Intrinsics.READ_FAR_EL1)
        {
            return asm.A64Enc.FAR_EL1;
        }
        if (id == compiler.Intrinsics.READ_TPIDR_EL1)
        {
            return asm.A64Enc.TPIDR_EL1;
        }
        if (id == compiler.Intrinsics.READ_TPIDR_EL0)
        {
            return asm.A64Enc.TPIDR_EL0;
        }
        if (id == compiler.Intrinsics.READ_DAIF)
        {
            return asm.A64Enc.DAIF;
        }
        return id == compiler.Intrinsics.READ_CNTP_CTL_EL0 ? compiler.Target.timerControl() : -1;
    }

    /** The system register a write intrinsic moves to (MSR), as Baseline's lowerIntrinsic; -1: not one. The EL2
     *  writes stay out: only the frameless boot path makes them. */
    static int writeReg(int id)
    {
        if (id == compiler.Intrinsics.WRITE_VBAR_EL1)
        {
            return asm.A64Enc.VBAR_EL1;
        }
        if (id == compiler.Intrinsics.WRITE_CNTP_TVAL_EL0)
        {
            return compiler.Target.timerValue();
        }
        if (id == compiler.Intrinsics.WRITE_CNTP_CTL_EL0)
        {
            return compiler.Target.timerControl();
        }
        if (id == compiler.Intrinsics.WRITE_TPIDR_EL1)
        {
            return asm.A64Enc.TPIDR_EL1;
        }
        if (id == compiler.Intrinsics.WRITE_TPIDR_EL0)
        {
            return asm.A64Enc.TPIDR_EL0;
        }
        if (id == compiler.Intrinsics.WRITE_MAIR_EL1)
        {
            return asm.A64Enc.MAIR_EL1;
        }
        if (id == compiler.Intrinsics.WRITE_TCR_EL1)
        {
            return asm.A64Enc.TCR_EL1;
        }
        if (id == compiler.Intrinsics.WRITE_TTBR0_EL1)
        {
            return asm.A64Enc.TTBR0_EL1;
        }
        if (id == compiler.Intrinsics.WRITE_SCTLR_EL1)
        {
            return asm.A64Enc.SCTLR_EL1;
        }
        return id == compiler.Intrinsics.WRITE_CPACR_EL1 ? asm.A64Enc.CPACR_EL1 : -1;
    }

    /** CACHEOP's aux for a by-address cache maintenance intrinsic; -1: not one. */
    static int cacheKind(int id)
    {
        if (id == compiler.Intrinsics.DC_CVAU)
        {
            return 0;
        }
        if (id == compiler.Intrinsics.DC_CVAC)
        {
            return 1;
        }
        if (id == compiler.Intrinsics.IC_IVAU)
        {
            return 2;
        }
        if (id == compiler.Intrinsics.PREFETCH)
        {
            return 4;
        }
        return id == compiler.Intrinsics.DC_CIVAC ? 3 : -1;
    }

    /** Magic.call0/call2/call3/callN: a BLR to a raw code address. */
    static boolean rawCall(int id)
    {
        return id == compiler.Intrinsics.CALL0 || id == compiler.Intrinsics.CALL2 || id == compiler.Intrinsics.CALL3
               || id == compiler.Intrinsics.CALL_N;
    }

    /** Baseline's lowerUnboxed / lowerIntrinsic / lowerAddressArray for the ids {@link #supportedIntrinsic} names,
     *  instruction for instruction in effect. Operands are in bytecode order: the receiver (or first argument)
     *  first. */
    private void intrinsic(Instr x, int d, int id)
    {
        if ((id == compiler.Intrinsics.LOAD64 || id == compiler.Intrinsics.STORE64) && x.in.length >= 1
            && foldedAddr(x.in[0]) >= 0)
        {
            Instr p = x.in[0];                               // the load or store addresses [base, #k] itself
            int base = v(p.in[0]);
            int off = foldedAddr(p);
            if (id == compiler.Intrinsics.LOAD64)
            {
                MInstr m = emit(LDRX, d, new int[] { base }, x);
                m.imm = off;
            }
            else
            {
                store(STRX, base, v(x.in[1]), off, false, x);
            }
            return;
        }
        int a = x.in.length > 0 ? v(x.in[0]) : -1;
        int b = x.in.length > 1 ? v(x.in[1]) : -1;
        if (id == compiler.Intrinsics.COPY_WORDS)
        {
            int[] cp = new int[3];
            for (int i = 0; i < 3; i++)
            {
                cp[i] = temp();
                MInstr mv = MInstr.move(cp[i], v(x.in[i]));
                mv.bci = x.bci;
                cur.add(mv);
            }
            emit(COPYW, -1, cp, x);
            return;
        }
        if (id == compiler.Intrinsics.LOG_REF || id == compiler.Intrinsics.LOG_SLOT)
        {
            barrier(a, b, id == compiler.Intrinsics.LOG_SLOT, x);   // Baseline's inline barrier, pinned (BARRIER)
            return;
        }
        if (id == compiler.Intrinsics.UB_MOVE || id == compiler.Intrinsics.BYTES
            || id == compiler.Intrinsics.ADDR_OF || id == compiler.Intrinsics.FROM_ADDR)
        {
            MInstr m = MInstr.move(d, a);                    // a reinterpret: the same 64-bit word
            m.bci = x.bci;
            cur.add(m);
        }
        else if (id == compiler.Intrinsics.UB_ZEXT32 || id == compiler.Intrinsics.UB_SXTW)
        {
            emit(id == compiler.Intrinsics.UB_ZEXT32 ? UXTW : SXTW, d, new int[] { a }, x);
        }
        else if (id >= compiler.Intrinsics.UB_ZERO && id <= compiler.Intrinsics.UB_SMAX)
        {
            MInstr m = emit(LIMM, d, null, x);
            m.imm = unboxedConstant(id);
        }
        else if (id == compiler.Intrinsics.UB_IS_ZERO)
        {
            MInstr m = emit(CSET, d, new int[] { a }, x);
            m.aux = 0;                                       // eq
        }
        else if (id == compiler.Intrinsics.UB_IS_MAX || id == compiler.Intrinsics.UB_IS_SMAX)
        {
            int k = temp();
            MInstr c = emit(LIMM, k, null, x);
            c.imm = id == compiler.Intrinsics.UB_IS_MAX ? -1L : Long.MAX_VALUE;
            MInstr m = emit(CSET, d, new int[] { a, k }, x);
            m.aux = 0;
        }
        else if ((id == compiler.Intrinsics.UB_ADD || id == compiler.Intrinsics.UB_SUB) && addImm(x.in[1]))
        {
            MInstr m = emit(ADDI, d, new int[] { a }, x);    // o.plus(8): add #8, not mov + add
            m.imm = id == compiler.Intrinsics.UB_ADD ? x.in[1].aux : -x.in[1].aux;
        }
        else if (id >= compiler.Intrinsics.UB_ADD && id <= compiler.Intrinsics.UB_ASR && id != compiler.Intrinsics.UB_NOT)
        {
            int[] ops = { ADD, SUB, AND, ORR, EOR, -1, LSLV, LSRV, ASRV };
            emit(ops[id - compiler.Intrinsics.UB_ADD], d, new int[] { a, b }, x);
        }
        else if (id == compiler.Intrinsics.UB_NOT)
        {
            emit(UBNOT, d, new int[] { a }, x);
        }
        else if (id >= compiler.Intrinsics.UB_EQ && id <= compiler.Intrinsics.UB_SGE)
        {
            MInstr m = emit(CSET, d, new int[] { a, b }, x);
            m.aux = unboxedCond(id);
        }
        else if (id == compiler.Intrinsics.UB_LD8S || id == compiler.Intrinsics.UB_LD16U
                 || id == compiler.Intrinsics.UB_LD16S)
        {
            emit(id == compiler.Intrinsics.UB_LD8S ? LDRSB : (id == compiler.Intrinsics.UB_LD16U ? LDRH : LDRSH), d,
                 new int[] { a }, x);
        }
        else if (id == compiler.Intrinsics.UB_ST16)
        {
            store(STRH, a, b, 0, false, x);
        }
        else if (id >= compiler.Intrinsics.UB_LD8S_OFF && id <= compiler.Intrinsics.UB_LD64_OFF)
        {
            int t = temp();
            emit(ADD, t, new int[] { a, b }, x);             // address + Offset
            int k = id - compiler.Intrinsics.UB_LD8S_OFF;
            int[] lops = { LDRSB, LDRB, LDRH, LDRSH, LDRSW, LDRX };
            MInstr m = emit(lops[k], d, new int[] { t }, x);
            m.imm = 0;
        }
        else if (id >= compiler.Intrinsics.UB_ST8_OFF && id <= compiler.Intrinsics.UB_ST64_OFF)
        {
            int t = temp();
            emit(ADD, t, new int[] { a, v(x.in[2]) }, x);    // (address, value, offset)
            int[] sops = { STRB, STRH, STRW, STRX };
            store(sops[id - compiler.Intrinsics.UB_ST8_OFF], t, b, 0, false, x);
        }
        else if (id == compiler.Intrinsics.LOAD8 || id == compiler.Intrinsics.LOAD32
                 || id == compiler.Intrinsics.LOAD64)
        {
            MInstr m = emit(id == compiler.Intrinsics.LOAD8 ? LDRB : (id == compiler.Intrinsics.LOAD32 ? LDRSW : LDRX),
                            d, new int[] { a }, x);
            m.imm = 0;
        }
        else if (id == compiler.Intrinsics.STORE8 || id == compiler.Intrinsics.STORE32
                 || id == compiler.Intrinsics.STORE64)
        {
            store(id == compiler.Intrinsics.STORE8 ? STRB : (id == compiler.Intrinsics.STORE32 ? STRW : STRX), a, b, 0,
                  false, x);
        }
        else if (id == compiler.Intrinsics.AA_NEW)
        {
            int t = newArray(x, sizeCheck(a, x), 8);                       // a long[] (newarray long) ...
            MInstr tag = emit(TAGARRAY, -1, new int[] { t }, x);
            tag.aux = 11;
            MInstr un = emit(TAGUNBOXED, -1, new int[] { t }, x);   // ... retyped when its elements are refs
            un.aux = (int) x.aux;
            MInstr m = MInstr.move(d, t);
            m.bci = x.bci;
            cur.add(m);
        }
        else if (id == compiler.Intrinsics.AA_GET)
        {
            boundsCheck(a, b, x);
            elementAddress(x, a, b, 3, d, LDRX);
        }
        else if (id == compiler.Intrinsics.AA_SET)
        {
            boundsCheck(a, b, x);
            int elem = elementAddress(x, a, b, 3, -1, -1);
            store(STRX, elem, v(x.in[2]), 0, false, x);
            if (ownerHoldsRefs((int) x.aux))
            {
                barrier(elem, v(x.in[2]), true, x);          // Object/DataReferenceArray: the slot log
            }
        }
        else if (id == compiler.Intrinsics.AA_LENGTH)
        {
            nullCheck(a, x);
            MInstr m = emit(LDRX, d, new int[] { a }, x);
            m.imm = ObjectModel.ARRAY_LENGTH_OFFSET;
        }
        else if (fenceKind(id) >= 0)
        {
            MInstr m = emit(FENCE, -1, null, x);
            m.aux = fenceKind(id);
        }
        else if (writeReg(id) >= 0)
        {
            MInstr m = emit(MSR, -1, new int[] { a }, x);
            m.aux = writeReg(id);
        }
        else if (cacheKind(id) >= 0)
        {
            MInstr m = emit(CACHEOP, -1, new int[] { a }, x);
            m.aux = cacheKind(id);
        }
        else if (rawCall(id))
        {
            rawCall(x, d, id);
        }
        else if (d >= 0)
        {
            MInstr m = emit(MRS, d, null, x);                // a system register read (nothing to do when unused)
            m.aux = readReg(id);
        }
    }

    /**
     * Baseline's CALL0/CALL2/CALL3/CALL_N: the arguments in x0.. and a BLR to the target, the result in x0. The
     * operands arrive as (target, args...); the target is pinned to the register after the arguments (callN's
     * argument buffer to x1), and the emitter moves callN's pair to x16/x17 before it loads x0..x15 from the buffer.
     * A raw call destroys every caller-saved register, as a call does; its return address gets a GC map site.
     */
    private void rawCall(Instr x, int d, int id)
    {
        int n = x.in.length;
        int[] uses = new int[n];
        int[] pins = new int[n];
        if (id == compiler.Intrinsics.CALL_N)
        {
            uses[0] = v(x.in[0]);
            pins[0] = 0;                                     // the target
            uses[1] = v(x.in[1]);
            pins[1] = 1;                                     // the argument buffer
        }
        else
        {
            for (int i = 1; i < n; i++)
            {
                uses[i - 1] = v(x.in[i]);
                pins[i - 1] = i - 1;                         // argument i-1 in x(i-1)
            }
            uses[n - 1] = v(x.in[0]);
            pins[n - 1] = n - 1;                             // the target after them
        }
        MInstr m = emit(RCALL, d, uses, x);
        m.fixedUses = pins;
        if (d >= 0)
        {
            m.fixedDefs = new int[] { 0 };
        }
        m.aux = id;
        m.imm = x.aux;
        m.clobbers = callerSaved();
    }

    /** Heap.allocArray(length, elemSize) into a new register (the array, untagged). */
    private int newArray(Instr x, int length, int elemSize)
    {
        int es = temp();
        MInstr k = emit(LIMM, es, null, x);
        k.imm = elemSize;
        int t = temp();
        f.vgc[t] = MFunc.GC_REF;
        MBlock join = null;
        if (syms.fastAlloc() && !uninterruptible && checks)
        {
            // The nursery fast path, as NEW's: t = the array, or 0 -> the Heap.allocArray call. The length is
            // non-negative here (sizeCheck); a length too big for the stub is its miss.
            fastAlloc(t, new int[] { length, es }, Symbols.ALLOC_FAST_ARRAY, x);
            MBlock from = cur;
            MBlock slow = subBlock(from);
            join = subBlock(slow);
            moveSuccs(from, join);
            condTo(CBNZ, new int[] { t }, 0, 0L, from, join, slow, x);
            cur = slow;
        }
        callInstr(HCALL, t, new int[] { length, es }, Symbols.HEAP_ALLOC_ARRAY, 0, x);
        if (join != null)
        {
            jumpTo(join, x);
            cur = join;
        }
        return t;
    }

    /** As Baseline's arrayElemSize: the newarray atype's element size in bytes. */
    private static int elemSize(int atype)
    {
        if (atype == 4 || atype == 8)
        {
            return 1;
        }
        if (atype == 5 || atype == 9)
        {
            return 2;
        }
        if (atype == 6 || atype == 10)
        {
            return 4;
        }
        return 8;
    }

    /** {@code &array[index]} for an element of {@code 1 << shift} bytes; with {@code lop} >= 0 also load it into
     *  {@code d}. Answers the address register. */
    private int elementAddress(Instr x, int arr, int index, int shift, int d, int lop)
    {
        int base = temp();
        MInstr a = emit(ADDI, base, new int[] { arr }, x);
        a.imm = ObjectModel.ARRAY_BASE_OFFSET;
        int elem = temp();
        MInstr s = emit(ADDLSL, elem, new int[] { base, index }, x);
        s.imm = shift;
        if (lop >= 0)
        {
            emit(lop, d, new int[] { elem }, x);
        }
        return elem;
    }

    private static long unboxedConstant(int id)
    {
        if (id == compiler.Intrinsics.UB_ZERO)
        {
            return 0L;
        }
        if (id == compiler.Intrinsics.UB_ONE)
        {
            return 1L;
        }
        return id == compiler.Intrinsics.UB_MAX ? -1L : Long.MAX_VALUE;
    }

    /** As Baseline's unboxedCond: the unsigned compares for addresses and words, the signed ones for Offset. */
    private static int unboxedCond(int id)
    {
        int[] conds = { 0, 1, 3, 9, 8, 2, 11, 13, 12, 10 };   // eq ne lo ls hi hs lt le gt ge
        return conds[id - compiler.Intrinsics.UB_EQ];
    }

    /** As Baseline's ownerHoldsRefs: the call's owner is an ObjectReferenceArray or DataReferenceArray, whose set
     *  takes the write barrier; an AddressArray or CodeArray holds raw words. */
    private boolean ownerHoldsRefs(int cp)
    {
        int off = classfile.ClassReader.refClassNameOff(g.cls, g.cpOff, cp);
        int n = classfile.ClassReader.u2(g.cls, off);
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < n; i++)
        {
            h = h ^ (classfile.ClassReader.u1(g.cls, off + 2 + i) & 0xFF);
            h = h * 0x100000001b3L;
        }
        int k = compiler.Unboxed.kindOfHash(h);
        return k == compiler.Unboxed.OBJECT_REFERENCE_ARRAY || k == compiler.Unboxed.DATA_REFERENCE_ARRAY;
    }

    /** {@code s.equals("lit")} sites compared inline (a statistic). */
    public static int literalEquals;

    private static long fnv(byte[] b, int utf8Off)
    {
        int n = classfile.ClassReader.u2(b, utf8Off);
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < n; i++)
        {
            h = h ^ (classfile.ClassReader.u1(b, utf8Off + 2 + i) & 0xFF);
            h = h * 0x100000001b3L;
        }
        return h;
    }

    /**
     * {@code s.equals("lit")} or {@code "lit".equals(o)} -- invokevirtual {@code java/lang/String.equals(Object)} with
     * a String literal of 0..8 Latin-1 characters on either side -- compared at the site (with the literal as the
     * receiver, {@code o} is first null-checked and type-checked: String is final, so its Type must be the literal's): the receiver's coder against the literal's, its
     * value array's length against n, and its first word, masked to n bytes, against the literal's bytes as a
     * constant (an array block is rounded to 8, so that word is inside it, as writer.BodyIntrinsics relies on). No
     * call and no loop, and each site has its own branches. A literal that is not Latin-1 at run time (compact
     * strings off) takes the ordinary call. The receiver's null check comes first, as for any invokevirtual.
     *
     * <p>MEASURED why (Pi, 2026-12-06): Json's hot code is {@code current.equals(" ")} and its kin; inlining
     * String.equals there (optinlinetop=64) took branch mispredicts 38 M -> 277 M, all in the shared
     * StringLatin1.equals body its many sites now reached. HotSpot inlines String.equals and folds the constant.
     */
    private boolean literalEquals(Instr x, int d, int cp)
    {
        if (x.in.length != 2 || d < 0)
        {
            return false;
        }
        // The literal is the argument (s.equals("lit")) or the receiver ("lit".equals(o), AWFY Json's form)
        int li = x.in[1].op == Op.LDC && g.cpTag[(int) x.in[1].aux] == 8 ? 1
               : (x.in[0].op == Op.LDC && g.cpTag[(int) x.in[0].aux] == 8 ? 0 : -1);
        if (li < 0)
        {
            return false;
        }
        if (fnv(g.cls, classfile.ClassReader.refClassNameOff(g.cls, g.cpOff, cp)) != 0x9ba35cf574bbb092L
                || fnv(g.cls, classfile.ClassReader.refNameOff(g.cls, g.cpOff, cp)) != 0x2fedf26ef08343d4L
                || fnv(g.cls, classfile.ClassReader.refDescOff(g.cls, g.cpOff, cp)) != 0x657194d0360b27eeL)
        {
            return false;                                    // not java/lang/String.equals(Ljava/lang/Object;)Z
        }
        long lay = syms.stringFieldOffsets();
        if (lay == 0L || !syms.exactVirtual(cp))
        {
            return false;
        }
        // The literal's characters (modified UTF-8), each Latin-1, at most 8
        int u = classfile.ClassReader.stringUtf8Off(g.cls, g.cpOff, (int) x.in[li].aux);
        int len = classfile.ClassReader.u2(g.cls, u);
        long k = 0L;
        int n = 0;
        int i = 0;
        while (i < len)
        {
            int b0 = classfile.ClassReader.u1(g.cls, u + 2 + i) & 0xFF;
            int c;
            if (b0 < 0x80)
            {
                c = b0;
                i += 1;
            }
            else if ((b0 & 0xE0) == 0xC0 && i + 1 < len)
            {
                c = ((b0 & 0x1F) << 6) | (classfile.ClassReader.u1(g.cls, u + 3 + i) & 0x3F);
                i += 2;
            }
            else
            {
                return false;                                // a 3-byte sequence: beyond Latin-1
            }
            if (c > 0xFF || n == 8)
            {
                return false;
            }
            k = k | ((long) c << (8 * n));
            n += 1;
        }
        literalEquals += 1;
        int valueOff = (int) (lay >>> 32);
        int coderOff = (int) (lay & 0xFFFFFFFFL);
        int recv = v(x.in[1 - li]);                          // the string compared against the literal
        int lit = v(x.in[li]);
        MBlock from = cur;
        MBlock typeB = li == 0 ? subBlock(from) : null;      // "lit".equals(o): o must be a String first
        MBlock tibB = li == 0 ? subBlock(typeB) : null;
        MBlock first = li == 0 ? tibB : from;
        MBlock litB = subBlock(first);
        MBlock lenB = subBlock(litB);
        MBlock wordB = n > 0 ? subBlock(lenB) : null;
        MBlock zero = subBlock(n > 0 ? wordB : lenB);
        MBlock one = n == 0 ? subBlock(zero) : null;         // only the empty literal matches on length alone
        MBlock slow = subBlock(n == 0 ? one : zero);
        MBlock join = subBlock(slow);
        moveSuccs(from, join);
        if (li == 0)
        {
            // String is final: o is a String iff o's Type is the literal's
            condTo(CBZ, new int[] { recv }, 0, 0L, from, zero, typeB, x);              // null: false
            cur = typeB;
            int tib = load(recv, ObjectModel.TIB_OFFSET, x);
            condTo(BCMP, new int[] { tib }, asm.A64Enc.LS, ObjectModel.MAX_RAW_ARRAY_TIB, typeB, zero, tibB, x);
            cur = tibB;
            int own = load(tib, 0, x);
            int ltib = load(lit, ObjectModel.TIB_OFFSET, x);
            int lty = load(ltib, 0, x);
            MBlock coderB = subBlock(tibB);
            condTo(BCMP, new int[] { own, lty }, asm.A64Enc.EQ, 0L, tibB, coderB, zero, x);
            cur = coderB;
            first = coderB;
        }
        int rc = load(recv, coderOff, x);
        int lc = load(lit, coderOff, x);
        condTo(BCMP, new int[] { rc, lc }, asm.A64Enc.EQ, 0L, first, litB, zero, x);  // coders differ: not equal
        cur = litB;
        condTo(CBZ, new int[] { lc }, 0, 0L, litB, lenB, slow, x);            // the literal is Latin-1 (compact)
        cur = lenB;
        int arr = load(recv, valueOff, x);
        int al = load(arr, ObjectModel.ARRAY_LENGTH_OFFSET, x);
        int kn = temp();
        MInstr kl = emit(LIMM, kn, null, x);
        kl.imm = n;
        condTo(BCMP, new int[] { al, kn }, asm.A64Enc.EQ, 0L, lenB, n > 0 ? wordB : one, zero, x);
        if (n > 0)
        {
            cur = wordB;
            int w = load(arr, ObjectModel.ARRAY_BASE_OFFSET, x);
            if (n < 8)
            {
                int m = temp();
                MInstr a = emit(ANDLOW, m, new int[] { w }, x);
                a.imm = 8L * n;
                w = m;
            }
            int kk = temp();
            MInstr kc = emit(LIMM, kk, null, x);
            kc.imm = k;
            MInstr cs = emit(CSET, d, new int[] { w, kk }, x);
            cs.aux = asm.A64Enc.EQ;
            jumpTo(join, x);
        }
        cur = zero;
        MInstr z = emit(LIMM, d, null, x);
        z.imm = 0L;
        jumpTo(join, x);
        if (n == 0)
        {
            cur = one;
            MInstr o = emit(LIMM, d, null, x);
            o.imm = 1L;
            jumpTo(join, x);
        }
        cur = slow;
        callInstr(CALL, d, new int[] { v(x.in[0]), v(x.in[1]) }, cp, 1, x);
        jumpTo(join, x);
        cur = join;
        return true;
    }

    /** The invokevirtuals Baseline lowers to a helper or a constant rather than a dispatch; true if this was one. */
    private boolean virtualSpecial(Instr x, int d, int cp)
    {
        int recv = v(x.in[0]);
        if (syms.isGetClass(cp))
        {
            callInstr(HCALL, d, new int[] { recv }, Symbols.GET_CLASS, 0, x);
            return true;
        }
        if (syms.isArrayClone(cp))
        {
            callInstr(HCALL, d, new int[] { recv }, Symbols.ARRAY_CLONE, 0, x);
            return true;
        }
        if (syms.isDesiredAssertionStatus(cp))
        {
            MInstr m = emit(LIMM, d, null, x);               // assertions are off: false
            m.imm = 0;
            return true;
        }
        int mop = syms.monitorOp(cp);
        if (mop == 1)
        {
            int zero = temp();
            MInstr z = emit(LIMM, zero, null, x);
            z.imm = 0;
            callInstr(HCALL, -1, new int[] { recv, zero }, Symbols.MON_WAIT, 0, x);   // wait() = wait(0)
            return true;
        }
        if (mop == 2)
        {
            callInstr(HCALL, -1, new int[] { recv, v(x.in[1]) }, Symbols.MON_WAIT, 0, x);
            return true;
        }
        if (mop == 3 || mop == 4)
        {
            callInstr(HCALL, -1, new int[] { recv }, mop == 3 ? Symbols.MON_NOTIFY : Symbols.MON_NOTALL, 0, x);
            return true;
        }
        return false;
    }

    /**
     * Baseline's emitStackCheck (vm.StackGuard): sp below this core's TPIDR_EL1 -- the running task's stack limit --
     * throws StackOverflowError. At bci -1, so {@link #throwValue} finds no handler of this method (none covers the
     * entry, as Baseline's throw block searches none): the error goes to the callers, with Baseline's helpers.
     */
    /**
     * Baseline's emitStackCheck: {@code sp} below this core's limit leaves through a COLD block at the end of the
     * layout ({@link #SOEXIT}) that pops the frame and branches to {@link Symbols#SOE_ENTRY} -- the error is thrown
     * from the caller's call site, as Baseline's tail does. No call anywhere: the first form was {@link #guard} with
     * a NEW_SOE helper call laid out between block 0 and the body, so every parameter's interval crossed a call and
     * left x0..x7 in every opt prologue -- Towers +17%, Richards +14%, NBody +13% on the Pi (AWFY), all of it gone
     * with the check off.
     */
    private void stackCheck()
    {
        int lim = temp();
        MInstr m = emit(MRS, lim, null, -1);
        m.aux = asm.A64Enc.TPIDR_EL1;
        int spv = temp();
        emit(SPVAL, spv, null, -1);
        MInstr br = emit(BCMP, -1, new int[] { spv, lim }, -1);
        br.aux = asm.A64Enc.LO;                              // sp below the limit (unsigned): the exit
        MBlock from = cur;
        MBlock ok = subBlock(from);
        MBlock exit = f.newBlock();
        exit.cover = from.cover;
        moveSuccs(from, ok);
        br.term = true;
        br.targets = new MBlock[] { exit, ok };
        from.link(ok);
        from.link(exit);
        cur = exit;
        MInstr x = emit(SOEXIT, -1, null, -1);
        x.term = true;
        cur = ok;
    }

    private void yieldPoint(int bci)
    {
        MInstr m = new MInstr(YIELD, null, null);
        m.bci = bci;
        // No floating-point register is lost at a poll: its rare call saves and reloads the ones this method uses
        // (A64Emit), so a double carried round a loop stays in its register -- every one is caller-saved, and a
        // poll that destroyed them would put each such value in memory on every iteration.
        m.clobbers = new long[] { new A64Target().regs().callerSaved(RegFile.INT), 0L };
        cur.add(m);
    }

    /** {@link #ALLOCF} for {@code new}: d = a nursery block of {@code want} bytes, or 0. */
    /** {@code new}s compiled with the pretenuring test ({@link Symbols#pretenureFlag}; a statistic). */
    public static int pretenuredNews;

    /** Lambdas created by opt bodies (a statistic). */
    public static int lambdas;

    /**
     * A {@code LambdaMetafactory} invokedynamic, as Baseline's lowerLambda: allocate the synthetic lambda object
     * ({@code new}'s nursery fast path, then {@code Heap.alloc}), store its TIB ({@link #LAMBDATIB}), then each captured
     * value raw at {@code 16 + 8c}. No barrier, as Baseline: the object is new, and a block handed out mature is logged
     * at birth (Heap.allocAs). MEASURED why: every method that made a lambda stayed on Baseline (R_DISPATCH) --
     * AWFY Havlak's loop finder and the som collections' callers: findLoops, processEdges, stepD, UnionFindNode.findSet
     * were Baseline in a Pi profile (2026-12-06).
     */
    private void lambda(Instr x, int d, int cp)
    {
        lambdas += 1;
        int bytes = syms.lambdaSize(cp);
        int want = (bytes + 7) & -8;
        if (want < ObjectModel.HEADER_SIZE)
        {
            want = ObjectModel.HEADER_SIZE;
        }
        MBlock join = null;
        if (syms.fastAlloc() && !uninterruptible && want <= Symbols.ALLOC_FAST_MAX)
        {
            fastNew(d, want, x);
            MBlock from = cur;
            MBlock slow = subBlock(from);
            join = subBlock(slow);
            moveSuccs(from, join);
            condTo(CBNZ, new int[] { d }, 0, 0L, from, join, slow, x);
            cur = slow;
        }
        int size = temp();
        MInstr k = emit(LIMM, size, null, x);
        k.imm = bytes;
        callInstr(HCALL, d, new int[] { size }, Symbols.HEAP_ALLOC, 0, x);
        if (join != null)
        {
            jumpTo(join, x);
            cur = join;
        }
        MInstr t = emit(LAMBDATIB, -1, new int[] { d }, x);
        t.aux = cp;
        for (int c = 0; c < x.in.length; c++)
        {
            store(STRX, d, v(x.in[c]), 16 + 8 * c, false, x);
        }
    }

    private void fastNew(int d, int want, Instr x)
    {
        int sz = temp();
        MInstr k = emit(LIMM, sz, null, x);
        k.imm = want;
        fastAlloc(d, new int[] { sz }, Symbols.ALLOC_FAST, x);
    }

    /**
     * {@link #ALLOCF}: d = what the {@code vm/AllocStub} entry {@code helper} answers for {@code args} (pinned to
     * x0..), or 0. The stub writes only x0..x8, x16, x17 (and the BL, x30), so values in x9..x15 live across it stay
     * where they are.
     */
    private void fastAlloc(int d, int[] args, int helper, Instr x)
    {
        MInstr m = emit(ALLOCF, d, args, x);
        int[] pins = new int[args.length];
        for (int i = 0; i < args.length; i++)
        {
            pins[i] = i;
        }
        m.fixedUses = pins;
        m.fixedDefs = new int[] { 0 };
        m.aux = helper;
        // the slow path is VM code, which may compute in any floating-point register
        m.clobbers = new long[] { RegFile.range(0, 8) | RegFile.range(16, 17) | RegFile.mask(30),
                                  new A64Target().regs().callerSaved(RegFile.FP) };
    }

    private static long[] callerSaved()
    {
        RegFile rf = new A64Target().regs();
        return new long[] { rf.callerSaved(RegFile.INT), rf.callerSaved(RegFile.FP) };
    }

    private void unaryCanon(int mop, int d, int a, boolean isInt, Instr x)
    {
        if (isInt)
        {
            int t = temp();
            emit(mop, t, new int[] { a }, x);
            emit(SXTW, d, new int[] { t }, x);
        }
        else
        {
            emit(mop, d, new int[] { a }, x);
        }
    }

    /** As Baseline: an int count masked to 5 bits, a long's left to the hardware (mod 64); an int result
     *  re-canonicalized, and an int {@code >>>} zero-extends its operand first. */
    private void shift(Instr x, int d, boolean isInt)
    {
        int a = v(x.in[0]);
        int n = v(x.in[1]);
        int mop = x.op == Op.SHL ? LSLV : (x.op == Op.SHR ? ASRV : LSRV);
        if (!isInt)
        {
            emit(mop, d, new int[] { a, n }, x);
            return;
        }
        int c = temp();
        MInstr mask = emit(ANDLOW, c, new int[] { n }, x);
        mask.imm = 5;
        if (x.op == Op.SHR)
        {
            emit(ASRV, d, new int[] { a, c }, x);           // asr of a canonical int stays canonical
            return;
        }
        int src = a;
        if (x.op == Op.USHR)
        {
            src = temp();
            emit(UXTW, src, new int[] { a }, x);
        }
        int t = temp();
        emit(mop, t, new int[] { src, c }, x);
        emit(SXTW, d, new int[] { t }, x);
    }

    private void conv(Instr x, int d)
    {
        int a = v(x.in[0]);
        int c = x.aux2;
        if (!(c == 0x85 || c == 0x88 || (c >= 0x91 && c <= 0x93)))
        {
            MInstr m = emit(FPOP, d, new int[] { a }, x);   // a conversion to or from float/double
            m.aux = c;
            return;
        }
        if (c == 0x85 && canonical(x.in[0], 0))
        {
            MInstr m = MInstr.move(d, a);                    // i2l of a canonical int: already its long (O2-1)
            m.bci = x.bci;
            cur.add(m);
            return;
        }
        int mop = c == 0x88 ? SXTW : (c == 0x91 ? SXTB : (c == 0x92 ? UXTH : SXTH));
        emit(c == 0x85 ? SXTW : mop, d, new int[] { a }, x);   // i2l re-sign-extends, as Baseline's does
    }

    /** frem/drem as Baseline's: the DREM helper (vm/VM.drem), a float widened to double around it. */
    private void frem(Instr x, int d)
    {
        boolean isFloat = x.kind == Kind.F;
        int a = v(x.in[0]);
        int b = v(x.in[1]);
        if (isFloat)
        {
            a = fconv(0x8D, a, x);                           // f2d
            b = fconv(0x8D, b, x);
        }
        int r = isFloat ? f.newVreg(RegFile.FP) : d;
        callInstr(HCALL, r, new int[] { a, b }, Symbols.DREM, 0, x);
        if (isFloat)
        {
            MInstr m = emit(FPOP, d, new int[] { r }, x);
            m.aux = 0x90;                                    // d2f
        }
    }

    private int fconv(int code, int a, Instr x)
    {
        int t = f.newVreg(RegFile.FP);                       // f2d's result
        MInstr m = emit(FPOP, t, new int[] { a }, x);
        m.aux = code;
        return t;
    }

    /** baload/caload/saload/iaload/laload/aaload: element address, then the sized load (Baseline's widths). */
    private void arrayLoad(Instr x, int d)
    {
        int c = x.aux2;
        boolean four = c == 0x2E || c == 0x30;               // iaload, faload: Baseline's sign-extending 4-byte load
        int shift = c == 0x33 ? 0 : (c == 0x34 || c == 0x35 ? 1 : (four ? 2 : 3));
        int lop = c == 0x33 ? LDRSB : (c == 0x34 ? LDRH : (c == 0x35 ? LDRSH : (four ? LDRSW : LDRX)));
        boundsCheck(v(x.in[0]), v(x.in[1]), x);
        int base = temp();
        MInstr a = emit(ADDI, base, new int[] { v(x.in[0]) }, x);
        a.imm = ObjectModel.ARRAY_BASE_OFFSET;
        int elem = temp();
        MInstr s = emit(ADDLSL, elem, new int[] { base, v(x.in[1]) }, x);
        s.imm = shift;
        emit(lop, d, new int[] { elem }, x);
    }

    /** A store, fenced on both sides when the field is volatile (Baseline's release + store-load). */
    private void store(int op, int base, int val, int off, boolean vol, Instr x)
    {
        if (vol)
        {
            emit(DMB, -1, null, x);
        }
        MInstr m = emit(op, -1, new int[] { base, val }, x);
        m.imm = off;
        if (vol)
        {
            emit(DMB, -1, null, x);
        }
    }

    /** The write barrier on copies of {@code obj} and {@code val}: it overwrites both registers, and the copies die
     *  at it, so no value anyone still needs is in them. */
    private void barrier(int obj, int val, boolean slotLog, Instr x)
    {
        int o = temp();
        int w = temp();
        MInstr a = MInstr.move(o, obj);
        a.bci = x.bci;
        cur.add(a);
        MInstr b = MInstr.move(w, val);
        b.bci = x.bci;
        cur.add(b);
        MInstr m = emit(BARRIER, -1, new int[] { o, w }, x);
        m.aux = slotLog ? 1 : 0;
    }

    /** xastore: the element's address, the sized store; aastore logs the ELEMENT in the slot log (S7-4d'). */
    private void arrayStore(Instr x)
    {
        int c = x.aux2;
        boolean four = c == 0x4F || c == 0x51;               // iastore, fastore
        int shift = c == 0x54 ? 0 : (c == 0x55 || c == 0x56 ? 1 : (four ? 2 : 3));
        int sop = c == 0x54 ? STRB : (c == 0x55 || c == 0x56 ? STRH : (four ? STRW : STRX));
        if (c == 0x53)
        {
            storeCheck(v(x.in[0]), v(x.in[2]), x);           // aastore: the covariant check comes first
        }
        boundsCheck(v(x.in[0]), v(x.in[1]), x);
        int base = temp();
        MInstr a = emit(ADDI, base, new int[] { v(x.in[0]) }, x);
        a.imm = ObjectModel.ARRAY_BASE_OFFSET;
        int elem = temp();
        MInstr s = emit(ADDLSL, elem, new int[] { base, v(x.in[1]) }, x);
        s.imm = shift;
        store(sop, elem, v(x.in[2]), 0, false, x);
        if (c == 0x53)
        {
            barrier(elem, v(x.in[2]), true, x);
        }
    }

    private static final int[] CONDS = { 0, 1, 11, 10, 12, 13 };     // eq ne lt ge gt le (A64Enc codes)

    /**
     * {@code lcmp} then {@code if<cond>} on its -1/0/1 (2026-12-08): {@code lcmp(a, b) <cond> 0} is {@code a <cond> b},
     * so the branch compares the two longs itself -- one {@code cmp} and a {@code b.cond}, where the lcmp's
     * {@code cmp; cset; csinv} and then a {@code cmp} or {@code cbz} of its result took four or five instructions. The
     * collector's trace compares longs on every slot it scans (Havlak's first drain: 6.8 G instructions).
     */
    /**
     * {@code fcmpl/fcmpg/dcmpl/dcmpg} then {@code if<cond>} on its -1/0/1 (2027-01-01): the branch tests the
     * {@code fcmp}'s flags itself, where the compare's {@code fcmp; cset; csinv} and a {@code cmp} of the result
     * took four instructions before the {@code b.cond}. The compare stays for any other reader and dies otherwise.
     */
    private static boolean fpIf(Instr x)
    {
        return x.op == Op.IF && x.in.length == 1 && x.aux2 >= 0x99 && x.aux2 <= 0x9E && x.in[0].op == Op.CMP
               && x.in[0].aux2 >= 0x95 && x.in[0].aux2 <= 0x98;
    }

    /**
     * The condition, on an {@code fcmp a, b}'s flags, under which {@code if<cond>} (0x99..0x9E) of the compare
     * bytecode {@code cmp} branches. An unordered pair sets N=0 Z=0 C=1 V=1, and the two families differ only
     * there: {@code cmpg} answers 1 (so lt/le are false, gt/ge true: MI, LS, HI, PL), {@code cmpl} answers -1 (lt/le
     * true, gt/ge false: LT, LE, GT, GE). Equal and not-equal are EQ and NE for both.
     */
    static int fpCond(int cmp, int ifOp)
    {
        boolean g = cmp == 0x96 || cmp == 0x98;
        if (ifOp == 0x99)
        {
            return asm.A64Enc.EQ;
        }
        if (ifOp == 0x9A)
        {
            return asm.A64Enc.NE;
        }
        if (ifOp == 0x9B)
        {
            return g ? asm.A64Enc.MI : asm.A64Enc.LT;
        }
        if (ifOp == 0x9C)
        {
            return g ? asm.A64Enc.PL : asm.A64Enc.GE;
        }
        if (ifOp == 0x9D)
        {
            return g ? asm.A64Enc.HI : asm.A64Enc.GT;
        }
        return g ? asm.A64Enc.LS : asm.A64Enc.LE;
    }

    private boolean fusedIf(Instr x)
    {
        return (x.op == Op.IF && x.in.length == 1 && x.aux2 >= 0x99 && x.aux2 <= 0x9E && x.in[0].op == Op.CMP
                && x.in[0].aux2 == 0x94) || unboxedIf(x);
    }

    /**
     * {@code ifeq}/{@code ifne} on an Address, Word or Offset compare ({@code o.LT(stop)}, 2026-12-09): the
     * intrinsic's {@code cmp; cset} and the {@code cbz} of its 0/1 become one {@code cmp} and a {@code b.cond} --
     * the condition itself for {@code ifne}, its inverse for {@code ifeq}. The collector's sweep loops test their
     * cursor against the bound this way on every block.
     */
    private boolean unboxedIf(Instr x)
    {
        if (x.op != Op.IF || x.in.length != 1 || (x.aux2 != 0x99 && x.aux2 != 0x9A))
        {
            return false;
        }
        int id = unboxedCompare(x.in[0]);
        return id >= compiler.Intrinsics.UB_EQ && id <= compiler.Intrinsics.UB_SGE;
    }

    /** The intrinsic id of an Address/Word/Offset compare call, or -1. */
    private int unboxedCompare(Instr c)
    {
        if (c.op != Op.INVOKE || c.aux2 == 0xB7 || c.aux2 == 0xBA || c.in == null || c.in.length != 2
            || !syms.isIntrinsicCall((int) c.aux))
        {
            return -1;
        }
        int id = syms.intrinsicId((int) c.aux);
        return id >= compiler.Intrinsics.UB_EQ && id <= compiler.Intrinsics.UB_SGE ? id : -1;
    }

    /**
     * {@code (v & 1 << k) != 0} (or {@code == 0}) as the branch's whole test (2026-12-09): an int {@code ifeq}/{@code
     * ifne} on an int AND, or a fused lcmp of a long AND against 0L under {@code ifeq}/{@code ifne}. Answers
     * {v's vreg, k, 1 to branch when the bit is SET}, or null. The AND itself is left to DeadCode when nothing else
     * reads it. The sweep's mark test {@code (st & 1L) != 0L} was {@code and; cmp #0; b.eq}.
     */
    private int[] bitTest(Instr x)
    {
        if (x.op != Op.IF || x.in.length != 1 || (x.aux2 != 0x99 && x.aux2 != 0x9A))
        {
            return null;
        }
        Instr a = x.in[0];
        if (a.op == Op.CMP && a.aux2 == 0x94 && cmpFused[a.id])
        {
            Instr z = a.in[1];
            if (z.op != Op.CONST || z.kind != Kind.J || z.aux != 0L)
            {
                return null;
            }
            a = a.in[0];
        }
        if (a.op != Op.AND || (a.kind != Kind.I && a.kind != Kind.J) || a.forward != null)
        {
            return null;
        }
        Instr k = a.in[1];
        if (k.op != Op.CONST || k.kind != a.kind)
        {
            return null;
        }
        long mask = a.kind == Kind.I ? (k.aux & 0xFFFF_FFFFL) : k.aux;
        if (Long.bitCount(mask) != 1)
        {
            return null;
        }
        int bit = Long.numberOfTrailingZeros(mask);
        return new int[] { v(a.in[0]), bit, x.aux2 == 0x9A ? 1 : 0 };
    }

    /** Per value: an Address/Word {@code plus(k)} whose every use is a {@link #foldsAddr} load or store. */
    private boolean[] addrFolded;

    /**
     * How often {@code p} appears in intrinsic {@code x}'s own frame state (its operand stack holds its arguments).
     * Nothing reads an intrinsic's state -- {@link #call} returns before the deopt countdown and the speculation
     * state -- so those are not uses that need {@code p} computed.
     */
    private static int inOwnState(Instr x, Instr p)
    {
        int k = 0;
        if (x.state != null)
        {
            for (Instr in : x.state.locals)
            {
                k += in == p ? 1 : 0;
            }
            for (Instr in : x.state.stack)
            {
                k += in == p ? 1 : 0;
            }
        }
        return k;
    }

    /** A 64-bit Magic load or store whose address is a {@link #foldedAddr} plus. */
    private boolean foldsAddr(Instr x)
    {
        if (x.op != Op.INVOKE || x.aux2 == 0xB7 || x.aux2 == 0xBA || x.in == null || x.in.length < 1
            || !syms.isIntrinsicCall((int) x.aux))
        {
            return false;
        }
        int id = syms.intrinsicId((int) x.aux);
        return (id == compiler.Intrinsics.LOAD64 || id == compiler.Intrinsics.STORE64) && foldedAddr(x.in[0]) >= 0;
    }

    /**
     * The offset k when {@code p} is {@code base.plus(k)} with k a constant multiple of 8 in [0, 32760] -- the
     * unsigned scaled offset of a 64-bit LDR/STR -- else -1 (2026-12-09). The sweep's {@code o.plus(8).loadLong()}
     * was {@code mov #8; add; ldr}; folded it is one {@code ldr [o, #8]}.
     */
    private int foldedAddr(Instr p)
    {
        if (p == null || p.forward != null || p.op != Op.INVOKE || p.aux2 == 0xB7 || p.aux2 == 0xBA || p.in == null
            || p.in.length != 2 || !syms.isIntrinsicCall((int) p.aux)
            || syms.intrinsicId((int) p.aux) != compiler.Intrinsics.UB_ADD)
        {
            return -1;
        }
        Instr k = p.in[1];
        if (k.op != Op.CONST || (k.kind != Kind.I && k.kind != Kind.J) || k.aux < 0 || k.aux > 32760 || (k.aux & 7) != 0)
        {
            return -1;
        }
        return (int) k.aux;
    }

    /** Per value: an lcmp whose every use -- operands, phis and deopt frame states alike -- is a {@link #fusedIf}, so
     *  it needs no register of its own. */
    private boolean[] cmpFused;

    private void countFusedCompares()
    {
        int n = g.instrCount();
        int[] uses = new int[n];
        int[] fused = new int[n];
        int[] folded = new int[n];
        for (int b = 0; b < g.nBlocks; b++)
        {
            Block blk = g.blocks[b];
            for (int i = 0; i < blk.nPhis; i++)
            {
                countUses(blk.phis[i], uses);
            }
            for (int i = 0; i < blk.nCode; i++)
            {
                Instr x = blk.code[i];
                countUses(x, uses);
                if (fusedIf(x))
                {
                    fused[x.in[0].id] += 1;
                }
                if (foldsAddr(x))
                {
                    folded[x.in[0].id] += 1 + inOwnState(x, x.in[0]);
                }
            }
        }
        cmpFused = new boolean[n];
        addrFolded = new boolean[n];
        for (int i = 0; i < n; i++)
        {
            cmpFused[i] = fused[i] > 0 && fused[i] == uses[i];
            addrFolded[i] = folded[i] > 0 && folded[i] == uses[i];
        }
    }

    private static void countUses(Instr x, int[] uses)
    {
        if (x.in != null)
        {
            for (Instr in : x.in)
            {
                countUse(in, uses);
            }
        }
        if (x.state != null)
        {
            for (Instr in : x.state.locals)
            {
                countUse(in, uses);
            }
            for (Instr in : x.state.stack)
            {
                countUse(in, uses);
            }
        }
    }

    private static void countUse(Instr in, int[] uses)
    {
        Instr v = in;
        while (v != null && v.forward != null)
        {
            v = v.forward;
        }
        if (v != null)
        {
            uses[v.id] += 1;
        }
        if (in != null && in != v)
        {
            uses[in.id] += 1;                          // the forwarded name too: never fuse what a stale use names
        }
    }

    private void branch(Instr x)
    {
        int op = x.aux2;
        MInstr m;
        int[] bt = bitTest(x);
        if (bt != null)
        {
            m = emit(TBIT, -1, new int[] { bt[0] }, x);      // (v & 1 << k) != 0: one tbnz, not and; cmp; b.cond
            m.aux = bt[1];
            m.imm = bt[2];
        }
        else if (unboxedIf(x))
        {
            Instr c = x.in[0];
            m = emit(BCMP, -1, new int[] { v(c.in[0]), v(c.in[1]) }, x);
            int cond = unboxedCond(unboxedCompare(c));
            m.aux = op == 0x9A ? cond : cond ^ 1;            // ifeq branches when the compare is FALSE
        }
        else if (fusedIf(x))
        {
            Instr c = x.in[0];
            Instr rhs = c.in[1];
            if (rhs.op == Op.CONST && rhs.kind == Kind.J && rhs.aux == 0L && (op == 0x99 || op == 0x9A))
            {
                m = emit(op == 0x99 ? CBZ : CBNZ, -1, new int[] { v(c.in[0]) }, x);   // lcmp(v, 0L) ==/!= 0: cbz
                m.term = true;
                m.targets = targets(x);
                return;
            }
            if (rhs.op == Op.CONST && rhs.kind == Kind.J && rhs.aux >= 0 && rhs.aux < 4096)
            {
                m = emit(BCMP, -1, new int[] { v(c.in[0]) }, x);   // cmp against the immediate
                m.imm = rhs.aux;
            }
            else
            {
                m = emit(BCMP, -1, new int[] { v(c.in[0]), v(c.in[1]) }, x);
            }
            m.aux = CONDS[op - 0x99];
        }
        else if (fpIf(x))
        {
            Instr c = x.in[0];
            m = emit(FBCMP, -1, new int[] { v(c.in[0]), v(c.in[1]) }, x);
            m.aux = fpCond(c.aux2, op);
            m.imm = c.aux2 <= 0x96 ? 1L : 0L;                // fcmpl, fcmpg: the S registers
        }
        else if (op == 0xC6 || op == 0xC7 || op == 0x99 || op == 0x9A)
        {
            boolean eq = op == 0xC6 || op == 0x99;
            m = emit(eq ? CBZ : CBNZ, -1, new int[] { v(x.in[0]) }, x);
        }
        else if (x.in.length == 1)
        {
            m = emit(BCMP, -1, new int[] { canonIn(x.in[0], x) }, x);
            m.aux = CONDS[op - 0x99];
        }
        else if (op < 0xA5 && imm12(x.in[1]))
        {
            m = emit(BCMP, -1, new int[] { canonIn(x.in[0], x) }, x);   // cmp against the immediate (O2-1)
            m.aux = CONDS[op - 0x9F];
            m.imm = x.in[1].aux;
        }
        else if (op >= 0xA5)
        {
            m = emit(BCMP, -1, new int[] { v(x.in[0]), v(x.in[1]) }, x);   // a reference: the whole register
            m.aux = CONDS[op - 0xA5];
        }
        else
        {
            m = emit(BCMP, -1, new int[] { canonIn(x.in[0], x), canonIn(x.in[1], x) }, x);
            m.aux = CONDS[op - 0x9F];
        }
        m.term = true;
        m.targets = targets(x);
    }

    /**
     * An int re-sign-extended where Baseline re-sign-extends it -- the ordered compares, the switches, i2l. Baseline
     * keeps its own results canonical, but an int can arrive with junk above bit 31 (a W-form load in an intrinsic,
     * a zero-extended value written to a field), and Baseline's answer at these points does not depend on it, so
     * this tier's must not either. {@code ifeq}/{@code ifne} test the whole register in both tiers. Dropping the
     * extension where the value is provably canonical is an O2 cleanup.
     */
    /** {@link #canon} unless the IR shows {@code in} is already a canonical int (O2-1). */
    private int canonIn(Instr in, Instr x)
    {
        return canonical(in, 0) ? v(in) : canon(v(in), x);
    }

    /** An int or long constant in [-4095, 4095]: an add's or subtract's 12-bit immediate (either sign). */
    private static boolean addImm(Instr in)
    {
        return in.op == Op.CONST && (in.kind == Kind.I || in.kind == Kind.J) && in.aux > -4096 && in.aux < 4096;
    }

    /**
     * The logical-immediate field of an int or long constant, or -1. An int is held sign-extended, so its 64-bit
     * pattern is the one encoded -- and AND, OR or XOR of two sign-extended ints is itself sign-extended.
     */
    private static int logicalImm(Instr in)
    {
        if (in.op != Op.CONST || (in.kind != Kind.I && in.kind != Kind.J))
        {
            return -1;
        }
        return asm.A64Enc.logicalImm(in.kind == Kind.I ? (long) (int) in.aux : in.aux);
    }

    /** An int constant in [0, 4095]: a compare's 12-bit immediate. */
    private static boolean imm12(Instr in)
    {
        return in.op == Op.CONST && in.kind == Kind.I && in.aux >= 0 && in.aux < 4096;
    }

    /**
     * Whether an int value is provably sign-extended from bit 31 in its register, by how this tier produces it: an
     * int constant (held sign-extended), int arithmetic and negation (re-extended by their SXTW), a compare's
     * -1/0/1, the narrowing and l2i conversions, the sign-extending (and the 16-bit zero-extending) array loads, the
     * left shifts (re-extended) -- and an {@code >>}, AND, OR, XOR or phi of canonical ints.
     * Parameters, field and static loads and calls are NOT: an int can arrive with junk above bit 31 there.
     */
    private static boolean canonical(Instr v, int depth)
    {
        if (v.kind != Kind.I || depth > 4)
        {
            return false;
        }
        int op = v.op;
        if (op == Op.CONST || op == Op.ADD || op == Op.SUB || op == Op.MUL || op == Op.DIV || op == Op.NEG
            || op == Op.CMP || op == Op.SHL || op == Op.USHR)
        {
            return true;
        }
        if (op == Op.CONV)
        {
            return v.aux2 == 0x88 || (v.aux2 >= 0x91 && v.aux2 <= 0x93);   // l2i, i2b, i2c, i2s
        }
        if (op == Op.ALOAD)
        {
            int c = v.aux2;
            return c == 0x2E || c == 0x33 || c == 0x34 || c == 0x35;      // iaload, baload, caload, saload
        }
        if (op == Op.SHR || op == Op.AND || op == Op.OR || op == Op.XOR || op == Op.PHI)
        {
            for (Instr in : v.in)
            {
                if (!canonical(in, depth + 1))
                {
                    return false;
                }
            }
            return v.in.length > 0;
        }
        return false;
    }

    private int canon(int a, Instr x)
    {
        int t = temp();
        emit(SXTW, t, new int[] { a }, x);
        return t;
    }

    private MBlock[] targets(Instr x)
    {
        MBlock[] t = new MBlock[x.targets.length];
        for (int i = 0; i < t.length; i++)
        {
            t[i] = mblock[x.targets[i].rpo];
        }
        return t;
    }
}
