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

import asm.A64Enc;
import asm.CodeBuffer;
import classfile.ClassReader;
import objectmodel.ObjectModel;

/**
 * The shared, {@code ClassFile}-free baseline compiler core: bytecode -> A64,
 * reading the constant pool through {@link ClassReader} over {@code byte[]} +
 * offset/tag tables and resolving every symbolic reference through the
 * {@link Symbols} seam. Because it names no JDK {@code ClassFile}, the same class
 * serves both the writer (via {@link BaselineCompiler} + {@link WriterSymbols})
 * and, in time, the on-metal loader (via a metal {@code Symbols}) — one compiler
 * for both worlds (PLAN.md §M5.4.5).
 */
public final class Baseline
{
    private static final int OP_BASE = 9;    // operand stack -> x9..x15
    // Arguments go in x0..x(nargs-1). x16/x17 are scratch and x19.. are locals, so x15 is the last
    // usable argument register -- and every dispatch trampoline must preserve all 16 across its own
    // call (see Loader.buildLazyTramp). Beyond this a call would silently pass garbage, which is what
    // demo deep10 did for as long as the trampolines saved only x0..x7; fail loudly instead.
    private static final int MAX_ARG_REGS = 16;
    private static final int OP_MAX = 7;
    // MEMORY-BASED FRAMES (frames/GC arc S1, PLAN.md): every local of a framed method lives in a fixed frame slot,
    // so no Baseline method saves, uses or restores x19..x28. The ONE exception is the frameless image entry
    // (VM.boot, isEntry): it has no frame to put locals in, so its first LOC_MAX locals stay in x19..x28 -- which
    // nothing else touches any more, so they survive every call and every caught exception untouched.
    private static final int LOC_BASE = 19;  // the entry method's locals -> x19..x28
    private static final int LOC_MAX = 10;   // ... and how many of them
    private static final int SCRATCH = 16;   // IP0 — not a local or operand register

    // The shared cp view (byte[] + offset/tag tables) that the metal loader also
    // parses (§4.3). The lowering above the Symbols seam reads constants,
    // descriptors and names through ClassReader over these, never through the
    // JDK-side ClassFile — which is what lets one lowering serve both worlds (§4.4).
    private final byte[] classBytes;
    private final int[] cpOff;
    private final int[] cpTag;

    private int sp;
    private int[] bcDepth;         // operand-stack depth at each branch target, or -1
    // The method's exception table as parallel arrays (a catchType of 0 = catch-all),
    // the metal-friendly form the shared athrow lowering iterates — no ClassFile.
    private int[] exStartPc;
    private int[] exEndPc;
    private int[] exHandlerPc;
    private int[] exCatchType;
    private int exCount;
    private boolean isEntry;
    private int frameSize;
    private int localSaveBase;
    private int spillBase;
    private int csBase;           // frame offset of the x21 callee-saved snapshot (debug check only)
    private boolean csCheck;      // this method does NOT own x21 and is being checked
    private int csId;             // the id printed at compile time and again if the check fires
    private int overflowBase;     // frame offset of local slot LOC_MAX
    private int osrBci = -1;      // O5-2 D3: the loop header emitHotCount is counting, while it does
    private int regLocals;        // locals held in x19..: min(maxLocals, LOC_MAX) for the entry, 0 for every other method
    private int locMax;           // slots below this live in x19..: LOC_MAX for the entry method, 0 otherwise
    private int overflowLocals;   // locals held in the frame (maxLocals - LOC_MAX)
    private int maxLocals;
    // #43 operand-stack spill: a pre-pass (computeDepths) finds the ACTUAL peak depth; when it exceeds OP_MAX
    // the operand stack becomes a circular register window (slot i -> x(OP_BASE + i%OP_MAX)) backed by frame
    // memory at opStackBase (regHolds[r] = the slot physical reg r holds, -1 = none). Shallow methods
    // (peak <= OP_MAX -- including any with a large DECLARED max_stack they never reach) compile byte-identically.
    private static final int OPSTACK_MARGIN = 4;   // extra deep-spill slots for exception-search temporaries
    private int maxActualDepth;
    private int[] reachDepth;     // computeDepths result: depth[pc] >= 0 iff pc is reachable (else dead code)
    private boolean[] wideTop;    // computeDepths result: the top operand entering pc is a long/double (category-2)
    private int curPos;           // bytecode offset of the op currently being lowered (for wideTop lookup)
    // computeDepths worklist state, held as fields so the seed helpers need not pass depth/mask/work as arguments.
    // This keeps this hot pre-pass register-only (peak <= OP_MAX) instead of spilling operands. NOTE: passing them
    // as params instead is also correct now -- the loadGuest hang this once masked was a `long[]`/`double[]`
    // PARAMETER bug in emitPrologue (a [J/[D param counted as 2 local slots), fixed there; it was never a
    // deep-operand-spill defect (the spill path is exercised correctly by many deep methods).
    private int[] preDepth;       // depth[pc] entering each pc (>=0 reachable)
    private long[] preMask;       // wide-mask entering each pc (bit i = slot i is long/double)
    private int[] preWork;        // worklist scratch
    private int opStackSlots;     // deep: sized operand-spill area (maxActualDepth + margin)
    private boolean deepStack;
    private boolean isSync;       // ACC_SYNCHRONIZED: emit the implicit monitor acquire/release
    private boolean syncInline;   // ... as a thin lock inline, the monitor found in local 0's frame slot (no record)
    /** STATIC synchronized methods compiled WITHOUT their monitor, because the world could not NAME one
     *  ({@link Symbols#selfClassMonitor} answered 0). Expected ZERO on the metal JIT -- this is not a count
     *  of static synchronized methods, it is a count of the ones left unsynchronized, and each is a method
     *  whose `synchronized` keyword does nothing. Reported on the batch line so the gap has a size. */
    public static int syncStaticSkipped;
    /** STATIC synchronized methods that reached compileBody AT ALL, counted before any gate. Without it
     *  {@code syncStaticSkipped == 0} cannot separate "every one is covered" from "the ACC_SYNCHRONIZED flag
     *  never arrived" -- which is exactly the pair of readings the first static-case boot had to tell apart. */
    public static int syncStaticSeen;
    private int[] regHolds = new int[OP_MAX];
    private int[] savedHolds = new int[OP_MAX];   // regHolds snapshot around an off-path (skipped) throw block
    private int opStackBase;

    // ----- outgoing arguments beyond the argument registers -----------------------------------------
    // x0..x15 carry arguments, so a 17-parameter method had nowhere to put the 17th and the JIT simply
    // refused it (FAIL_ARG_COUNT). Beyond MAX_ARG_REGS the LAST register changes meaning: x0..x14 carry
    // arguments 0..14 and x15 carries a POINTER to the rest, which the caller has written into its own
    // frame. Deliberately not the AAPCS scheme of pushing them below SP: VM.unwind reads a frame's saved
    // LR at [sp+0] and pops by the recorded frameSize, so a caller that moved SP across the call would
    // leave the walker off by the overflow whenever an exception unwound through it.
    //
    // The area sits at the END of the frame, after the operand spill, so every other offset is unchanged
    // and a method that makes no such call compiles byte-for-byte as before -- which is what keeps the
    // self-hosting fixpoint intact.
    private static final int ARG_REGS_WITH_PTR = MAX_ARG_REGS - 1;   // x0..x14 by value, x15 = the pointer
    private static final int ARG_PTR_REG = MAX_ARG_REGS - 1;         // x15
    private static final int ARG_TMP_REG = 16;                       // x16: scratch, free before/after a call
    private int outArgsBase;      // frame offset of outgoing argument ARG_REGS_WITH_PTR
    private int outArgsSlots;     // how many outgoing arguments the deepest call site passes in memory
    private CodeBuffer curCb;     // the body's CodeBuffer, so push/pop can emit spill/reload
    private boolean saveLR;
    private boolean nonLeaf;
    // Branch fixups never leave this class, so they are plain data rather than a
    // List: an array plus a count, grown by hand. Every future shape of this
    // compiler needs branch patching, so this conversion survives the core/wrapper
    // split (unlike the relocation records below, which are the writer's interface).
    private Fixup[] fixups = new Fixup[8];
    private int fixupCount;

    // B.cond/CBZ/CBNZ reach +-1 MiB, and the metal JIT expands bytecode about 44x (a 31 KB block of array stores
    // compiled to 1.4 MB, LongBranchProbe) -- so a plain 16-bit `ifeq` that javac never widens to goto_w can still
    // land out of range. A method whose bytecode is longer than FAR_BRANCH_BYTECODE emits every conditional branch
    // in the LONG form instead (inverted test over an unconditional B, +-128 MiB). 1 MiB / 4096 allows 256 bytes of
    // code per bytecode byte, well past the measured 44x; the patch loop still checks every displacement and fails
    // by name (FAIL_BRANCH_RANGE) if that margin were ever exceeded. Decided from the bytecode alone, so a sizing
    // pass and the real emit agree.
    private static final int FAR_BRANCH_BYTECODE = 4096;
    private boolean farBranches;

    // ----- symbol seam (PLAN.md §M5.4.2) -----------------------------------
    private static final int SYM_CP = 0;      // symbol identified by a constant-pool index
    private static final int SYM_HELPER = 1;  // symbol is a synthesised runtime helper

    /** The seam the shared lowering emits through. Here it is the {@link WriterSymbols}. */
    private final Symbols symbols;

    // A forward branch is emitted before its target word index is known, so it is
    // patched later. Rather than carry a closure per branch, each fixup records
    // *what kind* of branch it is plus its single operand — a register for
    // cbz/cbnz, a condition code for b.cond, nothing for an unconditional b.
    //
    // That defunctionalisation is not stylistic: a lambda compiles to
    // invokedynamic, which needs a bootstrap-method runtime that does not exist on
    // bare metal, so it would keep this compiler out of its own image (PLAN.md
    // §M5.1). Plain data patches the same way and compiles anywhere.
    private static final int FIX_B = 0;       // unconditional; arg unused
    private static final int FIX_CBZ = 1;     // arg = register to test
    private static final int FIX_CBNZ = 2;    // arg = register to test
    private static final int FIX_BCOND = 3;   // arg = condition code

    private static final class Fixup
    {
        final int wordIndex;
        final int targetBc;
        final int kind;
        final int arg;
        Fixup(int wordIndex, int targetBc, int kind, int arg)
        {
            this.wordIndex = wordIndex;
            this.targetBc = targetBc;
            this.kind = kind;
            this.arg = arg;
        }
    }

    /** Append a pending branch, growing the array by hand (no JDK collections). */
    private void addFixup(int wordIndex, int targetBc, int kind, int arg)
    {
        if (fixupCount == fixups.length)
        {
            Fixup[] bigger = new Fixup[fixups.length * 2];
            for (int i = 0; i < fixups.length; i++)
            {
                bigger[i] = fixups[i];
            }
            fixups = bigger;
        }
        // Bind the new Fixup to a local before the array store: writing
        // fixups[fixupCount] = new Fixup(a,b,c,d) directly keeps the array ref and
        // index on the operand stack across the 4-arg constructor, peaking at depth 8
        // — one past this compiler's 7 operand registers (OP_MAX). The local keeps it
        // self-compilable.
        Fixup f = new Fixup(wordIndex, targetBc, kind, arg);
        fixups[fixupCount] = f;
        fixupCount += 1;
    }

    /**
     * Emit a conditional branch to bytecode {@code targetBc}: {@code kind} is {@link #FIX_CBZ}/{@link #FIX_CBNZ}
     * (testing register {@code arg}) or {@link #FIX_BCOND} (condition {@code arg}). In a {@link #farBranches}
     * method it is two words -- the INVERTED test skipping the next word, then an unconditional B to the target --
     * so the reach is B's +-128 MiB instead of the conditional forms' +-1 MiB.
     */
    private void condBranch(CodeBuffer cb, int targetBc, int kind, int arg)
    {
        if (farBranches)
        {
            if (kind == FIX_CBZ)
            {
                cb.emit(A64Enc.cbnz(arg, 2));
            }
            else if (kind == FIX_CBNZ)
            {
                cb.emit(A64Enc.cbz(arg, 2));
            }
            else
            {
                cb.emit(A64Enc.bcond(arg ^ 1, 2));        // A64 inverts a condition by its low bit (EQ/NE, LT/GE, ...)
            }
            int w = cb.emit(A64Enc.b(0));
            addFixup(w, targetBc, FIX_B, 0);
            return;
        }
        int w = cb.emit(A64Enc.b(0));
        addFixup(w, targetBc, kind, arg);
    }

    /** True if a {@code kind} branch can reach {@code wordOffset} words: B is 26 bits, the conditional forms 19. */
    private static boolean branchReaches(int kind, int wordOffset)
    {
        int limit = kind == FIX_B ? 1 << 25 : 1 << 18;
        return wordOffset >= -limit && wordOffset < limit;
    }

    /** Encode a pending branch now that the distance to its target is known (in words). */
    private static int encodeBranch(Fixup f, int wordOffset)
    {
        if (f.kind == FIX_CBZ)
        {
            return A64Enc.cbz(f.arg, wordOffset);
        }
        if (f.kind == FIX_CBNZ)
        {
            return A64Enc.cbnz(f.arg, wordOffset);
        }
        if (f.kind == FIX_BCOND)
        {
            return A64Enc.bcond(f.arg, wordOffset);
        }
        return A64Enc.b(wordOffset);
    }

    // A compile failure (unsupported bytecode or a broken invariant) is reported
    // through the Symbols seam, not by building a String message or a JDK exception
    // here: String concat lowers to invokedynamic and java/lang exceptions aren't
    // loaded on metal, either of which would keep this core out of its own image.
    // symbols.fail never returns — the writer throws a rich diagnostic, the metal
    // halts — so call sites still need a dead return to satisfy definite assignment.

    private void emitEpilogue(CodeBuffer cb)
    {
        if (isEntry)
        {
            cb.emit(A64Enc.ret());
            return;
        }
        if (csCheck)
        {
            // Did this method leave x21 as it found it? It does not own the register, so anything else is a
            // caller's local destroyed. The return value is parked across the report: the helper clobbers x0.
            frameLoad(cb, 16, csBase);
            cb.emit(A64Enc.subReg(17, 21, 16));
            int skip = cb.emit(A64Enc.cbz(17, 0));
            frameStore(cb, 0, csBase + 8);
            cb.emit(A64Enc.movReg(0, 21));
            cb.emit(A64Enc.movz(1, csId, 0));
            symbols.callHelper(cb, Symbols.WATCH_X21);
            frameLoad(cb, 0, csBase + 8);
            cb.set(skip, A64Enc.cbz(17, cb.wordCount() - skip));
        }
        if (saveLR)
        {
            cb.emit(A64Enc.ldrx(30, 31, 0));
        }
        for (int i = 0; i < regLocals; i++)              // only the register-backed ones
        {
            frameLoad(cb, LOC_BASE + i, localSaveBase + i * 8);
        }
        if (frameSize > 0)
        {
            addConst(cb, 31, frameSize);
        }
        cb.emit(A64Enc.ret());
    }

    // ----- opcode dispatch -------------------------------------------------
    private int step(int op, byte[] code, int pos, CodeBuffer cb)
    {
        if (op == 0x00)
        {
            return 1;
        }  // nop
        else if (op == 0xB1)
        {
            emitSyncExit(cb);                                // ACC_SYNCHRONIZED: drop the implicit monitor
            emitEpilogue(cb);
            return 1;
        }  // return
        else if (op == 0xAC || op == 0xAD || op == 0xB0 || op == 0xAE || op == 0xAF)
        {
            emitSyncExit(cb);                                // ... BEFORE the value moves to x0: it is still
            cb.emit(A64Enc.movReg(0, popReg()));             //     an operand, so spillLive preserves it
            emitEpilogue(cb);
            return 1;
        }  // ireturn/lreturn/areturn/freturn/dreturn (all bit-preserving)

        else if (op == 0x02 || op == 0x03 || op == 0x04 || op == 0x05 || op == 0x06 || op == 0x07 || op == 0x08)
        {
            loadConst(cb, op - 0x03);
            return 1;
        }
        else if (op == 0x01 || op == 0x09)
        {
            loadConst(cb, 0);    // aconst_null (null == 0) / lconst_0
            return 1;
        }
        else if (op == 0x0A)
        {
            loadConst(cb, 1);
            return 1;
        }
        else if (op == 0x0B)
        {
            loadConst(cb, 0x0000_0000L);        // fconst_0 = 0.0f
            return 1;
        }
        else if (op == 0x0C)
        {
            loadConst(cb, 0x3F80_0000L);        // fconst_1 = 1.0f
            return 1;
        }
        else if (op == 0x0D)
        {
            loadConst(cb, 0x4000_0000L);        // fconst_2 = 2.0f
            return 1;
        }
        else if (op == 0x0E)
        {
            loadConst(cb, 0x0000_0000_0000_0000L);   // dconst_0 = 0.0
            return 1;
        }
        else if (op == 0x0F)
        {
            loadConst(cb, 0x3FF0_0000_0000_0000L);   // dconst_1 = 1.0
            return 1;
        }
        else if (op == 0x10)
        {
            // Mask then cast so the sign-extension is an explicit i2b (sxtb): correct and identical under
            // both baload semantics (the JVM's and this compiler's now both sign-extend; the mask+cast is
            // kept so the expression never depends on which one compiled this code).
            loadConst(cb, (byte) (code[pos + 1] & 0xFF));
            return 2;
        }
        else if (op == 0x11)
        {
            loadConst(cb, (short) u2(code, pos + 1));
            return 3;
        }
        else if (op == 0x12)
        {
            ldc(cb, code[pos + 1] & 0xFF);
            return 2;
        }
        else if (op == 0x13)
        {
            ldc(cb, u2(code, pos + 1));
            return 3;
        }
        else if (op == 0x14)
        {
            if (cpTag[u2(code, pos + 1)] == 17)                     // ldc2_w of a long/double DYNAMIC constant
            {
                ldcDynamic(cb, u2(code, pos + 1));
            }
            else
            {
                loadConst(cb, ClassReader.longValue(classBytes, cpOff, u2(code, pos + 1)));
            }
            return 3;
        }

        else if (op == 0x15 || op == 0x16 || op == 0x19 || op == 0x17 || op == 0x18)
        {
            load(cb, code[pos + 1] & 0xFF);
            return 2;
        }  // iload/lload/aload/fload/dload (all bit-preserving)
        else if (op == 0x22 || op == 0x23 || op == 0x24 || op == 0x25)
        {
            load(cb, op - 0x22);
            return 1;
        }  // fload_0..3
        else if (op == 0x26 || op == 0x27 || op == 0x28 || op == 0x29)
        {
            load(cb, op - 0x26);
            return 1;
        }  // dload_0..3
        else if (op == 0x1A || op == 0x1B || op == 0x1C || op == 0x1D)
        {
            load(cb, op - 0x1A);
            return 1;
        }  // iload_0..3
        else if (op == 0x1E || op == 0x1F || op == 0x20 || op == 0x21)
        {
            load(cb, op - 0x1E);
            return 1;
        }  // lload_0..3
        else if (op == 0x2A || op == 0x2B || op == 0x2C || op == 0x2D)
        {
            load(cb, op - 0x2A);
            return 1;
        }  // aload_0..3

        else if (op == 0x36 || op == 0x37 || op == 0x3A || op == 0x38 || op == 0x39)
        {
            store(cb, code[pos + 1] & 0xFF);
            return 2;
        }  // istore/lstore/astore/fstore/dstore (all bit-preserving)
        else if (op == 0x43 || op == 0x44 || op == 0x45 || op == 0x46)
        {
            store(cb, op - 0x43);
            return 1;
        }  // fstore_0..3
        else if (op == 0x47 || op == 0x48 || op == 0x49 || op == 0x4A)
        {
            store(cb, op - 0x47);
            return 1;
        }  // dstore_0..3
        else if (op == 0x3B || op == 0x3C || op == 0x3D || op == 0x3E)
        {
            store(cb, op - 0x3B);
            return 1;
        }  // istore_0..3
        else if (op == 0x3F || op == 0x40 || op == 0x41 || op == 0x42)
        {
            store(cb, op - 0x3F);
            return 1;
        }  // lstore_0..3
        else if (op == 0x4B || op == 0x4C || op == 0x4D || op == 0x4E)
        {
            store(cb, op - 0x4B);
            return 1;
        }  // astore_0..3
        else if (op == 0x57)
        {
            popReg();
            return 1;
        }  // pop (discard result)
        else if (op == 0x58)
        {
            popReg();                                        // pop2: one slot for a category-2 long/double,
            if (!wideTop[curPos]) { popReg(); }              // two for two category-1 values
            return 1;
        }  // pop2
        else if (op == 0x59)
        {
            dup(cb);
            return 1;
        }  // dup
        else if (op == 0x5A)
        {
            dupX1(cb);
            return 1;
        }  // dup_x1: ..,v2,v1 -> ..,v1,v2,v1
        else if (op == 0x5B)
        {
            dupX2(cb);
            return 1;
        }  // dup_x2 (category-1 form): ..,v3,v2,v1 -> ..,v1,v3,v2,v1
        else if (op == 0x5C)
        {
            dup2(cb);
            return 1;
        }  // dup2 (category-1 form: duplicate the top two slots)
        else if (op == 0x5D)
        {
            dup2X1(cb);
            return 1;
        }  // dup2_x1
        else if (op == 0x5E)
        {
            dup2X2(cb);
            return 1;
        }  // dup2_x2 (all four JVMS forms)
        else if (op == 0x5F)
        {
            swap(cb);
            return 1;
        }  // swap
        else if (op == 0x84)
        {
            iinc(cb, code[pos + 1] & 0xFF, (byte) (code[pos + 2] & 0xFF));   // mask+cast: explicit sxtb (see bipush)
            return 3;
        }

        // ---- array element load/store (base + index<<scale) ----
        else if (op == 0x33)
        {
            arrayLoad(cb, 0, pos);
            return 1;
        }  // baload  (byte, zero-ext)
        else if (op == 0x34)
        {
            arrayLoad(cb, 1, pos);
            return 1;
        }  // caload  (char, zero-ext)
        else if (op == 0x35)
        {
            arrayLoad(cb, 4, pos);
            return 1;
        }  // saload  (short, sign-ext)
        else if (op == 0x55)
        {
            arrayStore(cb, 1, pos);
            return 1;
        }  // castore
        else if (op == 0x56)
        {
            arrayStore(cb, 1, pos);
            return 1;
        }  // sastore  (short, 16-bit store — same as castore)
        else if (op == 0x2E)
        {
            arrayLoad(cb, 2, pos);
            return 1;
        }  // iaload  (int, sign-ext)
        else if (op == 0x2F)
        {
            arrayLoad(cb, 3, pos);
            return 1;
        }  // laload  (long)
        else if (op == 0x32)
        {
            arrayLoad(cb, 3, pos);
            return 1;
        }  // aaload  (ref)
        else if (op == 0x30)
        {
            arrayLoad(cb, 2, pos);
            return 1;
        }  // faload (4-byte, bit-preserving)
        else if (op == 0x31)
        {
            arrayLoad(cb, 3, pos);
            return 1;
        }  // daload (8-byte)
        else if (op == 0x54)
        {
            arrayStore(cb, 0, pos);
            return 1;
        }  // bastore
        else if (op == 0x4F)
        {
            arrayStore(cb, 2, pos);
            return 1;
        }  // iastore
        else if (op == 0x50)
        {
            arrayStore(cb, 3, pos);
            return 1;
        }  // lastore
        else if (op == 0x53)
        {
            arrayStore(cb, 3, pos, true);                       // aastore: covariant store type check
            return 1;
        }  // aastore
        else if (op == 0x51)
        {
            arrayStore(cb, 2, pos);
            return 1;
        }  // fastore (4-byte)
        else if (op == 0x52)
        {
            arrayStore(cb, 3, pos);
            return 1;
        }  // dastore (8-byte)
        else if (op == 0xBE)
        {
            arrayLength(cb, pos);
            return 1;
        }  // arraylength

        else if (op == 0x60 || op == 0x61)
        {
            binop(cb, BIN_ADD);
            canonInt(cb, op == 0x60);
            return 1;
        }
        else if (op == 0x64 || op == 0x65)
        {
            binop(cb, BIN_SUB);
            canonInt(cb, op == 0x64);
            return 1;
        }
        else if (op == 0x68 || op == 0x69)
        {
            binop(cb, BIN_MUL);
            canonInt(cb, op == 0x68);
            return 1;
        }
        else if (op == 0x6C || op == 0x6D)
        {
            divisorCheck(cb, opSlot(sp - 1), pos);              // idiv/ldiv by 0 -> ArithmeticException
            binop(cb, BIN_DIV);
            canonInt(cb, op == 0x6C);                           // idiv OVERFLOWS in exactly one case:
            return 1;                                           //   INT_MIN / -1, which JVMS says wraps back
        }                                                       //   to INT_MIN rather than throwing
        else if (op == 0x70 || op == 0x71)
        {
            divisorCheck(cb, opSlot(sp - 1), pos);              // irem/lrem by 0 -> ArithmeticException
            irem(cb);
            return 1;
        }  // irem/lrem
        else if (op == 0x74 || op == 0x75)
        {
            int r = opSlot(sp - 1);
            cb.emit(A64Enc.subReg(r, A64Enc.XZR, r));
            canonInt(cb, op == 0x74);                     // -INT_MIN overflows back to INT_MIN
            return 1;
        }  // ineg/lneg
        else if (op == 0x78 || op == 0x79)
        {
            maskShiftCount(cb, op == 0x78);
            binop(cb, BIN_SHL);
            canonInt(cb, op == 0x78);
            return 1;
        }  // ishl/lshl
        else if (op == 0x7A || op == 0x7B)
        {
            maskShiftCount(cb, op == 0x7A);              // asrv on a canonical int stays canonical: no canonInt
            binop(cb, BIN_ASR);
            return 1;
        }  // ishr/lshr
        else if (op == 0x7C)
        {
            maskShiftCount(cb, true);
            iushr(cb);                                   // int >>> : zero-extend the (maybe sign-extended) 32-bit value first
            canonInt(cb, true);                          // ... and re-sign-extend: `-1 >>> 0` is the int -1
            return 1;
        }  // iushr
        else if (op == 0x7D)
        {
            binop(cb, BIN_LSR);                          // long >>> : the full 64-bit lsrv is correct
            return 1;
        }  // lushr
        else if (op == 0x7E || op == 0x7F)
        {
            binop(cb, BIN_AND);
            return 1;
        }
        else if (op == 0x80 || op == 0x81)
        {
            binop(cb, BIN_OR);
            return 1;
        }  // ior/lor
        else if (op == 0x82 || op == 0x83)
        {
            binop(cb, BIN_XOR);
            return 1;
        }  // ixor/lxor
        else if (op == 0x94)
        {
            lcmp(cb);
            return 1;
        }  // lcmp -> -1/0/1

        else if (op == 0x85)
        {
            int r = opSlot(sp - 1);
            cb.emit(A64Enc.sxtw(r, r));     // i2l: sign-extend 32->64 (int ops don't keep the high half signed)
            return 1;
        }  // i2l
        else if (op == 0x88)
        {
            int r = opSlot(sp - 1);
            cb.emit(A64Enc.sxtw(r, r));     // l2i: canonicalise to a sign-extended int (the invariant i2l relies
            return 1;                       // on) -- the truncated long may carry dirty/unrelated high bits
        }  // l2i
        else if (op == 0x91)
        {
            int r = opSlot(sp - 1);
            cb.emit(A64Enc.sxtb(r, r));
            return 1;
        }  // i2b
        else if (op == 0x92)
        {
            int r = opSlot(sp - 1);
            cb.emit(A64Enc.uxth(r, r));
            return 1;
        }  // i2c
        else if (op == 0x93)
        {
            int r = opSlot(sp - 1);
            cb.emit(A64Enc.sxth(r, r));
            return 1;
        }  // i2s

        // ---- floating point: arithmetic, conversion, compare (operands are float/double BITS in GP regs) ----
        else if (op == 0x62 || op == 0x63) { fbinop(cb, 0, op == 0x63); return 1; }   // fadd / dadd
        else if (op == 0x66 || op == 0x67) { fbinop(cb, 1, op == 0x67); return 1; }   // fsub / dsub
        else if (op == 0x6A || op == 0x6B) { fbinop(cb, 2, op == 0x6B); return 1; }   // fmul / dmul
        else if (op == 0x6E || op == 0x6F) { fbinop(cb, 3, op == 0x6F); return 1; }   // fdiv / ddiv
        else if (op == 0x72 || op == 0x73) { frem(cb, op == 0x72); return 1; }        // frem / drem
        else if (op == 0x76 || op == 0x77) { fneg(cb, op == 0x77); return 1; }        // fneg / dneg
        else if (op == 0x95) { fcmp(cb, false, false); return 1; }   // fcmpl (NaN -> -1)
        else if (op == 0x96) { fcmp(cb, false, true); return 1; }    // fcmpg (NaN -> +1)
        else if (op == 0x97) { fcmp(cb, true, false); return 1; }    // dcmpl
        else if (op == 0x98) { fcmp(cb, true, true); return 1; }     // dcmpg
        else if (op == 0x86) { int r = opSlot(sp - 1); cb.emit(A64Enc.scvtfSW(0, r)); cb.emit(A64Enc.fmovStoW(r, 0)); return 1; }   // i2f
        else if (op == 0x87) { int r = opSlot(sp - 1); cb.emit(A64Enc.scvtfDW(0, r)); cb.emit(A64Enc.fmovDtoX(r, 0)); return 1; }   // i2d
        else if (op == 0x89) { int r = opSlot(sp - 1); cb.emit(A64Enc.scvtfSX(0, r)); cb.emit(A64Enc.fmovStoW(r, 0)); return 1; }   // l2f
        else if (op == 0x8A) { int r = opSlot(sp - 1); cb.emit(A64Enc.scvtfDX(0, r)); cb.emit(A64Enc.fmovDtoX(r, 0)); return 1; }   // l2d
        else if (op == 0x8B) { int r = opSlot(sp - 1); cb.emit(A64Enc.fmovWtoS(0, r)); cb.emit(A64Enc.fcvtzsWS(r, 0)); canonInt(cb, true); return 1; }  // f2i
        else if (op == 0x8C) { int r = opSlot(sp - 1); cb.emit(A64Enc.fmovWtoS(0, r)); cb.emit(A64Enc.fcvtzsXS(r, 0)); return 1; }  // f2l
        else if (op == 0x8D) { int r = opSlot(sp - 1); cb.emit(A64Enc.fmovWtoS(0, r)); cb.emit(A64Enc.fcvtDS(0, 0)); cb.emit(A64Enc.fmovDtoX(r, 0)); return 1; } // f2d
        else if (op == 0x8E) { int r = opSlot(sp - 1); cb.emit(A64Enc.fmovXtoD(0, r)); cb.emit(A64Enc.fcvtzsWD(r, 0)); canonInt(cb, true); return 1; }  // d2i
        else if (op == 0x8F) { int r = opSlot(sp - 1); cb.emit(A64Enc.fmovXtoD(0, r)); cb.emit(A64Enc.fcvtzsXD(r, 0)); return 1; }  // d2l
        else if (op == 0x90) { int r = opSlot(sp - 1); cb.emit(A64Enc.fmovXtoD(0, r)); cb.emit(A64Enc.fcvtSD(0, 0)); cb.emit(A64Enc.fmovStoW(r, 0)); return 1; } // d2f

        else if (op == 0x99 || op == 0xC6)
        {
            branchZero(cb, code, pos, true);
            return 3;
        }  // ifeq / ifnull (null == 0)
        else if (op == 0x9A || op == 0xC7)
        {
            branchZero(cb, code, pos, false);
            return 3;
        }  // ifne / ifnonnull
        else if (op == 0x9B)
        {
            branchCmpZero(cb, code, pos, A64Enc.LT);
            return 3;
        }
        else if (op == 0x9C)
        {
            branchCmpZero(cb, code, pos, A64Enc.GE);
            return 3;
        }
        else if (op == 0x9D)
        {
            branchCmpZero(cb, code, pos, A64Enc.GT);
            return 3;
        }
        else if (op == 0x9E)
        {
            branchCmpZero(cb, code, pos, A64Enc.LE);
            return 3;
        }
        else if (op == 0x9F)
        {
            branchCmp(cb, code, pos, A64Enc.EQ);
            return 3;
        }
        else if (op == 0xA0)
        {
            branchCmp(cb, code, pos, A64Enc.NE);
            return 3;
        }
        else if (op == 0xA1)
        {
            branchCmp(cb, code, pos, A64Enc.LT);
            return 3;
        }
        else if (op == 0xA2)
        {
            branchCmp(cb, code, pos, A64Enc.GE);
            return 3;
        }
        else if (op == 0xA3)
        {
            branchCmp(cb, code, pos, A64Enc.GT);
            return 3;
        }
        else if (op == 0xA4)
        {
            branchCmp(cb, code, pos, A64Enc.LE);
            return 3;
        }
        else if (op == 0xA5)
        {
            branchCmpRef(cb, code, pos, A64Enc.EQ);         // if_acmpeq — the full 64-bit reference
            return 3;
        }
        else if (op == 0xA6)
        {
            branchCmpRef(cb, code, pos, A64Enc.NE);         // if_acmpne
            return 3;
        }
        else if (op == 0xC4)
        {
            return wideOp(cb, code, pos);
        }  // wide
        else if (op == DEOPT_OP)
        {
            // O5-2: a deopt prologue's value -- its index as the helper's one argument, the value pushed back
            loadConst(cb, ((code[pos + 2] & 0xFF) << 8) | (code[pos + 3] & 0xFF));
            emitCall(cb, 1, true, false, SYM_HELPER, Symbols.DEOPT_VALUE);
            return 4;
        }
        else if (op == 0xC8)
        {
            int target = pos + s4(code, pos + 1);             // goto_w: a 4-byte signed offset
            syncOut(cb);
            int w = cb.emit(A64Enc.b(0));
            addFixup(w, target, FIX_B, 0);
            recordDepth(target);
            return 5;
        }  // goto_w
        else if (op == 0xA7)
        {
            int target = pos + s2(code, pos + 1);
            syncOut(cb);                                     // canonicalize the stack before the unconditional jump
            int w = cb.emit(A64Enc.b(0));
            addFixup(w, target, FIX_B, 0);
            recordDepth(target);
            return 3;
        }
        else if (op == 0xAA)
        {
            return tableswitch(cb, code, pos);
        }
        else if (op == 0xAB)
        {
            return lookupswitch(cb, code, pos);
        }

        else if (op == 0xB2)
        {
            getstatic(cb, u2(code, pos + 1));
            return 3;
        }
        else if (op == 0xB3)
        {
            putstatic(cb, u2(code, pos + 1));
            return 3;
        }
        else if (op == 0xB4)
        {
            getfield(cb, u2(code, pos + 1), pos);
            return 3;
        }
        else if (op == 0xB5)
        {
            putfield(cb, u2(code, pos + 1), pos);
            return 3;
        }
        else if (op == 0xB6)
        {
            int fused = fuseUnboxedCompare(cb, code, pos);
            if (fused > 0)
            {
                return fused;                               // the compare and the ifeq/ifne after it, as one branch
            }
            lowerInvokeVirtual(u2(code, pos + 1), cb, pos);
            return 3;
        }
        else if (op == 0xB7)
        {
            lowerInvokeSpecial(u2(code, pos + 1), cb);
            return 3;
        }
        else if (op == 0xB8)
        {
            lowerInvokeStatic(u2(code, pos + 1), cb, pos);
            return 3;
        }
        else if (op == 0xB9)
        {
            lowerInvokeInterface(u2(code, pos + 1), cb, pos);
            return 5;
        }  // invokeinterface
        else if (op == 0xBA)
        {
            lowerInvokeDynamic(u2(code, pos + 1), cb);
            return 5;
        }  // invokedynamic (index(2) + zero(2))
        else if (op == 0xBB)
        {
            lowerNew(u2(code, pos + 1), cb);
            return 3;
        }
        else if (op == 0xBC)
        {
            lowerNewArray(code[pos + 1] & 0xFF, cb, pos);
            return 2;
        }
        else if (op == 0xBD)
        {
            lowerAnewArray(cb, u2(code, pos + 1), pos);      // operand = element-class Class-entry
            return 3;
        }
        else if (op == 0xC5)
        {
            lowerMultiANewArray(cb, u2(code, pos + 1), code[pos + 3] & 0xFF, pos);
            return 4;
        }  // multianewarray: index(2) + dims(1)
        else if (op == 0xBF)
        {
            athrow(cb, pos);
            return 1;
        }  // athrow
        else if (op == 0xC0)
        {
            checkCast(cb, u2(code, pos + 1), pos);
            return 3;
        }  // checkcast
        else if (op == 0xC1)
        {
            instanceOf(cb, u2(code, pos + 1));
            return 3;
        }  // instanceof
        else if (op == 0xC2 || op == 0xC3)
        {
            // monitorenter/monitorexit: a real ownership-tracking, recursive, blocking monitor (VM.monEnter/
            // monExit). Needed for Thread.holdsLock + a contested lock; uncontested locks just acquire+release.
            nullCheck(cb, opSlot(sp - 1), pos);              // objectref on top; NPE if null (JVM semantics)
            if (deepStack || !symbols.implicitChecks())
            {
                emitCall(cb, 1, false, false, SYM_HELPER, op == 0xC2 ? Symbols.MON_ENTER : Symbols.MON_EXIT);
                return 1;
            }
            // The thin lock's fast path inline (ThinLock): one compare-and-swap of the status word, and the helper
            // only when that does not settle it. Not in a deep-stack method: its reloadLive invalidates the operand
            // registers at COMPILE time, which a spill the fast path skipped at run time would not match.
            cb.emit(A64Enc.movReg(0, popReg()));             // x0: the helper's argument too
            if (op == 0xC2)
            {
                ThinLock.emitEnter(cb, 0, 1);
            }
            else
            {
                ThinLock.emitExit(cb, 0, 1);
            }
            int done = cb.emit(A64Enc.cbz(1, 0));
            spillLive(cb);
            symbols.callHelper(cb, op == 0xC2 ? Symbols.MON_ENTER : Symbols.MON_EXIT);
            reloadLive(cb);
            cb.set(done, A64Enc.cbz(1, cb.wordCount() - done));
            return 1;
        }  // monitorenter / monitorexit

        else
        {
            symbols.fail(Symbols.FAIL_OPCODE, op, pos);
            return 0;                                        // unreachable: fail never returns
        }
    }

    // Binary-op kinds (plain ints, not an enum: the metal compiler has no enum support).
    private static final int BIN_ADD = 0;
    private static final int BIN_SUB = 1;
    private static final int BIN_MUL = 2;
    private static final int BIN_DIV = 3;
    private static final int BIN_AND = 4;
    private static final int BIN_OR = 5;
    private static final int BIN_XOR = 6;
    private static final int BIN_SHL = 7;
    private static final int BIN_ASR = 8;
    private static final int BIN_LSR = 9;

    // ----- register allocation ---------------------------------------------
    // Shallow methods (peak depth <= OP_MAX): slot i lives in x(OP_BASE+i), byte-identical to the original.
    // Deep methods (deepStack): the operand stack is a circular register window -- slot i lives in
    // x(OP_BASE + i%OP_MAX), with the displaced deeper slots held in frame memory at opStackBase. regHolds[r]
    // = the slot whose live value is currently in physical register OP_BASE+r (a "hole" = the mapped slot's
    // value is in memory, not the register). See opSlot/pushReg/popReg/syncOut/syncIn.
    private int pushReg()
    {
        if (!deepStack)
        {
            if (sp >= OP_MAX)
            {
                symbols.fail(Symbols.FAIL_STACK_OVERFLOW, sp, curPos);   // b = the bytecode being lowered
            }
            int r = OP_BASE + sp;      // avoid post-increment on a field (javac -> dup_x1)
            sp += 1;
            return r;
        }
        if (sp >= opStackSlots)
        {
            symbols.fail(Symbols.FAIL_STACK_OVERFLOW, sp, curPos);   // pre-pass under-counted the peak (a bug)
        }
        int r = sp % OP_MAX;
        if (sp >= OP_MAX && regHolds[r] == sp - OP_MAX)         // the displaced deeper slot is live in this reg
        {
            frameStore(curCb, OP_BASE + r, opStackBase + (sp - OP_MAX) * 8);   // save it before reuse
        }
        regHolds[r] = sp;
        sp += 1;
        return OP_BASE + r;
    }
    private int popReg()
    {
        if (sp <= 0)
        {
            symbols.fail(Symbols.FAIL_STACK_UNDERFLOW, sp, 0);
        }
        sp -= 1;
        if (!deepStack)
        {
            return OP_BASE + sp;
        }
        return opSlot(sp);         // materialise the popped value (reload from memory if it is a hole)
    }

    /**
     * Register holding operand slot {@code slot}, ensuring its live value is resident. For deep methods a slot
     * that was displaced to memory (a hole, or invalidated at a branch merge) is reloaded here on demand. For
     * shallow methods this is exactly {@code OP_BASE + slot} with no emit (byte-identical output).
     */
    private int opSlot(int slot)
    {
        if (!deepStack)
        {
            return OP_BASE + slot;
        }
        int r = slot % OP_MAX;
        if (regHolds[r] != slot)
        {
            // SAVE WHAT WE ARE ABOUT TO EVICT. Slots differing by a multiple of OP_MAX share this register by
            // construction, so reloading `slot` overwrites whatever it currently holds. pushReg has always
            // spilled the displaced slot before reusing a register; this path did not, and a value whose ONLY
            // copy was that register was simply LOST -- the next read of it reloaded a memory home nobody had
            // written and got whatever was there.
            //
            // Unlike pushReg, the held slot need not be exactly `slot - OP_MAX`: any live slot congruent mod
            // OP_MAX can be resident. `held < sp` is the liveness test -- a popped slot is dead and its memory
            // home is nobody's business. Spilling a slot that happens to be clean is a redundant store;
            // failing to spill a dirty one loses it.
            int held = regHolds[r];
            if (held >= 0 && held < sp && held != slot)
            {
                frameStore(curCb, OP_BASE + r, opStackBase + held * 8);
            }
            frameLoad(curCb, OP_BASE + r, opStackBase + slot * 8);
            regHolds[r] = slot;
        }
        return OP_BASE + r;
    }

    /** Spill every resident live operand slot to its memory home so memory is canonical (before a branch/call). */
    private void syncOut(CodeBuffer cb)
    {
        if (!deepStack)
        {
            return;
        }
        noteSpill(cb);
        for (int slot = 0; slot < sp; slot++)
        {
            int r = slot % OP_MAX;
            if (regHolds[r] == slot)                            // resident (holes are already in memory)
            {
                frameStore(cb, OP_BASE + r, opStackBase + slot * 8);
            }
        }
    }

    /** True if {@code pc} is the entry of some exception handler (control arrives there on an exception edge). */
    private boolean isHandlerPc(int pc)
    {
        for (int k = 0; k < exCount; k++)
        {
            if (exHandlerPc[k] == pc)
            {
                return true;
            }
        }
        return false;
    }

    /** Invalidate every operand register at a merge point / after a call: reads reload from (canonical) memory. */
    private void syncIn(CodeBuffer cb)
    {
        if (!deepStack)
        {
            return;
        }
        for (int r = 0; r < OP_MAX; r++)
        {
            regHolds[r] = -1;
        }
    }

    /** Whether {@code op} can fall through to the next bytecode (false = goto/return/athrow/switch). */
    private static boolean fallsThrough(int op)
    {
        return !(op == 0xA7 || op == 0xC8                       // goto / goto_w
              || (op >= 0xAC && op <= 0xB1)                     // *return
              || op == 0xBF                                     // athrow
              || op == 0xAA || op == 0xAB                       // tableswitch / lookupswitch
              || op == 0xA9);                                   // ret
    }
    /** Register holding local {@code slot}. Only valid when {@link #inReg} says so. */
    private int localReg(int slot)
    {
        if (slot < 0 || slot >= LOC_MAX)
        {
            symbols.fail(Symbols.FAIL_LOCAL_SLOT, slot, 0);
        }
        return LOC_BASE + slot;
    }
    /** True if this local lives in a register rather than the frame (only ever in the frameless entry method). */
    private boolean inReg(int slot)
    {
        return slot < locMax;
    }
    /** Frame offset of local {@code slot} (one not {@link #inReg}): the local area starts at slot {@code locMax}. */
    private int localMem(int slot)
    {
        return overflowBase + (slot - locMax) * 8;
    }
    private void expectEmpty(int site)
    {
        if (sp != 0)
        {
            symbols.fail(Symbols.FAIL_STACK_NOT_EMPTY, sp, site);
        }
    }

    private void loadConst(CodeBuffer cb, long v)
    {
        cb.emitAll(A64Enc.loadImm64(pushReg(), v));
    }
    private void load(CodeBuffer cb, int slot)
    {
        int r = pushReg();
        if (inReg(slot))
        {
            cb.emit(A64Enc.movReg(r, localReg(slot)));
        }
        else
        {
            frameLoad(cb, r, localMem(slot));
        }
    }
    private void store(CodeBuffer cb, int slot)
    {
        int r = popReg();
        if (inReg(slot))
        {
            cb.emit(A64Enc.movReg(localReg(slot), r));
        }
        else
        {
            frameStore(cb, r, localMem(slot));
        }
    }

    private void iinc(CodeBuffer cb, int slot, int delta)
    {
        if (inReg(slot))
        {
            int r = localReg(slot);
            addConst(cb, r, delta);
            cb.emit(A64Enc.sxtw(r, r));                    // iinc is an int op: keep it sign-extended (canonInt)
            return;
        }
        int r = SCRATCH;                                   // read-modify-write in the frame
        frameLoad(cb, r, localMem(slot));
        addConst(cb, r, delta);
        cb.emit(A64Enc.sxtw(r, r));
        frameStore(cb, r, localMem(slot));
    }

    /**
     * {@code r += delta} for an iinc constant: a signed byte, or a signed SHORT under {@code wide} (-32768..32767).
     *
     * <p>ADD/SUB immediate holds 12 bits, so a magnitude above 4095 is split into a low part and a part added
     * with the instruction's {@code LSL #12} form. Before this split the encoder MASKED the constant to 12 bits:
     * {@code i += 4096} compiled to {@code add x16, x16, #0} and a loop stepping by a page never advanced
     * (RuntimeProbe, found by sampling the PC of a spinning core). {@code |delta| <= 32768} needs at most 8 in
     * the high part, so two instructions always suffice; the common byte-sized delta still emits one.
     *
     * <p>The prologue and epilogue use it too, with {@code r = 31} (SP in ADD/SUB immediate): a frame over 4095
     * bytes was masked the same way, so {@code sub sp} reserved less than the method then wrote, over its
     * caller's frame (WideFrameProbe on main: a fault loop with SP at {@code 0xfffffffe0dc6acb0}).
     */
    private static void addConst(CodeBuffer cb, int r, int delta)
    {
        int mag = delta >= 0 ? delta : -delta;
        int lo = mag & 0xFFF;
        int hi = mag >>> 12;
        if (hi != 0)
        {
            cb.emit(delta >= 0 ? A64Enc.addImmLsl12(r, r, hi) : A64Enc.subImmLsl12(r, r, hi));
        }
        if (lo != 0 || hi == 0)
        {
            cb.emit(delta >= 0 ? A64Enc.addImm(r, r, lo) : A64Enc.subImm(r, r, lo));
        }
    }

    /** The largest byte offset an unsigned-offset {@code LDR/STR Xt, [SP, #off]} reaches: 4095 words. */
    private static final int FRAME_REACH = 0xFFF * 8;

    /**
     * {@code LDR Xt, [SP, #off]} for any frame offset. Past {@link #FRAME_REACH} (a frame of more than about 4090
     * slots) the address is built in {@code rt} itself -- it is about to be overwritten -- as {@code SP + (off
     * & ~0xFFF)}, and the load takes the remainder. Before this the offset overflowed the 12-bit field into the
     * register and opcode bits and encoded a different instruction (WideFrameProbe).
     */
    private static void frameLoad(CodeBuffer cb, int rt, int off)
    {
        if (off <= FRAME_REACH)
        {
            cb.emit(A64Enc.ldrx(rt, 31, off));
            return;
        }
        cb.emit(A64Enc.addImmLsl12(rt, 31, off >>> 12));
        cb.emit(A64Enc.ldrx(rt, rt, off & 0xFFF));
    }
    /**
     * {@code STR Xt, [SP, #off]} for any frame offset. Past {@link #FRAME_REACH} the address goes in x17, or in
     * x16 when x17 is the value: the IP0/IP1 scratch pair, which no local or operand lives in.
     */
    private static void frameStore(CodeBuffer cb, int rt, int off)
    {
        if (off <= FRAME_REACH)
        {
            cb.emit(A64Enc.strx(rt, 31, off));
            return;
        }
        int t = rt == 17 ? 16 : 17;
        cb.emit(A64Enc.addImmLsl12(t, 31, off >>> 12));
        cb.emit(A64Enc.strx(rt, t, off & 0xFFF));
    }
    /** {@code rd = SP + off} for any frame offset. */
    private static void frameAddr(CodeBuffer cb, int rd, int off)
    {
        if (off <= 0xFFF)
        {
            cb.emit(A64Enc.addImm(rd, 31, off));
            return;
        }
        cb.emit(A64Enc.addImmLsl12(rd, 31, off >>> 12));
        if ((off & 0xFFF) != 0)
        {
            cb.emit(A64Enc.addImm(rd, rd, off & 0xFFF));
        }
    }

    /**
     * Mask an INT shift COUNT to 5 bits, which is what the JVM specifies ({@code s & 0x1f}) and what the
     * 64-bit shift instructions do NOT do -- they use 6, so {@code x << 32} shifted the value clean out and
     * answered 0 where Java answers {@code x}. Invisible for the ordinary constant shift, and precisely wrong
     * for the rotate idiom {@code (x << n) | (x >>> (32 - n))} at {@code n == 0}, which is how hashing code is
     * written; {@code Integer.rotateLeft(x, 32)} returned 0 rather than {@code x}.
     *
     * <p>The LONG forms pass {@code isInt = false} and emit nothing: {@code s & 0x3f} is exactly the 6 bits
     * the instruction already uses.
     */
    private void maskShiftCount(CodeBuffer cb, boolean isInt)
    {
        if (isInt)
        {
            int r = opSlot(sp - 1);                      // the count is on top; the value is below it
            cb.emit(A64Enc.andLowBits(r, r, 5));
        }
    }

    /**
     * Re-establish the "an int lives sign-extended in its 64-bit register" invariant after an int operation
     * that can overflow 32 bits ({@code iadd}/{@code isub}/{@code imul}/{@code ishl}/{@code ineg}, and
     * {@code iushr}, whose zero-extended result may have bit 31 set).
     *
     * <p>Also after {@code idiv} and after {@code f2i}/{@code d2i}, which break the invariant in two
     * different ways and were both missing it:
     * <ul>
     * <li>{@code idiv} overflows in EXACTLY ONE case -- {@code INT_MIN / -1}, which JVMS 6.5 says wraps back
     *     to {@code INT_MIN} rather than throwing. A 64-bit SDIV answers {@code +2147483648} instead.</li>
     * <li>{@code f2i}/{@code d2i} lower to {@code FCVTZS} with a W destination, and an AArch64 W-form write
     *     ZERO-extends bits 63:32 -- so {@code (int) -1.5f} arrived as {@code 0x0000_0000_FFFF_FFFF}.
     *     Consumers that sign-extend first ({@code branchCmp}, {@code i2l}, {@code iadd}) repaired it by
     *     accident, which is why this stayed invisible; {@code idiv}, {@code irem} and {@code ishr} read the
     *     whole register and answered from the unsigned value instead.</li>
     * </ul>
     *
     * <p>Without this the invariant silently held only for values that never overflowed. Everything that masks
     * -- {@code Integer.toString}, {@code &}, the 32-bit compares -- still looked right, so the breakage stayed
     * invisible until something read the whole register: {@code idiv}/{@code irem} are 64-bit SDIVs, so an
     * overflowed int arrived as a huge POSITIVE number instead of a negative one. {@code String.hashCode}
     * overflows by construction, which made {@code Math.floorMod(hash, n)} return a negative index and sent
     * {@code ImmutableCollections.MapN.probe} (under {@code Map.copyOf}) off the end of its table.
     *
     * <p>The long forms of the same opcodes pass {@code isInt = false} and emit nothing.
     *
     * <p>The companion problem -- an int shift COUNT masked to 6 bits rather than 5 -- is handled by
     * {@link #maskShiftCount}.
     */
    private void canonInt(CodeBuffer cb, boolean isInt)
    {
        if (isInt)
        {
            int r = opSlot(sp - 1);
            cb.emit(A64Enc.sxtw(r, r));
        }
    }

    /**
     * irem: {@code r = a - (a/b)*b}. AArch64 has no remainder op, so it's an SDIV
     * plus MSUB. {@code r} aliases {@code a}'s register (pop, pop, push), so stash the
     * original {@code a} in SCRATCH first — SDIV would otherwise clobber it before MSUB
     * reads it back.
     */
    private void irem(CodeBuffer cb)
    {
        int b = popReg();
        int a = popReg();
        int r = pushReg();                          // same register as a
        cb.emit(A64Enc.movReg(SCRATCH, a));         // SCRATCH = a (original dividend)
        cb.emit(A64Enc.sdivReg(r, SCRATCH, b));     // r = a / b
        cb.emit(A64Enc.msub(r, r, b, SCRATCH));     // r = a - (a/b)*b
    }

    /** {@code iushr}: an int logical shift-right. Ints live sign-extended in 64-bit regs (see l2i/i2l), so a
     *  64-bit lsrv would shift the sign bits in — zero-extend the low 32 bits (uxtw) before the shift. */
    private void iushr(CodeBuffer cb)
    {
        int b = popReg();
        int a = popReg();
        int r = pushReg();
        cb.emit(A64Enc.uxtw(r, a));
        cb.emit(A64Enc.lsrv(r, r, b));
    }

    private void binop(CodeBuffer cb, int kind)
    {
        int b = popReg();
        int a = popReg();
        int r = pushReg();
        cb.emit(kind == BIN_ADD ? A64Enc.addReg(r, a, b)
              : kind == BIN_SUB ? A64Enc.subReg(r, a, b)
              : kind == BIN_MUL ? A64Enc.mulReg(r, a, b)
              : kind == BIN_DIV ? A64Enc.sdivReg(r, a, b)
              : kind == BIN_AND ? A64Enc.andReg(r, a, b)
              : kind == BIN_OR ? A64Enc.orrReg(r, a, b)
              : kind == BIN_XOR ? A64Enc.eorReg(r, a, b)
              : kind == BIN_SHL ? A64Enc.lslv(r, a, b)
              : kind == BIN_ASR ? A64Enc.asrv(r, a, b)
              : A64Enc.lsrv(r, a, b));                                // BIN_LSR
    }

    private void dup(CodeBuffer cb)
    {
        int top = opSlot(sp - 1);              // resident before the push (which may spill a displaced slot)
        cb.emit(A64Enc.movReg(pushReg(), top));
    }

    /**
     * dup_x1: {@code ..,v2,v1 -> ..,v1,v2,v1}. x16 holds v1 across the in-place register shift. Deep-safe: the
     * three slots (sp-2,sp-1,sp) map to distinct physical registers (their indices differ by &lt; OP_MAX), and
     * pushReg only spills a fourth (displaced) register -- so the shuffle registers are undisturbed. opSlot
     * materialises any hole first; for shallow methods it is exactly {@code OP_BASE + slot} (byte-identical).
     */
    private void dupX1(CodeBuffer cb)
    {
        int v1 = opSlot(sp - 1);
        int v2 = opSlot(sp - 2);
        int top = pushReg();
        cb.emit(A64Enc.movReg(16, v1));      // save v1 (the value being inserted below v2)
        cb.emit(A64Enc.movReg(top, 16));     // new top = v1
        cb.emit(A64Enc.movReg(v1, v2));      // shift v2 up
        cb.emit(A64Enc.movReg(v2, 16));      // insert v1 at the bottom
    }

    /**
     * {@code wide}: the same local-variable instruction with a TWO-byte local index (and, for {@code iinc},
     * a two-byte signed constant). javac emits it whenever an index or constant will not fit in a byte.
     *
     * <p>Every one of the 33 occurrences in JDK 26's java.base is {@code wide iinc} -- not one is a wide
     * load or store -- but all the forms are lowered here rather than just the one that happens to occur,
     * because the difference is only how the operand is read and a refusal is a method that will not compile.
     *
     * <p>{@code wide ret} is deliberately absent: {@code jsr}/{@code ret} are FORBIDDEN in a class file of
     * version 51 or above (JVMS 4.9.1), so it cannot appear in anything this VM loads.
     */
    private int wideOp(CodeBuffer cb, byte[] code, int pos)
    {
        int sub = code[pos + 1] & 0xFF;
        int slot = u2(code, pos + 2);
        if (sub == 0x84)                                     // wide iinc: u2 index, s2 constant
        {
            iinc(cb, slot, s2(code, pos + 4));
            return 6;
        }
        if (sub == 0x15 || sub == 0x16 || sub == 0x17 || sub == 0x18 || sub == 0x19)
        {
            load(cb, slot);                                  // iload/lload/fload/dload/aload
            return 4;
        }
        if (sub == 0x36 || sub == 0x37 || sub == 0x38 || sub == 0x39 || sub == 0x3A)
        {
            store(cb, slot);                                 // istore/lstore/fstore/dstore/astore
            return 4;
        }
        symbols.fail(Symbols.FAIL_OPCODE, 0xC400 | sub, pos);   // wide ret, or a malformed prefix
        return 0;
    }

    /**
     * Is operand slot {@code slot} a category-2 (long/double) value on entry to the bytecode being lowered?
     *
     * <p>{@code computeDepths} already builds a per-pc BITMASK of which operand slots are category-2 and
     * keeps it in {@code preMask} -- {@code wideTop} is just its top bit. The {@code dup*_x*} family needs
     * the slots BELOW the top to tell its JVMS forms apart, and reading them here costs no extra state.
     */
    private boolean slotWide(int slot)
    {
        return slot >= 0 && slot < 64 && preMask != null && ((preMask[curPos] >>> slot) & 1L) != 0L;
    }

    /**
     * dup_x2, both JVMS forms. joe-ng keeps a long/double in ONE slot, so the shape depends on whether the
     * value being stepped over is category-2:
     * <ul><li>form 1 (v2, v3 category-1): {@code ..,v3,v2,v1 -> ..,v1,v3,v2,v1}</li>
     * <li>form 2 (v2 category-2): {@code ..,v2,v1 -> ..,v1,v2,v1} -- exactly {@link #dupX1} here.</li></ul>
     * Form 2 used to take the three-slot path, which reads a slot that is not part of the group at all.
     */
    private void dupX2(CodeBuffer cb)
    {
        if (slotWide(sp - 2))                // form 2: one category-2 value below the top -> insert past ONE slot
        {
            dupX1(cb);
            return;
        }
        int v1 = opSlot(sp - 1);
        int v2 = opSlot(sp - 2);
        int v3 = opSlot(sp - 3);
        int top = pushReg();
        cb.emit(A64Enc.movReg(16, v1));
        cb.emit(A64Enc.movReg(top, 16));     // new top = v1
        cb.emit(A64Enc.movReg(v1, v2));      // shift v2 up
        cb.emit(A64Enc.movReg(v2, v3));      // shift v3 up
        cb.emit(A64Enc.movReg(v3, 16));      // insert v1 at the bottom
    }

    /**
     * dup2_x2, all four JVMS forms. The group duplicated is ONE slot when the top is category-2 and TWO
     * otherwise; it is inserted below ONE slot or TWO by the same test one level down. In joe-ng's one-slot
     * world that collapses to three shapes already implemented:
     * <ul><li>form 4 (v1, v2 both cat-2)      -&gt; {@link #dupX1}</li>
     * <li>form 2 (v1 cat-2; v2, v3 cat-1)     -&gt; the three-slot {@link #dupX2}</li>
     * <li>form 3 (v1, v2 cat-1; v3 cat-2)     -&gt; the three-slot {@link #dup2X1}</li>
     * <li>form 1 (all four cat-1)             -&gt; the four-slot shuffle below</li></ul>
     *
     * <p>javac emits this for compound assignment on a {@code long[]}/{@code double[]} element
     * ({@code a[i]++} is {@code dup2; laload; dup2_x2; lconst_1; ladd; lastore}), which is form 2 -- so an
     * ordinary Java statement did not compile at all before this.
     */
    private void dup2X2(CodeBuffer cb)
    {
        boolean topWide = wideTop[curPos];
        if (topWide)
        {
            if (slotWide(sp - 2)) { dupX1(cb); }    // form 4: one over one
            else { dupX2(cb); }                     // form 2: one over two
            return;
        }
        if (slotWide(sp - 3))
        {
            dup2X1(cb);                             // form 3: two over one
            return;
        }
        // form 1: two over two -- v4,v3,v2,v1 -> v2,v1,v4,v3,v2,v1
        int v1 = opSlot(sp - 1);
        int v2 = opSlot(sp - 2);
        int v3 = opSlot(sp - 3);
        int v4 = opSlot(sp - 4);
        cb.emit(A64Enc.movReg(16, v1));      // save v1
        cb.emit(A64Enc.movReg(17, v2));      // save v2
        int t1 = pushReg();
        int t2 = pushReg();
        cb.emit(A64Enc.movReg(t2, 16));      // new top = v1
        cb.emit(A64Enc.movReg(t1, 17));      // next = v2
        cb.emit(A64Enc.movReg(v1, v3));      // shift v3 up
        cb.emit(A64Enc.movReg(v2, v4));      // shift v4 up
        cb.emit(A64Enc.movReg(v3, 16));      // insert v1
        cb.emit(A64Enc.movReg(v4, 17));      // insert v2 at the bottom
    }

    /**
     * dup2, category-1 form: {@code ..., v2, v1 -> ..., v2, v1, v2, v1}. Every value
     * on joe-ng's stack occupies one register (longs included), so this duplicates the
     * top two slots — exactly what {@code arr[i] op= x} emits (dup the array ref+index
     * before the load). The category-2 form (dup2 of a single long/double) is not used
     * by the code we compile and is not handled.
     */
    private void dup2(CodeBuffer cb)
    {
        if (wideTop[curPos])          // category-2: the top is ONE long/double (1 slot) -> duplicate it, like dup
        {
            int top = opSlot(sp - 1);
            cb.emit(A64Enc.movReg(pushReg(), top));
            return;
        }
        int lo = opSlot(sp - 2);      // category-1: two 1-slot values -> duplicate both
        int hi = opSlot(sp - 1);      // v1 (top)
        cb.emit(A64Enc.movReg(pushReg(), lo));
        cb.emit(A64Enc.movReg(pushReg(), hi));
    }

    /**
     * dup2_x1, category-1 form: {@code ..., v3, v2, v1 -> ..., v2, v1, v3, v2, v1} (insert the top pair below
     * v3). Category-2 form (the top is one long/double over a category-1 value) is {@code ..., v2, v1 -> ...,
     * v1, v2, v1} -- exactly {@link #dupX1} since joe-ng keeps a long/double in one slot. x16/x17 hold the two
     * saved values across the shift; the five slots (sp-3..sp+1) span &lt; OP_MAX registers, so deep-safe like
     * {@link #dupX2}.
     */
    private void dup2X1(CodeBuffer cb)
    {
        if (wideTop[curPos])          // category-2: one wide value inserted below one -> dup_x1
        {
            dupX1(cb);
            return;
        }
        int v1 = opSlot(sp - 1);
        int v2 = opSlot(sp - 2);
        int v3 = opSlot(sp - 3);
        cb.emit(A64Enc.movReg(16, v1));      // save v1
        cb.emit(A64Enc.movReg(17, v2));      // save v2
        int t1 = pushReg();
        int t2 = pushReg();
        cb.emit(A64Enc.movReg(t2, 16));      // new top = v1
        cb.emit(A64Enc.movReg(t1, 17));      // next = v2
        cb.emit(A64Enc.movReg(v1, v3));      // shift v3 up (into the old v1 slot)
        cb.emit(A64Enc.movReg(v2, 16));      // insert v1
        cb.emit(A64Enc.movReg(v3, 17));      // insert v2 at the bottom
    }

    /** swap: {@code ..., v2, v1 -> ..., v1, v2}. Both are category-1 (the JVM forbids swap of category-2). */
    private void swap(CodeBuffer cb)
    {
        int v1 = opSlot(sp - 1);
        int v2 = opSlot(sp - 2);
        cb.emit(A64Enc.movReg(16, v1));
        cb.emit(A64Enc.movReg(v1, v2));
        cb.emit(A64Enc.movReg(v2, 16));
    }

    /** lcmp: push -1/0/1 for a&lt;b / a==b / a&gt;b (usually consumed by a following if). */
    private void lcmp(CodeBuffer cb)
    {
        int b = popReg();
        int a = popReg();
        int r = pushReg();
        cb.emit(A64Enc.cmpReg(a, b));
        cb.emit(A64Enc.cset(r, A64Enc.GT));            // a>b -> 1, else 0
        cb.emit(A64Enc.csinv(r, r, A64Enc.XZR, A64Enc.GE)); // a<b -> -1, else keep
    }

    // ----- floating point helpers (bits live in GP regs; v0/v1 are scratch FP regs) -----

    /** Float/double binary op {@code kind} (0 add,1 sub,2 mul,3 div): move to v0/v1, compute, move back. */
    private void fbinop(CodeBuffer cb, int kind, boolean dbl)
    {
        int b = popReg();
        int a = popReg();
        int r = pushReg();                              // r == a's register
        if (dbl)
        {
            cb.emit(A64Enc.fmovXtoD(0, a));
            cb.emit(A64Enc.fmovXtoD(1, b));
            cb.emit(kind == 0 ? A64Enc.faddd(0, 0, 1) : kind == 1 ? A64Enc.fsubd(0, 0, 1)
                  : kind == 2 ? A64Enc.fmuld(0, 0, 1) : A64Enc.fdivd(0, 0, 1));
            cb.emit(A64Enc.fmovDtoX(r, 0));
        }
        else
        {
            cb.emit(A64Enc.fmovWtoS(0, a));
            cb.emit(A64Enc.fmovWtoS(1, b));
            cb.emit(kind == 0 ? A64Enc.fadds(0, 0, 1) : kind == 1 ? A64Enc.fsubs(0, 0, 1)
                  : kind == 2 ? A64Enc.fmuls(0, 0, 1) : A64Enc.fdivs(0, 0, 1));
            cb.emit(A64Enc.fmovStoW(r, 0));
        }
    }

    /**
     * {@code frem}/{@code drem}: Java's {@code %} on floating point, which JLS 15.17.3 defines as C
     * {@code fmod} -- the TRUNCATED remainder, computed EXACTLY, not the rounded {@code IEEEremainder}.
     * AArch64 has no remainder instruction and the obvious identity {@code a - trunc(a/b)*b} is not exact
     * once the quotient is large, so this calls {@link vm.VM#drem}, which does the shift-and-subtract.
     *
     * <p>The float form widens both operands to double, takes the remainder there, and narrows back. That is
     * exact rather than convenient: the true remainder of two floats is itself a float (it is reached by
     * subtractions of float-representable values and is smaller than the divisor), every float is exactly a
     * double, and narrowing an exactly-representable float value rounds nothing.
     */
    private void frem(CodeBuffer cb, boolean isFloat)
    {
        if (isFloat)
        {
            int b = opSlot(sp - 1);
            int a = opSlot(sp - 2);
            cb.emit(A64Enc.fmovWtoS(0, a));
            cb.emit(A64Enc.fcvtDS(0, 0));
            cb.emit(A64Enc.fmovDtoX(a, 0));
            cb.emit(A64Enc.fmovWtoS(0, b));
            cb.emit(A64Enc.fcvtDS(0, 0));
            cb.emit(A64Enc.fmovDtoX(b, 0));
        }
        emitCall(cb, 2, true, false, SYM_HELPER, Symbols.DREM);
        if (isFloat)
        {
            int r = opSlot(sp - 1);
            cb.emit(A64Enc.fmovXtoD(0, r));
            cb.emit(A64Enc.fcvtSD(0, 0));
            cb.emit(A64Enc.fmovStoW(r, 0));
        }
    }

    /** fneg/dneg on the top-of-stack float/double bits. */
    private void fneg(CodeBuffer cb, boolean dbl)
    {
        int r = opSlot(sp - 1);
        if (dbl)
        {
            cb.emit(A64Enc.fmovXtoD(0, r));
            cb.emit(A64Enc.fnegd(0, 0));
            cb.emit(A64Enc.fmovDtoX(r, 0));
        }
        else
        {
            cb.emit(A64Enc.fmovWtoS(0, r));
            cb.emit(A64Enc.fnegs(0, 0));
            cb.emit(A64Enc.fmovStoW(r, 0));
        }
    }

    /** fcmpl/fcmpg/dcmpl/dcmpg -> -1/0/1. {@code gExpr}: NaN -> +1 (g) vs -1 (l). */
    private void fcmp(CodeBuffer cb, boolean dbl, boolean gExpr)
    {
        int b = popReg();
        int a = popReg();
        int r = pushReg();
        if (dbl)
        {
            cb.emit(A64Enc.fmovXtoD(0, a));
            cb.emit(A64Enc.fmovXtoD(1, b));
            cb.emit(A64Enc.fcmpd(0, 1));
        }
        else
        {
            cb.emit(A64Enc.fmovWtoS(0, a));
            cb.emit(A64Enc.fmovWtoS(1, b));
            cb.emit(A64Enc.fcmps(0, 1));
        }
        if (gExpr)                                      // NaN is unordered -> HI (C set, Z clear) -> +1
        {
            cb.emit(A64Enc.cset(r, A64Enc.HI));
            cb.emit(A64Enc.csinv(r, r, A64Enc.XZR, A64Enc.PL));   // only true LT (N set) -> -1
        }
        else                                            // NaN -> -1 (same shape as lcmp)
        {
            cb.emit(A64Enc.cset(r, A64Enc.GT));
            cb.emit(A64Enc.csinv(r, r, A64Enc.XZR, A64Enc.GE));
        }
    }

    // ----- static fields: absolute address in the image statics area --------
    /**
     * JVMS 5.5: trigger the target class's initialization AT THIS ACTIVE USE, when the Symbols seam says one
     * is needed (metal JIT, and only where the target is not yet initialized).
     *
     * <p>Spilled around, because the guard is a CALL and the operand stack lives in caller-saved x9.. -- the
     * discipline {@code appendChar} already uses. The spill is emitted ONLY when the guard is, so a compiler
     * whose seam declines (the writer) produces byte-identical code and the self-hosting fixpoint holds.
     */
    private void initGuardAt(CodeBuffer cb, int cp, boolean isClass)
    {
        if (!(isClass ? symbols.needsInitGuardClass(cp) : symbols.needsInitGuard(cp)))
        {
            return;
        }
        spillLive(cb);
        if (isClass)
        {
            symbols.initGuardClass(cb, cp);
        }
        else
        {
            symbols.initGuard(cb, cp);
        }
        reloadLive(cb);
    }

    private void getstatic(CodeBuffer cb, int cpIndex)
    {
        initGuardAt(cb, cpIndex, false);
        int r = pushReg();
        symbols.staticField(cb, r, cpIndex);
        cb.emit(A64Enc.ldrx(r, r, 0));
        if (symbols.isVolatileField(cpIndex, true))
        {
            cb.emit(A64Enc.dmbIsh());                    // volatile LOAD: later accesses stay after it
        }
    }
    private void putstatic(CodeBuffer cb, int cpIndex)
    {
        initGuardAt(cb, cpIndex, false);               // BEFORE the pop: spillLive only covers the stack
        boolean ref = Symbols.WRITE_BARRIER && fieldIsRef(cpIndex);
        int cell = -1;
        if (ref)
        {
            cell = pushReg();                          // a register apart from v, x16 and x17 for the barrier
            popReg();
        }
        int v = popReg();
        symbols.staticField(cb, 16, cpIndex);
        boolean vol = symbols.isVolatileField(cpIndex, true);
        if (vol)
        {
            cb.emit(A64Enc.dmbIsh());                    // volatile STORE: earlier accesses complete first
        }
        cb.emit(A64Enc.strx(v, 16, 0));
        if (vol)
        {
            cb.emit(A64Enc.dmbIsh());                    // ... and a later volatile load cannot pass it
        }
        if (ref)
        {
            // S7-4d'': log the CELL in the slot log, so a minor collection forwards the statics written since the
            // last one instead of scanning every static in the image and every class's statics block.
            cb.emit(A64Enc.movReg(cell, 16));
            writeBarrier(cb, cell, v, Symbols.SLOT_BITMAP, SLOT_SUMMARY_BIAS);
        }
    }

    /** instanceof/checkcast: push the target class's Type address, call the VM helper. */
    /**
     * {@code checkcast}: on the metal JIT, test with {@code VM.castOk(objref, targetType)} and throw a real
     * {@link Symbols#NEW_CCE ClassCastException} INLINE when it fails, leaving the objref on the stack when it
     * holds. The predicate exists because a VM helper cannot throw for its caller -- it has its own frame, so
     * the handler search would begin one frame too deep; throwing here puts the casting method's pc/sp in
     * front of the unwinder, exactly as the null/bounds/aastore checks already do.
     *
     * <p>The image writer keeps the {@link Symbols#CHECK_CAST} helper ({@link #imageCheckCast}): its code is check-free
     * by design (see {@link Symbols#implicitChecks}), and adding a throw path would perturb the self-hosting fixpoint.
     */
    private void checkCast(CodeBuffer cb, int classIndex, int pos)
    {
        if (!symbols.typeChecks())
        {
            imageCheckCast(cb, classIndex);
            return;
        }
        int t = pushReg();
        symbols.type(cb, t, classIndex);                         // t = target Type addr
        popReg();                                                // the objref stays on the stack; t is scratch
        cb.emit(A64Enc.movReg(0, opSlot(sp - 1)));               // x0 = objref
        cb.emit(A64Enc.movReg(1, t));                            // x1 = target Type
        spillLive(cb);                                           // preserve the operand stack across the call
        // EXACT-TYPE FAST PATH: null, or an object whose own Type IS the target, holds without the call. That is
        // most casts in a hot loop -- a VarHandle accessor casts `(byte[]) ba` and its handle on every access,
        // and MEASURED (ShaSpeedProbe on QEMU, qprof) castOk/instanceOf/typeAssignable were ~27% of a
        // byte-array-view VarHandle get. Emitted AFTER the spill and joining BEFORE the reload, so both paths
        // leave the operand stack in the same state; only the helper call is skipped. A raw array (TIB word <=
        // MAX_RAW_ARRAY_TIB, no Type) and every other answer still go to castOk.
        // Since 2026-12-04 a SUBCLASS also holds inline, by instanceOf's superclass display test (displayTest); only a
        // hit is answered here, so every failure is still castOk's.
        int fNull = cb.emit(A64Enc.cbz(0, 0));                   // null casts to anything
        cb.emit(A64Enc.ldrx(16, 0, ObjectModel.TIB_OFFSET));     // x16 = TIB
        cb.emit(A64Enc.cmpImm(16, ObjectModel.MAX_RAW_ARRAY_TIB));
        int fRaw = cb.emit(A64Enc.bcond(A64Enc.LS, 0));          // a raw array: no Type to compare
        cb.emit(A64Enc.ldrx(16, 16, 0));                         // x16 = TIB -> Type
        cb.emit(A64Enc.cmpReg(16, 1));
        int fExact = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));        // the exact Type: holds
        // ... or a SUBCLASS by the superclass display (instanceOf's test). Only a hit is answered here; a shallower
        // object, a miss and every case the test cannot decide ask castOk, which also owns the failure.
        nSlow = 0;
        slowBranch(cb, A64Enc.cbz(1, 0));                        // unresolved target: castOk trusts the verifier
        int fShallow = displayTest(cb);
        int fSub = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));          // display[target.depth] == target: holds
        int fMiss = cb.emit(A64Enc.b(0));
        cb.set(fNull, A64Enc.cbz(0, cb.wordCount() - fNull));
        cb.set(fExact, A64Enc.bcond(A64Enc.EQ, cb.wordCount() - fExact));
        cb.set(fSub, A64Enc.bcond(A64Enc.EQ, cb.wordCount() - fSub));
        cb.emit(A64Enc.movz(0, 1, 0));                           // x0 = 1: holds
        int fDone = cb.emit(A64Enc.b(0));
        cb.set(fRaw, A64Enc.bcond(A64Enc.LS, cb.wordCount() - fRaw));
        cb.set(fShallow, A64Enc.bcond(A64Enc.LT, cb.wordCount() - fShallow));
        cb.set(fMiss, A64Enc.b(cb.wordCount() - fMiss));
        patchSlow(cb);
        symbols.callHelper(cb, Symbols.CAST_OK);                 // x0 = 1 (holds) / 0 (throw)
        cb.set(fDone, A64Enc.b(cb.wordCount() - fDone));
        reloadLive(cb);
        // The objref's register is resolved HERE, on the path both outcomes share: in a deep method opSlot can
        // emit a reload and mark the slot resident, and doing that inside the throw block would leave the
        // fall-through believing a register holds the objref when only the (skipped) throw path loaded it.
        int obj = opSlot(sp - 1);
        int skip = cb.emit(A64Enc.cbnz(0, 0));                   // holds -> skip the throw
        symbols.type(cb, 16, classIndex);                        // x16 = target Type again (the call clobbered t)
        throwImplicit(cb, pos, Symbols.NEW_CCE, obj, 16);        // ClassCastException(objref, target)
        cb.set(skip, A64Enc.cbnz(0, cb.wordCount() - skip));
    }

    /**
     * The image writer's {@code checkcast}: the metal path's inline hits -- null, the exact Type, a subclass by the
     * superclass display -- leave the objref as it is; everything else calls {@link Symbols#CHECK_CAST}, which returns
     * the objref (or halts) as before, so no throw path is added. MEASURED (Json on the Pi, board profiler,
     * 2026-12-06): image-baked {@code String.equals}' pattern {@code instanceof String s} is an instanceof AND a
     * checkcast, and with every checkcast a call, VM.checkCast/instanceOf/typeAssignable/isArrayType were ~23% of the
     * benchmark's core. Scratch x16, x17, x2, x3, between spillLive and reloadLive as the call would clobber them.
     */
    private void imageCheckCast(CodeBuffer cb, int classIndex)
    {
        int t = pushReg();
        symbols.type(cb, t, classIndex);                         // t = target Type addr
        popReg();
        cb.emit(A64Enc.movReg(0, opSlot(sp - 1)));               // x0 = objref: the result on every path
        cb.emit(A64Enc.movReg(1, t));                            // x1 = target Type
        spillLive(cb);
        nSlow = 0;
        int fNull = cb.emit(A64Enc.cbz(0, 0));                   // null casts to anything
        cb.emit(A64Enc.ldrx(16, 0, ObjectModel.TIB_OFFSET));     // x16 = TIB
        cb.emit(A64Enc.cmpImm(16, ObjectModel.MAX_RAW_ARRAY_TIB));
        slowBranch(cb, A64Enc.bcond(A64Enc.LS, 0));              // a raw array: no Type to compare
        cb.emit(A64Enc.ldrx(16, 16, 0));                         // x16 = TIB -> Type
        cb.emit(A64Enc.cmpReg(16, 1));
        int fExact = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));        // the exact Type: holds
        slowBranch(cb, A64Enc.cbz(1, 0));                        // unresolved target: VM.checkCast trusts the verifier
        int fShallow = displayTest(cb);
        int fSub = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));          // display[target.depth] == target: holds
        cb.set(fShallow, A64Enc.bcond(A64Enc.LT, cb.wordCount() - fShallow));
        patchSlow(cb);                                           // a miss, or anything the test cannot decide
        symbols.callHelper(cb, Symbols.CHECK_CAST);              // x0 = objref (it halts on a failure)
        cb.set(fNull, A64Enc.cbz(0, cb.wordCount() - fNull));
        cb.set(fExact, A64Enc.bcond(A64Enc.EQ, cb.wordCount() - fExact));
        cb.set(fSub, A64Enc.bcond(A64Enc.EQ, cb.wordCount() - fSub));
        reloadLive(cb);
        popReg();                                                // the objref
        int r = pushReg();
        cb.emit(A64Enc.movReg(r, 0));
    }

    /**
     * {@code instanceof}, answered inline where {@code VM.typeAssignable} would answer in one step: null is 0; an object
     * whose own Type IS the target is 1; otherwise, for a target and a non-array object that both carry a superclass
     * DISPLAY, the object is an instance iff its depth reaches the target's and {@code display[target.depth]} is the
     * target (typeAssignable's O(1) class test, the one HotSpot also inlines). Everything else -- a raw array, an
     * unresolved target (Type 0), an interface target (no display), an array object (covariance), a Type with no
     * display -- calls {@link Symbols#INSTANCE_OF} as before. MEASURED (AWFY Json, qprof on QEMU, 2026-12-04): every
     * instanceof was that call, and instanceOf/typeAssignable and the array tests inside it were ~15% of the
     * benchmark's non-idle time; {@code String.equals}' {@code instanceof String} alone was a hot caller.
     * Scratch: x16, x17, x2, x3 -- caller-saved, so between spillLive and reloadLive, as the call would clobber them.
     */
    private void instanceOf(CodeBuffer cb, int classIndex)
    {
        int t = pushReg();
        symbols.type(cb, t, classIndex);                         // t = target Type addr
        popReg();
        cb.emit(A64Enc.movReg(0, opSlot(sp - 1)));               // x0 = objref
        cb.emit(A64Enc.movReg(1, t));                            // x1 = target Type
        spillLive(cb);
        nSlow = 0;
        int fNull = cb.emit(A64Enc.cbz(0, 0));                   // null: x0 is already the answer, 0
        slowBranch(cb, A64Enc.cbz(1, 0));                        // unresolved target: no Type to read
        cb.emit(A64Enc.ldrx(16, 0, ObjectModel.TIB_OFFSET));     // x16 = TIB
        cb.emit(A64Enc.cmpImm(16, ObjectModel.MAX_RAW_ARRAY_TIB));
        slowBranch(cb, A64Enc.bcond(A64Enc.LS, 0));              // a raw array: no Type
        cb.emit(A64Enc.ldrx(16, 16, 0));                         // x16 = the object's Type
        cb.emit(A64Enc.cmpReg(16, 1));
        int fOne = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));          // exactly the target
        int fZero = displayTest(cb);
        cb.emit(A64Enc.cset(0, A64Enc.EQ));
        int fDone1 = cb.emit(A64Enc.b(0));
        cb.set(fZero, A64Enc.bcond(A64Enc.LT, cb.wordCount() - fZero));
        cb.emit(A64Enc.movz(0, 0, 0));                           // shallower than the target: not an instance
        int fDone2 = cb.emit(A64Enc.b(0));
        cb.set(fOne, A64Enc.bcond(A64Enc.EQ, cb.wordCount() - fOne));
        cb.emit(A64Enc.movz(0, 1, 0));
        int fDone3 = cb.emit(A64Enc.b(0));
        patchSlow(cb);
        symbols.callHelper(cb, Symbols.INSTANCE_OF);            // x0 = 0/1
        cb.set(fNull, A64Enc.cbz(0, cb.wordCount() - fNull));
        cb.set(fDone1, A64Enc.b(cb.wordCount() - fDone1));
        cb.set(fDone2, A64Enc.b(cb.wordCount() - fDone2));
        cb.set(fDone3, A64Enc.b(cb.wordCount() - fDone3));
        reloadLive(cb);
        popReg();                                                // the objref
        int r = pushReg();
        cb.emit(A64Enc.movReg(r, 0));
    }

    /**
     * With x16 = the object's (typed) Type and x1 = the (non-zero) target Type, VM.typeAssignable's superclass display
     * test, ending in {@code cmp x2, x1} (EQ: an instance). What it cannot decide -- a target with no display (an
     * interface), an object Type with none, an ARRAY object (covariance) -- is a {@link #slowBranch}; the returned word
     * is a {@code b.lt} with offset 0, taken when the object is shallower than the target, for the caller to point.
     * Scratch x17, x2, x3.
     */
    private int displayTest(CodeBuffer cb)
    {
        return displayTest(cb, 1);
    }

    /** {@link #displayTest(CodeBuffer)} with the target Type in {@code t} (not x2, x3, x16 or x17). */
    private int displayTest(CodeBuffer cb, int t)
    {
        cb.emit(A64Enc.ldrx(17, t, ObjectModel.TYPE_DISPLAY_OFFSET));
        slowBranch(cb, A64Enc.cbz(17, 0));                       // target has no display: an interface
        cb.emit(A64Enc.ldrx(2, 16, ObjectModel.TYPE_DISPLAY_OFFSET));
        slowBranch(cb, A64Enc.cbz(2, 0));                        // the object's Type has none
        cb.emit(A64Enc.ldrx(3, 16, ObjectModel.TYPE_INSTANCE_SIZE_OFFSET));
        cb.emit(A64Enc.lslImm(3, 3, 32));
        cb.emit(A64Enc.lsrImm(3, 3, 48));                        // x3 = the tag bits (31..16)
        cb.emit(A64Enc.movz(17, (int) (ObjectModel.ARRAY_TYPE_TAG >>> 16), 0));
        cb.emit(A64Enc.cmpReg(3, 17));
        slowBranch(cb, A64Enc.bcond(A64Enc.EQ, 0));              // an array object: covariance, the helper's rules
        cb.emit(A64Enc.ldrx(17, t, ObjectModel.TYPE_DEPTH_OFFSET));
        cb.emit(A64Enc.ldrx(3, 16, ObjectModel.TYPE_DEPTH_OFFSET));
        cb.emit(A64Enc.cmpReg(3, 17));
        int lt = cb.emit(A64Enc.bcond(A64Enc.LT, 0));            // shallower than the target
        cb.emit(A64Enc.addRegLsl(2, 2, 17, 3));
        cb.emit(A64Enc.ldrx(2, 2, 0));                           // x2 = display[target.depth]
        cb.emit(A64Enc.cmpReg(2, t));
        return lt;
    }

    /** The branches of an inline type test to its helper call (nSlow of them), and each one's offset-0 encoding. */
    private final int[] slowAt = new int[8];
    private final int[] slowWord = new int[8];
    private int nSlow;

    private void slowBranch(CodeBuffer cb, int word)
    {
        slowWord[nSlow] = word;
        slowAt[nSlow] = cb.emit(word);
        nSlow += 1;
    }

    /** Point every {@link #slowBranch} here: cbz and b.cond both keep imm19 in bits 23..5. */
    private void patchSlow(CodeBuffer cb)
    {
        for (int i = 0; i < nSlow; i++)
        {
            int off = cb.wordCount() - slowAt[i];
            cb.set(slowAt[i], slowWord[i] | ((off & 0x7FFFF) << 5));
        }
        nSlow = 0;
    }

    // ----- object fields (8-byte slots; see objectmodel.ObjectModel) --------
    private void getfield(CodeBuffer cb, int cpIndex, int pos)
    {
        int off = symbols.fieldOffset(cpIndex);
        int obj = popReg();
        nullCheck(cb, obj, pos);                                 // this.f on null -> NPE
        int r = pushReg();
        cb.emit(A64Enc.ldrx(r, obj, off));
        if (symbols.isVolatileField(cpIndex, false))
        {
            // JSR-133 on ARMv8 (the JMM cookbook mapping): a volatile load is followed by a barrier, so no
            // later access is satisfied before it. Without it the four cores reorder freely: a lock released
            // by a volatile store (stock AtomicBoolean.set) could publish before the writes it guards.
            cb.emit(A64Enc.dmbIsh());
        }
    }

    private void putfield(CodeBuffer cb, int cpIndex, int pos)
    {
        if (symbols.isWatchedField(cpIndex))
        {
            // DEBUG (off unless Loader.FIELD_STORE_WATCH): print the value being STORED, at the store itself.
            // Watching the READ of a field says only what it ended up holding; watching the WRITES says which
            // assignment put it there, which is the question once the read is known correct.
            //
            // Read in place rather than dup'd, for the reason the argument watch had to be corrected:
            // `computeDepths` is a BYTECODE pre-pass and cannot see an operand the LOWERING pushes, so a dup
            // here raises the true peak one above what the frame was sized for -- and a method whose real
            // peak is exactly OP_MAX then overflows the register window. Metal only.
            cb.emit(A64Enc.movReg(0, opSlot(sp - 1)));           // x0 = the value about to be stored
            cb.emit(A64Enc.movz(1, cpIndex & 0xFFFF, 0));        // x1 = the SITE, matched to its ARMED line
            spillLive(cb);
            symbols.callHelper(cb, Symbols.WATCH_RET);
            reloadLive(cb);
        }
        int off = symbols.fieldOffset(cpIndex);
        int val = popReg();
        int obj = popReg();
        nullCheck(cb, obj, pos);                                 // this.f = v on null -> NPE
        boolean vol = symbols.isVolatileField(cpIndex, false);
        if (vol)
        {
            cb.emit(A64Enc.dmbIsh());                            // volatile STORE: release -- earlier accesses first
        }
        cb.emit(A64Enc.strx(val, obj, off));
        if (vol)
        {
            cb.emit(A64Enc.dmbIsh());                            // ... and store-load: a later volatile load waits
        }
        if (fieldIsRef(cpIndex))
        {
            writeBarrier(cb, obj, val);
        }
    }

    /**
     * The write barrier (frames/GC arc S7-2), after a reference store into the object at {@code obj}: log the object
     * -- set its bit in the log bitmap ({@link Symbols#LOG_BITMAP}) -- unless the value cannot need it. Inline, no
     * call, so nothing is spilled:
     * <pre>
     *   cbz  v, done                      a null store
     *   lsr  x16, v, #21 ; cmp x16, #NURSERY_BASE>>21 ; b.lo done      an image or mature value: not young
     *   lsr  x16, o, #21 ; cmp x16, #SPAN>>21 ; b.hs done      no bit (never an object today)
     *   movz x17, #LOG_BITMAP>>16, lsl #16
     *   lsr  x16, o, #9 ; add x17, x17, x16, lsl #3 ; ldr x16, [x17]      the bitmap word
     *   lsr  v, o, #3 ; lsrv o, x16, v ; tbnz o, #0, done                  already logged
     *   movz o, #1 ; lslv o, o, v ; orr x16, x16, o ; str x16, [x17]       log it
     *   lsr x16, x17, #9 ; movz o, #(LOG_SUMMARY - LOG_BITMAP/512)>>16, lsl #16
     *   strb wzr, [x16, o]                                                 and its summary byte (S7-4d): 0 = dirty
     * </pre>
     * For an {@code aastore}, {@code o} is the ELEMENT's address and the bitmap is the slot log (S7-4d'): same words,
     * another {@code movz} constant.
     * {@code obj} and {@code val} were popped and the store is done, so both are scratch here, as are x16/x17. A
     * non-atomic read-modify-write: a racing core can only lose a bit (that object is logged again on its next
     * store), never set one; the collector clears bits only stop-the-world.
     */
    private void writeBarrier(CodeBuffer cb, int obj, int val)
    {
        writeBarrier(cb, obj, val, Symbols.LOG_BITMAP, SUMMARY_BIAS);
    }

    /** The barrier into {@code bitmap} (the log bitmap, or the slot log with {@code obj} = the element's address). */
    private void writeBarrier(CodeBuffer cb, int obj, int val, long bitmap, long summaryBias)
    {
        emitWriteBarrier(cb, obj, val, bitmap == Symbols.SLOT_BITMAP);
    }

    /**
     * The write barrier's code, shared with the optimizing tier's back end ({@code compiler.opt.A64Emit}) so the two
     * tiers can never log differently: into the log bitmap ({@code slotLog} false; {@code obj} = the object), or
     * into the slot log ({@code obj} = the stored slot's address). Overwrites {@code obj}, {@code val}, x16, x17 and
     * the flags.
     */
    /**
     * {@code Magic.copyWords(dst, src, bytes)}, {@code bytes % 8 == 0}: an ldp/stp loop through x16/x17, then the odd
     * word. CONSUMES its three registers (advanced and counted down). Shared with the opt tier's COPYW (A64Emit).
     */
    public static void emitCopyWords(CodeBuffer cb, int dst, int src, int n)
    {
        cb.emit(A64Enc.subsImm(n, n, 16));
        int toTail = cb.emit(A64Enc.bcond(A64Enc.LT, 0));
        int loop = cb.emit(A64Enc.ldpPostX(16, 17, src, 16));
        cb.emit(A64Enc.stpPostX(16, 17, dst, 16));
        cb.emit(A64Enc.subsImm(n, n, 16));
        cb.emit(A64Enc.bcond(A64Enc.GE, loop - cb.wordCount()));
        cb.set(toTail, A64Enc.bcond(A64Enc.LT, cb.wordCount() - toTail));
        // n is now -16 (none left) or -8 (one word left): bit 3 tells them apart.
        int skip = cb.emit(A64Enc.tbz(n, 3, 0));
        cb.emit(A64Enc.ldrx(16, src, 0));
        cb.emit(A64Enc.strx(16, dst, 0));
        cb.set(skip, A64Enc.tbz(n, 3, cb.wordCount() - skip));
    }

    public static void emitWriteBarrier(CodeBuffer cb, int obj, int val, boolean slotLog)
    {
        long bitmap = slotLog ? Symbols.SLOT_BITMAP : Symbols.LOG_BITMAP;
        long summaryBias = slotLog ? SLOT_SUMMARY_BIAS : SUMMARY_BIAS;
        if (!Symbols.WRITE_BARRIER)
        {
            return;
        }
        // Only an old->young edge is logged: a value below the nurseries -- the image or the mature heap -- skips
        // the barrier, as does a holder that is young itself. MEASURED why (Pi, AWFY Havlak, 2026-12-10): the
        // remembered set scanned 1.36 M logged objects per run, 2.87 s, when the test was "value in the image".
        int s1 = cb.emit(A64Enc.cbz(val, 0));
        cb.emit(A64Enc.lsrImm(SCRATCH, val, 21));
        cb.emit(A64Enc.cmpImm(SCRATCH, (int) (Symbols.NURSERY_BASE >> 21)));
        int s2 = cb.emit(A64Enc.bcond(COND_LO, 0));
        cb.emit(A64Enc.lsrImm(SCRATCH, obj, 21));
        cb.emit(A64Enc.cmpImm(SCRATCH, (int) (Symbols.LOG_SPAN >> 21)));
        int s3 = cb.emit(A64Enc.bcond(COND_HS, 0));
        cb.emit(A64Enc.movz(17, (int) (bitmap >> 16), 1));
        cb.emit(A64Enc.lsrImm(SCRATCH, obj, 9));
        cb.emit(A64Enc.addRegLsl(17, 17, SCRATCH, 3));
        cb.emit(A64Enc.lsrImm(val, obj, 3));
        cb.emit(A64Enc.movz(obj, 1, 0));
        cb.emit(A64Enc.lslv(obj, obj, val));                  // obj = this word's bit (lslv takes val mod 64)
        // The OR is ATOMIC (S7-4d'''): a bitmap word covers 512 bytes, and two cores storing into neighbouring
        // objects -- two threads' arrays promoted side by side -- raced a plain load/orr/store and one lost its bit:
        // an unlogged old->young slot (ArenaChurnProbe under a 64 KB VERIFY nursery). Unconditional, so a bit
        // already set costs an exclusive pair rather than a test, and no bail path leaves the monitor armed.
        int retry = cb.emit(A64Enc.ldxr(SCRATCH, 17));
        cb.emit(A64Enc.orrReg(SCRATCH, SCRATCH, obj));
        cb.emit(A64Enc.stxr(val, SCRATCH, 17));
        cb.emit(A64Enc.cbnz(val, retry - cb.wordCount()));
        // THREE words, not five: x17 is the bitmap word's address, LOG_BITMAP + (o >> 9) * 8, so x17 >> 9 is
        // LOG_BITMAP/512 + (o >> 15) -- the summary index plus a constant the movz supplies -- and the store is of
        // the ZERO register, so 0 means dirty. Five words grew every barrier's code enough to cost the Pi one more
        // full collection per FrameBench run (the compiler's buffers scale with the code); a NOP-padded build with
        // no summary at all reproduced it, which is how the size, not the summary, was named.
        cb.emit(A64Enc.lsrImm(SCRATCH, 17, 9));
        cb.emit(A64Enc.movz(obj, (int) (summaryBias >> 16), 1));
        cb.emit(A64Enc.strbReg(31, SCRATCH, obj));
        int done = cb.wordCount();
        cb.set(s1, A64Enc.cbz(val, done - s1));
        cb.set(s2, A64Enc.bcond(COND_LO, done - s2));
        cb.set(s3, A64Enc.bcond(COND_HS, done - s3));
    }

    /** LOG_SUMMARY - LOG_BITMAP/512: one movz (a multiple of 64 KiB), checked where the class loads. */
    private static final long SUMMARY_BIAS = Symbols.LOG_SUMMARY - (Symbols.LOG_BITMAP >> 9);
    /** ... and LOG_SUMMARY - SLOT_BITMAP/512, for the aastore barrier into the slot log (S7-4d'). */
    private static final long SLOT_SUMMARY_BIAS = Symbols.LOG_SUMMARY - (Symbols.SLOT_BITMAP >> 9);
    static
    {
        if ((SUMMARY_BIAS & 0xFFFFL) != 0L || (SUMMARY_BIAS >> 32) != 0L)
        {
            throw new IllegalStateException("LOG_SUMMARY - LOG_BITMAP/512 must be a 64 KiB multiple below 4 GiB");
        }
        if ((SLOT_SUMMARY_BIAS & 0xFFFFL) != 0L || SLOT_SUMMARY_BIAS <= 0L || (SLOT_SUMMARY_BIAS >> 32) != 0L)
        {
            throw new IllegalStateException("LOG_SUMMARY - SLOT_BITMAP/512 must be a 64 KiB multiple below 4 GiB");
        }
        if ((Symbols.NURSERY_BASE & 0x1F_FFFFL) != 0L || (Symbols.NURSERY_BASE >> 21) > 0xFFFL)
        {
            throw new IllegalStateException("NURSERY_BASE must be a 2 MiB multiple whose >> 21 fits a cmp immediate");
        }
        if ((Symbols.SLOT_BITMAP & 0xFFFFL) != 0L || (Symbols.SLOT_BITMAP >> 32) != 0L)
        {
            throw new IllegalStateException("SLOT_BITMAP must be a 64 KiB multiple below 4 GiB (one movz)");
        }
    }
    private static final int COND_LO = 3;                  // unsigned lower (CC)
    private static final int COND_HS = 2;                  // unsigned higher or same (CS)

    // ----- allocation: new -> Heap.alloc(size), store TIB, push ref ---------
    /**
     * {@code new} is a call underneath ({@code Heap.alloc}), so it clobbers the
     * operand registers exactly like any other call — and is spilled around exactly
     * like one. It used to demand an empty operand stack instead, which made
     * ordinary expressions such as {@code f(new X())} or {@code a.b = new X()}
     * uncompilable; that single restriction blocked 14 of BaselineCompiler's own
     * methods from self-hosting (PLAN.md §M5.1).
     *
     * <p>The entry method is the exception: it is frameless (it sets up SP itself),
     * so there is no spill area to use and the old requirement still holds.
     */
    private void lowerNew(int classIndex, CodeBuffer cb)
    {
        initGuardAt(cb, classIndex, true);
        if (isEntry)
        {
            expectEmpty(Symbols.SITE_NEW);                                   // frameless: nowhere to spill
        }
        int size = symbols.objectSize(classIndex);
        if (size < 0)
        {
            // The class is not resolvable AT COMPILE TIME. Allocating with the current class's TIB is what the
            // loader used to do -- `new Missing()` returned an object of an unrelated type that passed the
            // wrong instanceof checks and dispatched into the wrong vtable, silently. Instead the site defers:
            // the helper runs only if the site is actually REACHED, and then either demand-loads the class and
            // allocates a correctly-typed object (a `new` the RTA closure could not see, e.g. inside a body
            // compiled on demand) or halts naming the class (a genuinely denylisted one on a cold branch --
            // a charset coder exception, an AssertionError, a jar verifier). Deferring rather than failing at
            // compile time is what keeps correct boots alive: most such sites are never taken.
            spillLive(cb);                                           // it demand-loads and allocates: clobbers x9..
            cb.emitAll(A64Enc.loadImm64(0, -size - 1));              // x0 = the site the loader recorded
            symbols.callHelper(cb, Symbols.NEW_UNRESOLVED);          // x0 = the object, or halts
            reloadLive(cb);
            cb.emit(A64Enc.movReg(pushReg(), 0));                    // push the reference
            return;
        }
        allocObject(cb, size);                                    // x0 = object base
        symbols.tib(cb, 1, classIndex);                           // x1 = &TIB
        cb.emit(A64Enc.strx(1, 0, ObjectModel.TIB_OFFSET));          // header.tib = &TIB
        cb.emit(A64Enc.movReg(pushReg(), 0));                        // push the reference
    }

    /**
     * x0 = a fresh young block of {@code size} bytes ({@code new}, a lambda): the nursery fast path
     * (vm/AllocStub) first, then -- on its miss, or where it does not apply -- the ordinary {@code Heap.alloc} call.
     *
     * <p>The stub touches only x0..x8, x16, x17, so the operands in x9..x15 stay put and the fast path needs no
     * spill; the miss arm spills, calls and reloads as before, so its call is mapped as before. Not for a circular
     * operand window (its registers' contents are compile-time state the miss arm would have to reconcile), nor for
     * Uninterruptible code: the collector allocates there while Heap.noCollect sends young requests to the mature
     * heap, a rule only Heap.alloc applies.
     */
    private void allocObject(CodeBuffer cb, int size)
    {
        int want = (size + 7) & -8;
        if (want < ObjectModel.HEADER_SIZE)
        {
            want = ObjectModel.HEADER_SIZE;
        }
        int fHave = -1;
        int noteMark = spillN;
        if (symbols.fastAlloc() && !deepStack && !uninterruptible() && want <= Symbols.ALLOC_FAST_MAX)
        {
            cb.emitAll(A64Enc.loadImm64(0, want));                   // x0 = the rounded size
            symbols.callHelper(cb, Symbols.ALLOC_FAST);              // x0 = the block, or 0
            fHave = cb.emit(A64Enc.cbnz(0, 0));
        }
        cb.emitAll(A64Enc.loadImm64(0, size));                       // x0 = size (Heap.alloc arg)
        spillLive(cb);                                               // Heap.alloc clobbers x9..
        symbols.callHelper(cb, Symbols.HEAP_ALLOC);                  // x0 = object base
        reloadLive(cb);
        if (fHave >= 0)
        {
            cb.set(fHave, A64Enc.cbnz(0, cb.wordCount() - fHave));
            restoreSpillNote(cb, noteMark);                          // calls after the block pair with the spill before it
        }
    }

    /**
     * The length on top of the operand stack is replaced by a fresh array of it ({@code newarray},
     * {@code anewarray}; the caller tags it): the nursery fast path ({@link Symbols#ALLOC_FAST_ARRAY}) first, as
     * {@link #allocObject} for objects, then -- on its miss, or where it does not apply -- the ordinary
     * {@code Heap.allocArray} call. On both arms the array ends in the length's own operand register.
     */
    private void allocArray(CodeBuffer cb, int elemSize)
    {
        int fDone = -1;
        int noteMark = spillN;
        if (symbols.fastAlloc() && !deepStack && !uninterruptible() && symbols.implicitChecks())
        {
            int lenReg = opSlot(sp - 1);                             // shallow: x(OP_BASE + sp - 1), no code
            cb.emit(A64Enc.movReg(0, lenReg));                       // x0 = the length (checked non-negative)
            cb.emit(A64Enc.movz(1, elemSize, 0));                    // x1 = the element size
            symbols.callHelper(cb, Symbols.ALLOC_FAST_ARRAY);        // x0 = the array, or 0
            int fSlow = cb.emit(A64Enc.cbz(0, 0));
            cb.emit(A64Enc.movReg(lenReg, 0));                       // the array replaces the length
            fDone = cb.emit(A64Enc.b(0));
            cb.set(fSlow, A64Enc.cbz(0, cb.wordCount() - fSlow));
        }
        loadConst(cb, elemSize);                                     // push elemSize
        emitCall(cb, 2, true, false, SYM_HELPER, Symbols.HEAP_ALLOC_ARRAY); // (length,elemSize)->ref, same register
        if (fDone >= 0)
        {
            cb.set(fDone, A64Enc.b(cb.wordCount() - fDone));
            restoreSpillNote(cb, noteMark);                          // calls after the block pair with the spill before it
        }
    }

    // ----- branches --------------------------------------------------------
    private void branchZero(CodeBuffer cb, byte[] code, int pos, boolean eq)
    {
        int v = popReg();
        int target = pos + s2(code, pos + 1);
        syncOut(cb);                                         // flush the remaining stack so the taken edge is canonical
        condBranch(cb, target, eq ? FIX_CBZ : FIX_CBNZ, v);
        recordDepth(target);
    }

    private void branchCmpZero(CodeBuffer cb, byte[] code, int pos, int cond)
    {
        int v = popReg();
        cb.emit(A64Enc.sxtw(v, v));                          // canonicalize: an overflowed int isn't sign-extended,
        cb.emit(A64Enc.cmpImm(v, 0));                        // and this is a 64-bit compare
        int target = pos + s2(code, pos + 1);
        syncOut(cb);
        condBranch(cb, target, FIX_BCOND, cond);
        recordDepth(target);
    }

    private void branchCmp(CodeBuffer cb, byte[] code, int pos, int cond)
    {
        int b = popReg();
        int a = popReg();
        cb.emit(A64Enc.sxtw(a, a));                          // canonicalize both (overflowed ints); harmless for
        cb.emit(A64Enc.sxtw(b, b));                          // canonical ints
        cb.emit(A64Enc.cmpReg(a, b));
        int target = pos + s2(code, pos + 1);
        syncOut(cb);
        condBranch(cb, target, FIX_BCOND, cond);
        recordDepth(target);
    }

    /**
     * {@code if_acmpeq}/{@code if_acmpne}: compare the WHOLE 64-bit register. This used to share
     * {@link #branchCmp}, whose SXTWs reduce both operands to their low 32 bits -- exact for heap references on a
     * 4 GB board, but an unboxed {@code Address == Address} compiles to this same bytecode, and two addresses
     * that differ only above bit 31 compared EQUAL. A reference is always a full 64-bit value (ifnull's CBZ has
     * always read it whole), so there is nothing to canonicalise.
     */
    private void branchCmpRef(CodeBuffer cb, byte[] code, int pos, int cond)
    {
        int b = popReg();
        int a = popReg();
        cb.emit(A64Enc.cmpReg(a, b));
        int target = pos + s2(code, pos + 1);
        syncOut(cb);
        condBranch(cb, target, FIX_BCOND, cond);
        recordDepth(target);
    }

    /**
     * {@code tableswitch}: pop the index, then a compare-branch chain over {@code low..high} (each case value
     * materialised in scratch x16, index canonicalised sign-extended), falling to {@code default}. The 0-3
     * padding bytes align {@code default} to a 4-byte boundary from the start of the code array.
     */
    private int tableswitch(CodeBuffer cb, byte[] code, int pos)
    {
        int p = pos + 1 + ((4 - ((pos + 1) & 3)) & 3);
        int def = s4(code, p);
        int low = s4(code, p + 4);
        int high = s4(code, p + 8);
        int idx = popReg();
        cb.emit(A64Enc.sxtw(idx, idx));
        syncOut(cb);                                        // all targets (and the default) see a canonical stack
        int k = 0;
        while (k <= high - low)
        {
            int target = pos + s4(code, p + 12 + k * 4);
            cb.emitAll(A64Enc.loadImm64(16, low + k));      // case value (sign-extended) in scratch x16
            cb.emit(A64Enc.cmpReg(idx, 16));
            condBranch(cb, target, FIX_BCOND, A64Enc.EQ);
            recordDepth(target);
            k += 1;
        }
        int wd = cb.emit(A64Enc.b(0));
        addFixup(wd, pos + def, FIX_B, 0);
        recordDepth(pos + def);
        return (p + 12 + (high - low + 1) * 4) - pos;
    }

    /** {@code lookupswitch}: pop the index, then a compare-branch chain over the sorted {match,offset} pairs. */
    private int lookupswitch(CodeBuffer cb, byte[] code, int pos)
    {
        int p = pos + 1 + ((4 - ((pos + 1) & 3)) & 3);
        int def = s4(code, p);
        int npairs = s4(code, p + 4);
        int idx = popReg();
        cb.emit(A64Enc.sxtw(idx, idx));
        syncOut(cb);                                        // all targets (and the default) see a canonical stack
        int k = 0;
        while (k < npairs)
        {
            int match = s4(code, p + 8 + k * 8);
            int target = pos + s4(code, p + 8 + k * 8 + 4);
            cb.emitAll(A64Enc.loadImm64(16, match));
            cb.emit(A64Enc.cmpReg(idx, 16));
            condBranch(cb, target, FIX_BCOND, A64Enc.EQ);
            recordDepth(target);
            k += 1;
        }
        int wd = cb.emit(A64Enc.b(0));
        addFixup(wd, pos + def, FIX_B, 0);
        recordDepth(pos + def);
        return (p + 8 + npairs * 8) - pos;
    }

    /** Signed big-endian 4-byte read (switch payloads). */
    public static int s4(byte[] b, int i)
    {
        return (b[i] << 24) | ((b[i + 1] & 0xFF) << 16) | ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
    }

    /** Record the operand-stack depth on the edge into branch target {@code bc}. */
    private void recordDepth(int bc)
    {
        if (bcDepth[bc] < 0)
        {
            bcDepth[bc] = sp;
        }
        else if (bcDepth[bc] != sp)
        {
            symbols.fail(Symbols.FAIL_STACK_DEPTH, bc, 0);
        }
    }

    // ----- calls / intrinsics ----------------------------------------------
    private void lowerInvokeStatic(int cpIndex, CodeBuffer cb, int pos)
    {
        // AN INTRINSIC IS NOT AN ACTIVE USE, AND GUARDING ONE IS ACTIVELY HARMFUL. `Magic.*` is a pseudo-class
        // of lowerings -- it has no <clinit>, is never registered and can never need initializing -- so a
        // guard here buys nothing. Worse, the guard is a CALL, and emitting it immediately before an
        // intrinsic leaves that intrinsic's operands live across it. jdk/internal/misc/Unsafe
        // .getLongUnaligned is `Magic.load64(Magic.addrOf(o) + offset)`, pure intrinsics, and it NPE'd there
        // -- the operand-clobbered-across-a-call family this file already records for Magic.call2.
        if (symbols.isIntrinsicCall(cpIndex))
        {
            intrinsicCp = cpIndex;
            lowerIntrinsic(symbols.intrinsicId(cpIndex), cb, pos);
            return;
        }
        // Math.multiplyHigh / unsignedMultiplyHigh: one instruction, no call and no init guard. MEASURED (Pi tick
        // sampler, HttpsDemo, 2026-11-07): Math.multiplyHigh was the top guest method inside the P-256 generator
        // table's <clinit> (1.13 s own time), a Java body of ~20 operations per call. Skipping the guard is not
        // a missed active use that matters: Math is initialized at launch, and its <clinit> touches nothing but
        // Math's own statics, which these two methods never read.
        int mh = symbols.mathIntrinsicId(cpIndex);
        // Math/StrictMath.sqrt(D)D: FSQRT is the IEEE correctly rounded root both are specified as, so it is
        // bit-identical to stock's FdLibm.Sqrt loop (~54 rounds of long arithmetic). Found reading AWFY NBody.
        // StrictMath has no <clinit>, and sqrt reads none of Math's statics, so no init guard is skipped that matters.
        if (mh == Intrinsics.FSQRT)
        {
            int r = opSlot(sp - 1);
            cb.emit(A64Enc.fmovXtoD(0, r));
            cb.emit(A64Enc.fsqrtd(0, 0));
            cb.emit(A64Enc.fmovDtoX(r, 0));
            return;
        }
        if (mh >= 0)
        {
            int y = popReg();
            int x = popReg();
            int r = pushReg();
            cb.emit(mh == Intrinsics.SMULH ? A64Enc.smulh(r, x, y) : A64Enc.umulh(r, x, y));
            return;
        }
        if (symbols.isGetCallerClass(cpIndex))
        {
            lowerGetCallerClass(cb);
            return;
        }
        if (symbols.isMhSigPoly(cpIndex))        // MethodHandle.linkTo*: not an active use of anything
        {
            lowerMhCall(cb, cpIndex, -1, false);
            return;
        }
        initGuardAt(cb, cpIndex, false);         // a REAL static call: JVMS 5.5 active use
        lowerCall(cpIndex, cb, false);
    }

    /**
     * {@code Reflection.getCallerClass()}: the class of the method that called THIS one. Stock's is a
     * VM intrinsic too (it walks frames, skipping reflection ones). Here the answer is already in this
     * method's frame: the prologue stores x30 at {@code [sp]} and SP does not move for the rest of the body
     * (outgoing overflow arguments live inside the frame for exactly that reason, see above), so
     * {@code [sp] - 4} is the call site in the caller, and CALLER_CLASS maps that pc to its method's class --
     * the same exact-containment lookup the field-updater overlays use. A reflective call through
     * Method.invoke answers the invoker, not the reflective caller; stock skips those frames, this does not.
     */
    private void lowerGetCallerClass(CodeBuffer cb)
    {
        int r = pushReg();
        cb.emit(A64Enc.ldrx(r, 31, 0));                     // this frame's saved LR: the return into our caller
        cb.emit(A64Enc.subImm(r, r, 4));                    // the call site itself
        emitCall(cb, 1, true, false, SYM_HELPER, Symbols.CALLER_CLASS);   // (pc) -> Class mirror, or null
    }

    /**
     * Guard the resolved dispatch target in x16 before {@code blr}-ing it: it must be non-null, 4-aligned, and
     * BELOW the top of the code arena ({@link Symbols#CODE_TOP_BYTE_MAX}). Anything else — most often a vtable
     * or itable slot that was never filled, or a slot index read past the end of a short TIB into adjacent
     * heap DATA — becomes an {@code ArrayIndexOutOfBoundsException} at this PC, reported with the call's own
     * source line, instead of a wild branch into memory that faults as an instruction abort or silently
     * reboots. Clobbers x17, which both callers have already freed.
     *
     * <p>Metal JIT only: trusted image code ({@code implicitChecks() == false}) stays check-free, like
     * {@code nullCheck}.
     */
    /**
     * Sanity-check the dispatch target in x16 before the {@code blr}. Two outcomes, because the two failures
     * mean different things:
     *
     * <p>A MISALIGNED or out-of-range word is not code at all -- a corrupt TIB, a stale slot -- and there is
     * nothing to do but throw.
     *
     * <p>A NULL slot means the target was simply never compiled, which is a resolvable state, not an error.
     * RTA runs at batch time, so a class instantiated only from a LAZILY compiled body was never seen to be
     * instantiated and its virtuals were never marked -- leaving vtable holes that only surface when someone
     * dispatches through one. (`java/util/regex/Pattern` reached exactly that way: `Pattern.compile` compiles
     * on demand, and the `new Pattern` inside it is invisible to the batch's reachability pass.) Rather than
     * mint stubs for every slot up front -- measured at 3-4x the code arena, nearly all of it never called --
     * the null slot is REPLACED with the resolve trampoline and the site's own {@code blr} calls that: the
     * trampoline preserves x0..x15, resolves against the RECEIVER's class, and tail-branches to the body.
     * A slot that is never dispatched through costs nothing.
     */
    private void dispatchTargetGuard(CodeBuffer cb, int pos, int methodCp)
    {
        if (!symbols.implicitChecks())
        {
            return;
        }
        int b0 = cb.emit(A64Enc.tbnz(16, 0, 0));        // misaligned (bit 0)
        int b1 = cb.emit(A64Enc.tbnz(16, 1, 0));        // misaligned (bit 1)
        cb.emit(A64Enc.lsrImm(17, 16, 24));             // x17 = the target's top byte
        cb.emit(A64Enc.cmpImm(17, Symbols.CODE_TOP_BYTE_MAX + 1));
        int b2 = cb.emit(A64Enc.bcond(A64Enc.HS, 0));   // at or above the code ceiling -> heap/large/unmapped
        int b3 = cb.emit(A64Enc.cbz(16, 0));            // null slot -> resolve it below, do not throw
        int ok = cb.emit(A64Enc.b(0));
        int nullAt = cb.wordCount();                    // the resolvable case: substitute the trampoline
        cb.set(b3, A64Enc.cbz(16, nullAt - b3));
        symbols.virtualSite(cb, methodCp);              // x17 = site index (name+descriptor of this call)
        symbols.helperInto(cb, 16, Symbols.VIRTUAL_RESOLVE);
        int back = cb.emit(A64Enc.b(0));
        int throwAt = cb.wordCount();                   // the unresolvable case: the word is not code
        cb.set(b0, A64Enc.tbnz(16, 0, throwAt - b0));
        cb.set(b1, A64Enc.tbnz(16, 1, throwAt - b1));
        cb.set(b2, A64Enc.bcond(A64Enc.HS, throwAt - b2));
        throwImplicit(cb, pos, Symbols.NEW_AIOOBE);
        cb.set(ok, A64Enc.b(cb.wordCount() - ok));
        cb.set(back, A64Enc.b(cb.wordCount() - back));
    }

    /** Virtual dispatch through the receiver's TIB vtable. Uses x16 (scratch) for the target. */
    private void lowerInvokeVirtual(int cpIndex, CodeBuffer cb, int pos)
    {
        if (symbols.isIntrinsicCall(cpIndex))
        {
            intrinsicCp = cpIndex;
            lowerIntrinsic(symbols.intrinsicId(cpIndex), cb, pos);  // an unboxed type's method: no null check, no call
            return;
        }
        if (symbols.isMhSigPoly(cpIndex))                       // MethodHandle.invokeExact/invoke/invokeBasic
        {
            lowerMhCall(cb, cpIndex, pos, true);
            return;
        }
        if (symbols.isGetClass(cpIndex))                        // Object.getClass(): intrinsic, not vtable dispatch
        {                                                       // (works uniformly on arrays, whose TIB has no vtable)
            nullCheck(cb, opSlot(sp - 1), pos);                 // the receiver is the sole operand on top
            emitCall(cb, 1, true, false, SYM_HELPER, Symbols.GET_CLASS);   // (obj) -> Class mirror
            return;
        }
        if (symbols.isArrayClone(cpIndex))                      // [T.clone(): intrinsic copy -- an array TIB has no
        {                                                       // vtable, so dispatch would BLR garbage
            nullCheck(cb, opSlot(sp - 1), pos);
            emitCall(cb, 1, true, false, SYM_HELPER, Symbols.ARRAY_CLONE);   // (array) -> shallow copy
            return;
        }
        if (symbols.isDesiredAssertionStatus(cpIndex))          // Class.desiredAssertionStatus(): assertions off -> false
        {                                                       // (drop the receiver, push 0; no mirror vtable needed)
            popReg();
            cb.emit(A64Enc.movReg(pushReg(), 31));              // result = XZR = 0 = false
            return;
        }
        int mop = symbols.monitorOp(cpIndex);                   // Object.wait/notify/notifyAll: lower to a VM helper
        if (mop != 0)                                           // directly (final methods; the vtable slot is a no-op)
        {
            if (mop == 1)                                       // wait()V -> objWait(recv, 0)
            {
                nullCheck(cb, opSlot(sp - 1), pos);
                cb.emit(A64Enc.movReg(pushReg(), 31));          // push ms = 0 (XZR) as the 2nd arg
                emitCall(cb, 2, false, false, SYM_HELPER, Symbols.MON_WAIT);
            }
            else if (mop == 2)                                  // wait(J)V -> objWait(recv, ms)
            {
                nullCheck(cb, opSlot(sp - 2), pos);             // receiver is below the ms operand
                emitCall(cb, 2, false, false, SYM_HELPER, Symbols.MON_WAIT);
            }
            else if (mop == 3)                                  // notify()V -> objNotify(recv)
            {
                nullCheck(cb, opSlot(sp - 1), pos);
                emitCall(cb, 1, false, false, SYM_HELPER, Symbols.MON_NOTIFY);
            }
            else                                                // notifyAll()V -> objNotifyAll(recv)
            {
                nullCheck(cb, opSlot(sp - 1), pos);
                emitCall(cb, 1, false, false, SYM_HELPER, Symbols.MON_NOTALL);
            }
            return;
        }
        if (symbols.defaultDispatch(cpIndex))
        {
            // The receiver class has no vtable slot for this method -- it inherits it as an interface
            // DEFAULT -- so dispatch through the itable instead. See Symbols.defaultDispatch.
            marshalReceiverAndArgs(cb, pos, paramCount(cpIndex) + 1);
            symbols.defaultIfaceType(cb, 16, cpIndex);
            itableDispatch(cb, pos, symbols.defaultIfaceSlot(cpIndex), cpIndex);
            return;
        }
        int slot = symbols.vtableSlot(cpIndex);
        if (slot < 0)
        {
            // The referenced class is not registered, so there is no slot to bake into the instruction. Put
            // the site index in x17 BEFORE emitCall -- arg marshalling writes x0..x15 and leaves x17 alone --
            // and let the trampoline resolve against the receiver it finds in x0 and tail-branch.
            symbols.virtualSite(cb, cpIndex);
            trampolineCall(cb, cpIndex, pos, true, Symbols.VIRTUAL_RESOLVE, symbols.hasVirtualSiteMemos());
            return;
        }
        int nargs = paramCount(cpIndex) + 1;    // receiver + params
        // DEBUG (off unless Loader.RECV_WATCH_ON). Wired here as well as into the interface path, which is
        // where it was born: armed on an `invokevirtual` it used to print NOTHING, which reads exactly like
        // a receiver that is always fine. An instrument that CANNOT FIRE looks exactly like a condition that
        // never happens -- this file's most-repeated lesson, paid again while chasing a Class.getName() that
        // answered 1. Before marshalling, for the reason watchReceiver's own doc gives.
        watchReceiver(cpIndex, cb);
        if (deepStack)
        {
            marshalArgsFromMemory(cb, nargs);   // receiver -> x0
            nullCheck(cb, 0, pos);              // dispatch on null -> NPE
        }
        else
        {
            int[] src = new int[nargs];
            for (int k = 0; k < nargs; k++)
            {
                src[k] = popReg();
            }
            nullCheck(cb, src[nargs - 1], pos);     // src[nargs-1] = the receiver (deepest); dispatch on null -> NPE
            for (int k = 0; k < nargs; k++)
            {
                cb.emit(A64Enc.movReg(nargs - 1 - k, src[k]));    // x0 = receiver
            }
            spillLive(cb);
        }
        emitReceiverProfile(cb, pos);                               // O4-4a: counted bodies only
        cb.emit(A64Enc.ldrx(16, 0, ObjectModel.TIB_OFFSET));       // x16 = receiver.tib
        cb.emit(A64Enc.ldrx(16, 16, ObjectModel.tibSlotOffset(ObjectModel.tibVMethodSlot(slot)))); // x16 = code
        // Null-vtable-slot guard (metal JIT only; the trusted image writer stays check-free like nullCheck): a 0
        // code word means the resolved global vtable slot has no method for THIS receiver's type -- e.g.
        // globalVtableSlot's name+desc fallback matched an unrelated class's slot (see Loader ~1864). Left as a
        // bare `blr 0` it wild-branches to 0x0 -> the boot trampoline -> a SILENT REBOOT that looks like a reset.
        // Trap it as an NPE at this PC (same shape as the itable-scan sentinel) so it's reported, not a reboot.
        dispatchTargetGuard(cb, pos, cpIndex);
        cb.emit(A64Enc.blr(16));
        reloadLive(cb);
        if (returnsValue(cpIndex))
        {
            cb.emit(A64Enc.movReg(pushReg(), 0));
            if (symbols.isWatchedCall(cpIndex))
            {
                // DEBUG (off unless Loader.CALL_WATCH_ON): print what THIS call returned, at the call site
                // itself. Reflection and same-package calls both marshal a return differently from a compiled
                // invokevirtual, so this is the only way to see the value the PROGRAM actually branched on.
                //
                // dup first -- the helper consumes its argument and the program still needs the value. Metal
                // only: WriterSymbols.isWatchedCall is always false, so baked code is byte-for-byte unchanged
                // and the self-hosting fixpoint holds.
                dup(cb);
                emitCall(cb, 1, false, false, SYM_HELPER, Symbols.WATCH_RET);
            }
        }
    }

    /**
     * Interface dispatch: move args to x0.., then inline-search the receiver's
     * itable directory (Type→dir of {interfaceType, itable}) for the target
     * interface's Type, index the itable by the method's slot, and {@code blr}.
     * Uses x16 (target/code), x17 (walker), x18 (temp) — args in x0..x15 untouched.
     */
    /**
     * DEBUG (off unless Loader.RECV_WATCH_ON): describe the RECEIVER this dispatch is about to use.
     *
     * <p>Read IN PLACE from the receiver's operand slot, never duped. `computeDepths` is a BYTECODE
     * pre-pass and cannot see a transient the lowering introduces, so a push here would raise the real peak
     * above the depth the frame was sized for -- the recorded trap that surfaced as
     * `JIT unsupported: reason=8 a=0x7` when the argument watch first pushed.
     *
     * <p>Called BEFORE marshalling rather than after: afterwards the receiver is in x0 with the arguments
     * behind it, and a helper call there would clobber the marshalled set. The receiver is the DEEPEST of
     * the {@code paramCount + 1} entries, so it sits at {@code sp - 1 - paramCount}.
     */
    private void watchReceiver(int cpIndex, CodeBuffer cb)
    {
        if (!symbols.isWatchedRecv(cpIndex))
        {
            return;
        }
        cb.emit(A64Enc.movReg(0, opSlot(sp - 1 - paramCount(cpIndex))));   // x0 = receiver, left on the stack
        cb.emit(A64Enc.movz(1, cpIndex & 0xFFFF, 0));                      // x1 = SITE, matched to its ARMED line
        spillLive(cb);
        symbols.callHelper(cb, Symbols.WATCH_RECV);
        reloadLive(cb);
    }

    private void lowerInvokeInterface(int cpIndex, CodeBuffer cb, int pos)
    {
        if (symbols.isObjectPublicMethod(cpIndex))
        {
            // JVMS 5.4.3.4: interface method resolution also searches java/lang/Object's public methods, and
            // javac emits `interfaceTyped.getClass()` (and toString/hashCode/equals/wait/notify) as an
            // invokeinterface whose owner is the INTERFACE. None of those has an itable slot, so the
            // directory walk would index a slot holding a REAL interface method and call it -- returning a
            // plausible, stable, completely wrong value rather than failing. They take the virtual path,
            // where they are intrinsics or sit in the prefix every vtable shares.
            lowerInvokeVirtual(cpIndex, cb, pos);
            return;
        }
        watchReceiver(cpIndex, cb);
        marshalReceiverAndArgs(cb, pos, paramCount(cpIndex) + 1);
        emitReceiverProfile(cb, pos);                                 // O4-4a: counted bodies only
        symbols.interfaceType(cb, 16, cpIndex);                       // x16 = &interfaceType
        itableDispatch(cb, pos, symbols.interfaceSlot(cpIndex), cpIndex);
    }

    /** Move the receiver to x0 and the arguments after it, null-checking the receiver. Shared by every
     *  dispatching call shape (vtable, itable, and an inherited interface default). */
    private void marshalReceiverAndArgs(CodeBuffer cb, int pos, int nargs)
    {
        if (deepStack)
        {
            marshalArgsFromMemory(cb, nargs);   // receiver -> x0
            nullCheck(cb, 0, pos);              // dispatch on null -> NPE
        }
        else
        {
            int[] src = new int[nargs];
            for (int k = 0; k < nargs; k++)
            {
                src[k] = popReg();
            }
            nullCheck(cb, src[nargs - 1], pos);     // receiver (deepest); dispatch on null -> NPE
            for (int k = 0; k < nargs; k++)
            {
                cb.emit(A64Enc.movReg(nargs - 1 - k, src[k]));    // x0 = receiver
            }
            spillLive(cb);
        }
    }

    /**
     * Dispatch through the receiver's itable, given the target interface's Type already in x16: walk the
     * itable directory for that Type, index the found table by {@code slot}, guard the target, call.
     *
     * <p>Used both by {@code invokeinterface} and by an {@code invokevirtual} naming a method the receiver
     * class inherits as an interface DEFAULT ({@link Symbols#defaultDispatch}) — the latter has no vtable
     * slot to dispatch through at all.
     */
    private void itableDispatch(CodeBuffer cb, int pos, int slot, int cpIndex)
    {
        cb.emit(A64Enc.ldrx(17, 0, ObjectModel.TIB_OFFSET));                           // x17 = receiver.tib
        cb.emit(A64Enc.ldrx(17, 17, ObjectModel.tibSlotOffset(ObjectModel.TIB_TYPE_SLOT))); // x17 = Type
        cb.emit(A64Enc.ldrx(17, 17, ObjectModel.TYPE_ITABLE_DIR_OFFSET));              // x17 = itable dir
        int search = cb.wordCount();
        // x18, NOT an argument register: x0..x15 all carry arguments here (x9 is the 9th), and this scan runs
        // after they are loaded. The scratch was x9, so every invokeinterface with nine or more arguments
        // passed the directory entry's interface Type as its 9th -- an ordinary class, a lambda and a proxy
        // alike (ProxyEdgeProbe's `nine via class`). x18 is written nowhere else on a call path.
        cb.emit(A64Enc.ldrx(18, 17, ObjectModel.ITABLE_ENTRY_IFACE_OFFSET));           // x18 = entry.interfaceType
        // Directory-sentinel guard (metal JIT only; the image writer's trusted code is check-free like nullCheck):
        // if the scan reaches the 0-terminator without a match, the receiver's itable dir lacks the target
        // interface. It must not dereference the sentinel's itable (blr 0) or walk PAST it into arbitrary heap
        // and blr a layout-dependent garbage word (the wild branch that reset/hung nondeterministically); it
        // takes the late-resolve path below instead, which is what makes an interface call work in a body
        // compiled after its batch.
        int miss = symbols.implicitChecks() ? cb.emit(A64Enc.cbz(18, 0)) : -1;
        cb.emit(A64Enc.cmpReg(18, 16));
        int beq = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));                                    // found?
        cb.emit(A64Enc.addImm(17, 17, ObjectModel.ITABLE_ENTRY_SIZE));                 // next entry
        cb.emit(A64Enc.b(search - cb.wordCount()));                                    // loop
        int back = -1;
        if (miss >= 0)
        {
            // RESOLVE LATE rather than throw. Reaching the 0-terminator means the receiver's directory has no
            // entry for this interface, and the ordinary reason is not a malformed program: RTA runs at batch
            // time, so an interface named only by a body compiled LAZILY (after its batch) is never pulled,
            // and the target interface Type baked into x16 is then 0 as well. `java/lang/String.split` is the
            // case in hand -- it compiles on demand and does `list.subList(0,n).toArray(result)`, an
            // invokeinterface on java/util/List, which appears nowhere in that image.
            //
            // This is the invokeinterface twin of the `newresolve`/`linkresolve` paths, and it needs no new
            // machinery: an interface call's target is whichever class NEAREST THE RECEIVER declares that
            // name+descriptor, which is precisely what VIRTUAL_RESOLVE answers. x17 held the directory cursor
            // and x16 the interface Type; both are dead here, so they can carry the site index and the
            // trampoline address into the shared `blr` below. x0 (the receiver) is untouched by the search.
            cb.set(miss, A64Enc.cbz(18, cb.wordCount() - miss));
            symbols.virtualSite(cb, cpIndex);                                          // x17 = site index
            symbols.helperInto(cb, 16, Symbols.VIRTUAL_RESOLVE);                       // x16 = the trampoline
            back = cb.emit(A64Enc.b(0));           // skip the itable load AND its guard: x16 is already a call
        }
        int found = cb.wordCount();
        cb.set(beq, A64Enc.bcond(A64Enc.EQ, found - beq));
        cb.emit(A64Enc.ldrx(17, 17, ObjectModel.ITABLE_ENTRY_TABLE_OFFSET));          // x17 = itable
        cb.emit(A64Enc.ldrx(16, 17, slot * ObjectModel.WORD));                        // x16 = code addr
        // Same guard as invokevirtual: the resolved imap slot (x16) must be a plausible code address (4-aligned,
        // below the ceiling, non-zero). An empty/garbage slot -- e.g. an interface method whose default wasn't
        // compiled, or a slot past a short imap -- otherwise `blr`s into arbitrary memory (a silent-reboot wild
        // branch). x17 is free here (the itable was already dereferenced into x16). Throw AIOOBE at this PC so it
        // is reported with the call's source line, not a reboot. Metal JIT only (trusted image code is check-free).
        dispatchTargetGuard(cb, pos, cpIndex);
        if (back >= 0)
        {
            cb.set(back, A64Enc.b(cb.wordCount() - back));   // the late-resolve path rejoins here
        }
        cb.emit(A64Enc.blr(16));
        reloadLive(cb);
        if (returnsValue(cpIndex))
        {
            cb.emit(A64Enc.movReg(pushReg(), 0));
        }
    }

    /**
     * invokedynamic — string concatenation only (M-B slice 1). Recognise the
     * {@code StringConcatFactory.makeConcatWithConstants} bootstrap and lower it directly (no MethodHandle
     * runtime): the N call-site args sit on the operand stack (slots 0..N-1); build a byte[] with the
     * VM string-builder (scStart, then scChar per recipe literal and scChar/scInt per  arg), then
     * wrap it in a mini {@code java/lang/String}. Args + builder survive each append via spill/reload.
     */
    private void lowerInvokeDynamic(int cpIndex, CodeBuffer cb)
    {
        if (symbols.isConcatIndy(cpIndex))
        {
            lowerConcat(cpIndex, cb);
        }
        else if (symbols.isLambdaIndy(cpIndex))
        {
            lowerLambda(cpIndex, cb);
        }
        else if (symbols.isRecordIndy(cpIndex))
        {
            lowerRecordTrap(cpIndex, cb);
        }
        else if (symbols.isTypeSwitchIndy(cpIndex))
        {
            lowerTypeSwitch(cpIndex, cb);
        }
        else
        {
            lowerIndyCall(cpIndex, cb);                          // any other bootstrap: linked at run time
        }
    }

    /**
     * An invokedynamic the JIT does not lower itself: an ordinary call of the site's descriptor to the INDY_INVOKE
     * trampoline, x17 = the dynamic site. Its resolver links the site once through the stock bootstrap machinery
     * and then runs the CallSite's current target with these same arguments.
     */
    private void lowerIndyCall(int cpIndex, CodeBuffer cb)
    {
        int idx = symbols.dynSiteIndex(cpIndex);
        cb.emit(A64Enc.movz(17, idx & 0xFFFF, 0));               // fixed width: sizing must not depend on idx
        cb.emit(A64Enc.movk(17, (idx >> 16) & 0xFFFF, 1));
        trampolineCall(cb, cpIndex, -1, false, Symbols.INDY_INVOKE);
    }

    /** ldc/ldc_w/ldc2_w of a MethodType, MethodHandle or dynamic constant: the LDC_CONST helper's answer. */
    private void ldcDynamic(CodeBuffer cb, int cpIndex)
    {
        int idx = symbols.dynSiteIndex(cpIndex);
        int r = pushReg();
        cb.emit(A64Enc.movz(r, idx & 0xFFFF, 0));
        cb.emit(A64Enc.movk(r, (idx >> 16) & 0xFFFF, 1));
        emitCall(cb, 1, true, false, SYM_HELPER, Symbols.LDC_CONST);
    }

    /**
     * A pattern-matching {@code switch}: {@code SwitchBootstraps.typeSwitch(Object target, int restart)}, lowered
     * INLINE from the case labels the bootstrap carries as static arguments -- no MethodHandle runtime. The call
     * site's two operands are the selector and the restart index (javac re-invokes with {@code restart = i+1} when
     * case {@code i}'s {@code when} guard fails); the result is the index of the FIRST label {@code >= restart}
     * that matches, {@code -1} for a null selector, or the label count when none matches -- the bootstrap's
     * specified answer.
     *
     * <pre>
     *   x16 = -1; cbz target, done
     *   for each label i:  cmp restart, #i; b.gt next   ;  copy target; instanceof label i; cbz next
     *                      x16 = i; b done
     *   next: ...
     *   x16 = n
     *   done: pop restart, pop target, push x16
     * </pre>
     *
     * <p>Each test is the {@code instanceof} lowering against the label's Type -- the CONSTANT_Class's, or for a
     * primitive-class label ({@code Rect(int w, int h)}) its wrapper's -- so an unloaded label class simply does
     * not match (no instance of it can exist). x16 holds the
     * answer across the branches: it is written only after the last helper call on every path.
     *
     * <p>LIMITS, each a NAMED compile failure rather than a wrong lowering: a String/Integer/EnumDesc label
     * ({@code 0xBA}, 3) and a method whose operand stack spills to memory ({@code 0xBA}, 4), where the register
     * window's residency bookkeeping cannot follow branches inside one lowering.
     */
    private void lowerTypeSwitch(int cpIndex, CodeBuffer cb)
    {
        // What the inline lowering cannot do -- a deep operand stack, a label count past the immediates, a
        // String/Integer/enum label -- goes to the stock SwitchBootstraps.typeSwitch through the generic
        // invokedynamic path instead of failing the compile (which used to halt any program with such a switch).
        if (deepStack)
        {
            lowerIndyCall(cpIndex, cb);
            return;
        }
        int n = symbols.typeSwitchLabelCount(cpIndex);
        if (n > 4095)
        {
            lowerIndyCall(cpIndex, cb);
            return;
        }
        int k = 0;
        while (k < n)
        {
            if (symbols.typeSwitchLabelClass(cpIndex, k) == -1)
            {
                lowerIndyCall(cpIndex, cb);
                return;
            }
            k += 1;
        }
        int selKind = symbols.typeSwitchSelectorKind(cpIndex);
        if (selKind != 'L' && selKind != '[')
        {
            lowerPrimitiveTypeSwitch(cpIndex, cb, n, selKind);
            return;
        }
        int tgt = opSlot(sp - 2);
        cb.emit(A64Enc.movn(16, 0, 0));                            // x16 = -1: the null selector's answer
        int nullAt = cb.emit(A64Enc.cbz(tgt, 0));
        int[] matched = new int[n];
        int i = 0;
        while (i < n)
        {
            int rst = opSlot(sp - 1);
            cb.emit(A64Enc.cmpImm(rst, i));
            int before = cb.emit(A64Enc.bcond(A64Enc.GT, 0));      // restart > i: this label is not a candidate
            int copy = pushReg();
            cb.emit(A64Enc.movReg(copy, opSlot(sp - 3)));         // the selector, above restart
            int lt = pushReg();                                    // as typeCheck: the label's Type above it
            symbols.typeSwitchLabelType(cb, lt, cpIndex, i);
            emitCall(cb, 2, true, false, SYM_HELPER, Symbols.INSTANCE_OF);
            int r = popReg();
            int miss = cb.emit(A64Enc.cbz(r, 0));
            cb.emit(A64Enc.movz(16, i, 0));
            matched[i] = cb.emit(A64Enc.b(0));
            int next = cb.wordCount();
            cb.set(before, A64Enc.bcond(A64Enc.GT, next - before));
            cb.set(miss, A64Enc.cbz(r, next - miss));
            i += 1;
        }
        cb.emit(A64Enc.movz(16, n, 0));                            // no label matched
        int done = cb.wordCount();
        cb.set(nullAt, A64Enc.cbz(tgt, done - nullAt));
        i = 0;
        while (i < n)
        {
            cb.set(matched[i], A64Enc.b(done - matched[i]));
            i += 1;
        }
        popReg();                                                  // restart
        popReg();                                                  // selector
        cb.emit(A64Enc.movReg(pushReg(), 16));
    }

    /**
     * typeSwitch on a PRIMITIVE selector -- javac's lowering of a record component pattern such as
     * {@code Rect(int w, int h)}, whose site is {@code (II)I}: the component value arrives unboxed and every label
     * is the matching primitive class. Such a label matches UNCONDITIONALLY (the conversion is the identity), so
     * the answer is the first label at or after {@code restart}, or {@code n}; a primitive has no null case.
     * Any other label on a primitive selector needs SwitchBootstraps' exact-conversion table (preview primitive
     * patterns) and is a named failure ({@code 0xBA}, 6).
     */
    private void lowerPrimitiveTypeSwitch(int cpIndex, CodeBuffer cb, int n, int selKind)
    {
        int k = 0;
        while (k < n)
        {
            if (symbols.typeSwitchPrimitiveLabel(cpIndex, k) != selKind)
            {
                lowerIndyCall(cpIndex, cb);                         // the stock bootstrap handles mixed labels
                return;
            }
            k += 1;
        }
        int[] matched = new int[n];
        int i = 0;
        while (i < n)
        {
            cb.emit(A64Enc.cmpImm(opSlot(sp - 1), i));
            int before = cb.emit(A64Enc.bcond(A64Enc.GT, 0));      // restart > i: not a candidate
            cb.emit(A64Enc.movz(16, i, 0));
            matched[i] = cb.emit(A64Enc.b(0));
            cb.set(before, A64Enc.bcond(A64Enc.GT, cb.wordCount() - before));
            i += 1;
        }
        cb.emit(A64Enc.movz(16, n, 0));
        int done = cb.wordCount();
        i = 0;
        while (i < n)
        {
            cb.set(matched[i], A64Enc.b(done - matched[i]));
            i += 1;
        }
        popReg();                                                  // restart
        popReg();                                                  // selector
        cb.emit(A64Enc.movReg(pushReg(), 16));
    }

    /**
     * A record's ObjectMethods-synthesised {@code equals}/{@code hashCode}/{@code toString}
     * ({@code java.lang.runtime.ObjectMethods.bootstrap}). We don't synthesise record semantics yet — RTA pulls
     * these in for any instantiated record (e.g. {@code Collectors$CollectorImpl}), but they are effectively
     * never invoked in the paths we run. Consume the call-site args, emit a runtime trap (never returns), then
     * push a dummy result so the method's trailing {@code Xreturn} still type-checks. If one is ever really
     * called it halts loudly (with a backtrace) rather than returning a wrong value.
     */
    private void lowerRecordTrap(int cpIndex, CodeBuffer cb)
    {
        int kind = symbols.recordKind(cpIndex);
        if (kind == 0)
        {
            int nargs0 = paramCount(cpIndex);                    // an ObjectMethods site that is none of the
            sp = sp - nargs0;                                    // three -- halt loudly rather than answer 0
            symbols.recordTrap(cb);
            cb.emit(A64Enc.movz(pushReg(), 0, 0));
            return;
        }
        // The call-site args ARE the arguments: (record) for hashCode/toString, (record, Object) for equals.
        // Move them into x0..x1 BEFORE spilling -- spillLive writes the operand registers to their frame
        // homes and reloadLive brings them back, and neither touches x0/x1, so the args survive the call.
        int nargs = paramCount(cpIndex);
        int argBase = sp - nargs;
        int a = 0;
        while (a < nargs)
        {
            cb.emit(A64Enc.movReg(a, opSlot(argBase + a)));
            a += 1;
        }
        sp = sp - nargs;
        spillLive(cb);
        symbols.recordCall(cb, kind);                            // x0 = int hash / 0-1 equals / String ref
        reloadLive(cb);
        cb.emit(A64Enc.movReg(pushReg(), 0));
    }

    /**
     * A lambda ({@code LambdaMetafactory}): allocate the synthetic lambda object, set its (synthesised) TIB,
     * store the captured values (the call-site args on the operand stack) into its fields, and push it. Its
     * itable then dispatches the functional-interface method into the lambda body. Slice 1c: zero-arg SAM.
     */
    private void lowerLambda(int cpIndex, CodeBuffer cb)
    {
        int nc = paramCount(cpIndex);                            // captured values, on operand slots argBase..
        int argBase = sp - nc;
        allocObject(cb, symbols.lambdaSize(cpIndex));            // x0 = lambda object; the captures stay in their
                                                                 //   operand slots (kept, or spilled and reloaded)
        symbols.lambdaTib(cb, 1, cpIndex);                       // x1 = synthetic TIB
        cb.emit(A64Enc.strx(1, 0, ObjectModel.TIB_OFFSET));      // obj.tib = TIB
        int c = 0;
        while (c < nc)
        {
            // opSlot, NOT `OP_BASE + slot`: in a DEEP method the operand stack lives in frame memory and a
            // slot's register is a circular-window one that opSlot loads (spilling whatever it evicts). The raw
            // form is only valid while every operand is resident, which is why this used to refuse deepStack
            // outright -- and that refusal is what stopped the console launcher, whose stream-chaining
            // `ClasspathScannerLoader.getInstance()` pushes past OP_MAX. In a SHALLOW method opSlot returns
            // exactly `OP_BASE + slot`, so shallow codegen is byte-for-byte unchanged and the self-hosting
            // fixpoint holds.
            //
            // Read-then-store per capture, so no eviction can lose one: the value is consumed immediately, and
            // `sp` still counts the captures here (opSlot's liveness test needs that) -- it drops to argBase
            // only after the loop.
            cb.emit(A64Enc.strx(opSlot(argBase + c), 0, 16 + c * 8));   // obj.field[c] = capture c
            c = c + 1;
        }
        sp = argBase;                                            // drop the captures
        cb.emit(A64Enc.movReg(pushReg(), 0));                    // push the lambda object
    }

    /** A string concatenation ({@code StringConcatFactory}). */
    private void lowerConcat(int cpIndex, CodeBuffer cb)
    {
        int nargs = paramCount(cpIndex);                         // args occupy the top nargs operand slots
        int argBase = sp - nargs;                                // operand-slot index of the first arg
        emitCall(cb, 0, true, false, SYM_HELPER, Symbols.SC_START);   // scStart -> builder on top
        int sbFrom = cb.wordCount();
        int sbIdx = sp - 1;                                      // operand-SLOT of the builder (opSlot maps it to a reg;
                                                                 // in a deep method that's a circular-window register)
        int recipeOff = symbols.concatRecipeOff(cpIndex);        // Utf8 body: [u2 len][chars]
        int len = u2(classBytes, recipeOff);
        int p = recipeOff + 2;
        int argIdx = 0;
        int i = 0;
        while (i < len)
        {
            int c = classBytes[p + i] & 0xFF;
            // The recipe is a class-file Utf8, i.e. MODIFIED UTF-8: a literal outside ASCII is two or three bytes
            // for ONE char. Appending those bytes one by one turned "café " into "cafÃ© ". Decode a unit first.
            if ((c & 0xE0) == 0xC0 && i + 1 < len)
            {
                c = ((c & 0x1F) << 6) | (classBytes[p + i + 1] & 0x3F);
                i = i + 1;
            }
            else if ((c & 0xF0) == 0xE0 && i + 2 < len)
            {
                c = ((c & 0x0F) << 12) | ((classBytes[p + i + 1] & 0x3F) << 6) | (classBytes[p + i + 2] & 0x3F);
                i = i + 2;
            }
            if (c == 0x01)                                       //  -> the next dynamic arg
            {
                appendArg(cb, sbIdx, argBase + argIdx, cpIndex, argIdx);
                argIdx = argIdx + 1;
            }
            else if (c == 0x02)                                  //  -> a constant operand (slice 1b)
            {
                symbols.fail(Symbols.FAIL_OPCODE, 0xBA, 1);
            }
            else
            {
                appendChar(cb, sbIdx, c);                        // a literal recipe byte
            }
            i = i + 1;
        }
        noteRefTransient(sbFrom, cb.wordCount(), sbIdx);         // the builder is a reference at every append's call
        cb.emit(A64Enc.movReg(0, opSlot(sbIdx)));                // x0 = builder
        sp = argBase;                                            // drop the builder + the nargs args (keep the rest)
        spillLive(cb);                                           // the operand stack is x9.. (caller-saved): preserve any
        symbols.callHelper(cb, Symbols.SC_END);                  // live operand BELOW the args (e.g. a receiver pushed
        symbols.concatResult(cb);                                // before `a + b`) across the BL. x0 = the String.
        reloadLive(cb);
        cb.emit(A64Enc.movReg(pushReg(), 0));                    // push the result String (at slot argBase)
    }

    /** Append one literal recipe byte {@code c} to the builder at operand-slot {@code sbIdx}. */
    private void appendChar(CodeBuffer cb, int sbIdx, int c)
    {
        cb.emit(A64Enc.movReg(0, opSlot(sbIdx)));
        cb.emitAll(A64Enc.loadImm64(1, c));
        spillLive(cb);                                           // the append helper clobbers x9.. (operand slots)
        symbols.callHelper(cb, Symbols.SC_CHAR);
        reloadLive(cb);
    }

    /** Append the arg at operand-slot {@code argSlot} (call-site arg {@code argIdx}) to the builder, by its kind. */
    private void appendArg(CodeBuffer cb, int sbIdx, int argSlot, int cpIndex, int argIdx)
    {
        int k = paramKind(cpIndex, argIdx);
        int helper;
        if (k == 'C')
        {
            helper = Symbols.SC_CHAR;
        }
        else if (k == 'Z')
        {
            helper = Symbols.SC_BOOL;                            // the WORD true/false (JLS 15.18.1), not 1/0
        }
        else if (k == 'I' || k == 'S' || k == 'B')
        {
            helper = Symbols.SC_INT;
        }
        else if (k == 'D')
        {
            helper = Symbols.SC_DOUBLE;                          // raw bits travel in the operand register
        }
        else if (k == 'F')
        {
            helper = Symbols.SC_FLOAT;                           // ... and a float is NOT a widened double
        }
        else if (k == 'J')
        {
            helper = Symbols.SC_LONG;                            // long -> decimal
        }
        else if (k == 'L')
        {
            helper = Symbols.SC_STR;                             // String/byte[] -> its bytes (TIB-disambiguated)
        }
        else
        {
            symbols.fail(Symbols.FAIL_OPCODE, 0xBA, 2);          // unsupported concat arg type (D/F: later)
            return;
        }
        cb.emit(A64Enc.movReg(0, opSlot(sbIdx)));                // x0 = builder (fetched first, so a shared window
        cb.emit(A64Enc.movReg(1, opSlot(argSlot)));              // register can't clobber it) ; x1 = arg
        spillLive(cb);
        symbols.callHelper(cb, helper);
        reloadLive(cb);
    }

    /** Descriptor kind of param {@code j} of the {@code *ref} at {@code refCp}: a primitive char, or 'L' for a ref. */
    private int paramKind(int refCp, int j)
    {
        int descOff = ClassReader.refDescOff(classBytes, cpOff, refCp);
        int p = descOff + 3;                                     // past u2 length(2) + '(' (1)
        int idx = 0;
        while ((classBytes[p] & 0xFF) != ')')
        {
            boolean arr = false;
            while ((classBytes[p] & 0xFF) == '[')
            {
                arr = true;
                p = p + 1;
            }
            int c = classBytes[p] & 0xFF;
            if (c == 'L')
            {
                while ((classBytes[p] & 0xFF) != ';')
                {
                    p = p + 1;
                }
                p = p + 1;
            }
            else
            {
                p = p + 1;
            }
            if (idx == j)
            {
                return arr ? 'L' : c;
            }
            idx = idx + 1;
        }
        return 'V';
    }

    private void lowerInvokeSpecial(int cpIndex, CodeBuffer cb)
    {
        if (symbols.isSkippableInit(cpIndex))
        {
            popReg();                                            // super() into a JDK class — discard receiver
            return;
        }
        lowerCall(cpIndex, cb, true);                            // constructor: receiver is arg0
    }

    /** athrow: null-check the exception on top of the stack and dispatch it with {@link #throwStored}. */
    private void athrow(CodeBuffer cb, int pos)
    {
        int athrowStart = cb.wordCount();
        int ref = opSlot(sp - 1);                               // stays on top: throwStored takes it from there
        // JVMS athrow: "if objectref is null, athrow throws a NullPointerException instead of objectref."
        // Without this the null goes to the handler search as the thrown object, where `instanceOf(null, T)`
        // matches nothing, the unwind is handed 0, and the VM reports `BAD THROW exc=0x0` -- an internal
        // diagnostic in place of an ordinary Java exception a catch block would have handled. picocli's
        // Interpreter.maybeThrow is `aload_1; athrow`, so a null argument there stopped the console launcher
        // with a VM error rather than the NPE stock produces.
        //
        // Same guard the deref/receiver checks use, so it costs one never-taken branch and is emitted ONLY by
        // the metal JIT (implicitChecks) -- the writer stays check-free and the self-hosting fixpoint holds.
        nullCheck(cb, ref, pos);
        throwStored(cb, pos, athrowStart);
    }

    /**
     * Dispatch the exception ON TOP OF THE OPERAND STACK (the throwing bytecode is at {@code pos}, whose machine
     * code starts at word {@code athrowStart}): try each covering try/catch entry, else unwind to a caller. Shared
     * by explicit {@code athrow} and the implicit checks. Never falls through — every path branches to a handler
     * or halts after the unwind call. Each helper call gets a
     * {@link #dup} of it, and the stack slot carries it across the call ({@link #emitCall} preserves the operands
     * below its arguments), so a matching handler is entered with it already in place and the unwind consumes it.
     *
     * <p>IT USED TO LIVE IN ONE GLOBAL WORD (a synthetic {@code vm/VM.$exception} static) between those calls,
     * re-read after each: a throw on another core in that window replaced it, so a thread could catch, or unwind
     * with, ANOTHER THREAD'S exception. Measured with ExcMessageRaceProbe (four threads failing casts and stores): a data abort at a
     * garbage address and a nested fault in the unwind, instead of 24000 caught exceptions.
     */
    private void throwStored(CodeBuffer cb, int pos, int athrowStart)
    {
        if (symbols.captureTraces())
        {
            // Record the throw-site frame chain into the exception BEFORE the (possibly same-method) handler
            // search, so printStackTrace() has frames even when this method catches it inline. captureTrace
            // is idempotent (first throw wins), so a later cross-method unwind won't overwrite it.
            dup(cb);
            int tp = pushReg();
            symbols.codePc(cb, tp, athrowStart);
            int ts = pushReg();
            cb.emit(A64Enc.movFromSp(ts));
            emitCall(cb, 3, false, false, SYM_HELPER, Symbols.CAPTURE_TRACE);
        }
        for (int i = 0; i < exCount; i++)
        {
            if (exStartPc[i] > pos || pos >= exEndPc[i])
            {
                continue;
            }
            if (exCatchType[i] == 0)
            {
                emitCatch(cb, exHandlerPc[i]);    // finally / catch-all
                return;
            }
            dup(cb);
            int t = pushReg();
            symbols.type(cb, t, exCatchType[i]);
            emitCall(cb, 2, true, false, SYM_HELPER, Symbols.INSTANCE_OF);  // (exc, catchType) -> int
            int cond = popReg();
            opSlot(sp - 1);                 // the exception resident BEFORE the branch (see emitCatch): a reload
                                            //   emitted after it would run on the matched path only
            int skip = cb.emit(A64Enc.cbz(cond, 0));
            emitCatch(cb, exHandlerPc[i]);                       // matched
            cb.set(skip, A64Enc.cbz(cond, cb.wordCount() - skip));
        }
        // no local handler: unwind the stack — unwind(exc, thisPC, SP); the exception on top is the first argument
        int pc = pushReg();
        symbols.codePc(cb, pc, athrowStart);                    // a PC inside this method (relocated by the writer)
        int spReg = pushReg();
        cb.emit(A64Enc.movFromSp(spReg));
        emitCall(cb, 3, false, false, SYM_HELPER, Symbols.UNWIND);
        emitHalt(cb);                                            // unwind never returns
    }

    // ----- implicit (JVM-synthesised) exceptions: null-deref -> NPE, bad index -> AIOOBE -----
    // Emitted only when symbols.implicitChecks() (the on-metal JIT); the image writer stays check-free.
    // Each check branches OVER an out-of-line throw block, so the common (in-bounds / non-null) path costs
    // one compare + one never-taken branch. The throw block synthesises the exception object and routes it
    // through the same handler-search + unwind as an explicit athrow, at this bytecode's PC.

    /** Allocate the exception (via {@code newHelper}) and throw it as if {@code athrow} occurred at {@code pos}. */
    private void throwImplicit(CodeBuffer cb, int pos, int newHelper)
    {
        throwImplicit(cb, pos, newHelper, -1, -1);
    }

    /**
     * {@link #throwImplicit}, first moving {@code arg0Reg}/{@code arg1Reg} (when not -1) into x0/x1 as the helper's
     * arguments -- at the top of the throw block, before anything there can clobber them (the helper call itself
     * takes no operand-stack arguments, so with sp at 0 nothing is emitted ahead of its BL).
     */
    private void throwImplicit(CodeBuffer cb, int pos, int newHelper, int arg0Reg, int arg1Reg)
    {
        if (arg0Reg >= 0)
        {
            cb.emit(A64Enc.movReg(0, arg0Reg));
            cb.emit(A64Enc.movReg(1, arg1Reg));
        }
        int shared = sharedThrow(newHelper, pos);
        int savedSp = sp;                                       // the throw block is off the fall-through path
        int noteMark = spillN;
        // The throw block is skipped at runtime (a never-taken branch guards it), so it must NOT perturb the
        // compiler's operand-stack model for the fall-through code that follows. sp is saved below; for deep
        // methods the circular-window residency map (regHolds) is likewise saved -- the block's spill/reload
        // (syncOut/syncIn) mutates it, but those instructions never execute on the non-throwing path.
        if (deepStack)
        {
            for (int i = 0; i < OP_MAX; i++) { savedHolds[i] = regHolds[i]; }   // (throwImplicit is not re-entrant)
        }
        sp = 0;                                                 // the JVM clears the operand stack when throwing;
        // reset BEFORE the exception alloc so it (and the handler search) run at empty depth -- otherwise a
        // check emitted MID-expression (the aastore covariant check runs before its operands are popped, sp high)
        // would push the exception past OP_MAX. The fall-through operands are discarded on throw, so not spilling
        // them here is correct; sp is restored below for the code after the (skipped) throw block.
        int athrowStart = cb.wordCount();
        if (shared >= 0)
        {
            emitCall(cb, 0, false, false, SYM_HELPER, shared);  // allocates, captures the trace and unwinds from here
            emitHalt(cb);                                       // never returns
        }
        else
        {
            emitCall(cb, 0, true, false, SYM_HELPER, newHelper);    // -> exception object pushed (at sp=0)
            throwStored(cb, pos, athrowStart);                  // handler search + unwind — never falls through
        }
        sp = savedSp;                                           // restore the model for the code after the check
        if (deepStack)
        {
            for (int i = 0; i < OP_MAX; i++) { regHolds[i] = savedHolds[i]; }
        }
        restoreSpillNote(cb, noteMark);                         // calls after the block pair with the spill before it
    }

    /** Throw blocks that took a shared throw path, over every compile (a statistic). */
    public static int sharedThrows;

    /**
     * The shared throw path ({@link Symbols#THROW_NPE} and its siblings) for the exception {@code newHelper}
     * allocates, or -1. Only where no exception-table entry of this method covers {@code pos}: the helper throws from
     * the call site and the unwinder takes it from there, as the opt tier's {@code A64Select.throwNew} does. One call
     * in place of the block's allocate and unwind.
     */
    private int sharedThrow(int newHelper, int pos)
    {
        int shared = newHelper == Symbols.NEW_NPE ? Symbols.THROW_NPE
                   : newHelper == Symbols.NEW_AIOOBE ? Symbols.THROW_AIOOBE
                   : newHelper == Symbols.NEW_AIOOBE_IDX ? Symbols.THROW_AIOOBE_IDX : -1;
        if (shared < 0)
        {
            return -1;
        }
        for (int i = 0; i < exCount; i++)
        {
            if (exStartPc[i] <= pos && pos < exEndPc[i])
            {
                return -1;
            }
        }
        sharedThrows += 1;
        return shared;
    }

    /**
     * A method of an unboxed type ({@code magic.Address/Word/Offset/Extent}, classified by {@link Unboxed}) whose
     * id is in the {@code UB_} block: instructions on the operand registers, with the same operand order as the
     * bytecode -- the receiver (or first argument) is deepest. No call, no allocation, no null check.
     */
    private void lowerUnboxed(int id, CodeBuffer cb)
    {
        if (id == Intrinsics.UB_MOVE || id == Intrinsics.UB_ZEXT32 || id == Intrinsics.UB_SXTW)
        {
            int a = popReg();
            int d = pushReg();
            if (id == Intrinsics.UB_ZEXT32)
            {
                cb.emit(A64Enc.uxtw(d, a));
            }
            else if (id == Intrinsics.UB_SXTW)
            {
                cb.emit(A64Enc.sxtw(d, a));
            }
            else if (d != a)
            {
                cb.emit(A64Enc.movReg(d, a));       // reinterpret in place (pop/push land on the same slot)
            }
        }
        else if (id == Intrinsics.UB_ZERO || id == Intrinsics.UB_ONE || id == Intrinsics.UB_MAX || id == Intrinsics.UB_SMAX)
        {
            int d = pushReg();
            if (id == Intrinsics.UB_ZERO)
            {
                cb.emit(A64Enc.movz(d, 0, 0));
            }
            else if (id == Intrinsics.UB_ONE)
            {
                cb.emit(A64Enc.movz(d, 1, 0));
            }
            else if (id == Intrinsics.UB_MAX)
            {
                cb.emit(A64Enc.movn(d, 0, 0));       // ~0
            }
            else
            {
                cb.emit(A64Enc.movn(d, 0x8000, 3));  // ~(0x8000 << 48) = 0x7FFF_FFFF_FFFF_FFFF
            }
        }
        else if (id == Intrinsics.UB_IS_ZERO)
        {
            int a = popReg();
            int r = pushReg();
            cb.emit(A64Enc.cmpImm(a, 0));
            cb.emit(A64Enc.cset(r, A64Enc.EQ));
        }
        else if (id == Intrinsics.UB_IS_MAX || id == Intrinsics.UB_IS_SMAX)
        {
            int a = popReg();
            int r = pushReg();
            cb.emit(id == Intrinsics.UB_IS_MAX ? A64Enc.movn(16, 0, 0) : A64Enc.movn(16, 0x8000, 3));
            cb.emit(A64Enc.cmpReg(a, 16));
            cb.emit(A64Enc.cset(r, A64Enc.EQ));
        }
        else if (id == Intrinsics.UB_ADD)
        {
            binop(cb, BIN_ADD);
        }
        else if (id == Intrinsics.UB_SUB)
        {
            binop(cb, BIN_SUB);
        }
        else if (id == Intrinsics.UB_AND)
        {
            binop(cb, BIN_AND);
        }
        else if (id == Intrinsics.UB_OR)
        {
            binop(cb, BIN_OR);
        }
        else if (id == Intrinsics.UB_XOR)
        {
            binop(cb, BIN_XOR);
        }
        else if (id == Intrinsics.UB_LSL)
        {
            binop(cb, BIN_SHL);
        }
        else if (id == Intrinsics.UB_LSR)
        {
            binop(cb, BIN_LSR);
        }
        else if (id == Intrinsics.UB_ASR)
        {
            binop(cb, BIN_ASR);
        }
        else if (id == Intrinsics.UB_NOT)
        {
            int a = popReg();
            int r = pushReg();
            cb.emit(A64Enc.movn(16, 0, 0));
            cb.emit(A64Enc.eorReg(r, a, 16));
        }
        else if (id >= Intrinsics.UB_EQ && id <= Intrinsics.UB_SGE)
        {
            int b = popReg();
            int a = popReg();
            int r = pushReg();
            cb.emit(A64Enc.cmpReg(a, b));
            cb.emit(A64Enc.cset(r, unboxedCond(id)));
        }
        else if (id == Intrinsics.UB_LD8S || id == Intrinsics.UB_LD16U || id == Intrinsics.UB_LD16S)
        {
            int a = popReg();
            int r = pushReg();
            cb.emit(id == Intrinsics.UB_LD8S ? A64Enc.ldrsb(r, a, 0)
                    : id == Intrinsics.UB_LD16U ? A64Enc.ldrh(r, a, 0) : A64Enc.ldrsh(r, a, 0));
        }
        else if (id == Intrinsics.UB_ST16)
        {
            int v = popReg();
            int a = popReg();
            cb.emit(A64Enc.strh(v, a, 0));
        }
        else if (id >= Intrinsics.UB_LD8S_OFF && id <= Intrinsics.UB_LD64_OFF)
        {
            int o = popReg();
            int a = popReg();
            int r = pushReg();                          // a's slot: the sum, then the value, in one register
            cb.emit(A64Enc.addReg(r, a, o));
            cb.emit(id == Intrinsics.UB_LD8S_OFF ? A64Enc.ldrsb(r, r, 0)
                    : id == Intrinsics.UB_LD8U_OFF ? A64Enc.ldrb(r, r, 0)
                    : id == Intrinsics.UB_LD16U_OFF ? A64Enc.ldrh(r, r, 0)
                    : id == Intrinsics.UB_LD16S_OFF ? A64Enc.ldrsh(r, r, 0)
                    : id == Intrinsics.UB_LD32_OFF ? A64Enc.ldrsw(r, r, 0)
                    : A64Enc.ldrx(r, r, 0));
        }
        else
        {
            int o = popReg();                           // the _OFF stores: (address, value, offset)
            int v = popReg();
            int a = popReg();
            cb.emit(A64Enc.addReg(16, a, o));
            cb.emit(id == Intrinsics.UB_ST8_OFF ? A64Enc.strb(v, 16, 0)
                    : id == Intrinsics.UB_ST16_OFF ? A64Enc.strh(v, 16, 0)
                    : id == Intrinsics.UB_ST32_OFF ? A64Enc.strw(v, 16, 0)
                    : A64Enc.strx(v, 16, 0));
        }
    }

    /**
     * An unboxed comparison ({@code a.LT(b)}, {@code o.sGE(p)}, {@code a.isZero()}, ...) whose boolean goes straight
     * into an {@code ifeq}/{@code ifne}: one compare and one conditional branch, as the {@code long} code it
     * replaces compiles to -- not a {@code CSET} into a register and a second branch on that. Returns the bytes
     * consumed (both instructions), or 0 to compile them separately: when the {@code if} is itself a branch target
     * or an exception-range boundary, it must keep its own code address.
     */
    private int fuseUnboxedCompare(CodeBuffer cb, byte[] code, int pos)
    {
        int cp = u2(code, pos + 1);
        if (pos + 5 >= code.length || fusionBlocked == null || !symbols.isIntrinsicCall(cp))
        {
            return 0;
        }
        int next = code[pos + 3] & 0xFF;
        if ((next != 0x99 && next != 0x9A) || fusionBlocked[pos + 3])
        {
            return 0;
        }
        int id = symbols.intrinsicId(cp);
        boolean zero = id == Intrinsics.UB_IS_ZERO;
        if (!zero && (id < Intrinsics.UB_EQ || id > Intrinsics.UB_SGE))
        {
            return 0;
        }
        boolean jumpIfTrue = next == 0x9A;                  // ifne: taken when the comparison holds
        int target = pos + 3 + s2(code, pos + 4);
        if (zero)
        {
            int v = popReg();
            syncOut(cb);
            condBranch(cb, target, jumpIfTrue ? FIX_CBZ : FIX_CBNZ, v);
        }
        else
        {
            int b = popReg();
            int a = popReg();
            cb.emit(A64Enc.cmpReg(a, b));
            syncOut(cb);
            int c = unboxedCond(id);
            condBranch(cb, target, FIX_BCOND, jumpIfTrue ? c : c ^ 1);   // A64 inverts a condition by its low bit
        }
        recordDepth(target);
        return 6;
    }

    /** Bytecode positions that must keep their own code address: branch targets and exception-table pcs. */
    private boolean[] fusionBlocked;

    private boolean[] fusionBlocked(byte[] code)
    {
        boolean[] b = new boolean[code.length + 1];
        int pos = 0;
        while (pos < code.length)
        {
            int op = code[pos] & 0xFF;
            if ((op >= 0x99 && op <= 0xA8) || op == 0xC6 || op == 0xC7)
            {
                mark(b, pos + s2(code, pos + 1));            // if*, goto, jsr, ifnull, ifnonnull
            }
            else if (op == 0xC8 || op == 0xC9)
            {
                mark(b, pos + s4(code, pos + 1));            // goto_w, jsr_w
            }
            else if (op == 0xAA)
            {
                int p = pos + 1 + ((4 - ((pos + 1) & 3)) & 3);
                mark(b, pos + s4(code, p));
                int low = s4(code, p + 4);
                int high = s4(code, p + 8);
                for (int k = 0; k <= high - low; k++)
                {
                    mark(b, pos + s4(code, p + 12 + k * 4));
                }
            }
            else if (op == 0xAB)
            {
                int p = pos + 1 + ((4 - ((pos + 1) & 3)) & 3);
                mark(b, pos + s4(code, p));
                int n = s4(code, p + 4);
                for (int k = 0; k < n; k++)
                {
                    mark(b, pos + s4(code, p + 8 + k * 8 + 4));
                }
            }
            int len = (op == 0xC8 || op == 0xC9) ? 5 : opLen(op, code, pos);
            pos += len < 1 ? 1 : len;
        }
        for (int k = 0; k < exCount; k++)
        {
            mark(b, exStartPc[k]);
            mark(b, exEndPc[k]);
            mark(b, exHandlerPc[k]);
        }
        return b;
    }

    private static void mark(boolean[] b, int pc)
    {
        if (pc >= 0 && pc < b.length)
        {
            b[pc] = true;
        }
    }

    /** The condition a UB_ comparison sets its result on. */
    private static int unboxedCond(int id)
    {
        if (id == Intrinsics.UB_EQ)
        {
            return A64Enc.EQ;
        }
        if (id == Intrinsics.UB_NE)
        {
            return A64Enc.NE;
        }
        if (id == Intrinsics.UB_LO)
        {
            return A64Enc.LO;
        }
        if (id == Intrinsics.UB_LS)
        {
            return A64Enc.LS;
        }
        if (id == Intrinsics.UB_HI)
        {
            return A64Enc.HI;
        }
        if (id == Intrinsics.UB_HS)
        {
            return A64Enc.HS;
        }
        if (id == Intrinsics.UB_SLT)
        {
            return A64Enc.LT;
        }
        if (id == Intrinsics.UB_SLE)
        {
            return A64Enc.LE;
        }
        if (id == Intrinsics.UB_SGT)
        {
            return A64Enc.GT;
        }
        return A64Enc.GE;                               // UB_SGE
    }

    /** The bytecode positions that a BACKWARD branch targets -- every loop's header -- for {@link #emitStopPoll}. */
    private boolean[] loopHeaders;
    /** The prologue's register arguments: x{@code a} went to local slot {@code argSlot[a]}, for a < this count. */
    private int prologueArgRegs;
    private final int[] argSlot = new int[MAX_ARG_REGS];
    /** This method polls the stop word at its loop headers ({@link #emitStopPoll}). */
    private boolean stopPollsOn;
    /** This method has yieldpoints: in its prologue (when framed) and at its loop headers ({@link #emitYieldPoll}). */
    private boolean yieldPolls;
    /** Whether this class implements {@code magic/Uninterruptible}: -1 not yet read, else 0 or 1. Per class. */
    private int uninterruptibleCls = -1;
    /** FNV-1a of {@code magic/Uninterruptible} (Unboxed.hash); CompilerTest checks it against the name. */
    public static final long UNINTERRUPTIBLE_HASH = -7359856749976340663L;
    /** Yieldpoints emitted, over every method this JVM or VM has compiled. */
    public static long yieldPollsEmitted;

    /** True if the class being compiled implements {@code magic/Uninterruptible}: its code gets no yieldpoints. */
    private boolean uninterruptible()
    {
        if (uninterruptibleCls < 0)
        {
            int afterCp = ClassReader.afterCp(classBytes, cpOff, cpTag);
            uninterruptibleCls = ClassReader.implementsDirectly(classBytes, cpOff, afterCp, UNINTERRUPTIBLE_HASH)
                    ? 1 : 0;
        }
        return uninterruptibleCls != 0;
    }

    /**
     * A yieldpoint (frames/GC arc S3): load the request word ({@link Symbols#YIELD_CELL}) and, when any core's byte
     * is set, call {@link Symbols#YIELDPOINT}, which takes this core's request -- a task switch or a park for a
     * collection -- and returns. Emitted with an empty operand stack (the prologue, or a loop header at depth 0),
     * so the call preserves nothing and its reference map holds only the locals. Four instructions and a
     * never-taken branch while nothing is requested. Like {@link #emitStopPoll}, the helper block leaves the
     * compiler's operand model as it found it for the code that follows.
     */
    /**
     * O4-4a: record this call's receiver type in the site's profile row ({@link Symbols#profileRow}; the board's
     * {@code vm.ReceiverProfile}): the first TIB seen claims the row, and a call with any other counts a miss, up to
     * {@link #PROFILE_MISS_CAP}. A call with the row's own type STORES NOTHING: counting hits too cost the Pi's
     * define 25% (489-500 -> 624-626 ms), since the define runs Baseline bodies that never get hot, and every
     * virtual call in them wrote a shared line. Counted bodies only -- the hot recompile reads the row. x0 is the
     * receiver, already null-checked; x16..x18 are free (the dispatch after loads them itself).
     */
    private void emitReceiverProfile(CodeBuffer cb, int pos)
    {
        long row = hotCell != 0L ? symbols.profileRow(pos) : 0L;
        if (row == 0L)
        {
            return;
        }
        cb.emit(A64Enc.ldrx(16, 0, ObjectModel.TIB_OFFSET));          // x16 = receiver.tib
        cb.emitAll(A64Enc.loadImm64(17, row));
        cb.emit(A64Enc.ldrx(18, 17, 16));                             // x18 = the row's type
        cb.emit(A64Enc.cmpReg(18, 16));
        int same = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));               // the row's type: nothing to record
        int miss = cb.emit(A64Enc.cbnz(18, 0));                       // a type already there: another type
        cb.emit(A64Enc.strx(16, 17, 16));                             // the first receiver claims the row
        int claimed = cb.emit(A64Enc.b(0));
        cb.set(miss, A64Enc.cbnz(18, cb.wordCount() - miss));
        cb.emit(A64Enc.ldrx(18, 17, 24));
        cb.emit(A64Enc.cmpImm(18, PROFILE_MISS_CAP));
        int full = cb.emit(A64Enc.bcond(A64Enc.HS, 0));              // capped: a polymorphic site stops writing
        cb.emit(A64Enc.addImm(18, 18, 1));
        cb.emit(A64Enc.strx(18, 17, 24));
        cb.set(same, A64Enc.bcond(A64Enc.EQ, cb.wordCount() - same));
        cb.set(claimed, A64Enc.b(cb.wordCount() - claimed));
        cb.set(full, A64Enc.bcond(A64Enc.HS, cb.wordCount() - full));
    }

    /** O4-4a: a site's misses stop counting here (a 12-bit immediate for the compare). */
    public static final int PROFILE_MISS_CAP = 4000;

    /** O4-2: this body's hotness counter cell ({@link Symbols#counterCell}), read once per compile; 0 = none. */
    private long hotCell;

    /**
     * O4-2: count this entry or back edge down in the body's counter cell, and at zero ask {@link Symbols#OPT_HOT}
     * to recompile it -- once: the count goes on below zero and never meets it again. Five instructions and a
     * never-taken branch on the fast path; racing cores may lose a decrement, which only delays the recompile (as
     * HotSpot's counters). The slow path is the yieldpoint's shape: a helper call with nothing on the operand stack,
     * which in the prologue puts back x30 and the arguments it clobbered.
     */
    private void emitHotCount(CodeBuffer cb, boolean prologue)
    {
        cb.emitAll(A64Enc.loadImm64(16, hotCell));
        cb.emit(A64Enc.ldrx(17, 16, 0));
        cb.emit(A64Enc.subImm(17, 17, 1));
        cb.emit(A64Enc.strx(17, 16, 0));
        int over = cb.emit(A64Enc.cbnz(17, 0));                 // not hot yet (or long since): straight on
        int savedSp = sp;
        int[] holds = null;
        if (deepStack)
        {
            holds = new int[OP_MAX];
            for (int i = 0; i < OP_MAX; i++)
            {
                holds[i] = regHolds[i];
            }
        }
        cb.emit(A64Enc.movReg(0, 16));                          // x0 = the cell
        if (!prologue && saveLR && osrBci >= 0 && symbols.osrOn() && !isSync)
        {
            // O5-2 D3: a loop header -- the stack is empty here -- may leave for an OSR body: x1 = local 0, x2 = the
            // header bci. Given one, pop this frame and enter it as this frame's caller would have: no argument (its
            // prologue fetches the locals), the LR this frame saved, and x19..x28 untouched (no Baseline frame but
            // the entry's uses them), so the OSR body returns straight to the caller.
            cb.emit(A64Enc.addImm(1, 31, localMem(0)));
            cb.emitAll(A64Enc.loadImm64(2, (long) osrBci));
            emitCall(cb, 0, false, false, SYM_HELPER, Symbols.OPT_OSR);
            int stay = cb.emit(A64Enc.cbz(0, 0));
            cb.emit(A64Enc.movReg(16, 0));
            for (int r = 0; r < 8; r++)
            {
                cb.emit(A64Enc.movReg(r, 31));
            }
            cb.emit(A64Enc.ldrx(30, 31, 0));
            if (frameSize > 0)
            {
                addConst(cb, 31, frameSize);
            }
            cb.emit(A64Enc.br(16));
            cb.set(stay, A64Enc.cbz(0, cb.wordCount() - stay));
        }
        else
        {
            emitCall(cb, 0, false, false, SYM_HELPER, Symbols.OPT_HOT);
        }
        if (prologue)
        {
            cb.emit(A64Enc.ldrx(30, 31, 0));
            for (int a = 0; a < prologueArgRegs; a++)
            {
                frameLoad(cb, a, localMem(argSlot[a]));
            }
        }
        sp = savedSp;
        if (holds != null)
        {
            for (int i = 0; i < OP_MAX; i++)
            {
                regHolds[i] = holds[i];
            }
        }
        cb.set(over, A64Enc.cbnz(17, cb.wordCount() - over));
    }

    /**
     * The stack-limit check (vm.StackGuard): {@code sp} below this core's {@code TPIDR_EL1} -- the running task's
     * limit, 0 for an unchecked stack -- branches to the cold tail ({@link #emitStackCheckTail}), which throws
     * {@code StackOverflowError} from the caller's call site. After the frame is built, not before: the limit sits a
     * red zone above the stack's base, so a frame that crosses it is still in the task's own stack. Three
     * instructions and a branch that falls through; on-metal only, like the null and bounds checks (the writer's
     * code stays check-free). AWFY Havlak's recursion through /run overflowed a 32 KB stack into the heap with
     * nothing checking (STATUS.md "HAVLAK").
     */
    private void emitStackCheck(CodeBuffer cb, int codeBytes)
    {
        cb.emit(A64Enc.mrs(16, A64Enc.TPIDR_EL1));
        cb.emit(A64Enc.cmpSpReg(16));                           // the extended form reads SP: no mov
        stackChecksEmitted += 1;
        stackCheckFar = codeBytes > FAR_BRANCH_BYTECODE;        // the farBranches test (decided before it is set)
        if (stackCheckFar)
        {
            // A b.lo reaches +-1 MiB and the tail is after the whole body: sun/text/resources/cldr/
            // FormatData_en.getContents() compiles past that, and the encoder's range check threw
            // IllegalArgumentException out of its lazy compile, killing WebServerDemo's main. The long form,
            // as condBranch's: the inverted test over a B (+-128 MiB) to the tail.
            cb.emit(A64Enc.bcond(A64Enc.HS, 2));
            stackCheckBranch = cb.emit(A64Enc.b(0));
            return;
        }
        stackCheckBranch = cb.emit(A64Enc.bcond(A64Enc.LO, 0)); // below the limit: the tail, after the body
    }

    /** The stack check's branch to the tail is the long form: a {@code B} behind {@code b.hs}, not a {@code b.lo}. */
    private boolean stackCheckFar;

    /** The branch of this method's stack check to its tail, or -1: {@link #emitStackCheckTail} patches it. */
    private int stackCheckBranch = -1;

    /**
     * The stack check's cold tail, after the last bytecode's code: undo the prologue -- x30, the saved register
     * locals, the frame -- and BRANCH to {@link Symbols#SOE_ENTRY}, which then runs as if this method's caller had
     * called it and throws from that call site. No call here, so no call site and no map: a call in the tail would
     * have taken the last bytecode's map, wrong at entry. The fast path is three instructions and a branch that
     * falls through; an inline throw block cost a TAKEN branch per call and was the measured cost (Pi, AWFY).
     */
    private void emitStackCheckTail(CodeBuffer cb)
    {
        if (stackCheckBranch < 0)
        {
            return;
        }
        int disp = cb.wordCount() - stackCheckBranch;
        if (!branchReaches(stackCheckFar ? FIX_B : FIX_BCOND, disp))
        {
            symbols.fail(Symbols.FAIL_BRANCH_RANGE, 0, disp);       // never an encoder throw (see the fixups)
        }
        cb.set(stackCheckBranch, stackCheckFar ? A64Enc.b(disp) : A64Enc.bcond(A64Enc.LO, disp));
        cb.emit(A64Enc.ldrx(30, 31, 0));
        for (int i = 0; i < regLocals; i++)
        {
            frameLoad(cb, LOC_BASE + i, localSaveBase + i * 8);
        }
        if (frameSize > 0)
        {
            addConst(cb, 31, frameSize);
        }
        symbols.helperInto(cb, 16, Symbols.SOE_ENTRY);
        cb.emit(A64Enc.br(16));
        stackCheckBranch = -1;
    }

    /** Stack-limit checks emitted, over every method this JVM or VM has compiled. */
    public static long stackChecksEmitted;

    private void emitYieldPoll(CodeBuffer cb, boolean prologue)
    {
        cb.emitAll(A64Enc.loadImm64(16, symbols.yieldCellAddr()));
        cb.emit(A64Enc.ldrx(16, 16, 0));
        int over = cb.emit(A64Enc.cbz(16, 0));                  // nothing requested anywhere: straight on
        int savedSp = sp;
        int[] holds = null;
        if (deepStack)
        {
            holds = new int[OP_MAX];
            for (int i = 0; i < OP_MAX; i++)
            {
                holds[i] = regHolds[i];
            }
        }
        emitCall(cb, 0, false, false, SYM_HELPER, Symbols.YIELDPOINT);
        if (prologue)
        {
            // The body starts with the registers its caller left: x30 and the argument registers. Code reads them
            // there -- Magic.readLR() as a method's FIRST op is the caller-sensitive idiom (getCallerClass, the
            // trace fill), and a helper entered from a stub reads x0 -- so the slow path, whose call clobbered
            // them, puts them back from the frame the prologue just wrote.
            cb.emit(A64Enc.ldrx(30, 31, 0));
            for (int a = 0; a < prologueArgRegs; a++)
            {
                frameLoad(cb, a, localMem(argSlot[a]));
            }
        }
        sp = savedSp;
        if (holds != null)
        {
            for (int i = 0; i < OP_MAX; i++)
            {
                regHolds[i] = holds[i];
            }
        }
        cb.set(over, A64Enc.cbz(16, cb.wordCount() - over));
        if (cb.baseRaw() != 0L || cb.relocatable)
        {
            yieldPollsEmitted += 1;
        }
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

    /** Mark each target of a backward goto/goto_w/if* branch; switches are left out (javac loops never use them). */
    private static boolean[] loopHeaders(byte[] code)
    {
        boolean[] h = new boolean[code.length];
        int pos = 0;
        while (pos < code.length)
        {
            int op = code[pos] & 0xFF;
            int target = -1;
            if ((op >= 0x99 && op <= 0xA7) || op == 0xC6 || op == 0xC7)
            {
                target = pos + s2(code, pos + 1);          // if<cond>, if_icmp*, if_acmp*, goto, ifnull, ifnonnull
            }
            else if (op == 0xC8)
            {
                target = pos + s4(code, pos + 1);          // goto_w
            }
            if (target >= 0 && target <= pos && target < code.length)
            {
                h[target] = true;
            }
            int len = (op == 0xC8 || op == 0xC9) ? 5 : opLen(op, code, pos);
            pos += len < 1 ? 1 : len;
        }
        return h;
    }

    /**
     * A STOPPABLE program's poll, at a loop header with an empty operand stack: if the stop word is nonzero (a stop
     * is pending for SOME task), ask {@link Symbols#STOP_POLL} for this task's stop error and throw it when there is
     * one. A {@code while (true) {}} makes no calls and holds no lock, so this is the only place it can be stopped;
     * here the throw is an ordinary call-site throw, at a bytecode boundary -- never mid-allocation or mid-monitor,
     * which is where a timer tick could land -- and the program's handlers and monitors unwind normally.
     *
     * <p>Costs a load and a never-taken branch per iteration while no stop is pending. Like {@link #throwImplicit},
     * the helper block leaves the compiler's operand model as it found it for the code that follows.
     */
    private void emitStopPoll(CodeBuffer cb, int pos)
    {
        cb.emitAll(A64Enc.loadImm64(16, symbols.stopCellAddr()));
        cb.emit(A64Enc.ldrx(16, 16, 0));
        int over = cb.emit(A64Enc.cbz(16, 0));                  // no stop pending anywhere: straight on
        int savedSp = sp;
        int[] holds = null;                                     // own copy, not savedHolds: not re-entrant
        if (deepStack)
        {
            holds = new int[OP_MAX];
            for (int i = 0; i < OP_MAX; i++)
            {
                holds[i] = regHolds[i];
            }
        }
        int start = cb.wordCount();
        emitCall(cb, 0, true, false, SYM_HELPER, Symbols.STOP_POLL);   // -> this task's stop error, or 0
        int r = opSlot(sp - 1);
        int keep = cb.emit(A64Enc.cbz(r, 0));                   // not this task: carry on
        throwStored(cb, pos, start);                            // handler search + unwind -- never falls through
        cb.set(keep, A64Enc.cbz(r, cb.wordCount() - keep));
        sp = savedSp;
        if (holds != null)
        {
            for (int i = 0; i < OP_MAX; i++)
            {
                regHolds[i] = holds[i];
            }
        }
        cb.set(over, A64Enc.cbz(16, cb.wordCount() - over));
    }

    /** Throw ArithmeticException if the divisor {@code divReg} is zero (AArch64 SDIV/UDIV return 0, don't trap). */
    private void divisorCheck(CodeBuffer cb, int divReg, int pos)
    {
        if (!symbols.runtimeChecks())
        {
            return;
        }
        int over = cb.emit(A64Enc.cbnz(divReg, 0));            // divisor != 0 -> skip the throw block
        throwImplicit(cb, pos, Symbols.NEW_ARITH);
        cb.set(over, A64Enc.cbnz(divReg, cb.wordCount() - over));
    }

    /** Throw NPE if {@code refReg} is null (a deref/receiver/arraylength of null). */
    private void nullCheck(CodeBuffer cb, int refReg, int pos)
    {
        if (!symbols.runtimeChecks())
        {
            return;
        }
        int over = cb.emit(A64Enc.cbnz(refReg, 0));             // ref != null -> skip the throw block
        throwImplicit(cb, pos, Symbols.NEW_NPE);
        cb.set(over, A64Enc.cbnz(refReg, cb.wordCount() - over));
    }

    /**
     * {@code newarray}/{@code anewarray}: throw {@code NegativeArraySizeException} unless the length is >= 0
     * (JVMS 6.5). Without it a negative length is not merely a missing throw -- it is a BOUNDS-CHECK BYPASS.
     * {@code Heap.allocArray} stores the length as a sign-extended 64-bit word, and {@link #boundsCheck}
     * compares UNSIGNED (so that a negative index becomes a huge one and throws); {@code -1} therefore reads
     * back as {@code 0xFFFF_FFFF_FFFF_FFFF} and every index is below it. {@code new int[-1]} allocated 20
     * bytes and then accepted a store at ANY index.
     *
     * <p>The length is canonicalised first because the test has to be sound against a non-canonical int:
     * {@code f2i}/{@code d2i} write a W register, which zero-extends, so {@code (int) -1.5f} arrives as
     * {@code 0x0000_0000_FFFF_FFFF} -- a 64-bit signed test would call that POSITIVE and wave it through,
     * and {@code allocArray} would then store it as the same all-ones length. One {@code sxtw} makes the
     * guard independent of that, and leaves a canonical int for the allocator to store.
     */
    private void negativeSizeCheck(CodeBuffer cb, int pos)
    {
        negativeSizeCheckAt(cb, sp - 1, pos);
    }

    /** {@link #negativeSizeCheck} on an arbitrary operand slot -- {@code multianewarray} checks EVERY count,
     *  and JVMS 6.5 checks them all before allocating anything. */
    private void negativeSizeCheckAt(CodeBuffer cb, int slot, int pos)
    {
        if (!symbols.runtimeChecks())
        {
            return;                                             // resolve the length's register only INSIDE the
        }                                                       //   guard: opSlot can EMIT in a deep method, and
        int lenReg = opSlot(slot);                              //   the writer's output must stay byte-identical
        cb.emit(A64Enc.sxtw(lenReg, lenReg));                   // the length is an int: canonicalise before testing
        cb.emit(A64Enc.cmpImm(lenReg, 0));
        int over = cb.emit(A64Enc.bcond(A64Enc.GE, 0));         // length >= 0 -> skip the throw block
        throwImplicit(cb, pos, Symbols.NEW_NASE, lenReg, lenReg);    // stock's message is the length
        cb.set(over, A64Enc.bcond(A64Enc.GE, cb.wordCount() - over));
    }

    /**
     * ACC_SYNCHRONIZED entry: take the receiver's monitor and record it against this frame's SP.
     *
     * <p>A synchronized METHOD carries no monitorenter/monitorexit bytecode -- javac emits those only for a
     * synchronized BLOCK -- so the monitor is the compiler's job. Without it `synchronized` on a method gave
     * NO mutual exclusion whatever, on a VM that schedules four cores off one run queue; java.base alone has
     * 475 instance-synchronized methods (Hashtable, Vector, StringBuffer, Properties...).
     *
     * <p>Emitted after the prologue, so local slot 0 already holds {@code this}, and BEFORE the first
     * bytecode, so no handler range covers it -- an acquire that has not happened must not be released.
     *
     * <p>A STATIC synchronized method locks the class's own {@code Class} object instead
     * ({@link Symbols#selfClassMonitor}), which is the same cached mirror {@code Foo.class} yields -- so the
     * two forms exclude each other, as JVMS 2.11.10 requires. It was once recorded as blocked on
     * {@code WriterSymbols.classLiteral} throwing; that is not the constraint, because the implicit monitor
     * is METAL-JIT ONLY (see compileBody) and never asked of the host writer at all. A world that genuinely
     * cannot name the monitor answers 0 and the method is compiled unsynchronized AND COUNTED, rather than
     * taking an acquire nothing would release -- see {@link #syncStaticSkipped}.
     */
    private void emitSyncEnter(CodeBuffer cb, boolean isStatic)
    {
        if (!isSync || isEntry)
        {
            return;
        }
        if (isStatic)
        {
            symbols.emitSelfClassMonitor(cb, 0);                // x0 = this class's Class object
        }
        else
        {
            frameLoad(cb, 0, localMem(0));                      // x0 = this (an instance method always has slot 0;
                                                                // never the frameless entry, so always in the frame)
        }
        if (syncInline)
        {
            // The thin lock inline, and NO per-call record: the monitor is local 0's frame slot for the whole run
            // (ThinLock.storesLocal0 said nothing writes it), which is where this method's returns and the
            // unwinder (VM.syncSlotAt) find it.
            ThinLock.emitEnter(cb, 0, 1);
            int done = cb.emit(A64Enc.cbz(1, 0));
            symbols.callHelper(cb, Symbols.MON_ENTER);
            cb.set(done, A64Enc.cbz(1, cb.wordCount() - done));
            return;
        }
        cb.emit(A64Enc.movFromSp(1));                           // x1 = this frame's SP -- the unwinder's key
        symbols.callHelper(cb, Symbols.MON_ENTER_SYNC);
    }

    /**
     * ACC_SYNCHRONIZED normal return: release the monitor this frame took.
     *
     * <p>Emitted at the RETURN SITE rather than inside {@link #emitEpilogue}, and before the return value is
     * moved to x0, so the value is still an ordinary operand that {@code spillLive}/{@code reloadLive}
     * preserves across the call. Doing it after the move would need x0 parked somewhere, and the frame has
     * no spare slot for it.
     *
     * <p>The other two ways out are covered elsewhere: an exception passing through releases in
     * {@code VM.monUnwindSync} as the unwinder pops the frame, and a handler INSIDE this method keeps the
     * monitor (its frame is not popped) until it reaches one of these returns.
     */
    private void emitSyncExit(CodeBuffer cb)
    {
        if (!isSync || isEntry)
        {
            return;
        }
        if (syncInline && !deepStack)
        {
            frameLoad(cb, 0, localMem(0));                      // x0 = this: the monitor
            ThinLock.emitExit(cb, 0, 1);
            int done = cb.emit(A64Enc.cbz(1, 0));
            spillLive(cb);                                      // the return value, only when the helper is called
            symbols.callHelper(cb, Symbols.MON_EXIT);
            reloadLive(cb);
            cb.set(done, A64Enc.cbz(1, cb.wordCount() - done));
            return;
        }
        spillLive(cb);
        if (syncInline)                                         // deep stack: the spill is not conditional there
        {
            frameLoad(cb, 0, localMem(0));
            symbols.callHelper(cb, Symbols.MON_EXIT);
        }
        else
        {
            symbols.callHelper(cb, Symbols.MON_EXIT_SYNC);
        }
        reloadLive(cb);
    }

    /** Null-check the array, then throw AIOOBE unless {@code indexReg} is in {@code [0, length)}. */
    private void boundsCheck(CodeBuffer cb, int arrReg, int indexReg, int pos)
    {
        if (!symbols.runtimeChecks())
        {
            return;
        }
        nullCheck(cb, arrReg, pos);                             // a[i] on null -> NPE, not AIOOBE
        cb.emit(A64Enc.ldrx(16, arrReg, ObjectModel.ARRAY_LENGTH_OFFSET));   // x16 = length (scratch, no call before use)
        cb.emit(A64Enc.cmpReg(indexReg, 16));
        int over = cb.emit(A64Enc.bcond(A64Enc.LO, 0));         // unsigned index < length -> ok (negative -> huge -> throws)
        throwImplicit(cb, pos, Symbols.NEW_AIOOBE_IDX, indexReg, 16);   // stock's message names both
        cb.set(over, A64Enc.bcond(A64Enc.LO, cb.wordCount() - over));
    }

    /**
     * Branch to a handler with the exception on top of the stack (it expects it at depth 1). A handler takes it
     * in SLOT 0'S REGISTER (x9) even in a deep method -- the merge-point code marks slot 0 resident there, because
     * that is how the cross-method unwind delivers it -- so it is moved there explicitly: in a deep method the
     * helper calls before this left it only in memory, and the handler read whatever x9 held (InflaterProbe:
     * {@code BAD THROW exc=0xFFFFFFFFFFFFFFFF} from a synchronized block's rethrow).
     */
    private void emitCatch(CodeBuffer cb, int handlerPc)
    {
        int exc = opSlot(sp - 1);
        if (exc != OP_BASE)
        {
            cb.emit(A64Enc.movReg(OP_BASE, exc));
        }
        syncOut(cb);            // deep: also spill it to slot 0's memory home
        int w = cb.emit(A64Enc.b(0));
        addFixup(w, handlerPc, FIX_B, 0);
        recordDepth(handlerPc);                                  // fall-through (next check) keeps the exception
    }

    private void emitHalt(CodeBuffer cb)
    {
        int h = cb.emit(A64Enc.wfe());
        cb.emit(A64Enc.b(h - cb.wordCount()));                      // spin
    }

    /** Magic.gc(): spill x19..x28 (+LR) so live refs are scannable, call the collector, restore. */
    private void lowerGc(CodeBuffer cb)
    {
        // SPILL BEFORE THE FRAME IS BUILT, because spillLive's offsets are relative to the CURRENT SP.
        // Two things ride on it: the collector call clobbers x9.., and the conservative root scan starts
        // at the gc frame's SP and runs up through this method's frame -- so a reference whose only copy
        // was an operand register is both destroyed AND invisible to the trace without this.
        spillLive(cb);
        int frame = 96;                                          // 10 locals (80) + LR (8), 16-aligned
        cb.emit(A64Enc.subImm(31, 31, frame));
        cb.emit(A64Enc.strx(30, 31, 80));                          // save LR (we make a call)
        for (int i = 0; i < 10; i++)
        {
            cb.emit(A64Enc.strx(19 + i, 31, i * 8));    // spill x19..x28
        }
        cb.emit(A64Enc.movFromSp(0));                              // x0 = scanFrom (bottom of spilled regs)
        symbols.callHelper(cb, Symbols.GC_COLLECT);
        for (int i = 0; i < 10; i++)
        {
            cb.emit(A64Enc.ldrx(19 + i, 31, i * 8));    // restore
        }
        cb.emit(A64Enc.ldrx(30, 31, 80));
        cb.emit(A64Enc.addImm(31, 31, frame));
        reloadLive(cb);                                          // SP is this method's again: offsets line up
    }

    /** A real call: args to x0.. (receiver first if any), BL to a cp method, result from x0. */
    private void lowerCall(int cpIndex, CodeBuffer cb, boolean hasReceiver)
    {
        if (symbols.isWatchedCallArgs(cpIndex) && paramCount(cpIndex) > 0)
        {
            // DEBUG (off unless Loader.ARG_WATCH_ON): print the LAST ARGUMENT this call is about to pass,
            // at the call site. `isWatchedCall` prints what a call RETURNED, which cannot see a value that
            // is lost on the way IN -- and a value handed down a chain of frames as an argument is exactly
            // the case where the caller and the callee disagree. Every frame that can lose such a value is
            // a call site, so watching the argument names the frame instead of narrowing to two.
            //
            // IT MUST NOT PUSH AN OPERAND, and that is not tidiness. `computeDepths` is a BYTECODE pre-pass:
            // it cannot see a transient the LOWERING introduces, so a `dup` here raises the real peak by one
            // above the depth the frame was sized for. A method whose true peak is exactly OP_MAX then
            // overflows the register window -- measured, as `JIT unsupported: reason=8 a=0x7` in picocli's
            // ArgSpec, which is this project's recorded lowering-transient trap. (The putfield watch pushes
            // the same way and has the same latent flaw; it has simply never been armed on a peak-depth
            // method.) So the value is read from the top operand's register in place, exactly as checkCast
            // reads its objref, with spillLive/reloadLive preserving the stack across the helper call.
            // Metal only -- WriterSymbols.isWatchedCallArgs is always false, so baked code is byte-for-byte
            // unchanged and the self-hosting fixpoint holds.
            cb.emit(A64Enc.movReg(0, opSlot(sp - 1)));           // x0 = the last argument, left on the stack
            cb.emit(A64Enc.movz(1, cpIndex & 0xFFFF, 0));        // x1 = the SITE, matched to its ARMED line
            spillLive(cb);
            symbols.callHelper(cb, Symbols.WATCH_ARG);
            reloadLive(cb);
        }
        emitCall(cb, paramCount(cpIndex), returnsValue(cpIndex), hasReceiver, SYM_CP, cpIndex);
        // NOT gated on maxLocals: in a method that does not OWN slot 2, x21 still holds the CALLER'S local,
        // which is exactly the value being traced. Dropping the guard lets the same watch follow x21 one
        // frame deeper, into the callee that the launcher bisect named.
        if (symbols.watchLocal2() && inReg(2))
        {
            // Print the caller's OWN local slot 2 after this call returns. The value is read from the
            // register the local lives in, so it reports what the next `aload_2` would see -- which is the
            // question when a local is alive before a call and null after it.
            cb.emit(A64Enc.movReg(0, localReg(2)));
            cb.emit(A64Enc.movz(1, cpIndex & 0xFFFF, 0));        // x1 = the SITE that just returned
            spillLive(cb);
            symbols.callHelper(cb, Symbols.WATCH_ARG);
            reloadLive(cb);
        }
        if (symbols.isWatchedCall(cpIndex) && returnsValue(cpIndex))
        {
            // The return watch was wired into lowerInvokeVirtual ALONE, so arming it on a STATIC method was
            // silent -- measured: `Assert.notNull` is invokestatic, and a whole launcher boot produced not
            // one line. A watch that cannot fire reads exactly like a watch that fired and found nothing,
            // which is the failure this file records against three earlier diagnostics.
            //
            // Read in place rather than dup'd, for the lowering-transient reason above.
            cb.emit(A64Enc.movReg(0, opSlot(sp - 1)));           // x0 = the value just returned
            cb.emit(A64Enc.movz(1, cpIndex & 0xFFFF, 0));        // x1 = the SITE, matched to its ARMED line
            spillLive(cb);
            symbols.callHelper(cb, Symbols.WATCH_RET);
            reloadLive(cb);
        }
    }

    /** Parameter count of the {@code *ref} at cp index {@code refCp} (each = one arg register). */
    private int paramCount(int refCp)
    {
        return ClassReader.descParamCount(classBytes, ClassReader.refDescOff(classBytes, cpOff, refCp));
    }

    /** Whether the {@code *ref} at cp index {@code refCp} returns a value (non-void). */
    private boolean returnsValue(int refCp)
    {
        return ClassReader.descReturnKind(classBytes, ClassReader.refDescOff(classBytes, cpOff, refCp)) != 'V';
    }

    /**
     * The calling convention around a symbolic call: move args to x0.., spill live
     * operands, delegate the BL to the {@link Symbols} seam, reload, land the result.
     * {@code symKind}/{@code symArg} name the target (a cp index, or a helper id).
     * The signature is given as {@code paramCount}/{@code returnsValue} rather than a
     * descriptor string so helper calls need no String literals (metal has no ldc-string).
     */
    private void emitCall(CodeBuffer cb, int paramCount, boolean returnsValue, boolean hasReceiver, int symKind, int symArg)
    {
        int nargs = paramCount + (hasReceiver ? 1 : 0);
        if (nargs > MAX_ARG_REGS && !deepStack)
        {
            // Unreachable in valid bytecode: pushing more than MAX_ARG_REGS arguments takes the operand stack
            // past OP_MAX, which is exactly what sets deepStack. Guarded rather than assumed, because the
            // register path has no memory to put an overflow argument in and would silently pass garbage.
            symbols.fail(Symbols.FAIL_ARG_COUNT, nargs, 0);
        }
        if (deepStack)
        {
            marshalArgsFromMemory(cb, nargs);                    // load args straight from canonical memory
        }
        else
        {
            int[] src = new int[nargs];
            for (int k = 0; k < nargs; k++)
            {
                src[k] = popReg();    // src[0] = last arg (top of stack)
            }
            for (int k = 0; k < nargs; k++)
            {
                cb.emit(A64Enc.movReg(nargs - 1 - k, src[k]));    // -> x(argIndex)
            }
            spillLive(cb);                                       // preserve operand values below the args
        }
        if (symKind == SYM_CP)
        {
            symbols.call(cb, symArg, hasReceiver);
        }
        else
        {
            symbols.callHelper(cb, symArg);
        }
        reloadLive(cb);
        if (returnsValue)
        {
            cb.emit(A64Enc.movReg(pushReg(), 0));
        }
    }

    /**
     * A {@code java.lang.invoke.MethodHandle} signature-polymorphic call: the MH_INVOKE trampoline with x17 = the
     * site, whose resolver reads the kind from the site's NAME and everything else from its descriptor and the
     * argument registers -- {@code invokeBasic} dispatches on the handle's LambdaForm, {@code linkTo*} on the
     * trailing MemberName, {@code invokeExact}/{@code invoke} check (or adapt) the handle first. The arguments
     * are marshalled exactly as for an ordinary call of that descriptor, which is the whole trick: a LambdaForm
     * method takes the handle as its first parameter, so the registers are already in its layout. The
     * invokevirtual forms null-check the handle first, as invokevirtual must.
     */
    private void lowerMhCall(CodeBuffer cb, int cpIndex, int pos, boolean hasReceiver)
    {
        symbols.virtualSite(cb, cpIndex);
        trampolineCall(cb, cpIndex, pos, hasReceiver, Symbols.MH_INVOKE);
    }

    /**
     * Marshal like {@link #emitCall} and call a resolve TRAMPOLINE (x17 already holds the site index), with the
     * receiver, if there is one, NULL-CHECKED first, as the slotted virtual path does.
     *
     * <p>The late-virtual path used to go through emitCall, which checks nothing, so a null receiver reached
     * the trampoline's resolver -- and that answers the denylist trap for a receiver it cannot dispatch on.
     * MEASURED: a null VarHandle.vform made isAccessModeSupported print a DENYLIST TRAP with an empty callee,
     * where JVMS 6.5 invokevirtual throws NullPointerException.
     */
    private void trampolineCall(CodeBuffer cb, int cpIndex, int pos, boolean hasReceiver, int helper)
    {
        trampolineCall(cb, cpIndex, pos, hasReceiver, helper, false);
    }

    /**
     * As above; with {@code inlineCache}, a late VIRTUAL site first tests its own write-once memo (see
     * {@link Symbols#virtualSiteMemo}) right here: when the receiver's Type is the one the site first resolved
     * for, it calls the memoised body directly and the trampoline is never entered.
     *
     * <p>MEASURED (ShaSpeedProbe on QEMU, qprof): a byte-array-view VarHandle {@code get} is a late virtual
     * site, and the memo already answered every call -- but only after the trampoline saved x0..x15 and LR and
     * went through VMNatives.virtualResolve -> Loader.virtualResolve -> siteMemoHit -> receiverAddress, ~38% of
     * the access. The hit costs ten instructions here. A miss (a second receiver Type, a site not yet resolved,
     * a raw-array receiver) takes the trampoline exactly as before; x17 is reloaded with the site index first,
     * because the probe used it.
     */
    private void trampolineCall(CodeBuffer cb, int cpIndex, int pos, boolean hasReceiver, int helper,
            boolean inlineCache)
    {
        int nargs = paramCount(cpIndex) + (hasReceiver ? 1 : 0);
        if (nargs > MAX_ARG_REGS && !deepStack)
        {
            symbols.fail(Symbols.FAIL_ARG_COUNT, nargs, 0);   // unreachable in valid bytecode: see emitCall
        }
        if (deepStack)
        {
            marshalArgsFromMemory(cb, nargs);                 // receiver -> x0
            if (hasReceiver)
            {
                nullCheck(cb, 0, pos);
            }
        }
        else
        {
            int[] src = new int[nargs];
            for (int k = 0; k < nargs; k++)
            {
                src[k] = popReg();                            // src[nargs-1] = the receiver (deepest)
            }
            if (hasReceiver)
            {
                nullCheck(cb, src[nargs - 1], pos);
            }
            for (int k = 0; k < nargs; k++)
            {
                cb.emit(A64Enc.movReg(nargs - 1 - k, src[k]));
            }
            spillLive(cb);
        }
        if (inlineCache)
        {
            // x0 is the receiver, null-checked above. Writer order is body, barrier, Type (publishSiteMemo),
            // so a reader that matches the Type and then reads the body after a barrier sees that body.
            cb.emit(A64Enc.ldrx(16, 0, ObjectModel.TIB_OFFSET));        // x16 = TIB
            cb.emit(A64Enc.cmpImm(16, ObjectModel.MAX_RAW_ARRAY_TIB));
            int cRaw = cb.emit(A64Enc.bcond(A64Enc.LS, 0));            // a raw array: no Type
            cb.emit(A64Enc.ldrx(16, 16, 0));                           // x16 = receiver Type
            symbols.virtualSiteMemo(cb, 17, cpIndex, false);           // x17 = &memo Type
            cb.emit(A64Enc.ldrx(17, 17, 0));
            cb.emit(A64Enc.cmpReg(16, 17));                            // 0 (unresolved) never matches a Type
            int cMiss = cb.emit(A64Enc.bcond(A64Enc.NE, 0));
            cb.emit(A64Enc.dmbIsh());                                  // the Type was read before the body
            symbols.virtualSiteMemo(cb, 16, cpIndex, true);            // x16 = &memo body
            cb.emit(A64Enc.ldrx(16, 16, 0));
            cb.emit(A64Enc.blr(16));                                   // the call the trampoline would tail-branch to
            int cDone = cb.emit(A64Enc.b(0));
            cb.set(cRaw, A64Enc.bcond(A64Enc.LS, cb.wordCount() - cRaw));
            cb.set(cMiss, A64Enc.bcond(A64Enc.NE, cb.wordCount() - cMiss));
            symbols.virtualSite(cb, cpIndex);                          // x17 = the site index again
            symbols.callHelper(cb, helper);
            cb.set(cDone, A64Enc.b(cb.wordCount() - cDone));
        }
        else
        {
            symbols.callHelper(cb, helper);
        }
        reloadLive(cb);
        if (returnsValue(cpIndex))
        {
            cb.emit(A64Enc.movReg(pushReg(), 0));
        }
    }

    /**
     * Deep-method arg marshalling: spill the operand stack to memory (canonical), then load the top {@code
     * nargs} slots directly into {@code x0..x(nargs-1)} and pop them. Reading from memory rather than the
     * circular registers sidesteps the case where two args map to the same physical register (nargs &gt;
     * OP_MAX) or where an arg is a not-yet-resident hole. The receiver (if any) lands in x0.
     */
    private void marshalArgsFromMemory(CodeBuffer cb, int nargs)
    {
        syncOut(cb);                                            // every live slot now in opStackBase memory
        int regArgs = nargs > MAX_ARG_REGS ? ARG_REGS_WITH_PTR : nargs;
        for (int k = 0; k < nargs; k++)
        {
            int slot = sp - 1 - k;                              // src[0] = top of stack -> highest arg reg
            int arg = nargs - 1 - k;
            if (arg < regArgs)
            {
                frameLoad(cb, arg, opStackBase + slot * 8);
            }
            else
            {
                // Past the registers: stage it in this frame's outgoing-argument area. x16 is scratch here --
                // the dispatch sequences that use it run after every argument is in place.
                frameLoad(cb, ARG_TMP_REG, opStackBase + slot * 8);
                frameStore(cb, ARG_TMP_REG, outArgsBase + (arg - regArgs) * 8);
            }
        }
        if (nargs > MAX_ARG_REGS)
        {
            frameAddr(cb, ARG_PTR_REG, outArgsBase);   // x15 = &args[ARG_REGS_WITH_PTR], last
        }
        sp -= nargs;                                            // args consumed
    }

    // ----- arrays: [header][length @16][elements @24], element = base + index<<scale -----
    private void lowerNewArray(int atype, CodeBuffer cb, int pos)
    {
        negativeSizeCheck(cb, pos);                              // length is on top; NegativeArraySizeException if < 0
        allocArray(cb, arrayElemSize(atype));                    // (length) -> ref
        symbols.tagArray(cb, opSlot(sp - 1), atype, false);    // tag the result (top of stack) as its array Type
    }

    /** How many dimensions {@code multianewarray} can allocate at once -- the counts ride in x0..x3. */
    private static final int MAX_MULTI_DIMS = 4;

    /**
     * {@code multianewarray} (JVMS 6.5). The counts are the top {@code dims} operands, outermost deepest.
     *
     * <p>The recursion happens in {@code VM.multiNewArray}, driven by the array DESCRIPTOR rather than by
     * {@code dims}, so the form where dims is FEWER than the type's rank ({@code new short[a][b][]}) needs no
     * case of its own. All that is emitted here is the JVMS check order -- every count is tested BEFORE
     * anything is allocated -- and the marshalling.
     *
     * <p>The counts are moved straight into the argument registers rather than pushed as operands, because
     * pushing would raise the true operand peak above what {@code computeDepths} sized the frame for: the
     * pre-pass is a BYTECODE pass and cannot see operands a LOWERING invents. That is the same correction
     * the field-store watch and the argument watch each had to make.
     *
     * <p>More than {@link #MAX_MULTI_DIMS} dimensions is refused at COMPILE time, exactly as the whole opcode
     * used to be. Every one of the 16 occurrences in JDK 26's java.base is dims=2.
     */
    private void lowerMultiANewArray(CodeBuffer cb, int classCp, int dims, int pos)
    {
        if (dims < 1 || dims > MAX_MULTI_DIMS)
        {
            symbols.fail(Symbols.FAIL_OPCODE, 0xC500 | dims, pos);
            return;
        }
        int i = 0;
        while (i < dims)                                         // JVMS: ALL dimensions checked before any alloc
        {
            negativeSizeCheckAt(cb, sp - dims + i, pos);
            i += 1;
        }
        // ARGUMENT ORDER MUST MATCH vm/VM.multiNewArray(JIIIII)J EXACTLY -- x0 = desc, x1 = dims, x2.. = the
        // counts. The first cut put the counts in x0..x3 and the descriptor in x4, which the helper then read
        // as a descriptor address of 2 and a dims of 3; the very first `new int[2][3]` came back malformed.
        symbols.arrayDescAddr(cb, 0, classCp);                   // x0 = the {u2 len}{bytes} descriptor
        cb.emit(A64Enc.movz(1, dims, 0));                        // x1 = dims
        i = 0;
        while (i < MAX_MULTI_DIMS)                               // x2..x5 = counts, padded (the helper reads dims)
        {
            if (i < dims)
            {
                cb.emit(A64Enc.movReg(2 + i, opSlot(sp - dims + i)));
            }
            else
            {
                cb.emit(A64Enc.movz(2 + i, 0, 0));
            }
            i += 1;
        }
        spillLive(cb);                                           // the helper clobbers the operand registers
        symbols.callHelper(cb, Symbols.MULTI_NEW_ARRAY);
        reloadLive(cb);
        i = 0;
        while (i < dims)
        {
            popReg();                                            // the counts are consumed
            i += 1;
        }
        cb.emit(A64Enc.movReg(pushReg(), 0));                    // ... and the array replaces them
    }

    /**
     * anewarray: an array of references — the element is an 8-byte pointer, so it
     * allocates exactly like a {@code long[]}. The constant-pool operand names the
     * element class, but nothing needs it: element access ({@code aaload}/
     * {@code aastore}) is untyped, and array TIBs (for typed GC) are set later.
     */
    private void lowerAnewArray(CodeBuffer cb, int classCp, int pos)
    {
        negativeSizeCheck(cb, pos);                             // length is on top; NegativeArraySizeException if < 0
        allocArray(cb, ObjectModel.WORD);                       // 8-byte reference elements: (length) -> ref
        symbols.tagArray(cb, opSlot(sp - 1), classCp, true);  // tag the result as [L<element>;
    }

    /**
     * {@code magic.AddressArray}: a {@code long[]} at run time, so each op IS the array bytecode's lowering -- the
     * same instructions, null/bounds checks and allocation call as {@code newarray long} / {@code laload} /
     * {@code lastore} / {@code arraylength}. The operand stack matches too: create's [length] -> [array], get's
     * [array, index] -> [value], set's [array, index, value] -> [], length's [array] -> [int].
     */
    private void lowerAddressArray(int id, CodeBuffer cb, int pos)
    {
        if (id == Intrinsics.AA_NEW)
        {
            lowerNewArray(11, cb, pos);                         // atype 11 = T_LONG (JVMS newarray)
            symbols.tagUnboxedArray(cb, opSlot(sp - 1), intrinsicCp);   // ... retyped when its elements are refs
        }
        else if (id == Intrinsics.AA_GET)
        {
            arrayLoad(cb, 3, pos);
        }
        else if (id == Intrinsics.AA_SET)
        {
            arrayStore(cb, 3, pos, false, ownerHoldsRefs(intrinsicCp));  // Object/DataReferenceArray: log
        }
        else
        {
            arrayLength(cb, pos);
        }
    }

    /**
     * Whether the unboxed array a call at {@code cp} belongs to holds REFERENCES -- {@code ObjectReferenceArray},
     * {@code DataReferenceArray} -- so its {@code set} takes the write barrier. An {@code AddressArray} or
     * {@code CodeArray} holds raw addresses and stays exactly {@code lastore}.
     */
    private boolean ownerHoldsRefs(int cp)
    {
        int off = ClassReader.refClassNameOff(classBytes, cpOff, cp);
        int n = ClassReader.u2(classBytes, off);
        long h = 0xcbf29ce484222325L;                         // Unboxed.hash over the owner's name
        int i = 0;
        while (i < n)
        {
            h = h ^ (ClassReader.u1(classBytes, off + 2 + i) & 0xFF);
            h = h * 0x100000001b3L;
            i += 1;
        }
        int k = Unboxed.kindOfHash(h);
        return k == Unboxed.OBJECT_REFERENCE_ARRAY || k == Unboxed.DATA_REFERENCE_ARRAY;
    }

    /** The {@code magic.AddressArray} op an invoke at {@code cp} lowers to, or -1 when it is anything else. */
    private int addressArrayOp(int cp)
    {
        if (!symbols.isIntrinsicCall(cp))
        {
            return -1;
        }
        int id = symbols.intrinsicId(cp);
        return id >= Intrinsics.AA_NEW && id <= Intrinsics.AA_LENGTH ? id : -1;
    }

    private void arrayLength(CodeBuffer cb, int pos)
    {
        int arr = popReg();
        nullCheck(cb, arr, pos);                                 // arraylength of null -> NPE
        int r = pushReg();
        cb.emit(A64Enc.ldrx(r, arr, ObjectModel.ARRAY_LENGTH_OFFSET));
    }

    private void arrayLoad(CodeBuffer cb, int scale, int pos)
    {
        int index = popReg(), arr = popReg();
        boundsCheck(cb, arr, index, pos);                        // null/bounds before the raw deref
        int r = pushReg();                                       // r == arr's register
        int shift = scale == 4 ? 1 : scale;                      // short: 2-byte element (shift 1), signed load
        cb.emit(A64Enc.addImm(arr, arr, ObjectModel.ARRAY_BASE_OFFSET));
        cb.emit(A64Enc.addRegLsl(arr, arr, index, shift));          // arr = &elem[index]
        cb.emit(scale == 0 ? A64Enc.ldrsb(r, arr, 0)                // byte (SIGN-ext — JVM baload semantics;
                                                                    //   stock String.utf8/countPositives branch
                                                                    //   on negative bytes, so zero-ext mis-decodes)
                : scale == 1 ? A64Enc.ldrh(r, arr, 0)               // char (zero-ext — unsigned)
                : scale == 4 ? A64Enc.ldrsh(r, arr, 0)              // short (sign-ext)
                : scale == 2 ? A64Enc.ldrsw(r, arr, 0)              // int (sign-ext)
                : A64Enc.ldrx(r, arr, 0));                          // long / ref
    }

    private void arrayStore(CodeBuffer cb, int scale, int pos)
    {
        arrayStore(cb, scale, pos, false);
    }

    private void arrayStore(CodeBuffer cb, int scale, int pos, boolean isRef)
    {
        arrayStore(cb, scale, pos, isRef, isRef);
    }

    /** {@code barrier}: emit the write barrier after the store ({@code aastore}, and the unboxed-array set). */
    private void arrayStore(CodeBuffer cb, int scale, int pos, boolean isRef, boolean barrier)
    {
        if (isRef && symbols.typeChecks())
        {
            // aastore covariant check BEFORE popping: operands are [.., arr(sp-3), index(sp-2), val(sp-1)].
            arrayStoreCheck(cb, opSlot(sp - 3), opSlot(sp - 1), pos);
        }
        int val = popReg();
        int index = popReg();
        int arr = popReg();
        boundsCheck(cb, arr, index, pos);                        // null/bounds before the raw store
        if (barrier && Symbols.WRITE_BARRIER)
        {
            // The barrier logs the ELEMENT in the slot log, not the array (S7-4d'): a minor collection forwards
            // that one slot instead of rescanning a 32 K-entry table for one young entry.
            cb.emit(A64Enc.addImm(arr, arr, ObjectModel.ARRAY_BASE_OFFSET));
            cb.emit(A64Enc.addRegLsl(arr, arr, index, scale));          // arr = &elem[index]
            cb.emit(A64Enc.strx(val, arr, 0));
            writeBarrier(cb, arr, val, Symbols.SLOT_BITMAP, SLOT_SUMMARY_BIAS);
            return;
        }
        cb.emit(A64Enc.addImm(arr, arr, ObjectModel.ARRAY_BASE_OFFSET));
        cb.emit(A64Enc.addRegLsl(arr, arr, index, scale));
        cb.emit(scale == 0 ? A64Enc.strb(val, arr, 0)
                : scale == 1 ? A64Enc.strh(val, arr, 0)             // char/short
                : scale == 2 ? A64Enc.strw(val, arr, 0)
                : A64Enc.strx(val, arr, 0));
    }

    /**
     * {@code aastore} covariant store check: {@code VM.arrayStoreOk(arr, val)} -> 1 if the value may be stored
     * (null / raw or Object[] array / assignable), else 0 -> throw ArrayStoreException at {@code pos}. The
     * operands stay on the stack (spillLive/reloadLive bracket the call), so the store proceeds after.
     * Since 2026-12-05 the common answers are inline and only the rest call: a null value; a null array (the
     * store's own null check throws after); a raw or primitive array; an {@code Object[]} -- the element Type's
     * display[0] is itself only at Object, the root of every chain; a value whose Type IS the element Type; a
     * subclass of it by instanceOf's display test. MEASURED (AWFY on QEMU, qprof, 2026-12-04): arrayStoreOk and the
     * type tests under it were ~24% of Towers (a TowersDisk into a TowersDisk[]) and ~12% of Storage (arrays into
     * an Object[]). Scratch x16, x17, x2, x3, x4 -- caller-saved, between spillLive and reloadLive as the call.
     */
    private void arrayStoreCheck(CodeBuffer cb, int arrReg, int valReg, int pos)
    {
        cb.emit(A64Enc.movReg(0, arrReg));                       // x0 = array
        cb.emit(A64Enc.movReg(1, valReg));                       // x1 = value
        spillLive(cb);                                           // preserve the operand stack across the call
        nSlow = 0;
        int[] fOk = new int[7];
        int nOk = 0;
        fOk[nOk++] = cb.emit(A64Enc.cbz(1, 0));                  // null is stored anywhere
        fOk[nOk++] = cb.emit(A64Enc.cbz(0, 0));                  // null array: the store throws NPE after
        cb.emit(A64Enc.ldrx(16, 0, ObjectModel.TIB_OFFSET));
        cb.emit(A64Enc.cmpImm(16, ObjectModel.MAX_RAW_ARRAY_TIB));
        fOk[nOk++] = cb.emit(A64Enc.bcond(A64Enc.LS, 0));        // a raw array: arrayStoreOk's 1
        cb.emit(A64Enc.ldrx(16, 16, 0));                         // the array's Type
        cb.emit(A64Enc.ldrx(4, 16, ObjectModel.ARRAY_TYPE_ELEMENT_OFFSET));   // x4 = the element Type
        fOk[nOk++] = cb.emit(A64Enc.cbz(4, 0));                  // none: arrayStoreOk's 1
        cb.emit(A64Enc.ldrx(2, 4, ObjectModel.TYPE_DISPLAY_OFFSET));
        slowBranch(cb, A64Enc.cbz(2, 0));                        // an interface element
        cb.emit(A64Enc.ldrx(3, 2, 0));
        cb.emit(A64Enc.cmpReg(3, 4));
        fOk[nOk++] = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));        // Object[] holds anything
        cb.emit(A64Enc.ldrx(16, 1, ObjectModel.TIB_OFFSET));
        cb.emit(A64Enc.cmpImm(16, ObjectModel.MAX_RAW_ARRAY_TIB));
        slowBranch(cb, A64Enc.bcond(A64Enc.LS, 0));              // a raw-array value
        cb.emit(A64Enc.ldrx(16, 16, 0));                         // x16 = the value's Type
        cb.emit(A64Enc.cmpReg(16, 4));
        fOk[nOk++] = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));        // exactly the element Type
        int fShallow = displayTest(cb, 4);
        fOk[nOk++] = cb.emit(A64Enc.bcond(A64Enc.EQ, 0));        // a subclass of it
        int fMiss = cb.emit(A64Enc.b(0));                        // a miss: arrayStoreOk decides and owns the throw
        for (int i = 0; i < nOk; i++)
        {
            int off = cb.wordCount() - fOk[i];
            cb.set(fOk[i], cb.get(fOk[i]) | ((off & 0x7FFFF) << 5));   // cbz and b.cond: imm19 in bits 23..5
        }
        cb.emit(A64Enc.movz(0, 1, 0));                           // x0 = 1: may be stored
        int fDone = cb.emit(A64Enc.b(0));
        cb.set(fShallow, A64Enc.bcond(A64Enc.LT, cb.wordCount() - fShallow));
        cb.set(fMiss, A64Enc.b(cb.wordCount() - fMiss));
        patchSlow(cb);
        symbols.callHelper(cb, Symbols.ARRAY_STORE_OK);          // x0 = 1 (ok) / 0 (throw)
        cb.set(fDone, A64Enc.b(cb.wordCount() - fDone));
        reloadLive(cb);
        int skip = cb.emit(A64Enc.cbnz(0, 0));                   // ok -> skip the throw
        throwImplicit(cb, pos, Symbols.NEW_ASE, valReg, valReg); // not assignable -> ArrayStoreException(value)
        cb.set(skip, A64Enc.cbnz(0, cb.wordCount() - skip));
    }

    /** newarray atype -> element size in bytes (JVMS Table 6.5.newarray-A). */
    private int arrayElemSize(int atype)
    {
        int size = atype == 4 || atype == 8 ? 1             // boolean, byte
                 : atype == 5 || atype == 9 ? 2             // char, short
                 : atype == 6 || atype == 10 ? 4            // float, int
                 : atype == 7 || atype == 11 ? 8            // double, long
                 : 0;
        if (size == 0)
        {
            symbols.fail(Symbols.FAIL_NEWARRAY_ATYPE, atype, 0);
        }
        return size;
    }

    // Where the operand stack was spilled, and how deep: {word index, depth} per spill, in emission order. The
    // reference map (RefMaps) reads it to know which operand slots a call's frame really holds -- the slots a
    // bytecode pops before its call are dead there, the ones it pops after are live, and the lowering's own
    // transients are live too; only the spill that preceded the call can say which.
    // Allocated only when a map is being built: a Baseline is made per compile, and on cores 1-3 every array it
    // allocates is never reclaimed.
    private int[] spillW;
    private int[] spillD;
    private int spillN;
    // Typed transients (frames/GC arc S4): an operand slot ABOVE the bytecode's own stack that the lowering
    // keeps a reference in across its calls -- the string-concat builder. The dataflow cannot see it, so the
    // lowering says so: {word from, word to, slot}. RefMaps types that slot a reference at the calls in range.
    private int[] trW0;
    private int[] trW1;
    private int[] trSlot;
    private int trN;

    /** Record that operand slot {@code slot} holds a reference from word {@code w0} up to (not including)
     *  {@code w1}. */
    private void noteRefTransient(int w0, int w1, int slot)
    {
        if (!gcMaps && !mapNotes)
        {
            return;
        }
        if (trW0 == null)
        {
            trW0 = new int[8];
            trW1 = new int[8];
            trSlot = new int[8];
        }
        if (trN == trW0.length)
        {
            int[] a = new int[trN * 2];
            int[] b = new int[trN * 2];
            int[] c = new int[trN * 2];
            for (int i = 0; i < trN; i++)
            {
                a[i] = trW0[i];
                b[i] = trW1[i];
                c[i] = trSlot[i];
            }
            trW0 = a;
            trW1 = b;
            trSlot = c;
        }
        trW0[trN] = w0;
        trW1[trN] = w1;
        trSlot[trN] = slot;
        trN += 1;
    }

    private int curBcWord;         // the word the bytecode being lowered starts at

    private void noteSpill(CodeBuffer cb)
    {
        noteSpillDepth(cb, sp);
    }

    /**
     * After an out-of-line block that the fall-through path jumps over (a {@link #throwImplicit} block), note
     * again the spill that was current before it: the block's own spills lie between the bytecode's spill and its
     * next call in word order, and {@code RefMaps} pairs a call with the last spill before it -- measured, the
     * dispatch guard's AIOOBE block made a virtual call's popped receiver slot read as live (a stale
     * {@code Type} in a reference slot, the S4 shadow check's one map error). {@code mark} is {@link #spillN}
     * before the block; a spill from an earlier bytecode does not count, so that case notes depth 0.
     */
    private void restoreSpillNote(CodeBuffer cb, int mark)
    {
        if ((!gcMaps && !mapNotes) || spillN == mark)
        {
            return;
        }
        int d = 0;
        if (mark > 0 && spillW[mark - 1] >= curBcWord)
        {
            d = spillD[mark - 1];
        }
        noteSpillDepth(cb, d);
    }

    private void noteSpillDepth(CodeBuffer cb, int depth)
    {
        if (!gcMaps && !mapNotes)
        {
            return;
        }
        if (spillW == null)
        {
            spillW = new int[64];
            spillD = new int[64];
        }
        if (spillN == spillW.length)
        {
            int[] w = new int[spillN * 2];
            int[] d = new int[spillN * 2];
            for (int i = 0; i < spillN; i++)
            {
                w[i] = spillW[i];
                d[i] = spillD[i];
            }
            spillW = w;
            spillD = d;
        }
        spillW[spillN] = cb.wordCount();
        spillD[spillN] = depth;
        spillN += 1;
    }

    /** Spill operand-stack values (x9..) to the frame so a call can't clobber them. */
    private void spillLive(CodeBuffer cb)
    {
        if (deepStack)
        {
            syncOut(cb);       // spill the whole circular window to its canonical memory homes
            return;
        }
        noteSpill(cb);
        for (int i = 0; i < sp; i++)
        {
            frameStore(cb, OP_BASE + i, spillBase + i * 8);
        }
    }
    private void reloadLive(CodeBuffer cb)
    {
        if (deepStack)
        {
            syncIn(cb);        // invalidate registers; reads reload from memory on demand
            return;
        }
        for (int i = 0; i < sp; i++)
        {
            frameLoad(cb, OP_BASE + i, spillBase + i * 8);
        }
    }

    /**
     * Emit a {@code magic/Magic} intrinsic, dispatched by its {@link Intrinsics} id
     * (resolved per world behind {@link Symbols#intrinsicId}). Branching on an int
     * rather than a {@code String} key keeps this compilable on metal.
     */
    /** The constant-pool index of the call {@link #lowerIntrinsic} is lowering (for {@code create}'s retag). */
    private int intrinsicCp;

    private void lowerIntrinsic(int id, CodeBuffer cb, int pos)
    {
        if (id >= Intrinsics.UB_MOVE && id <= Intrinsics.UB_ST64_OFF)
        {
            lowerUnboxed(id, cb);
            return;
        }
        if (id >= Intrinsics.AA_NEW && id <= Intrinsics.AA_LENGTH)
        {
            lowerAddressArray(id, cb, pos);
            return;
        }
        if (id == Intrinsics.WFE)
        {
            cb.emit(A64Enc.wfe());
        }
        else if (id == Intrinsics.ISB)
        {
            cb.emit(A64Enc.isb());
        }
        else if (id == Intrinsics.SVC)
        {
            cb.emit(A64Enc.svc0());
        }
        else if (id == Intrinsics.SEV)
        {
            cb.emit(A64Enc.sev());
        }
        else if (id == Intrinsics.WRITE_MAIR_EL1)
        {
            cb.emit(A64Enc.msr(A64Enc.MAIR_EL1, popReg()));
        }
        else if (id == Intrinsics.WRITE_TCR_EL1)
        {
            cb.emit(A64Enc.msr(A64Enc.TCR_EL1, popReg()));
        }
        else if (id == Intrinsics.WRITE_TTBR0_EL1)
        {
            cb.emit(A64Enc.msr(A64Enc.TTBR0_EL1, popReg()));
        }
        else if (id == Intrinsics.TLBI_ALL)
        {
            cb.emit(A64Enc.tlbiVmalle1());
        }
        else if (id == Intrinsics.SPIN_LOCK)
        {
            int a = popReg();                               // address of the lock word
            cb.emit(A64Enc.movz(16, 1, 0));                 // x16 = 1 (value to store on acquire)
            cb.emit(A64Enc.ldaxrw(17, a));                  // retry: w17 = *lock  (acquire)
            cb.emit(A64Enc.cbnz(17, -1));                   // held -> spin
            cb.emit(A64Enc.stlxrw(17, 16, a));              // try to store 1; w17 = status
            cb.emit(A64Enc.cbnz(17, -3));                   // store failed -> retry (back to ldaxr)
        }
        else if (id == Intrinsics.CAS64)
        {
            // cas64(addr, expect, update) -> boolean. Operands were pushed left to right, so they pop in
            // reverse. x16/x17 are the scratch pair the other exclusive lowerings already use.
            int upd = popReg();
            int exp = popReg();
            int a = popReg();
            int r = pushReg();
            //                                              retry:
            cb.emit(A64Enc.ldaxr(17, a));                // x17 = *addr                     (load-acquire excl)
            cb.emit(A64Enc.cmpReg(17, exp));             // *addr == expect ?
            cb.emit(A64Enc.bcond(A64Enc.NE, 5));         // no  -> fail (skip 4 insns to CLREX)
            cb.emit(A64Enc.stlxr(16, upd, a));           // try store; w16 = 0 on success   (store-release excl)
            cb.emit(A64Enc.cbnz(16, -4));                // store lost the monitor -> retry (back to ldaxr)
            cb.emit(A64Enc.movz(r, 1, 0));               // r = true
            cb.emit(A64Enc.b(3));                        // -> end
            //                                              fail:
            // CLREX IS NOT OPTIONAL. The LDAXR above armed the exclusive monitor and this path stores
            // nothing, so leaving it armed lets a LATER, UNRELATED STLXR on this core succeed against it --
            // a store that should have failed silently taking effect somewhere else entirely.
            cb.emit(A64Enc.clrex());
            cb.emit(A64Enc.movz(r, 0, 0));               // r = false
            //                                              end:
        }
        else if (id == Intrinsics.SPIN_UNLOCK)
        {
            cb.emit(A64Enc.stlrw(31, popReg()));            // STLR wzr, [lock]  (release)
        }
        else if (id == Intrinsics.LOG_REF || id == Intrinsics.LOG_SLOT)
        {
            // logRef(holder, value) / logSlot(slot, value): the inline write barrier, as putfield / aastore emit it
            // after their store -- no call, so no collection can fall between a raw store and its log
            int val = popReg();
            int holder = popReg();
            emitWriteBarrier(cb, holder, val, id == Intrinsics.LOG_SLOT);
        }
        else if (id == Intrinsics.DSB)
        {
            cb.emit(A64Enc.dsb());
        }
        else if (id == Intrinsics.DC_CVAU)
        {
            cb.emit(A64Enc.dcCvau(popReg()));      // clean the D-cache line at the address arg
        }
        else if (id == Intrinsics.COPY_WORDS)
        {
            // copyWords(dst, src, bytes): operands pop in reverse. x16/x17 carry the pair; the three operand
            // registers are consumed (advanced and counted down), as the write barrier consumes its own.
            int n = popReg();
            int src = popReg();
            int dst = popReg();
            emitCopyWords(cb, dst, src, n);
        }
        else if (id == Intrinsics.DC_CVAC)
        {
            cb.emit(A64Enc.dcCvac(popReg()));      // clean the D-cache line to PoC at the address arg
        }
        else if (id == Intrinsics.IC_IALLU)
        {
            cb.emit(A64Enc.icIallu());
        }
        else if (id == Intrinsics.IC_IVAU)
        {
            cb.emit(A64Enc.icIvau(popReg()));      // invalidate the I-cache line at the address arg, all cores
        }
        else if (id == Intrinsics.PREFETCH)
        {
            cb.emit(A64Enc.prfmPldl1keep(popReg()));
        }
        else if (id == Intrinsics.DC_CIVAC)
        {
            cb.emit(A64Enc.dcCivac(popReg()));     // clean+invalidate the D-cache line to PoC at the address arg
        }
        else if (id == Intrinsics.READ_CURRENT_EL)
        {
            cb.emit(A64Enc.mrs(pushReg(), A64Enc.CurrentEL));
        }
        else if (id == Intrinsics.READ_MPIDR)
        {
            cb.emit(A64Enc.mrs(pushReg(), A64Enc.MPIDR_EL1));
        }
        else if (id == Intrinsics.SPAWN)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.SPAWN);       // (runnable) -> void
        }
        else if (id == Intrinsics.SEM_WAIT)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.SEM_WAIT);    // (sem) -> void
        }
        else if (id == Intrinsics.SEM_POST)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.SEM_POST);    // (sem) -> void
        }
        else if (id == Intrinsics.SLEEP_MS)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.SLEEP_MS);    // (ms) -> void
        }
        else if (id == Intrinsics.NEW_SEM)
        {
            emitCall(cb, 1, true, false, SYM_HELPER, Symbols.NEW_SEM);      // (initial) -> int
        }
        else if (id == Intrinsics.REPORT)
        {
            emitCall(cb, 2, false, false, SYM_HELPER, Symbols.REPORT);      // (who, state) -> void
        }
        else if (id == Intrinsics.PRINT_STR)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.PRINT_STR);   // (string) -> void
        }
        else if (id == Intrinsics.WRITE_VBAR_EL1)
        {
            cb.emit(A64Enc.msr(A64Enc.VBAR_EL1, popReg()));
        }
        else if (id == Intrinsics.READ_ESR_EL1)
        {
            cb.emit(A64Enc.mrs(pushReg(), A64Enc.ESR_EL1));
        }
        else if (id == Intrinsics.READ_ELR_EL1)
        {
            cb.emit(A64Enc.mrs(pushReg(), A64Enc.ELR_EL1));
        }
        else if (id == Intrinsics.READ_FAR_EL1)
        {
            cb.emit(A64Enc.mrs(pushReg(), A64Enc.FAR_EL1));
        }
        else if (id == Intrinsics.READ_TPIDR_EL1)
        {
            cb.emit(A64Enc.mrs(pushReg(), A64Enc.TPIDR_EL1));
        }
        else if (id == Intrinsics.WRITE_TPIDR_EL1)
        {
            cb.emit(A64Enc.msr(A64Enc.TPIDR_EL1, popReg()));
        }
        else if (id == Intrinsics.READ_TPIDR_EL0)
        {
            cb.emit(A64Enc.mrs(pushReg(), A64Enc.TPIDR_EL0));
        }
        else if (id == Intrinsics.WRITE_TPIDR_EL0)
        {
            cb.emit(A64Enc.msr(A64Enc.TPIDR_EL0, popReg()));
        }
        else if (id == Intrinsics.READ_CNTFRQ_EL0)
        {
            cb.emit(A64Enc.mrs(pushReg(), A64Enc.CNTFRQ_EL0));
        }
        else if (id == Intrinsics.READ_CNTPCT_EL0)
        {
            cb.emit(A64Enc.mrs(pushReg(), Target.counter()));
        }
        else if (id == Intrinsics.WRITE_CNTP_TVAL_EL0)
        {
            cb.emit(A64Enc.msr(Target.timerValue(), popReg()));
        }
        else if (id == Intrinsics.WRITE_CNTP_CTL_EL0)
        {
            cb.emit(A64Enc.msr(Target.timerControl(), popReg()));
        }
        else if (id == Intrinsics.ENABLE_IRQ)
        {
            cb.emit(A64Enc.msrDaifClr(3));                  // unmask IRQ + FIQ (DAIF.I and .F)
        }
        else if (id == Intrinsics.READ_DAIF)
        {
            cb.emit(A64Enc.mrs(pushReg(), A64Enc.DAIF));
        }
        else if (id == Intrinsics.DISABLE_IRQ)
        {
            cb.emit(A64Enc.msrDaifSet(3));
        }
        else if (id == Intrinsics.READ_CNTP_CTL_EL0)
        {
            cb.emit(A64Enc.mrs(pushReg(), Target.timerControl()));
        }
        else if (id == Intrinsics.GC)
        {
            lowerGc(cb);
        }
        else if (id == Intrinsics.CALL0)
        // A BLR CLOBBERS x9.., WHICH IS THE OPERAND STACK, so these three arms need the same spill/reload an
        // ordinary call has always had (emitCall) -- and never had it. An operand still live below the
        // intrinsic's own arguments came back destroyed: `scStr(sb, Magic.call2(..))` appended through a
        // wrecked `sb` with no null, no trap and no fault. spillLive emits NOTHING at depth 0, so a site with
        // nothing live compiles byte-for-byte as before.
        {
            int addr = popReg();
            spillLive(cb);
            cb.emit(A64Enc.blr(addr));
            reloadLive(cb);
            cb.emit(A64Enc.movReg(pushReg(), 0));
        }
        else if (id == Intrinsics.CALL2)
        // addr, a->x0, b->x1, blr, result x0
        {
            int b = popReg();
            int a = popReg();
            int addr = popReg();
            cb.emit(A64Enc.movReg(16, addr));               // args to x0/x1/x16 BEFORE the spill: spillLive
            cb.emit(A64Enc.movReg(0, a));                   //   writes the OPERAND registers to their frame
            cb.emit(A64Enc.movReg(1, b));                   //   homes and touches neither x0/x1 nor x16
            spillLive(cb);
            cb.emit(A64Enc.blr(16));
            reloadLive(cb);
            cb.emit(A64Enc.movReg(pushReg(), 0));
        }
        else if (id == Intrinsics.CALL3)
        // addr, a->x0, b->x1, c->x2, blr, result x0 -- CALL2's shape with one more argument
        {
            int c = popReg();
            int b = popReg();
            int a = popReg();
            int addr = popReg();
            cb.emit(A64Enc.movReg(16, addr));
            cb.emit(A64Enc.movReg(0, a));
            cb.emit(A64Enc.movReg(1, b));
            cb.emit(A64Enc.movReg(2, c));
            spillLive(cb);
            cb.emit(A64Enc.blr(16));
            reloadLive(cb);
            cb.emit(A64Enc.movReg(pushReg(), 0));
        }
        else if (id == Intrinsics.CALL_N)
        // (addr, argsPtr): x0..x15 <- [argsPtr..+120], blr addr, result x0 -- ALL the JIT's argument registers.
        // This loaded x0..x7 only, so a reflective call with a 9th argument (receiver included) handed the
        // callee whatever x8..x15 held. Past 16 the caller lays out x15 as the POINTER to the rest, exactly as a
        // compiled call does (see ARG_PTR_REG), so this needs no arity.
        //
        // x9..x15 are ALSO the operand-stack registers that hold addr and argsPtr, so both move to the IP
        // scratch pair first, and the live operands spill BEFORE the loads overwrite them (this spilled after,
        // which was safe only while the loads stopped at x7).
        {
            int argsPtr = popReg();
            int addr = popReg();
            cb.emit(A64Enc.movReg(16, addr));               // x16 = target
            cb.emit(A64Enc.movReg(17, argsPtr));            // x17 = the argument buffer
            spillLive(cb);                                  // before x9..x15 are overwritten below
            for (int r = 0; r < MAX_ARG_REGS; r++)
            {
                cb.emit(A64Enc.ldrx(r, 17, r * 8));         // xr <- [argsPtr + r*8]
            }
            cb.emit(A64Enc.blr(16));
            reloadLive(cb);
            cb.emit(A64Enc.movReg(pushReg(), 0));           // result x0
        }
        else if (id == Intrinsics.ERET)
        {
            cb.emit(A64Enc.eret());
        }
        else if (id == Intrinsics.DROP_TO_EL1)
        {
            lowerDropToEL1(cb);
        }

        else if (id == Intrinsics.WRITE_HCR_EL2)
        {
            cb.emit(A64Enc.msr(A64Enc.HCR_EL2, popReg()));
        }
        else if (id == Intrinsics.WRITE_CPTR_EL2)
        {
            cb.emit(A64Enc.msr(A64Enc.CPTR_EL2, popReg()));
        }
        else if (id == Intrinsics.WRITE_CNTHCTL_EL2)
        {
            cb.emit(A64Enc.msr(A64Enc.CNTHCTL_EL2, popReg()));
        }
        else if (id == Intrinsics.WRITE_CNTVOFF_EL2)
        {
            cb.emit(A64Enc.msr(A64Enc.CNTVOFF_EL2, popReg()));
        }
        else if (id == Intrinsics.WRITE_SCTLR_EL1)
        {
            cb.emit(A64Enc.msr(A64Enc.SCTLR_EL1, popReg()));
        }
        else if (id == Intrinsics.WRITE_SPSR_EL2)
        {
            cb.emit(A64Enc.msr(A64Enc.SPSR_EL2, popReg()));
        }
        else if (id == Intrinsics.WRITE_ELR_EL2)
        {
            cb.emit(A64Enc.msr(A64Enc.ELR_EL2, popReg()));
        }
        else if (id == Intrinsics.WRITE_CPACR_EL1)
        {
            cb.emit(A64Enc.msr(A64Enc.CPACR_EL1, popReg()));
        }
        else if (id == Intrinsics.WRITE_SP)
        {
            cb.emit(A64Enc.movToSp(popReg()));
        }
        else if (id == Intrinsics.READ_SP)
        {
            cb.emit(A64Enc.movFromSp(pushReg()));
        }
        else if (id == Intrinsics.READ_LR)
        {
            cb.emit(A64Enc.movReg(pushReg(), 30));             // x30 (link register) = caller return address
        }
        else if (id == Intrinsics.READ_X0)
        {
            cb.emit(A64Enc.movReg(pushReg(), 0));              // x0 = the faulting call's receiver (trap diagnostic)
        }
        else if (id == Intrinsics.READ_X16)
        {
            cb.emit(A64Enc.movReg(pushReg(), 16));             // x16 = a dispatch's target (wild-branch diagnostic)
        }
        else if (id == Intrinsics.SAVE_CALLEE_SAVED)
        {
            int buf = popReg();
            for (int i = 0; i < 10; i++)
            {
                cb.emit(A64Enc.strx(19 + i, buf, i * 8));      // x19..x28, as the thrower left them
            }
        }
        else if (id == Intrinsics.READ_X19)
        {
            cb.emit(A64Enc.movReg(pushReg(), 19));             // x19: callee-saved, so it survives what clobbers x0
        }
        else if (id == Intrinsics.RESUME)
        // exc->x9, SP=sp, br pc (no return); the handler's locals are already in its frame
        {
            int locBuf = popReg();                              // base of the reconstructed-locals buffer
            int nloc = popReg();                                // regLocals of the handler's method
            int exc = popReg();
            int spv = popReg();
            int pc = popReg();
            // The handler's locals are in ITS frame, which the unwind leaves intact (frames/GC arc S1). But opt code
            // keeps values in x19..x28 across calls and saves its caller's copies in its frame (O2-3), so when
            // `nloc` is non-zero the unwinder hands the callee-saved registers the popped frames had saved: x19..x28
            // reload from `locBuf`. None of the operand registers below is one of them.
            // Each word is ZEROED once loaded: locBuf is the task's VMUnwind cell, which the collector scans
            // conservatively as "an unwind in flight". Left holding the last exception's registers, every task's cell
            // named stale heap words for ever, and the first one a full collection met built core 0's whole
            // block-start bitmap -- ~34 ms of each Havlak full collection (2026-12-07). Rt = 31 stores XZR.
            int skip = cb.emit(A64Enc.cbz(nloc, 0));
            for (int i = 0; i < 10; i++)
            {
                cb.emit(A64Enc.ldrx(19 + i, locBuf, i * 8));
                cb.emit(A64Enc.strx(31, locBuf, i * 8));
            }
            cb.set(skip, A64Enc.cbz(nloc, cb.wordCount() - skip));
            cb.emit(A64Enc.movReg(16, pc));                     // x16 = target (x9 gets clobbered below)
            cb.emit(A64Enc.movReg(17, spv));                    // x17 = handler frame SP (installed as the new SP)
            cb.emit(A64Enc.movReg(9, exc));                     // exception -> handler's stack slot (x9)
            cb.emit(A64Enc.movToSp(17));
            cb.emit(A64Enc.br(16));
        }

        else if (id == Intrinsics.STORE32)
        {
            int val = popReg();
            int addr = popReg();
            cb.emit(A64Enc.strw(val, addr, 0));
        }
        else if (id == Intrinsics.STORE8)
        {
            int val = popReg();
            int addr = popReg();
            cb.emit(A64Enc.strb(val, addr, 0));
        }
        else if (id == Intrinsics.STORE64)
        {
            int val = popReg();
            int addr = popReg();
            cb.emit(A64Enc.strx(val, addr, 0));
        }
        else if (id == Intrinsics.LOAD32)
        {
            // SIGN-extending, because Magic.load32 is declared to return an INT and Java says an int with
            // bit 31 set is negative. `ldrw` zero-extends, which left the value INCONSISTENT with itself:
            // a compare and an (int)->(long) cast already saw it as signed (both sxtw first), while `/`,
            // `%` and `>>` read the whole register and answered from the unsigned value -- so an MMIO word
            // of 0xFFFFFFFF was -1 to `< 0` and 4294967295 to `/`. Same invariant, and the same repair, as
            // f2i/d2i.
            //
            // NO CALL SITE'S BEHAVIOUR CHANGES, checked rather than assumed across all 79 of them: every
            // consumer either MASKS, uses `>>>` (iushr uxtw's first), COMPARES (branchCmp sxtw's),
            // widens to long (i2l sxtw's), or does + - * (canonInt re-canonicalises). The only two
            // arithmetic shifts on a load32 result are `(hw >> 16) & 0xFFFF` and `(x >> 10) & 0xFFF`, both
            // masked; the instruction-word decoders use `>>> 26`; and the two unmasked `sum >> 16`
            // checksum folds accumulate from load8, never from load32.
            int addr = popReg();
            int r = pushReg();
            cb.emit(A64Enc.ldrsw(r, addr, 0));
        }
        else if (id == Intrinsics.LOAD8)
        {
            int addr = popReg();
            int r = pushReg();
            cb.emit(A64Enc.ldrb(r, addr, 0));
        }
        else if (id == Intrinsics.ADDR_OF || id == Intrinsics.FROM_ADDR)
        {
            int a = popReg();                   // reference<->address are the same value (no handles/compressed oops)
            int d = pushReg();
            if (d != a)
            {
                cb.emit(A64Enc.movReg(d, a));   // reinterpret in place (pop/push land on the same slot)
            }
        }
        else if (id == Intrinsics.MON_WAIT)
        {
            emitCall(cb, 2, false, false, SYM_HELPER, Symbols.MON_WAIT);    // (obj, ms) -> void
        }
        else if (id == Intrinsics.MON_NOTIFY)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.MON_NOTIFY);  // (obj) -> void
        }
        else if (id == Intrinsics.MON_NOTALL)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.MON_NOTALL);  // (obj) -> void
        }
        else if (id == Intrinsics.THREAD_JOIN)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.THREAD_JOIN); // (threadObj) -> void
        }
        else if (id == Intrinsics.STACK_TRACE)
        {
            // thread receiver is on top; append this call site's PC + SP so a self-trace walks from here
            int tp = pushReg();
            symbols.codePc(cb, tp, cb.wordCount());
            int ts = pushReg();
            cb.emit(A64Enc.movFromSp(ts));
            emitCall(cb, 3, true, false, SYM_HELPER, Symbols.STACK_TRACE);  // (thread, pc, sp) -> StackTraceElement[]
        }
        else if (id == Intrinsics.ALL_THREADS)
        {
            emitCall(cb, 0, true, false, SYM_HELPER, Symbols.ALL_THREADS);  // () -> Thread[]
        }
        else if (id == Intrinsics.HOLDS_LOCK)
        {
            emitCall(cb, 1, true, false, SYM_HELPER, Symbols.HOLDS_LOCK);   // (obj) -> int (1 = held by us)
        }
        else if (id == Intrinsics.INTR)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.INTERRUPT);   // (thread) -> void
        }
        else if (id == Intrinsics.SET_PRIO)
        {
            emitCall(cb, 2, false, false, SYM_HELPER, Symbols.SET_PRIO);    // (thread, prio) -> void
        }
        else if (id == Intrinsics.GET_PRIO)
        {
            emitCall(cb, 1, true, false, SYM_HELPER, Symbols.GET_PRIO);     // (thread) -> int
        }
        else if (id == Intrinsics.IS_INTR)
        {
            emitCall(cb, 1, true, false, SYM_HELPER, Symbols.IS_INTERRUPTED);  // (thread) -> int
        }
        else if (id == Intrinsics.WAS_INTR)
        {
            emitCall(cb, 0, true, false, SYM_HELPER, Symbols.CHECK_INTR);   // () -> int (reads + clears)
        }
        else if (id == Intrinsics.IS_ALIVE)
        {
            emitCall(cb, 1, true, false, SYM_HELPER, Symbols.IS_ALIVE);     // (thread) -> int
        }
        else if (id == Intrinsics.JOIN_TIMED)
        {
            emitCall(cb, 2, true, false, SYM_HELPER, Symbols.JOIN_TIMED);   // (thread, millis) -> int status
        }
        else if (id == Intrinsics.PARK)
        {
            emitCall(cb, 0, false, false, SYM_HELPER, Symbols.PARK);        // () -> void
        }
        else if (id == Intrinsics.UNPARK)
        {
            emitCall(cb, 1, false, false, SYM_HELPER, Symbols.UNPARK);      // (thread) -> void
        }
        else if (id == Intrinsics.LOAD64)
        {
            int addr = popReg();
            int r = pushReg();
            cb.emit(A64Enc.ldrx(r, addr, 0));
        }

        else if (id == Intrinsics.BYTES)
        {
            /* no-op: the operand is already an interned byte[] ref */;
        }

        else
        {
            symbols.fail(Symbols.FAIL_INTRINSIC_ID, id, 0);
        }
    }

    private void lowerDropToEL1(CodeBuffer cb)
    {
        expectEmpty(Symbols.SITE_DROP_TO_EL1);
        cb.emit(A64Enc.mrs(0, A64Enc.CurrentEL));
        int tbz = cb.emit(A64Enc.tbz(0, 3, 0));
        set64(cb, 0, 0x8000_0000L);
        cb.emit(A64Enc.msr(A64Enc.HCR_EL2, 0));
        set64(cb, 0, 0x33FFL);
        cb.emit(A64Enc.msr(A64Enc.CPTR_EL2, 0));
        set64(cb, 0, 0x3L);
        cb.emit(A64Enc.msr(A64Enc.CNTHCTL_EL2, 0));
        cb.emit(A64Enc.msr(A64Enc.CNTVOFF_EL2, A64Enc.XZR));
        set64(cb, 0, 0x30D0_0800L);
        cb.emit(A64Enc.msr(A64Enc.SCTLR_EL1, 0));
        set64(cb, 0, 0x3C5L);
        cb.emit(A64Enc.msr(A64Enc.SPSR_EL2, 0));
        int elr = cb.reserveAddr(0);
        cb.emit(A64Enc.msr(A64Enc.ELR_EL2, 0));
        cb.emit(A64Enc.eret());
        int cont = cb.wordCount();
        cb.set(tbz, A64Enc.tbz(0, 3, cont - tbz));
        cb.patchAddr(elr, 0, cb.pcAt(cont));
    }

    private boolean isNonLeaf(byte[] code)
    {
        int pos = 0;
        while (pos < code.length)
        {
            int op = code[pos] & 0xFF;
            // magic.AddressArray: decided exactly as the array bytecode it lowers to -- create allocates (a call,
            // like newarray); get/set/length are non-leaf only when implicit checks put a BL on their throw path
            // (like laload/lastore/arraylength below). Ahead of the generic intrinsic rules, which would call
            // these instructions-only.
            if (op == 0xB6 || op == 0xB8)
            {
                int aa = addressArrayOp(u2(code, pos + 1));
                if (aa == Intrinsics.AA_NEW || (aa >= 0 && symbols.runtimeChecks()))
                {
                    return true;
                }
                if (aa >= 0)
                {
                    pos += opLen(op, code, pos);
                    continue;
                }
            }
            if (op == 0xB6 && symbols.isIntrinsicCall(u2(code, pos + 1)) && !symbols.intrinsicEmitsCall(u2(code, pos + 1)))
            {
                pos += opLen(op, code, pos);            // an unboxed type's method: instructions, not a call
                continue;
            }
            if (op == 0xBB || op == 0xBC || op == 0xBD || op == 0xB6 || op == 0xB9 || op == 0xBA || op == 0xBF || op == 0xC0 || op == 0xC1)
            {
                return true;    // new/newarray/anewarray/invokevirtual/invoke{interface,dynamic}/athrow/checkcast/instanceof
            }
            if (op == 0x72 || op == 0x73 || op == 0xC5 || op == DEOPT_OP)
            {
                return true;    // frem/drem emit a BL to VM.drem; multianewarray one to VM.multiNewArray.
            }                   //   Missing this, a method whose ONLY call is one of them saves no LR and
                                //   returns to junk -- the trap a synchronized-method monitor hits too.
            // A GUARDED STATIC ACCESS IS A CALL. getstatic/putstatic emit the JVMS 5.5 trigger (a BL to
            // VM.ensureInitByName) when the seam says the target is not yet initialized -- so a method whose
            // ONLY call is that guard saves no LR, and its own `ret` returns to the instruction after the BL:
            // a silent infinite loop over its own tail, not a fault. MEASURED: the overlay's
            // MethodHandles.lookup() is `getstatic INSTANCE; areturn`, and it span there for ever, which is
            // what stalled every java.math closure (SharedThreadContainer.<clinit> calls it).
            //
            // `new` (0xBB) and a real invokestatic (0xB8) already answer true above, and those are the only
            // other sites initGuardAt is reached from -- so this closes the set rather than one case.
            //
            // The predicate is the SAME ONE THE EMIT USES and is consulted per compile with the same memo, so
            // the two passes cannot disagree. It is also MONOTONE in the safe direction: a class can only go
            // from needing a guard to not needing one as it initializes, so the worst this can do is save an
            // LR that turns out unnecessary. The writer's seam defaults to false, so its codegen -- and the
            // byte-for-byte self-hosting fixpoint -- is untouched.
            if (op == 0xB2 || op == 0xB3)                        // getstatic/putstatic
            {
                if (symbols.needsInitGuard(u2(code, pos + 1)))
                {
                    return true;
                }
            }
            // With implicit checks on, a deref/index emits a BL to newNpe/newAioobe on its throw path — so a
            // method with getfield/putfield/arraylength/array-load/store is non-leaf and must save LR (else a
            // cross-method unwind can't read its return address). Image code (checks off) is unaffected.
            if (symbols.runtimeChecks()
                && (op == 0xB4 || op == 0xB5 || op == 0xBE
                    || (op >= 0x2E && op <= 0x35) || (op >= 0x4F && op <= 0x56)))
            {
                return true;
            }
            // idiv/ldiv/irem/lrem emit divisorCheck, whose throw path is a BL to newArith -- the same reason.
            // MEASURED missing: `static int divideDeep(int a, int b) { return a / b; }` saved no LR, so a divide
            // by zero in it unwound to an `<unclaimed pc>` and skipped its caller's catch (ArithMessageProbe).
            if (symbols.runtimeChecks()
                && (op == 0x6C || op == 0x6D || op == 0x70 || op == 0x71))
            {
                return true;
            }
            // An ldc of a MethodHandle, MethodType or dynamic constant is a BL to the LDC_CONST helper. MEASURED
            // missing: a generated `get()` that is only `ldc <condy>; areturn` saved no LR, and its `ret` returned
            // to the instruction after the BL -- the X30 == PC spin the guarded-static case above records.
            if (op == 0x12 || op == 0x13 || op == 0x14)
            {
                int ci = op == 0x12 ? (code[pos + 1] & 0xFF) : u2(code, pos + 1);
                if (cpTag[ci] == 15 || cpTag[ci] == 16 || cpTag[ci] == 17)
                {
                    return true;
                }
            }
            if (op == 0xB8)                                      // invokestatic
            {
                int idx = u2(code, pos + 1);
                if (!symbols.isIntrinsicCall(idx) || symbols.intrinsicEmitsCall(idx))
                {
                    return true;    // real call, or an intrinsic that emits BL/BLR
                }
            }
            if (op == 0xB7)                                      // invokespecial
            {
                if (!symbols.isSkippableInit(u2(code, pos + 1)))
                {
                    return true;
                }
            }
            pos += opLen(op, code, pos);
        }
        return false;
    }

    /** Byte length of an opcode — only the ones this compiler emits appear here. */
    /**
     * Net operand-stack change of one bytecode (this VM keeps EVERY value -- longs/doubles included -- in a
     * single register/slot, so all deltas are category-1). Used by {@link #computeDepths} to pre-compute the
     * actual operand depth at every bytecode, which decides whether the method needs the deep-stack spill path
     * ({@link #deepStack}) -- keyed off ACTUAL depth, not the classfile's declared max_stack.
     */
    private int stackDelta(int op, byte[] code, int pos)
    {
        if (op >= 0x02 && op <= 0x2D) { return 1; }        // *const / bipush..ldc2_w / *load / *load_<n>
        if (op == 0x01) { return 1; }                      // aconst_null
        if (op >= 0x2E && op <= 0x35) { return -1; }       // *aload (pop arrayref+index, push value)
        if (op >= 0x36 && op <= 0x4E) { return -1; }       // *store / *store_<n>
        if (op >= 0x4F && op <= 0x56) { return -3; }       // *astore (pop arrayref+index+value)
        if (op == 0x57) { return -1; }                     // pop
        if (op == 0x58) { return -2; }                     // pop2 (category-1 form)
        if (op == 0x59 || op == 0x5A || op == 0x5B) { return 1; }   // dup / dup_x1 / dup_x2
        if (op == 0x5C || op == 0x5D || op == 0x5E) { return 2; }   // dup2 / dup2_x1 / dup2_x2
        if (op == 0x5F) { return 0; }                      // swap
        if (op >= 0x60 && op <= 0x73) { return -1; }       // add/sub/mul/div/rem (i,l,f,d)
        if (op >= 0x74 && op <= 0x77) { return 0; }        // neg
        if (op >= 0x78 && op <= 0x83) { return -1; }       // shl/shr/ushr/and/or/xor
        if (op == 0x84) { return 0; }                      // iinc
        if (op >= 0x85 && op <= 0x93) { return 0; }        // i2l..i2s conversions (1 slot -> 1 slot)
        if (op >= 0x94 && op <= 0x98) { return -1; }       // lcmp / fcmp / dcmp
        if (op >= 0x99 && op <= 0x9E) { return -1; }       // ifeq..ifle
        if (op >= 0x9F && op <= 0xA6) { return -2; }       // if_icmp* / if_acmp*
        if (op == 0xA7 || op == 0xC8) { return 0; }        // goto / goto_w
        if (op == 0xAA || op == 0xAB) { return -1; }       // tableswitch / lookupswitch (pop index)
        if (op >= 0xAC && op <= 0xB0) { return -1; }       // ireturn..areturn
        if (op == 0xB1) { return 0; }                      // return
        if (op == 0xB2) { return 1; }                      // getstatic
        if (op == 0xB3) { return -1; }                     // putstatic
        if (op == 0xB4) { return 0; }                      // getfield (pop objref, push value)
        if (op == 0xB5) { return -2; }                     // putfield
        if (op == 0xB6 || op == 0xB7 || op == 0xB9)        // invoke virtual/special/interface (has receiver)
        {
            int cp = u2(code, pos + 1);
            return (returnsValue(cp) ? 1 : 0) - paramCount(cp) - 1;
        }
        if (op == 0xB8 || op == 0xBA)                      // invokestatic / invokedynamic (no receiver)
        {
            int cp = u2(code, pos + 1);
            return (returnsValue(cp) ? 1 : 0) - paramCount(cp);
        }
        if (op == 0xBB) { return 1; }                      // new
        if (op == 0xBC || op == 0xBD || op == 0xBE) { return 0; }   // newarray / anewarray / arraylength
        if (op == 0xBF) { return -1; }                     // athrow (then unwinds -- no fallthrough successor)
        if (op == 0xC0 || op == 0xC1) { return 0; }        // checkcast / instanceof
        if (op == 0xC2 || op == 0xC3) { return -1; }       // monitorenter / monitorexit
        if (op == 0xC4)                                    // wide: iinc=0, load=+1, store=-1
        {
            int w = code[pos + 1] & 0xFF;
            return w == 0x84 ? 0 : (w >= 0x36 ? -1 : 1);
        }
        if (op == 0xC5) { return 1 - (code[pos + 3] & 0xFF); }      // multianewarray: -dims + 1
        if (op == 0xC6 || op == 0xC7) { return -1; }       // ifnull / ifnonnull
        if (op == 0xC9) { return 1; }                      // jsr_w
        if (op == 0xA8) { return 1; }                      // jsr
        if (op == DEOPT_OP) { return 1; }                  // a deopt prologue's value
        return 0;                                          // nop, ret, and anything else
    }

    /**
     * Pre-pass: how many outgoing arguments the deepest call site in {@code code} has to pass in MEMORY.
     * Zero for almost every method, and zero means the frame layout below is unchanged.
     *
     * <p>Only real invokes are counted. A helper call ({@code Heap.alloc}, the dispatch trampolines) takes a
     * handful of arguments by construction, and the entry method makes none of its own.
     */
    private int maxOutgoingOverflow(byte[] code)
    {
        int worst = 0;
        int pos = 0;
        while (pos < code.length)
        {
            int op = code[pos] & 0xFF;
            if (op == 0xB6 || op == 0xB7 || op == 0xB8 || op == 0xB9)
            {
                int cp = ((code[pos + 1] & 0xFF) << 8) | (code[pos + 2] & 0xFF);
                int nargs = paramCount(cp) + (op == 0xB8 ? 0 : 1);   // invokestatic has no receiver
                if (nargs > MAX_ARG_REGS && nargs - ARG_REGS_WITH_PTR > worst)
                {
                    worst = nargs - ARG_REGS_WITH_PTR;
                }
            }
            pos += opLen(op, code, pos);
        }
        return worst;
    }

    /**
     * Pre-pass: the actual operand-stack depth entering each bytecode, by forward data-flow (valid bytecode has
     * one depth per pc; the JVM verifier guarantees it). Sets {@link #deepStack}/frame sizing from the real
     * peak depth -- so a method whose DECLARED max_stack exceeds the register budget but never actually goes
     * deep (e.g. vm/VM.run) stays on the fast register-only path. Returns depth[] (-1 = unreached).
     */
    /**
     * The number of local slots the BODY actually reaches -- highest slot referenced, plus one, plus another
     * for a long/double, which occupies two.
     *
     * <p>Derived from the bytecode so it is independent of the {@code max_locals} handed in. On the metal
     * that value arrives through loader state rather than straight from javac, and if it is ever too small
     * the prologue saves too few callee-saved registers while the body writes them anyway -- corrupting the
     * CALLER'S locals with no fault of its own. A disagreement is worth a line; nothing else can see it.
     */
    private int maxLocalSlotUsed(byte[] code)
    {
        int need = 0;
        int pc = 0;
        while (pc < code.length)
        {
            int op = code[pc] & 0xFF;
            int slot = -1;
            int width = 1;
            if (op == 0xC4)                                      // wide: u2 index
            {
                int wop = code[pc + 1] & 0xFF;
                slot = ((code[pc + 2] & 0xFF) << 8) | (code[pc + 3] & 0xFF);
                width = (wop == 0x16 || wop == 0x18 || wop == 0x37 || wop == 0x39) ? 2 : 1;
            }
            else if (op == 0x15 || op == 0x17 || op == 0x19 || op == 0x36 || op == 0x38 || op == 0x3A)
            {
                slot = code[pc + 1] & 0xFF;                      // iload/fload/aload/istore/fstore/astore
            }
            else if (op == 0x16 || op == 0x18 || op == 0x37 || op == 0x39)
            {
                slot = code[pc + 1] & 0xFF;                      // lload/dload/lstore/dstore -- two slots
                width = 2;
            }
            else if (op == 0x84)                                 // iinc
            {
                slot = code[pc + 1] & 0xFF;
            }
            else if (op >= 0x1A && op <= 0x2D)                   // *load_<n>
            {
                slot = (op - 0x1A) % 4;
                width = (op >= 0x1E && op <= 0x21) || (op >= 0x26 && op <= 0x29) ? 2 : 1;   // lload_n / dload_n
            }
            else if (op >= 0x3B && op <= 0x4E)                   // *store_<n>
            {
                slot = (op - 0x3B) % 4;
                width = (op >= 0x3F && op <= 0x42) || (op >= 0x47 && op <= 0x4A) ? 2 : 1;   // lstore_n / dstore_n
            }
            if (slot >= 0 && slot + width > need)
            {
                need = slot + width;
            }
            int len = opLen(op, code, pc);
            if (len <= 0)
            {
                return need;                                     // unknown form: say what was seen, guess nothing
            }
            pc += len;
        }
        return need;
    }

    private int[] computeDepths(byte[] code)
    {
        int[] depth = new int[code.length];
        long[] mask = new long[code.length];               // wide-mask entering each pc: bit i = slot i is long/double
        wideTop = new boolean[code.length];
        int[] work = new int[code.length + 8];
        preDepth = depth; preMask = mask; preWork = work;   // expose to the seed helpers (keeps calls <= OP_MAX)
        int wc = 0;
        for (int k = 0; k < code.length; k++) { depth[k] = -1; }
        depth[0] = 0; mask[0] = 0L;
        work[wc++] = 0;
        for (int k = 0; k < exCount; k++)                  // handler entry: the caught exception (depth 1, a ref)
        {
            int h = exHandlerPc[k];
            if (depth[h] < 0) { depth[h] = 1; mask[h] = 0L; work[wc++] = h; }
        }
        int peak = 0;
        while (wc > 0)
        {
            int pc = work[--wc];
            int d = depth[pc];
            long m = mask[pc];
            int op = code[pc] & 0xFF;
            boolean tw = d > 0 && ((m >>> (d - 1)) & 1L) != 0L;     // is the top operand a long/double?
            wideTop[pc] = tw;
            int after = d + stackDeltaW(op, code, pc, tw);
            long am = maskAfter(op, code, pc, d, m, tw);
            if (after > peak) { peak = after; }
            // Some lowerings transiently hold a value ABOVE the not-yet-consumed operands, reaching a higher sp
            // than the net delta shows: string-concat pushes a builder over its args, instanceof/checkcast pushes
            // the target Type over the objref, and an explicit athrow's trace/unwind pushes a few temporaries.
            // computeDepths must count those toward maxActualDepth, or a method that fits in OP_MAX by net depth
            // but overflows mid-lowering stays wrongly classified shallow (FAIL_STACK_OVERFLOW at emit).
            int trans = 0;
            if (op == 0xC0 || op == 0xC1)                              // checkcast / instanceof: +1 (target Type)
            {
                trans = d + 1;
            }
            else if (op == DEOPT_OP)                                   // the value's index, the helper's argument
            {
                trans = d + 1;
            }
            else if (op == 0xB8 && addressArrayOp(((code[pc + 1] & 0xFF) << 8) | (code[pc + 2] & 0xFF))
                    == Intrinsics.AA_NEW)
            {
                trans = d + 1;                                        // AddressArray.create: newarray's +1
            }
            else if (op == 0xBC || op == 0xBD)                         // newarray / anewarray: +1 (element size
            {                                                          //   pushed over the length for the alloc call)
                // Uncounted, a method whose net peak is exactly OP_MAX was classified shallow and its 8th push
                // failed at emit: `m.invoke(null, new String[1])` inside a concatenation (LacRepro's main) died
                // as `JIT unsupported: reason=8 a=7 b=217` -- b the anewarray.
                trans = d + 1;
            }
            else if (op == 0xBA && symbols.isConcatIndy(((code[pc + 1] & 0xFF) << 8) | (code[pc + 2] & 0xFF)))
            {
                trans = d + 1;                                        // string-concat builder over the args
            }
            else if (op == 0xBA && symbols.isTypeSwitchIndy(((code[pc + 1] & 0xFF) << 8) | (code[pc + 2] & 0xFF)))
            {
                trans = d + 2;                                        // typeSwitch: selector copy + label Type
            }
            else if (op == 0xBF)
            {
                // athrow: throwStored keeps the exception on top and pushes over it -- a dup, the pc and the sp for
                // captureTrace (+3), or a dup and a Type for a catch check, the pc and the sp for the unwind (+2).
                trans = d + (symbols.captureTraces() ? 3 : 2);
            }
            if (trans > peak) { peak = trans; }
            int len = opLen(op, code, pc);
            if (op == 0xC8 || op == 0xC9) { len = 5; }
            boolean fall = fallsThrough(op);
            if (fall && pc + len < code.length && depth[pc + len] < 0)
            {
                depth[pc + len] = after; mask[pc + len] = am; work[wc++] = pc + len;
            }
            // branch/switch targets get the POST-op depth+mask too (their operands were already consumed).
            // depth/mask/work live in fields (preDepth/preMask/preWork) so these seed calls stay <= OP_MAX,
            // keeping this hot pre-pass register-only (see the field decls for why this is a perf choice, not
            // a correctness workaround -- the underlying [J/[D-param bug is fixed in emitPrologue).
            if ((op >= 0x99 && op <= 0x9E) || (op >= 0x9F && op <= 0xA6) || op == 0xC6 || op == 0xC7 || op == 0xA7)
            {
                int t = pc + s2(code, pc + 1);
                wc = seedDepth(wc, t, after, am);
            }
            else if (op == 0xC8) { int t = pc + s4(code, pc + 1); wc = seedDepth(wc, t, after, am); }
            else if (op == 0xAA) { wc = tableTargets(code, pc, after, am, wc); }
            else if (op == 0xAB) { wc = lookupTargets(code, pc, after, am, wc); }
        }
        this.maxActualDepth = peak;
        return depth;
    }

    /** Seed {@code preDepth[target]=d}/{@code preMask[target]=m} if unset and enqueue it; returns the new worklist count. */
    private int seedDepth(int wc, int target, int d, long m)
    {
        if (target >= 0 && target < preDepth.length && preDepth[target] < 0)
        {
            preDepth[target] = d; preMask[target] = m; preWork[wc++] = target;
        }
        return wc;
    }
    private int tableTargets(byte[] code, int pc, int d, long m, int wc)
    {
        int p = pc + 1 + ((4 - ((pc + 1) & 3)) & 3);
        int lo = s4(code, p + 4);
        int hi = s4(code, p + 8);
        int t0 = pc + s4(code, p);                                                      // default
        wc = seedDepth(wc, t0, d, m);
        for (int i = 0; i <= hi - lo; i++) { int ti = pc + s4(code, p + 12 + i * 4); wc = seedDepth(wc, ti, d, m); }
        return wc;
    }
    private int lookupTargets(byte[] code, int pc, int d, long m, int wc)
    {
        int p = pc + 1 + ((4 - ((pc + 1) & 3)) & 3);
        int n = s4(code, p + 4);
        int t0 = pc + s4(code, p);                                                      // default
        wc = seedDepth(wc, t0, d, m);
        for (int i = 0; i < n; i++) { int ti = pc + s4(code, p + 8 + i * 8 + 4); wc = seedDepth(wc, ti, d, m); }
        return wc;
    }

    // ----- operand wide-tracking (category-2 = long/double) --------------------------------------------
    // This VM keeps a long/double in ONE operand slot, but the JVM's dup2/pop2/dup2_x* have DIFFERENT stack
    // effects for a category-2 value (one long/double) vs two category-1 values. computeDepths abstract-
    // interprets a wide-mask (which slots hold a long/double) so those ops get the right depth AND so the
    // codegen (via wideTop[pc]) emits the 1-slot form for a long. Without this, `dup2` of a long duplicated the
    // slot BELOW it too -- corrupting the stack (e.g. String.join's length check compared garbage -> false OOM).

    /** Net stack change, wide-aware: pop2/dup2/dup2_x1/dup2_x2 differ when the top is a category-2 long/double. */
    private int stackDeltaW(int op, byte[] code, int pos, boolean topWide)
    {
        if (op == 0x58) { return topWide ? -1 : -2; }                              // pop2
        if (op == 0x5C || op == 0x5D || op == 0x5E) { return topWide ? 1 : 2; }    // dup2 / dup2_x1 / dup2_x2
        return stackDelta(op, code, pos);
    }

    private static boolean mbit(long m, int i) { return i >= 0 && ((m >>> i) & 1L) != 0L; }
    private static long mput(long m, int i, boolean v) { return v ? (m | (1L << i)) : (m & ~(1L << i)); }

    /** The wide-mask entering the NEXT bytecode (bit i set iff operand slot i holds a long/double). */
    private long maskAfter(int op, byte[] code, int pos, int d, long m, boolean tw)
    {
        if (op == 0x59) { return mput(m, d, mbit(m, d - 1)); }                     // dup
        if (op == 0x5F)                                                            // swap (both category-1)
        {
            boolean v1 = mbit(m, d - 1), v2 = mbit(m, d - 2);
            return mput(mput(m, d - 1, v2), d - 2, v1);
        }
        if (op == 0x5A)                                                            // dup_x1: v2,v1 -> v1,v2,v1
        {
            boolean v1 = mbit(m, d - 1), v2 = mbit(m, d - 2);
            m = mput(m, d - 2, v1); m = mput(m, d - 1, v2); return mput(m, d, v1);
        }
        if (op == 0x5B)                                                            // dup_x2, both forms
        {
            boolean v1 = mbit(m, d - 1), v2 = mbit(m, d - 2);
            if (v2)                                                                // form 2: over ONE cat-2 slot
            {
                m = mput(m, d - 2, v1); m = mput(m, d - 1, v2); return mput(m, d, v1);
            }
            boolean v3 = mbit(m, d - 3);                                           // form 1: over two cat-1 slots
            m = mput(m, d - 3, v1); m = mput(m, d - 2, v3); m = mput(m, d - 1, v2); return mput(m, d, v1);
        }
        if (op == 0x5C)                                                            // dup2
        {
            if (tw) { return mput(m, d, true); }                                   // cat-2: dup the one long slot
            boolean v1 = mbit(m, d - 1), v2 = mbit(m, d - 2);                       // cat-1: dup top two
            m = mput(m, d, v2); return mput(m, d + 1, v1);
        }
        if (op == 0x5D)                                                            // dup2_x1
        {
            if (tw)                                                                // cat-2 long over one cat-1 (= dup_x1)
            {
                boolean w = mbit(m, d - 1), u = mbit(m, d - 2);
                m = mput(m, d - 2, w); m = mput(m, d - 1, u); return mput(m, d, w);
            }
            boolean v1 = mbit(m, d - 1), v2 = mbit(m, d - 2), v3 = mbit(m, d - 3);  // cat-1 two over one
            m = mput(m, d - 3, v2); m = mput(m, d - 2, v1); m = mput(m, d - 1, v3);
            m = mput(m, d, v2); return mput(m, d + 1, v1);
        }
        if (op == 0x5E)                                                            // dup2_x2, all four forms
        {
            boolean v1 = mbit(m, d - 1), v2 = mbit(m, d - 2);
            if (tw)                                                                // group is ONE slot
            {
                if (v2)                                                            // form 4: one over one
                {
                    m = mput(m, d - 2, v1); m = mput(m, d - 1, v2); return mput(m, d, v1);
                }
                boolean v3 = mbit(m, d - 3);                                       // form 2: one over two
                m = mput(m, d - 3, v1); m = mput(m, d - 2, v3); m = mput(m, d - 1, v2); return mput(m, d, v1);
            }
            boolean w3 = mbit(m, d - 3);
            if (w3)                                                                // form 3: two over ONE cat-2
            {
                m = mput(m, d - 3, v2); m = mput(m, d - 2, v1); m = mput(m, d - 1, w3);
                m = mput(m, d, v2); return mput(m, d + 1, v1);
            }
            boolean v4 = mbit(m, d - 4);                                           // form 1: two over two
            m = mput(m, d - 4, v2); m = mput(m, d - 3, v1); m = mput(m, d - 2, v4); m = mput(m, d - 1, w3);
            m = mput(m, d, v2); return mput(m, d + 1, v1);
        }
        // generic: pop P slots off the top, then (maybe) push one value
        int p = pops(op, code, pos);
        int nd = d - p;
        if (nd < 0) { nd = 0; }
        long r = m & (nd >= 64 ? -1L : (1L << nd) - 1L);                            // clear the popped (top) bits
        int pw = pushW(op, code, pos);
        if (pw >= 0) { r = mput(r, nd, pw == 1); }
        return r;
    }

    /** Number of operands {@code op} pops (matches Baseline's popReg count / DepthScan). */
    private int pops(int op, byte[] code, int pos)
    {
        if (op >= 0x2E && op <= 0x35) { return 2; }        // *aload (arrayref, index)
        if (op >= 0x36 && op <= 0x4E) { return 1; }        // *store
        if (op >= 0x4F && op <= 0x56) { return 3; }        // *astore
        if (op == 0x57) { return 1; }                      // pop
        if (op >= 0x60 && op <= 0x73) { return 2; }        // add/sub/mul/div/rem
        if (op >= 0x74 && op <= 0x77) { return 1; }        // neg
        if (op >= 0x78 && op <= 0x83) { return 2; }        // shl/shr/ushr/and/or/xor
        if (op >= 0x85 && op <= 0x93) { return 1; }        // conversions
        if (op >= 0x94 && op <= 0x98) { return 2; }        // lcmp/fcmp/dcmp
        if (op >= 0x99 && op <= 0x9E) { return 1; }        // if<cond>
        if (op >= 0x9F && op <= 0xA6) { return 2; }        // if_icmp / if_acmp
        if (op == 0xAA || op == 0xAB) { return 1; }        // tableswitch / lookupswitch
        if (op >= 0xAC && op <= 0xB0) { return 1; }        // *return (value)
        if (op == 0xB3) { return 1; }                      // putstatic
        if (op == 0xB4) { return 1; }                      // getfield (objref)
        if (op == 0xB5) { return 2; }                      // putfield
        if (op == 0xB6 || op == 0xB7 || op == 0xB9) { return paramCount(u2(code, pos + 1)) + 1; }
        if (op == 0xB8 || op == 0xBA) { return paramCount(u2(code, pos + 1)); }
        if (op == 0xBC || op == 0xBD || op == 0xBE) { return 1; }   // newarray/anewarray/arraylength
        if (op == 0xBF) { return 1; }                      // athrow
        if (op == 0xC0 || op == 0xC1) { return 1; }        // checkcast/instanceof
        if (op == 0xC2 || op == 0xC3) { return 1; }        // monitorenter/exit
        if (op == 0xC5) { return code[pos + 3] & 0xFF; }   // multianewarray dims
        if (op == 0xC6 || op == 0xC7) { return 1; }        // ifnull/ifnonnull
        if (op == 0xC4) { int w = code[pos + 1] & 0xFF; return (w >= 0x36 && w != 0x84) ? 1 : 0; }   // wide store
        return 0;
    }

    /** Whether {@code op} pushes a value, and if so whether it is wide: -1 = pushes nothing, 0 = non-wide, 1 = wide. */
    private int pushW(int op, byte[] code, int pos)
    {
        if (op == 0x09 || op == 0x0A || op == 0x0E || op == 0x0F || op == 0x14 || op == 0x16 || op == 0x18) { return 1; }  // l/d const/ldc2_w/lload/dload
        if (op >= 0x1E && op <= 0x21) { return 1; }        // lload_0-3
        if (op >= 0x26 && op <= 0x29) { return 1; }        // dload_0-3
        if (op == 0x2F || op == 0x31) { return 1; }        // laload / daload
        if (op == 0x61 || op == 0x65 || op == 0x69 || op == 0x6D || op == 0x71) { return 1; }  // ladd/lsub/lmul/ldiv/lrem
        if (op == 0x63 || op == 0x67 || op == 0x6B || op == 0x6F || op == 0x73) { return 1; }  // dadd/dsub/dmul/ddiv/drem
        if (op == 0x75 || op == 0x77) { return 1; }        // lneg / dneg
        if (op == 0x79 || op == 0x7B || op == 0x7D) { return 1; }   // lshl/lshr/lushr
        if (op == 0x7F || op == 0x81 || op == 0x83) { return 1; }   // land/lor/lxor
        if (op == 0x85 || op == 0x87 || op == 0x8A || op == 0x8C || op == 0x8D || op == 0x8F) { return 1; }  // i2l,i2d,l2d,f2l,f2d,d2l
        if (op == 0xB2 || op == 0xB4) { return fieldIsWide(u2(code, pos + 1)) ? 1 : 0; }        // getstatic / getfield
        if (op == 0xB6 || op == 0xB7 || op == 0xB8 || op == 0xB9 || op == 0xBA)                 // invoke*
        {
            int cp = u2(code, pos + 1);
            if (!returnsValue(cp)) { return -1; }
            return returnIsWide(cp) ? 1 : 0;
        }
        if (op == 0xC4)                                    // wide: lload/dload push wide, other loads non-wide, store/iinc none
        {
            int w = code[pos + 1] & 0xFF;
            if (w == 0x84 || (w >= 0x36 && w <= 0x39) || w == 0x3A) { return -1; }   // iinc / stores
            return (w == 0x16 || w == 0x18) ? 1 : 0;
        }
        if (op == DEOPT_OP)                                // a deopt prologue's value: wide for a long/double
        {
            int k = code[pos + 1] & 0xFF;
            return k == DEOPT_J || k == DEOPT_D ? 1 : 0;
        }
        // pushes exactly one non-wide value:
        if (op == 0x01) { return 0; }                      // aconst_null
        if (op >= 0x02 && op <= 0x08) { return 0; }        // iconst
        if (op == 0x0B || op == 0x0C || op == 0x0D) { return 0; }   // fconst
        if (op == 0x10 || op == 0x11 || op == 0x12 || op == 0x13) { return 0; }     // bipush/sipush/ldc/ldc_w
        if (op == 0x15 || op == 0x17 || op == 0x19) { return 0; }   // iload/fload/aload
        if (op >= 0x1A && op <= 0x1D) { return 0; }        // iload_0-3
        if (op >= 0x22 && op <= 0x25) { return 0; }        // fload_0-3
        if (op >= 0x2A && op <= 0x2D) { return 0; }        // aload_0-3
        if (op == 0x2E || op == 0x30 || (op >= 0x32 && op <= 0x35)) { return 0; }   // i/f/a/b/c/s aload
        if (op >= 0x60 && op <= 0x72 && (op & 1) == 0) { return 0; }   // i*/f* add/sub/mul/div/rem (even opcodes)
        if (op == 0x74 || op == 0x76) { return 0; }        // ineg / fneg
        if (op == 0x78 || op == 0x7A || op == 0x7C || op == 0x7E || op == 0x80 || op == 0x82) { return 0; }  // i shifts/logic
        if (op == 0x86 || op == 0x88 || op == 0x89 || op == 0x8B || op == 0x8E || op == 0x90) { return 0; }  // i2f,l2i,l2f,f2i,d2i,d2f
        if (op >= 0x91 && op <= 0x98) { return 0; }        // i2b/i2c/i2s / lcmp/fcmp/dcmp
        if (op == 0xBB || op == 0xC0 || op == 0xC1 || op == 0xC5) { return 0; }     // new/checkcast/instanceof/multianewarray
        return -1;                                         // stores, pop*, returns, branches, put*, void: no push
    }

    private boolean returnIsWide(int refCp)
    {
        int k = ClassReader.descReturnKind(classBytes, ClassReader.refDescOff(classBytes, cpOff, refCp));
        return k == 'J' || k == 'D';
    }
    private boolean fieldIsRef(int fieldCp)
    {
        return fieldIsRef(classBytes, cpOff, fieldCp);
    }

    /** Whether a store to the Fieldref at {@code fieldCp} gets the write barrier: its descriptor is a class or an
     *  array -- which includes the unboxed {@code magic} types, as Baseline has always decided it. */
    public static boolean fieldIsRef(byte[] classBytes, int[] cpOff, int fieldCp)
    {
        int off = ClassReader.refDescOff(classBytes, cpOff, fieldCp);
        int c = ClassReader.u1(classBytes, off + 2);
        return c == 'L' || c == '[';
    }

    private boolean fieldIsWide(int fieldCp)
    {
        int off = ClassReader.refDescOff(classBytes, cpOff, fieldCp);   // descriptor Utf8 (u2 length, then bytes)
        int c = ClassReader.u1(classBytes, off + 2);                    // first field-descriptor char
        return c == 'J' || c == 'D';
    }

    /**
     * O5-2 deoptimization: the pseudo-op a deopt resume body's prologue is built from (impdep1, which no class file
     * may contain). {@code 0xFE kind k_hi k_lo} pushes captured value {@code k} of the deoptimizing task, a value of
     * {@code kind} (one of the DEOPT_* below), through {@link Symbols#DEOPT_VALUE}.
     */
    public static final int DEOPT_OP = 0xFE;
    public static final int DEOPT_I = 1;
    public static final int DEOPT_J = 2;
    public static final int DEOPT_F = 3;
    public static final int DEOPT_D = 4;
    public static final int DEOPT_A = 5;

    public static int opLen(int op, byte[] code, int pos)
    {
        if (op == DEOPT_OP)
        {
            return 4;
        }
        // 2-byte: bipush/ldc/iload/lload/aload/fload/dload/istore/lstore/astore/fstore/dstore/newarray
        if (op == 0x10 || op == 0x12 || op == 0x15 || op == 0x16 || op == 0x19 || op == 0x17 || op == 0x18
            || op == 0x36 || op == 0x37 || op == 0x3A || op == 0x38 || op == 0x39 || op == 0xBC)
        {
            return 2;
        }
        if (op == 0xB9 || op == 0xBA)                        // invokeinterface (idx,count,0) / invokedynamic (idx,0)
        {
            return 5;
        }
        // 3-byte: sipush/ldc_w/ldc2_w/iinc/if*/goto/get-put static-field/invoke*/new/anewarray/checkcast/instanceof
        if (op == 0x11 || op == 0x13 || op == 0x14 || op == 0x84 || op == 0x99
            || op == 0x9A || op == 0x9B || op == 0x9C || op == 0x9D || op == 0x9E
            || op == 0x9F || op == 0xA0 || op == 0xA1 || op == 0xA2 || op == 0xA3
            || op == 0xA4 || op == 0xA5 || op == 0xA6 || op == 0xA7 || op == 0xB2 || op == 0xB3 || op == 0xB4
            || op == 0xB5 || op == 0xB6 || op == 0xB7 || op == 0xB8 || op == 0xBB
            || op == 0xBD || op == 0xC0 || op == 0xC1 || op == 0xC6 || op == 0xC7)   // ifnull / ifnonnull (3-byte)
        {
            return 3;
        }
        if (op == 0xAA)                                     // tableswitch
        {
            int p = pos + 1 + ((4 - ((pos + 1) & 3)) & 3);
            return (p + 12 + (s4(code, p + 8) - s4(code, p + 4) + 1) * 4) - pos;
        }
        if (op == 0xAB)                                     // lookupswitch
        {
            int p = pos + 1 + ((4 - ((pos + 1) & 3)) & 3);
            return (p + 8 + s4(code, p + 4) * 8) - pos;
        }
        if (op == 0xC4)                                     // wide (iinc = 6, else 4)
        {
            return (code[pos + 1] & 0xFF) == 0x84 ? 6 : 4;
        }
        // goto_w / jsr_w: a 4-byte branch offset. Absent here, opLen fell through to 1, and EVERY scan that
        // steps bytecode with it (isNonLeaf, maxLocalSlotUsed) would desync on the rest of the method --
        // which is why computeDepths and the dead-code skip each carry their own `len = 5` special case.
        if (op == 0xC8 || op == 0xC9)
        {
            return 5;
        }
        if (op == 0xC5)                                     // multianewarray: index(2)+dims(1)
        {
            return 4;
        }
        return 1;
    }

    private static void set64(CodeBuffer cb, int rd, long v)
    {
        cb.emitAll(A64Enc.loadImm64(rd, v));
    }

    /** ldc/ldc_w: int constant, or a String literal interned as a byte[] object. */
    private void ldc(CodeBuffer cb, int cpIndex)
    {
        if (cpTag[cpIndex] == ClassReader.TAG_STRING)
        {
            int r = pushReg();
            symbols.string(cb, r, cpIndex);
        }
        else if (cpTag[cpIndex] == ClassReader.TAG_INTEGER || cpTag[cpIndex] == 4)
        {
            loadConst(cb, ClassReader.intValue(classBytes, cpOff, cpIndex));   // Integer or Float (32-bit bits)
        }
        else if (cpTag[cpIndex] == 7)                                          // CONSTANT_Class: a class literal (X.class)
        {
            int r = pushReg();
            symbols.classLiteral(cb, r, cpIndex);
        }
        else if (cpTag[cpIndex] == 15 || cpTag[cpIndex] == 16 || cpTag[cpIndex] == 17)
        {
            ldcDynamic(cb, cpIndex);                                           // MethodHandle / MethodType / Dynamic
        }
        else
        {
            symbols.fail(Symbols.FAIL_LDC_CONST, cpIndex, 0);
        }
    }

    private static int u2(byte[] b, int i)
    {
        return ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF);
    }
    private static int s2(byte[] b, int i)
    {
        return (short) u2(b, i);
    }

    // ---- constructor + method-body compile entry (the core/driver split, M5.4.5) ----

    public Baseline(byte[] classBytes, int[] cpOff, int[] cpTag, Symbols symbols)
    {
        this.classBytes = classBytes;
        this.cpOff = cpOff;
        this.cpTag = cpTag;
        this.symbols = symbols;
    }

    /** Set the method's exception table (parallel arrays) before {@link #compileBody}. */
    public void setExceptionTable(int[] startPc, int[] endPc, int[] handlerPc, int[] catchType, int n)
    {
        this.exStartPc = startPc;
        this.exEndPc = endPc;
        this.exHandlerPc = handlerPc;
        this.exCatchType = catchType;
        this.exCount = n;
    }

    // Handler machine-PC ranges (bytecode -> word index), filled by compileBody for
    // the driver to zip with catch classes into its HandlerRange table.
    private int[] hStartW;
    private int[] hEndW;
    private int[] hHandlerW;

    // Bytecode-index -> machine word offset (from method start), filled by compileBody. bcToWord[bci] is the
    // word offset of the first instruction of the bytecode at bci, or -1 for non-instruction-boundary bytes /
    // unreached code. The stack-trace resolver inverts it: PC -> word offset -> bci -> source line (via the
    // classfile LineNumberTable). Same array the branch fixups use; captured here for the driver.
    private int[] lastBcToWord;

    public int frameSize() { return frameSize; }

    /** A synchronized method compiled with no per-call record: the frame offset of the slot that holds its monitor
     *  (local 0) from its entry to its return, for the unwinder to release it by; -1 for every other method. */
    public int syncSlotOffset() { return syncInline ? localMem(0) : -1; }

    /** Whether compileBody appends a reference map (default yes). The metal loader's sizing pass turns it off: it
     *  only measures the code, and on cores 1-3 every allocation it makes is never reclaimed. */
    public void setGcMaps(boolean on) { gcMaps = on; }

    /** Without a map ({@link #setGcMaps} off): still record the notes a map needs, and keep them
     *  ({@link #mapInputs}) so the map can be built later. */
    public void setMapNotes(boolean on)
    {
        mapNotes = on;
    }

    private boolean mapNotes;
    private MapInputs mapInputs;

    /** After a compile with {@link #setMapNotes}: the deferred map's inputs, or null (no map wanted). */
    public MapInputs mapInputs()
    {
        return mapInputs;
    }

    /** A relocatable compile (see {@link CodeBuffer#relocatable}): the body is compiled at base 0. */
    public void setRelocatable(boolean on)
    {
        relocatable = on;
    }

    private boolean relocatable;

    /** After a relocatable compile: whether something read the base the fixups do not cover. */
    public boolean baseRead()
    {
        return curCb != null && curCb.baseRead;
    }
    private boolean gcMaps = true;

    /** Word offset of this body's reference map ({@link RefMaps}), after its last instruction; 0 = none. */
    public int gcMapWord() { return gcMapWord; }
    private int gcMapWord;
    /** Framed, calling methods the reference-map dataflow could not model (jsr/ret, an unknown form): no map. */
    public static int gcMapsUnsolved;
    /** Words of code, and of reference map after it, over every body that got a map (the map's cost). */
    public static long gcMapCodeWords;
    public static long gcMapWords;

    /** Number of locals held in callee-saved x19.. (so unwind can restore a handler's pre-try locals). */
    public int regLocals() { return regLocals; }

    /** Whether this frame saved LR at [sp+0] -- which is also what puts its saved locals at [sp+8+k*8]. The
     *  unwinder reads them at that fixed offset, so a frame WITHOUT it must not be described as having any:
     *  image code has implicitChecks() off, so a leaf java.base method is saveLR=false with localSaveBase=0,
     *  and reading its locals at +8 hands back the next slot. Such a frame can never be an intermediate
     *  popped frame anyway -- it makes no calls, and athrow makes a method non-leaf. */
    public boolean savesLR() { return saveLR; }
    public int handlerCount() { return exCount; }
    public int handlerStartWord(int i) { return hStartW[i]; }
    public int handlerEndWord(int i) { return hEndW[i]; }
    public int handlerWord(int i) { return hHandlerW[i]; }
    public int[] bcToWord() { return lastBcToWord; }

    /** Whether the last body compiled in DEEP mode: its actual peak operand depth (computeDepths, one entry per
     *  value -- a long is ONE, not javac's two max_stack slots -- plus lowering transients) exceeded OP_MAX. */
    public boolean deepStack() { return deepStack; }

    /**
     * Compile one method body to A64 words at absolute {@code base}; {@code isEntry}
     * means frameless. Frame size and handler word-ranges are read back via the
     * accessors above. The exception table must already be set.
     */
    public int[] compileBody(byte[] code, int descOff, boolean isStatic, int maxLocals, long base, boolean isEntry)
    {
        return compileBody(code, descOff, isStatic, false, maxLocals, base, isEntry);
    }

    public int[] compileBody(byte[] code, int descOff, boolean isStatic, boolean isSynchronized,
                             int maxLocals, long base, boolean isEntry)
    {
        this.isEntry = isEntry;
        this.maxLocals = maxLocals;
        // GATED ON implicitChecks(), i.e. METAL JIT ONLY, for the same reason the null/bounds/cast checks are:
        // the writer's baked closure is trusted VM-adjacent code that must not block. The one baked
        // instance-synchronized method is guestsrc Throwable.fillInStackTrace, which sits ON THE EXCEPTION
        // PATH -- and VMScheduler.monEnter can block and YIELD, so acquiring there hands the scheduler a
        // yield in the middle of an unwind. That is what the first cut did, and the demo suite died three
        // set-pieces in with a Thread whose Type read as garbage.
        this.isSync = isSynchronized && !isEntry && symbols.implicitChecks();
        // A STATIC synchronized method locks its own Class object, so it needs a world that can NAME one.
        // The query is here rather than at the emit because a synchronized method is never a leaf and the
        // frame must be sized for the helper call before the prologue is written. Answering 0 means compile
        // it unsynchronized and SAY SO -- an acquire with no nameable monitor could never be paired with a
        // release, and an unpaired release pops a record belonging to an OUTER frame.
        if (isSynchronized && isStatic && !isEntry)
        {
            syncStaticSeen += 1;         // ... counted BEFORE the gates, so 0 means the flag never arrived
        }
        if (this.isSync && isStatic && symbols.selfClassMonitor() == 0L)
        {
            this.isSync = false;
            syncStaticSkipped += 1;      // measured, not silently dropped -- see emitSyncEnter
        }
        this.syncInline = this.isSync && !isStatic && !ThinLock.storesLocal0(code);
        // A SYNCHRONIZED METHOD IS NEVER A LEAF, whatever its bytecode says: this compiler is about to add
        // the monitor calls. Getting this wrong is not a missed optimisation -- a leaf saves no LR and gets
        // NO operand spill area (spillWords = 0), so emitSyncExit's spillLive would write outside the frame
        // and the helper's return would come back to a clobbered x30.
        // Stop polls are the same trap: emitStopPoll adds a helper CALL the bytecode does not show, so a method that
        // gets one is no leaf either. As a leaf it saved no LR, and while no stop was pending the call never ran --
        // so it measured fine; the first time a stop was pending ANYWHERE, every polled leaf loop's helper call
        // overwrote x30 and its `ret` jumped back into its own body (the Pi went silent, 2026-11-14).
        // Yieldpoints (S3) share the loop headers, and the same trap: a poll is a call, so a method with a loop is
        // never a leaf while it polls. A method with no loop keeps its leaf status -- it gets no prologue poll either,
        // since a leaf runs for a bounded time and returns.
        this.stopPollsOn = !isEntry && symbols.implicitChecks() && symbols.stopPolls() && symbols.stopCellAddr() != 0L;
        this.hotCell = isEntry || uninterruptible() ? 0L : symbols.counterCell();
        this.yieldPolls = !isEntry && symbols.yieldCellAddr() != 0L && !uninterruptible();
        loopHeaders = stopPollsOn || yieldPolls ? loopHeaders(code) : null;
        if (loopHeaders != null && !anyTrue(loopHeaders))
        {
            loopHeaders = null;                  // no loop: no poll, and the method may stay a leaf
        }
        this.nonLeaf = isNonLeaf(code) || this.isSync || loopHeaders != null;
        this.saveLR = !isEntry && nonLeaf;
        // Every local of a framed method lives in the frame (see localMem); only the frameless entry keeps its
        // first LOC_MAX in x19..x28 (it has no frame -- and a local past those would be a compile failure there).
        this.locMax = isEntry ? LOC_MAX : 0;
        this.regLocals = maxLocals < locMax ? maxLocals : locMax;
        this.overflowLocals = maxLocals > locMax ? maxLocals - locMax : 0;
        // frame: [LR?][saved local regs: none since S1][locals][operand spill area]
        this.localSaveBase = saveLR ? 8 : 0;
        this.overflowBase = localSaveBase + regLocals * 8;
        this.spillBase = overflowBase + overflowLocals * 8;
        // Pre-pass: the ACTUAL peak operand depth (not the DECLARED max_stack, which is often larger than a
        // method ever reaches). Only when the real peak exceeds OP_MAX does the operand stack spill to memory;
        // shallow methods stay register-only and byte-identical. The spill area (opStackBase) doubles as the
        // call-preservation area (spillLive), sized to the peak for deep methods, OP_MAX otherwise.
        int needLocals = maxLocalSlotUsed(code);
        if (needLocals > maxLocals)
        {
            symbols.reportLocalsUndersized(needLocals, maxLocals);
        }
        this.reachDepth = computeDepths(code);   // depth[pc] >= 0 iff pc is reachable (control-flow pre-pass)
        this.deepStack = maxActualDepth > OP_MAX;
        if (deepStack && isEntry)
        {
            symbols.fail(Symbols.FAIL_STACK_OVERFLOW, maxActualDepth, 0);   // frameless entry can't spill; unexpected
        }
        this.opStackBase = spillBase;
        this.outArgsSlots = maxOutgoingOverflow(code);
        // +OPSTACK_MARGIN: the exception-search path (throwStored) pushes a few synthetic temporaries (exc/pc/sp,
        // or obj/catchType) ABOVE the current depth, beyond what computeDepths (which sees only normal flow) counts.
        this.opStackSlots = deepStack ? maxActualDepth + OPSTACK_MARGIN : 0;
        int spillWords = deepStack ? opStackSlots : ((!isEntry && nonLeaf) ? OP_MAX : 0);
        this.outArgsBase = opStackBase + spillWords * 8;
        // The check applies only to a method that does NOT own local slot 2: one that does saves and restores
        // x21 itself, so it cannot be the violator. Two extra words: the entry snapshot, and somewhere to park
        // the return value across the report call.
        this.csCheck = symbols.checkX21() && !isEntry && saveLR && maxLocals <= 2;
        this.csId = (int) (base & 0xFFFF);              // stable across the size and emit passes
        this.csBase = outArgsBase + outArgsSlots * 8;
        int savedWords = (saveLR ? 1 : 0) + regLocals + overflowLocals + spillWords + outArgsSlots
                + (csCheck ? 2 : 0);
        this.frameSize = isEntry ? 0 : A64Enc.align16(savedWords * 8);
        sp = 0;
        for (int r = 0; r < OP_MAX; r++)
        {
            regHolds[r] = -1;
        }

        CodeBuffer cb = new CodeBuffer(base);
        cb.relocatable = relocatable;
        this.curCb = cb;
        spillN = 0;
        trN = 0;
        if (hotCell != 0L)
        {
            // O4-2b: the patchable entry. A counted body's first word is a NOP that a recompile turns into
            // `B <opt body>` ("not entrant", HotSpot). NOP -> B is in the ARM ARM's set of instructions another
            // core may be executing while they are rewritten (B2.2.5, concurrent modification and execution),
            // which an arbitrary prologue instruction is not -- the reason HotSpot's AArch64 prologue starts with
            // a NOP too.
            cb.emit(A64Enc.nop());
        }
        if (!isEntry)
        {
            emitPrologue(cb, descOff, isStatic);
        }
        stackCheckBranch = -1;               // per method: an abandoned compile must not leave its index behind
        if (!isEntry && saveLR && symbols.implicitChecks() && !uninterruptible())
        {
            emitStackCheck(cb, code.length); // before the monitor: a synchronized method never throws holding it
        }
        emitSyncEnter(cb, isStatic);         // ACC_SYNCHRONIZED: after the prologue (slot 0 = this), before bci 0
        if (yieldPolls && saveLR)
        {
            emitYieldPoll(cb, true);         // the prologue yieldpoint: arguments are in their frame slots by now
        }
        if (hotCell != 0L && saveLR)
        {
            emitHotCount(cb, true);          // O4-2: an invocation
        }

        farBranches = code.length > FAR_BRANCH_BYTECODE;
        fusionBlocked = fusionBlocked(code);
        int[] bcToWord = new int[code.length];
        // Drive sp from the control-flow pre-pass at EVERY reachable bytecode, not just at branch targets
        // recorded so far. A loop header reached linearly before its back-edge is compiled would otherwise carry
        // a stale sp (the recordDepth for that edge hasn't run yet) -- and if its linear predecessor is dead/
        // skipped, that stale sp underflows. reachDepth[pc] is the sound operand depth entering pc (>=0 reachable,
        // -1 dead); seeding bcDepth with it makes recordDepth a consistency check rather than the sole source.
        bcDepth = reachDepth;
        for (int k = 0; k < code.length; k++)
        {
            bcToWord[k] = -1;
        }
        int pos = 0;
        boolean prevFalls = true;
        while (pos < code.length)
        {
            bcToWord[pos] = cb.wordCount();
            curBcWord = cb.wordCount();
            // Skip UNREACHABLE (dead) bytecode: javac emits cleanup stores after a goto/return/athrow in
            // finally/synchronized patterns that no edge reaches. Compiling it linearly would run the operand
            // model with a stale/empty sp and underflow on those stores. reachDepth (the control-flow pre-pass)
            // marks it; nothing branches into it (a branch target has reachDepth >= 0), so dropping it is safe.
            if (reachDepth[pos] < 0)
            {
                int dop = code[pos] & 0xFF;
                int dlen = (dop == 0xC8 || dop == 0xC9) ? 5 : opLen(dop, code, pos);
                pos += dlen < 1 ? 1 : dlen;
                prevFalls = false;               // no reachable fall-through emerges from skipped code
                continue;
            }
            if (bcDepth[pos] >= 0)
            {
                // Merge point (branch target / handler / label reached by fall-through). Normalise the deep
                // operand stack to memory so every incoming edge agrees: if the linear predecessor falls in
                // here, flush its live registers first; then invalidate so reads reload from memory.
                if (deepStack)
                {
                    if (prevFalls)
                    {
                        // THE FALL-THROUGH EDGE'S FLUSH BELONGS TO THAT EDGE, so the label goes AFTER it. It was
                        // bound before it, and every BRANCH to this point ran the flush too -- storing registers
                        // its own edge had left stale over memory that branch had just made canonical. MEASURED
                        // (frames/GC arc S7-2): `x = c ? new ArrayList<>() : null` in a deep method --
                        // `str x9, [slot0]; bl ArrayList.<init>; b L2; L1: mov x9, #0; L2: str x9, [slot0]` --
                        // stored whatever x9 held after the call over the new object. ArrayList.<init> happened
                        // to leave `this` in x9; the write barrier's scratch use of that register exposed it as
                        // a null list in SwitchBootstraps (IndyProbe's enum switches).
                        syncOut(cb);
                        bcToWord[pos] = cb.wordCount();
                        curBcWord = cb.wordCount();
                    }
                    syncIn(cb);
                    if (isHandlerPc(pos))
                    {
                        // A HANDLER RECEIVES THE EXCEPTION IN A REGISTER, NOT IN MEMORY. syncIn has just
                        // declared every operand register invalid, so the handler's first read of slot 0 would
                        // load the frame spill slot -- which NO ONE WROTE on the cross-method path.
                        //
                        // The inline path (emitCatch) spills it and got away with this; an exception thrown by
                        // a CALLEE arrives through VM.unwind -> Magic.resume, which only sets the register. The
                        // handler then read whatever that slot last held: a previous exception (the probe's
                        // catch returned another method's message), `this` (picocli's parse, which then passed
                        // it to maybeThrow and threw a non-Throwable), or garbage (an undefined instruction).
                        //
                        // BOTH paths deliver it in x9, which IS slot 0's register (OP_BASE + 0 % OP_MAX), so
                        // recording that residency is all it takes -- no store, no new convention.
                        regHolds[0] = 0;
                    }
                }
                sp = bcDepth[pos];    // merge point: adopt the branch-edge depth
            }
            if (loopHeaders != null && loopHeaders[pos] && sp == 0)
            {
                if (stopPollsOn)
                {
                    emitStopPoll(cb, pos);         // a stoppable program: see emitStopPoll
                }
                if (yieldPolls)
                {
                    emitYieldPoll(cb, false);      // a loop's yieldpoint: see emitYieldPoll
                }
                if (hotCell != 0L)
                {
                    osrBci = pos;
                    emitHotCount(cb, false);       // O4-2: a back edge
                    osrBci = -1;
                }
            }
            int op = code[pos] & 0xFF;
            curPos = pos;                          // so wide-sensitive lowerings (dup2/pop2) can read wideTop[pc]
            pos += step(op, code, pos, cb);
            prevFalls = fallsThrough(op);
        }

        for (int fi = 0; fi < fixupCount; fi++)
        {
            Fixup f = fixups[fi];
            int target = bcToWord[f.targetBc];
            if (target < 0)
            {
                symbols.fail(Symbols.FAIL_BRANCH_TARGET, f.targetBc, 0);
            }
            if (!branchReaches(f.kind, target - f.wordIndex))
            {
                symbols.fail(Symbols.FAIL_BRANCH_RANGE, f.targetBc, target - f.wordIndex);   // never an encoder throw
            }
            cb.set(f.wordIndex, encodeBranch(f, target - f.wordIndex));
        }
        emitStackCheckTail(cb);                    // cold, map-free: after every bytecode's code
        int codeWords = cb.wordCount();
        hStartW = new int[exCount];
        hEndW = new int[exCount];
        hHandlerW = new int[exCount];
        for (int k = 0; k < exCount; k++)
        {
            hStartW[k] = bcToWord[exStartPc[k]];
            hEndW[k] = exEndPc[k] < code.length ? bcToWord[exEndPc[k]] : codeWords;
            hHandlerW[k] = bcToWord[exHandlerPc[k]];
        }
        lastBcToWord = bcToWord;                         // capture for the stack-trace resolver (PC -> bci -> line)
        // The reference map (frames/GC arc S2) rides after the last instruction, so it lives and dies with the
        // code. Only a framed method that calls has a site; the frameless entry keeps its locals in registers.
        gcMapWord = 0;
        mapInputs = null;
        if (!gcMaps && mapNotes && saveLR && !isEntry)
        {
            // deferred (vm.LazyMaps): keep exactly what RefMaps would have been handed, for a map built later
            int nLoc = needLocals > maxLocals ? needLocals : maxLocals;
            int opSlots = deepStack ? opStackSlots : OP_MAX;
            if (maxActualDepth + OPSTACK_MARGIN > opSlots)
            {
                opSlots = maxActualDepth + OPSTACK_MARGIN;
            }
            mapInputs = new MapInputs(code, nLoc, opSlots, exStartPc, exEndPc, exHandlerPc, exCount, descOff, isStatic,
                                      bcToWord, overflowBase, spillBase, outArgsBase, outArgsSlots, spillW, spillD,
                                      spillN, trW0, trW1, trSlot, trN);
        }
        if (gcMaps && saveLR && !isEntry)
        {
            int nLoc = needLocals > maxLocals ? needLocals : maxLocals;
            int opSlots = deepStack ? opStackSlots : OP_MAX;     // the whole spill area, so the shadow check
            if (maxActualDepth + OPSTACK_MARGIN > opSlots)       //   can tell a stale spill slot from a frame word
            {
                opSlots = maxActualDepth + OPSTACK_MARGIN;
            }
            RefMaps rm = new RefMaps(classBytes, cpOff, cpTag, code, nLoc, opSlots,
                    exStartPc, exEndPc, exHandlerPc, exCount);
            if (rm.solve(descOff, isStatic))
            {
                gcMapWord = rm.emitMap(cb, codeWords, bcToWord, overflowBase, spillBase, outArgsBase, outArgsSlots,
                        spillW, spillD, spillN, trW0, trW1, trSlot, trN);
                if (gcMapWord != 0)
                {
                    gcMapCodeWords += codeWords;
                    gcMapWords += cb.wordCount() - codeWords;
                }
            }
            else
            {
                gcMapsUnsolved += 1;
            }
        }
        return cb.toWords();
    }

    // ----- prologue / epilogue --------------------------------------------
    private void emitPrologue(CodeBuffer cb, int descOff, boolean isStatic)
    {
        if (frameSize > 0)
        {
            addConst(cb, 31, -frameSize);    // sub sp, sp, #frame
        }
        if (saveLR)
        {
            cb.emit(A64Enc.strx(30, 31, 0));    // str x30, [sp]
        }
        for (int i = 0; i < regLocals; i++)              // only the register-backed ones
        {
            frameStore(cb, LOC_BASE + i, localSaveBase + i * 8);
        }
        if (csCheck)
        {
            frameStore(cb, 21, csBase);        // x21 as this method FOUND it (it does not own it)
            symbols.reportX21Site(csId);
        }
        // instance methods receive `this` as x0 -> slot 0; each parameter is one
        // argument register (long/double included), stepping its local slots wide.
        // Beyond MAX_ARG_REGS the caller passes x0..x14 by value and x15 as a pointer to the rest (see
        // marshalArgsFromMemory). Read them here, in the prologue, before anything can touch x15 -- the moves
        // below target x19.. (register locals) or the frame, so it survives the whole loop.
        int total = ClassReader.descParamCount(classBytes, descOff) + (isStatic ? 0 : 1);
        int regArgs = total > MAX_ARG_REGS ? ARG_REGS_WITH_PTR : MAX_ARG_REGS;
        int arg = 0;
        int slot = 0;
        prologueArgRegs = 0;
        if (!isStatic)
        {
            if (inReg(0))
            {
                cb.emit(A64Enc.movReg(localReg(0), 0));
            }
            else
            {
                frameStore(cb, 0, localMem(0));
            }
            argSlot[0] = 0;
            prologueArgRegs = 1;
            arg = 1;
            slot = 1;
        }
        int p = descOff + 2 + 1;                         // past u2 length and '('
        while (ClassReader.u1(classBytes, p) != ')')
        {
            int from = arg;
            if (arg >= regArgs)
            {
                from = ARG_TMP_REG;                      // x16 = the incoming argument, loaded via x15
                cb.emit(A64Enc.ldrx(ARG_TMP_REG, ARG_PTR_REG, (arg - regArgs) * 8));
            }
            if (inReg(slot))
            {
                cb.emit(A64Enc.movReg(localReg(slot), from));
            }
            else
            {
                frameStore(cb, from, localMem(slot));
            }
            if (arg < regArgs)
            {
                argSlot[arg] = slot;
                prologueArgRegs = arg + 1;
            }
            arg++;
            int q = p;
            while (ClassReader.u1(classBytes, q) == '[')  // array prefixes fold into the element
            {
                q++;
            }
            int elem = ClassReader.u1(classBytes, q);
            // Only a BARE long/double is category-2 (2 local slots). An ARRAY of long/double ([J / [D) is a
            // reference -> 1 slot; treating it as 2 shifted every later parameter's local slot by one register,
            // so the prologue and body disagreed (e.g. seedDepth(int[], long[] mask, int[], ...) read garbage
            // and looped forever). Real bug behind the #43 loadGuest hang -- NOT a deep-operand-spill defect.
            boolean bareWide = (q == p) && (elem == 'J' || elem == 'D');
            slot += bareWide ? 2 : 1;
            if (elem == 'L')
            {
                while (ClassReader.u1(classBytes, q) != ';')
                {
                    q++;
                }
            }
            p = q + 1;
        }
    }
}
