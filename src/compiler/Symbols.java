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

import asm.CodeBuffer;

/**
 * The seam between the baseline compiler's code generation and symbol resolution
 * (PLAN.md §M5.4.2).
 *
 * <p>Every symbolic reference the compiler emits — a call, or an address load for a
 * TIB, a Type, a static field or an interned string — flows through here. The
 * compiler names the target by <em>constant-pool index</em> (or, for its own
 * synthesised runtime calls, by a helper id), never by a resolved string or
 * address, because the two contexts resolve it differently and at different times:
 *
 * <ul>
 *   <li>the <b>writer</b> can't know an address until layout, so its implementation
 *       emits a placeholder and records the site for {@code ImageBuilder} to
 *       relocate — keeping the {@code String} keys and record lists on its side;</li>
 *   <li>the <b>metal</b> JIT has already loaded its dependencies, so its
 *       implementation emits the resolved address immediately, straight from the
 *       loader's registries.</li>
 * </ul>
 *
 * With resolution behind this interface, the code generation above it is identical
 * in both worlds — which is what lets one compiler serve both (M5.4.4). Each method
 * emits into {@code cb}; the compiler has already set up the calling convention
 * around the call (argument moves, operand spill) and continues after it.
 */
public interface Symbols
{
    // Synthesised runtime helpers the compiler calls that are not in any classfile.
    int HEAP_ALLOC = 0;         // vm/Heap.alloc(I)Lmagic/Address;
    int HEAP_ALLOC_ARRAY = 1;   // vm/Heap.allocArray(II)Lmagic/Address;
    int GC_COLLECT = 2;         // vm/VM.gcCollect(J)V
    int INSTANCE_OF = 3;        // vm/VM.instanceOf(Lmagic/ObjectReference;Lmagic/Address;)I
    int CHECK_CAST = 4;         // vm/VM.checkCast(Lmagic/ObjectReference;Lmagic/Address;)J
    int UNWIND = 5;             // vm/VMUnwind.unwind(Lmagic/ObjectReference;Lmagic/Address;Lmagic/Address;)V
    // Scheduler helpers reachable from JIT-loaded guest code (the mini java.base runtime).
    int SPAWN = 6;              // vm/VM.startThread(J)V  — start a task running a Runnable
    int SEM_WAIT = 7;           // vm/VM.semWait(I)V
    int SEM_POST = 8;           // vm/VM.semPost(I)V
    int SLEEP_MS = 9;           // vm/VM.sleep(J)V
    int NEW_SEM = 10;           // vm/VM.newSem(I)I  — allocate a semaphore, return its index
    int REPORT = 11;            // vm/VM.philReport(II)V — formatted status line (no String concat on metal)
    // invokedynamic string-concat (M-B slice 1): a growable byte[] builder + a status print.
    int SC_START = 12;          // vm/VM.scStart()Lmagic/Address; -> a builder
    int SC_CHAR = 13;           // vm/VM.scChar(Lmagic/Address;I)V  — append one byte
    int SC_INT = 14;            // vm/VM.scInt(Lmagic/Address;I)V   — append an int in decimal
    int SC_END = 15;            // vm/VMConcat.scEnd(Lmagic/ObjectReference;)Lmagic/ObjectReference;    — finish -> the String
    int PRINT_STR = 16;         // vm/VM.printStr(Lmagic/ObjectReference;)V — print a mini java/lang/String's value bytes
    int SC_STR = 17;            // vm/VM.scStr(Lmagic/Address;Lmagic/ObjectReference;)V   — append a String/byte[] (slice 1b)
    int SC_LONG = 18;           // vm/VM.scLong(Lmagic/Address;J)V  — append a long in decimal (slice 1b)
    // Implicit (JVM-synthesised) exceptions: allocate the exception object the JIT throws on a failed check.
    int NEW_NPE = 19;           // vm/VM.newNpe()J    — a java/lang/NullPointerException (null deref)
    int NEW_AIOOBE = 20;        // vm/VM.newAioobe()J — a java/lang/ArrayIndexOutOfBoundsException (bad index)
    int GET_CLASS = 21;         // vm/VM.getClassOf(Lmagic/ObjectReference;)J — Object.getClass() -> the receiver's Class mirror
    int ARRAY_CLONE = 22;       // vm/VM.arrayClone(Lmagic/ObjectReference;)J — [T.clone() -> a shallow array copy (no vtable on array TIBs)
    int CAPTURE_TRACE = 23;     // vm/VMUnwind.captureTrace(Lmagic/ObjectReference;Lmagic/Address;Lmagic/Address;)V — fill exc's backtrace at the throw site (all throws)
    int NEW_ARITH = 24;         // vm/VM.newArith()J  — a java/lang/ArithmeticException (integer / or % by zero)
    // Object monitors + Thread.join: the mini java.base runtime's wait/notify/join lower to VM scheduler helpers.
    int MON_WAIT = 25;          // vm/VM.objWait(Lmagic/ObjectReference;J)V — park the current task on an object until notified
    int WATCH_RET = 49;         // vm/VM.watchRet(J)V — DEBUG: print the value a watched call returned
    int WATCH_RECV = 52;        // vm/VM.watchRecv(Lmagic/ObjectReference;J)V — DEBUG: describe a watched call's RECEIVER — its
                                // TIB, Type, class NAME and first field slots. WATCH_ARG prints a VALUE;
                                // when the question is "is this object the class we think it is", a value
                                // cannot answer it and a wrongly-typed receiver prints as a plausible number.
    int WATCH_X21 = 51;         // vm/VM.watchX21(JJ)V — DEBUG: a callee-saved register left changed
    int WATCH_ARG = 50;         // vm/VM.watchArg(J)V — DEBUG: print an ARGUMENT a watched call is passing.
                                // A SEPARATE id from WATCH_RET on purpose: with both watches armed the two
                                // print identically, and an unlabelled column of values is exactly the
                                // "instrument that conflates two things" failure this project records.
    int VIRTUAL_RESOLVE = 48;   // the late virtual-dispatch trampoline: resolve x17's site against x0's
                                //   receiver, restore the args, and tail-branch to the real method
    int MON_NOTIFY = 26;        // vm/VM.objNotify(Lmagic/ObjectReference;)V — wake one waiter on an object
    int MON_NOTALL = 27;        // vm/VM.objNotifyAll(Lmagic/ObjectReference;)V — wake every waiter on an object
    int THREAD_JOIN = 28;       // vm/VM.threadJoin(J)V    — block until a Thread's task has exited
    int STACK_TRACE = 29;       // vm/VM.threadStackTrace(JJJ)J — a StackTraceElement[] for a Thread's stack
    int ALL_THREADS = 30;       // vm/VM.allThreads()J          — a Thread[] of every live task's Thread object
    int MON_ENTER = 31;         // vm/VMScheduler.monEnter(Lmagic/ObjectReference;)V — monitorenter (real, blocking, recursive)
    int MON_EXIT = 32;          // vm/VMScheduler.monExit(Lmagic/ObjectReference;)V  — monitorexit
    int HOLDS_LOCK = 33;        // vm/VM.holdsLock(Lmagic/ObjectReference;)I — Thread.holdsLock
    int INTERRUPT = 34;         // vm/VM.interrupt(J)V          — Thread.interrupt
    int IS_INTERRUPTED = 35;    // vm/VM.isInterrupted(J)I      — Thread.isInterrupted
    int CHECK_INTR = 36;        // vm/VM.checkClearInterrupt()I — Thread.sleep interruption check (clears)
    int IS_ALIVE = 37;          // vm/VM.isAlive(J)I            — Thread.isAlive
    int JOIN_TIMED = 38;        // vm/VM.joinTimed(JJ)I         — Thread.join(Duration)
    int PARK = 39;              // vm/VM.park()V                — LockSupport.park
    int UNPARK = 40;            // vm/VM.unpark(J)V             — LockSupport.unpark
    int NEW_ASE = 41;           // vm/VM.newAse(J)J   — a java/lang/ArrayStoreException (aastore type mismatch)
    int ARRAY_STORE_OK = 42;    // vm/VM.arrayStoreOk(Lmagic/ObjectReference;Lmagic/ObjectReference;)I — 1 if a value may be aastore'd into an array, else 0
    int NEW_UNRESOLVED = 43;    // vm/VM.newUnresolved(J)J — `new` the loader cannot resolve at compile time
    int CAST_OK = 44;           // vm/VM.castOk(Lmagic/ObjectReference;Lmagic/Address;)I  — 1 if a checkcast holds, else 0 (the JIT then throws)
    int NEW_CCE = 45;           // vm/VM.newCce(Lmagic/ObjectReference;Lmagic/DataReference;)J   — a java/lang/ClassCastException (failed checkcast)
    int SET_PRIO = 46;          // vm/VMScheduler.setPriority(JI)V — Thread.setPriority (0..1024 scale)
    int GET_PRIO = 47;          // vm/VMScheduler.getPriority(J)I  — Thread.getPriority (0..1024 scale)
    // NOTE FOR THE NEXT HELPER ADDED: these ids are ONE namespace (everything MetalSymbols.helperAddr
    // switches on) but they are NOT declared in one block -- WATCH_RET/WATCH_RECV/WATCH_X21/WATCH_ARG and
    // VIRTUAL_RESOLVE sit EARLIER in this file at 48..52, above the run that ends at GET_PRIO = 47. This one
    // first shipped as 48, colliding with VIRTUAL_RESOLVE, and helperAddr tests VIRTUAL_RESOLVE first -- so
    // every negative-length throw branched into the late-virtual trampoline with the LENGTH in x0 and
    // reported `BAD RECEIVER recv=0xFFFFFFFFFFFFFFFF site=storeFence()V`, naming a method nothing had called.
    // Take the max over the WHOLE file, not the line above.
    int NEW_NASE = 53;          // vm/VM.newNase(J)J   — a java/lang/NegativeArraySizeException (newarray/anewarray)
    int DREM = 54;              // vm/VM.drem(DD)D    — frem/drem (no AArch64 remainder instruction)
    int MULTI_NEW_ARRAY = 55;   // vm/VM.multiNewArray(JIIIII)J — multianewarray (JVMS 6.5)
    int MON_ENTER_SYNC = 56;    // vm/VM.monEnterSync(Lmagic/ObjectReference;J)V — a SYNCHRONIZED METHOD's implicit monitorenter
    int MON_EXIT_SYNC = 57;     // vm/VM.monExitSync()V    — ... and its release on normal return
    int SC_BOOL = 58;           // vm/VMConcat.scBool(Lmagic/Address;I)V — append "true"/"false" (JLS 15.18.1), NOT 1/0
    int SC_DOUBLE = 59;         // vm/VMConcat.scDouble(Lmagic/Address;J)V — append a double (raw BITS in), JLS 15.18.1
    int SC_FLOAT = 60;          // vm/VMConcat.scFloat(Lmagic/Address;I)V  — ... and a float, which is NOT the same string
    // JVMS 5.5 initialization AT THE ACTIVE USE. 61 is the max over the WHOLE file + 1, per the NOTE at the
    // declaration: the ids are one namespace but NOT one contiguous block, so appending after the last line
    // picks a used number (NEW_NASE took VIRTUAL_RESOLVE's 48 exactly that way).
    int ENSURE_INIT = 61;       // vm/VM.ensureInitByName(Lmagic/Address;)V — initialize the class named by an absolute Utf8
    // The bounds check's own AIOOBE, carrying stock's message: x0 = the index, x1 = the length.
    int NEW_AIOOBE_IDX = 62;    // vm/VM.newAioobeIndex(JJ)J — "Index i out of bounds for length n"
    // Reflection.getCallerClass(): the class of a code address -- the CALL SITE in the caller of the method
    // that asked (its saved LR - 4). See Baseline.lowerGetCallerClass.
    int CALLER_CLASS = 63;      // vm/VMNatives.classAtPc(J)J — the Class mirror of the method containing a pc
    // A java.lang.invoke.MethodHandle signature-polymorphic call (invokeExact, invoke, invokeBasic, linkTo*): the
    // method-handle trampoline. Same shape as VIRTUAL_RESOLVE -- x17 = the site, x0..x15 preserved, tail-branch
    // to the target -- and its resolver reads the KIND from the site's name. See Baseline.lowerMhCall.
    int MH_INVOKE = 64;         // vm/MethodHandles.mhTramp() -> VMNatives.mhResolve(JJ)J
    // invokedynamic with a bootstrap the JIT does not lower itself: the indy trampoline (x17 = the dynamic site).
    int INDY_INVOKE = 65;       // vm/Indy.indyTramp() -> VMNatives.indyResolve(JJ)J
    // ldc of a MethodType, MethodHandle or dynamic constant: x0 = the dynamic site -> its value (object or bits).
    int LDC_CONST = 66;         // vm/VMNatives.ldcConst(J)J
    // A stoppable program's loop-header poll (Baseline.emitStopPoll): this task's pending stop error, or 0.
    int STOP_POLL = 67;         // vm/VM.stopPoll()J
    // A yieldpoint's slow path (Baseline.emitYieldPoll): this core's switch request is set -- take it here.
    int YIELDPOINT = 68;        // vm/VMScheduler.yieldpoint()V
    // O4-2: a Baseline body's hotness counter reached zero (Baseline.emitHotCount): x0 = its counter cell.
    int OPT_HOT = 69;           // vm/OptJit.hot(J)V
    // O5-2: a deopt resume body's prologue fetches captured value x0 of this task (Baseline.DEOPT_OP).
    int DEOPT_VALUE = 70;       // vm/Deopt.value(I)J
    // O5-2: an optimizing-tier trap's BL target -- the generated stub that saves x0..x30 and calls Deopt.trap.
    int DEOPT_TRAP = 71;        // VM.deoptTrapAddr (generated at boot, not a Java method)
    // O5-2 D3: a loop header's hotness count reached zero (Baseline.emitHotCount): x0 = the cell, x1 = the frame's
    // local 0, x2 = the header bci. Answers an OSR body to continue in, or 0 (stay in Baseline).
    int OPT_OSR = 72;           // vm/Osr.backEdge(JJI)J
    /** Where a prologue's stack check (sp below the task's TPIDR_EL1 limit) branches once it has popped its frame:
     *  vm/VM.stackOverflowEntry()V, which throws java/lang/StackOverflowError from the caller's call site. */
    int SOE_ENTRY = 73;         // vm/VM.stackOverflowEntry()V
    /** A {@code new}'s nursery fast path (Baseline.lowerNew): x0 = the rounded size in, the block or 0 out; clobbers
     *  only x1..x8, x16, x17. Generated at run time (vm/AllocStub), not a Java method; see {@link #fastAlloc}. */
    int ALLOC_FAST = 74;        // vm.AllocStub.addr (generated on first use)
    /** {@link #ALLOC_FAST} for {@code newarray}/{@code anewarray}: x0 = the length (checked non-negative), x1 = the
     *  element size; the array (element-size word, length, zeroed) or 0 out; the same clobbers. */
    int ALLOC_FAST_ARRAY = 75;  // vm.AllocStub.arrayAddr (generated with ALLOC_FAST)
    /** A shared throw path (the opt tier's {@code A64Select.sharedThrow}): called from a failed check's throw block,
     *  allocates the exception and throws it from the CALL SITE (x30 - 4, the caller's sp) -- one {@code bl} in place
     *  of the block's allocate / capture-trace / unwind sequence. Never returns. */
    int THROW_NPE = 76;         // vm/VM.throwNpe()V
    int THROW_AIOOBE = 77;      // vm/VM.throwAioobe()V
    /** {@link #THROW_AIOOBE} with stock's message: x0 = the index, x1 = the length ({@link #NEW_AIOOBE_IDX}). */
    int THROW_AIOOBE_IDX = 80;  // vm/VM.throwAioobeIndex(JJ)V
    /** A {@code new} of a class whose objects nearly all survive their first minor collection (the board's census,
     *  vm.Nursery): straight into the mature heap, no copy later. */
    int HEAP_ALLOC_OLD = 78;    // vm/Heap.allocTenured(I)Lmagic/Address;
    /** {@link #ALLOC_FAST} into this core's tenured buffer (a pretenured {@code new}): x0 = the rounded size in, the
     *  block or 0 out (then {@link #HEAP_ALLOC_OLD}); the same clobbers. */
    int ALLOC_FAST_OLD = 79;    // vm.AllocStub.oldAddr (generated with ALLOC_FAST)
    /** The largest block {@link #ALLOC_FAST} takes: one nursery card (vm.Nursery.CARD_SHIFT = 12), so a block
     *  spans at most one card start and the stub's crossing-map update is a single store. */
    int ALLOC_FAST_MAX = 4096;

    /**
     * The yieldpoint request word (frames/GC arc S3): one byte per core, nonzero while that core is asked to
     * reach a safepoint. Every poll loads the whole word, so a request on ANY core sends every core's polls to
     * the helper, which answers only its own byte. A fixed cell beside {@code vm/Heap.STOP_CELL}, named here
     * because the host writer bakes it into image code and cannot see {@code vm.Heap}.
     */
    long YIELD_CELL = 0x03FF_0220L;

    /**
     * The write barrier's log bitmap (frames/GC arc S7-2): one bit per 8 bytes of memory below {@link #LOG_SPAN},
     * which covers the image and every heap region (core 0's small and large regions, cores 1-3's arenas end at
     * 0x2A00_0000). A reference store {@code o.f = v} sets the bit of the object's START, once per object per
     * collection; the collector reads and clears it. An {@code aastore} logs its SLOT in {@link #SLOT_BITMAP} instead. Fixed RAM just above the arenas
     * (no firmware or device-tree use there: config.txt loads no DTB), named here because the writer bakes it into
     * image code and cannot see {@code vm.WriteBarrier}. 10.5 MiB.
     */
    long LOG_BITMAP = 0x2A00_0000L;
    long LOG_SPAN = 0x2A00_0000L;

    /**
     * A summary over the log bitmap (frames/GC arc S7-4d): one byte per 32 KiB of memory (64 bitmap words), ZERO
     * when any of its bitmap words may hold a logged bit and 0xFF when none does (zero = dirty, so the barrier
     * stores {@code wzr}). The barrier sets it on the slow path that sets a bit, so a
     * minor collection reads ~21 KiB instead of the bitmap's ~3 MiB of mostly zero words. Right after the bitmap,
     * below the nurseries.
     */
    long LOG_SUMMARY = 0x2AB0_0000L;

    /**
     * The slot log (frames/GC arc S7-4d'): the log bitmap's twin, one bit per 8 bytes below {@link #LOG_SPAN}, set by
     * the {@code aastore} barrier for the stored-into ELEMENT rather than the array. A minor collection forwards each
     * logged slot instead of scanning the whole array: the loader's method and field tables (16-32 K entries) were
     * rescanned in full whenever one young entry went in -- 8.7 M slots on the virt FrameBench run. It shares
     * {@link #LOG_SUMMARY}: a 32 MiB multiple, so {@code LOG_SUMMARY - SLOT_BITMAP/512} is one {@code movz} too.
     * Above the nurseries' scratch and the heap's crossing map. 10.5 MiB.
     */
    long SLOT_BITMAP = 0x2E00_0000L;

    /**
     * The nurseries' base ({@code vm.Nursery.BASE}): everything young lies at or above it, and nothing mature or in
     * the image does. The write barrier logs a store only when the VALUE is at or above it -- an old->young edge, the
     * only kind a minor collection needs -- so a 2 MiB multiple, tested with one {@code lsr}/{@code cmp}.
     */
    long NURSERY_BASE = 0x2AC0_0000L;

    /** Whether Baseline emits the write barrier after reference stores (frames/GC arc S7-2). */
    boolean WRITE_BARRIER = true;

    /**
     * The largest value a code address's top byte (bits 31..24) can take, for the dispatch-target guard.
     * Image code sits below {@code vm/Heap.IMAGE_CEILING == 0x02F0_0000} and the JIT arena spans
     * {@code [0x0400_0000, 0x0600_0000)} ({@code vm/Heap.CODE_BASE}/{@code CODE_LIMIT}), so a real target's top
     * byte is at most 5 — while the data heap begins at {@code vm/Heap.BASE == 0x0600_0000}, giving it a top
     * byte of 6 or more. (The fixed scratch band, 0x0300_0000-0x0400_0000, has top byte 3 and so passes; it
     * holds no vtable-reachable words.)
     *
     * <p>The guard previously tested {@code addr >> 28 == 0}, i.e. a ceiling of {@code 0x1000_0000}, which is
     * {@code Heap.LARGE_LIMIT} — the top of the LARGE-OBJECT region rather than the top of CODE. Every
     * ordinary heap pointer passed it, so a vtable slot holding a data pointer still reached the {@code blr}
     * and wild-branched. That is how {@code java/util/jar/Attributes/TestAttrsNL} faults at
     * {@code elr=0x0416_1D80}: a plausible-looking, 4-aligned, non-null word that is simply not code.
     */
    int CODE_TOP_BYTE_MAX = 5;

    /** Emit a {@code BL} to the method at Methodref/InterfaceMethodref index {@code methodCp}. */
    void call(CodeBuffer cb, int methodCp);

    /** {@link #call}, saying whether the callee takes a receiver in x0: the metal side records it for the precise
     *  stack walk, which types a link trampoline's saved arguments by the callee's descriptor (frames/GC arc S6d-2). */
    default void call(CodeBuffer cb, int methodCp, boolean hasReceiver)
    {
        call(cb, methodCp);
    }

    /** Emit a {@code BL} to a synthesised runtime helper (one of the ids above). */
    void callHelper(CodeBuffer cb, int helper);

    /** True if {@code athrow} should record the throw-site backtrace into the exception (so
     *  {@code printStackTrace()} has frames even for a same-method inline catch). Metal JIT only;
     *  the image writer's exceptions are internal and its methods carry no on-metal line info. */
    default boolean captureTraces() { return false; }

    /** True if a {@code new} should try {@link #ALLOC_FAST} before its {@code HEAP_ALLOC} call. Metal JIT only:
     *  the host writer has no stub to branch to. */
    default boolean fastAlloc() { return false; }

    /** Load into {@code reg} the TIB address of the class at {@code classCp} (for {@code new}). */
    void tib(CodeBuffer cb, int reg, int classCp);

    /** Load into {@code reg} the Type address of the class at {@code classCp}. */
    void type(CodeBuffer cb, int reg, int classCp);

    /**
     * Whether every instance of the class at {@code classCp} carries exactly that class's Type: the class is resolved
     * now (so {@link #type} loads a non-zero Type), final, and neither an interface nor an array class. A type test
     * against it is then one Type compare (the opt tier's {@code A64Select.instanceOf}). False when unsure.
     */
    default boolean exactClass(int classCp)
    {
        return false;
    }

    /**
     * Whether an invokevirtual of Methodref {@code methodCp} has one possible target for ever: the named class is final
     * (as {@link #exactClass}) and declares the method itself, so a direct {@link #call} of the same Methodref binds
     * what every dispatch would select. False when unsure.
     */
    default boolean exactVirtual(int methodCp)
    {
        return false;
    }

    /**
     * {@code java/lang/String}'s instance field offsets for the opt tier's literal compare ({@code A64Select}'s
     * {@code literalEquals}): {@code (value << 32) | coder}, or 0 when unknown (the writer's answer).
     */
    default long stringFieldOffsets()
    {
        return 0L;
    }

    /**
     * The address of the class at {@code classCp}'s pretenuring flag word, or 0 (none: the writer, or the census off).
     * A compiled {@code new} loads it at each allocation and calls {@link #HEAP_ALLOC_OLD} when it is set.
     */
    default long pretenureFlag(int classCp)
    {
        return 0L;
    }

    /** Load into {@code reg} the Class-mirror address for the CONSTANT_Class at {@code classCp} (a class literal). */
    void classLiteral(CodeBuffer cb, int reg, int classCp);

    /**
     * Materialise, in {@code reg}, the address of the ARRAY DESCRIPTOR Utf8 ({@code {u2 len}{bytes}}) named by
     * the {@code CONSTANT_Class} at {@code classCp} -- "[[I", "[[Ljava/lang/String;". {@code multianewarray}
     * is the only caller: its helper walks that descriptor to get the array TIB and the element size at EVERY
     * level, which is what makes the "fewer dimensions than the type" form ({@code new short[a][b][]}) fall
     * out rather than needing a case.
     *
     * <p>Default is a refusal, like {@link #classLiteral}: the host writer resolves array types by NAME at
     * relocation time and has no address to hand at compile time. Nothing in the bake domain uses the opcode.
     */
    default void arrayDescAddr(CodeBuffer cb, int reg, int classCp)
    {
        throw new UnsupportedOperationException("multianewarray not compiled by the host writer");
    }

    /**
     * The {@code Class} OBJECT a STATIC synchronized method locks (JVMS 2.11.10), or 0 when this world
     * cannot name one -- in which case the compiler emits NO implicit monitor for that method and counts it
     * ({@code Baseline.syncStaticSkipped}) rather than emitting an acquire it could never pair with.
     *
     * <p>Queried BEFORE the prologue, because a synchronized method is never a leaf and the frame has to be
     * sized for the helper call. {@link #emitSelfClassMonitor} then materialises the same address; the
     * mirror is cached per Type, so asking twice costs one lookup and yields the identical object.
     *
     * <p>That identity is the whole correctness argument: it is the object {@code Foo.class} and
     * {@code getClass()} answer, so a {@code static synchronized} method and a {@code synchronized
     * (Foo.class)} block exclude each other, which JVMS 2.11.10 requires.
     */
    default long selfClassMonitor()
    {
        return 0L;      // host writer: it bakes no class literals, and emits no implicit monitor either
    }

    /** Materialise {@link #selfClassMonitor} in {@code reg}. Only called when the query answered non-zero. */
    default void emitSelfClassMonitor(CodeBuffer cb, int reg)
    {
        throw new UnsupportedOperationException("static synchronized not compiled by the host writer");
    }

    /** True if the field STORE at {@code fieldCp} is being watched: the compiler precedes it with a
     *  WATCH_RET helper call printing the value stored. Debug only; the writer always answers false. */
    boolean isWatchedField(int fieldCp);

    /** True if the call at {@code methodCp} has its LAST ARGUMENT watched: the compiler precedes it with a
     *  WATCH_RET helper call printing the value about to be passed. Debug only; the writer always answers
     *  false. Watching an argument, not a return, is what names WHICH frame in a hand-off chain lost a
     *  reference -- a return watch cannot see a value that never arrived. */
    boolean isWatchedCallArgs(int methodCp);

    /** True to describe the RECEIVER of this dispatch site (see {@link #WATCH_RECV}). */
    boolean isWatchedRecv(int methodCp);

    /** Report a method whose body uses a local slot its {@code max_locals} does not cover. The prologue saves
     *  exactly {@code min(max_locals, LOC_MAX)} callee-saved registers, so a body that writes past that
     *  CORRUPTS ITS CALLER'S LOCALS and nothing else would say so. The writer is silent (its max_locals comes
     *  straight from javac); the metal JIT reports, because there max_locals arrives through loader state. */
    void reportLocalsUndersized(int needed, int declared);

    /** True while compiling a class whose LOCAL SLOT 2 is being traced: the compiler prints that local after
     *  every call, which bisects a method's calls in one run. Reading a value at two points says only THAT it
     *  was lost; reading it after each call says WHICH call lost it. Debug only; the writer answers false. */
    boolean watchLocal2();

    /** True while compiling under the x21 CALLEE-SAVED DISCIPLINE CHECK: a method that does not OWN local
     *  slot 2 snapshots x21 at entry and compares at exit, reporting if it changed. Printing the register
     *  cannot find a violator, because most frames legitimately own it; asking each frame "did you leave it
     *  as you found it?" can. Debug only; the writer answers false. */
    boolean checkX21();

    /** Name the class of a method instrumented by {@link #checkX21()}, at compile time, so a runtime id is
     *  traceable to something. Debug only; the writer does nothing. */
    void reportX21Site(int id);

    /** True if the call at {@code methodCp} is being WATCHED: the compiler follows it with a WATCH_RET
     *  helper call that prints what it returned. Debug only; the writer always answers false. */
    boolean isWatchedCall(int methodCp);

    /** True if the method ref at {@code methodCp} is {@code getClass()Ljava/lang/Class;} — intrinsified to GET_CLASS. */
    boolean isGetClass(int methodCp);

    /**
     * True if the method ref at {@code methodCp} is one of {@code java/lang/invoke/MethodHandle}'s
     * signature-polymorphic methods the VM links itself -- {@code invokeExact}, {@code invoke},
     * {@code invokeBasic} and the four {@code linkTo*} -- lowered to the MH_INVOKE trampoline rather than to an
     * ordinary call, since no method with the site's descriptor exists to call.
     */
    boolean isMhSigPoly(int methodCp);

    /**
     * The index of the DYNAMIC SITE for the invokedynamic or loadable constant at {@code cpIndex} -- what the
     * INDY_INVOKE trampoline and the LDC_CONST helper are handed. Both link through a guest linker that reads the
     * bootstrap specifier from the class file, which only the metal can do, so the writer refuses the method.
     */
    int dynSiteIndex(int cpIndex);

    /**
     * True if the invokestatic is {@code jdk.internal.reflect.Reflection.getCallerClass()} -- intrinsified to
     * the class of the asking method's own caller, which is in the asking method's frame (its saved LR).
     */
    default boolean isGetCallerClass(int methodCp) { return false; }

    /** True if the invokevirtual is {@code Class.desiredAssertionStatus()Z} (intrinsify to false). */
    default boolean isDesiredAssertionStatus(int methodCp) { return false; }

    /** True if the method ref at {@code methodCp} is an ARRAY {@code clone()} (owner starts '[') — intrinsified to ARRAY_CLONE. */
    default boolean isArrayClone(int methodCp) { return false; }

    /**
     * True if the *ref at {@code methodCp} names one of {@code java/lang/Object}'s PUBLIC methods, whatever
     * its owner.
     *
     * <p>JVMS 5.4.3.4: interface method resolution searches the interface, its superinterfaces, AND Object's
     * public methods. javac relies on that -- {@code interfaceTyped.getClass()} is emitted as an
     * {@code invokeinterface} whose owner is the INTERFACE -- and such a method has no itable slot, so
     * dispatching it through the directory indexes a slot belonging to a real interface method and calls
     * that instead. These refs must take the VIRTUAL path, where Object's methods are intrinsics or occupy
     * the prefix every vtable shares.
     */
    default boolean isObjectPublicMethod(int methodCp) { return false; }

    /**
     * Object-monitor op for an invokevirtual to {@code java/lang/Object}: 0 = none, 1 = {@code wait()V},
     * 2 = {@code wait(J)V}, 3 = {@code notify()V}, 4 = {@code notifyAll()V}. Lowered DIRECTLY to a VM helper
     * (like getClass) rather than dispatched through the vtable — wait/notify are final (never overridden),
     * and the mini Object's bodies aren't compiled, so a vtable dispatch would hit a no-op slot.
     */
    default int monitorOp(int methodCp) { return 0; }

    /**
     * Tag a freshly-allocated array (in {@code arrReg}) with its array Type, so checkcast/instanceof against an
     * array class resolve. {@code operand} is the {@code newarray} atype when {@code isRef} is false, else the
     * {@code anewarray} element-class Class-entry. A no-op where array Types don't exist (the host writer): the
     * array stays raw (element size in its header), which is all its untyped uses need.
     */
    void tagArray(CodeBuffer cb, int arrReg, int operand, boolean isRef);

    /**
     * Retype the {@code long[]} an unboxed array's {@code create} (call {@code methodCp}) just allocated, when its
     * elements are references (frames/GC arc S6b): an {@code ObjectReferenceArray} becomes an {@code Object[]} and a
     * {@code DataReferenceArray} a {@code vm.DataRefElem[]}, whose array Type marks its elements data references --
     * so the collector follows them exactly. An {@code AddressArray} stays a {@code long[]}: raw.
     */
    void tagUnboxedArray(CodeBuffer cb, int arrReg, int methodCp);

    /** Load into {@code reg} the Type address of the interface owning InterfaceMethodref {@code ifaceMethodCp}. */
    void interfaceType(CodeBuffer cb, int reg, int ifaceMethodCp);

    /** Load into {@code reg} the address of the static field at Fieldref index {@code fieldCp}. */
    void staticField(CodeBuffer cb, int reg, int fieldCp);

    /**
     * Emit a JVMS 5.5 initialization trigger for the class named by the {@code *ref} at {@code refCp}.
     * A NO-OP by default, which is what keeps the WRITER byte-for-byte identical and the self-hosting
     * fixpoint ({@code compiler: N checks}) intact -- the baked world's statics come from StaticSnapshot, so
     * nothing there is produced by running an initializer.
     *
     * <p>Emitted at the ACTIVE USES (getstatic/putstatic/invokestatic/new) because that is where the
     * specification triggers initialization, and MEASUREMENT says nothing weaker suffices: reordering the
     * pending-init drain was built and booted and does not fix it, because whatever order is chosen, some
     * constructor reads a field of a class scheduled later (see test/jdk/junit/ClinitOrderProbe).
     */
    default void initGuard(CodeBuffer cb, int refCp)
    {
    }

    /** {@link #initGuard} for a {@code CONSTANT_Class} operand -- {@code new}, whose cp index IS the class. */
    default void initGuardClass(CodeBuffer cb, int classCp)
    {
    }

    /**
     * Whether {@link #initGuard} will emit anything -- asked BEFORE it, because the guard is a call and the
     * operand stack lives in caller-saved registers, so the caller must spill around it. Emitting that spill
     * unconditionally would change the writer's codegen, so the question must be askable without the answer.
     */
    default boolean needsInitGuard(int refCp)
    {
        return false;
    }

    /** {@link #needsInitGuard} for a {@code CONSTANT_Class} operand. */
    default boolean needsInitGuardClass(int classCp)
    {
        return false;
    }

    /** Load into {@code reg} the address of the interned string at String index {@code stringCp}. */
    void string(CodeBuffer cb, int reg, int stringCp);

    /**
     * Load into {@code reg} the absolute PC of the instruction at word index
     * {@code targetWord} within this same method — a self reference (the athrow site
     * a stack unwind reports). The image and the on-metal JIT both compile at the
     * final base, so the default resolves it immediately; the metal writer compiles
     * at base 0 and relocates, so it overrides this to record the site.
     */
    default void codePc(CodeBuffer cb, int reg, int targetWord)
    {
        cb.patchAddr(cb.reserveAddr(reg), reg, cb.pcAt(targetWord));
    }

    /**
     * O4-4a: the address of the receiver-profile row for the virtual or interface call at bytecode {@code bci} of
     * the body being compiled, or 0 = do not profile it (no counter cell, the writer). The same address every time
     * it is asked for the same site of the same compile.
     */
    default long profileRow(int bci)
    {
        return 0L;
    }

    /**
     * O4-3c: called by the opt emitter before it emits an instruction that resolves through THIS pool (an inlined
     * callee's, {@code MInstr.pool}), and {@link #leavePool} after. A pool that reads a global class context (the
     * board's) makes its class current here; the writer's pools carry their class and need nothing.
     */
    default void enterPool()
    {
    }

    /** O4-3c: the partner of {@link #enterPool}: the context it changed is the caller's again. */
    default void leavePool()
    {
    }

    /**
     * Whether the core should emit implicit runtime checks (null-deref -> NullPointerException, bad array
     * index -> ArrayIndexOutOfBoundsException). Only the on-metal JIT (which has the mini exception
     * hierarchy loaded and can allocate the exception object) enables these; the image writer keeps its
     * output check-free — trusted VM/board code doesn't rely on them, and adding checks would perturb the
     * byte-for-byte self-hosting fixpoint. Default off; {@code MetalSymbols} overrides it on.
     */
    default boolean implicitChecks()
    {
        return false;
    }

    /**
     * Whether the method being compiled carries the JVMS runtime checks: null, array bounds, divide by zero,
     * negative array size, the array-store type check, and a {@code checkcast} that throws ClassCastException.
     * The board's JIT always does ({@link #implicitChecks}); the image writer answers per class
     * ({@code WriterSymbols.runtimeChecks}). Everything else {@link #implicitChecks} gates -- the dispatch guards,
     * the stack check, synchronized-method monitors, stop polls, traps -- is not part of this.
     */
    default boolean runtimeChecks()
    {
        return implicitChecks();
    }

    /**
     * The two of {@link #runtimeChecks} that test a TYPE: the array-store check and the throwing {@code checkcast}.
     * Apart from the rest because the VM's own image code cannot carry them: a string literal there is a
     * {@code byte[]} ({@code WriterSymbols.string}, the Magic.bytes contract), so a literal stored into a
     * {@code String[]} fails the check (MEASURED 2026-12-17: ArrayStoreException in
     * {@code compiler/opt/A64Select.<clinit>} at boot, the value's Type the byte[] Type). Never true where
     * {@link #runtimeChecks} is false.
     */
    default boolean typeChecks()
    {
        return runtimeChecks();
    }

    /**
     * Whether the method being compiled belongs to a program that can be STOPPED (a {@code /run} program: its
     * classes came from {@code defineClass} while the runner marked them). Then every loop header polls
     * {@link #stopCellAddr} and, when a stop is pending anywhere, asks {@link #STOP_POLL} whether it is this
     * thread's -- a call site the unwinder handles like any other, at a bytecode boundary with an empty operand
     * stack. Metal JIT only; default off.
     */
    default boolean stopPolls()
    {
        return false;
    }

    /**
     * O4-2: the hotness counter cell of the body being compiled, or 0 for none (the writer, an opt body, a method the
     * optimizing tier would not take). A cell is the count down to a recompile, then what names the method; Baseline
     * decrements it in a non-leaf body's prologue and at every loop header and calls {@link #OPT_HOT} at zero.
     */
    default long counterCell()
    {
        return 0L;
    }

    /** The word that is nonzero while any task has a stop pending ({@code vm/Heap.STOP_CELL}); 0 = none. */
    default long stopCellAddr()
    {
        return 0L;
    }

    /**
     * The yieldpoint request word ({@link #YIELD_CELL}) this world's code polls, or 0 for no yieldpoints. Polls go
     * in every framed method's prologue and at every loop header, except in a class that implements
     * {@code magic/Uninterruptible}.
     */
    /** O5-2: the {@code optdeopt=N} countdown cell the optimizing tier decrements before each call (0: off). */
    default long deoptCountdownCell()
    {
        return 0L;
    }

    /** O5-2 D3: a loop header's count calls {@link #OPT_OSR} (on-stack replacement) instead of {@link #OPT_HOT}. */
    default boolean osrOn()
    {
        return false;
    }

    /** O5-2 D2: a speculation's failing arm (a profile guard's miss, a broken CHA patch point) deoptimizes instead of
     *  dispatching. */
    default boolean deoptGuards()
    {
        return false;
    }

    default long yieldCellAddr()
    {
        return 0L;
    }

    // ----- fatal compiler diagnostics -----
    // A compiler bug or an unsupported bytecode is unrecoverable; the core reports it
    // through fail() rather than building a String message or a JDK exception, which
    // would keep the core off metal (String concat lowers to invokedynamic; java/lang
    // exceptions aren't loaded there). fail() never returns: the writer throws a rich
    // diagnostic (see WriterSymbols), the metal halts. Args carry the offending value.
    int FAIL_OPCODE = 0;            // a = opcode, b = bytecode pos
    int FAIL_LOCAL_SLOT = 1;        // a = slot
    int FAIL_STACK_NOT_EMPTY = 2;   // a = depth, b = site (0 new, 1 dropToEL1)
    int FAIL_STACK_DEPTH = 3;       // a = bytecode index
    int FAIL_NEWARRAY_ATYPE = 4;    // a = atype
    int FAIL_INTRINSIC_ID = 5;      // a = intrinsic id
    int FAIL_LDC_CONST = 6;         // a = cp index
    int FAIL_BRANCH_TARGET = 7;     // a = target bytecode index
    int FAIL_STACK_OVERFLOW = 8;    // operand stack too deep
    int FAIL_STACK_UNDERFLOW = 9;   // operand stack underflow
    int FAIL_BL_RANGE = 10;         // a = call-site addr >>12, b = target addr >>12 (bl exceeds +-128 MiB)
    int FAIL_ARG_COUNT = 11;        // a = argument count (more args than there are argument registers)
    int FAIL_BRANCH_RANGE = 12;     // a = target bytecode index, b = word displacement (past the branch's reach)

    // Sites for FAIL_STACK_NOT_EMPTY's b argument.
    int SITE_NEW = 0;
    int SITE_DROP_TO_EL1 = 1;

    /** Report an unrecoverable compile failure. Never returns. */
    void fail(int reason, int a, int b);

    // ----- symbol queries: values the lowering needs but resolves per world -----
    // These return a number rather than emitting; the writer resolves it from the
    // classfile at compile time, the metal from its loaded-class registries. Either
    // way the lowering names the target only by cp index (M5.4.4).

    /** Byte offset of the instance field at Fieldref index {@code fieldCp} within its object. */
    int fieldOffset(int fieldCp);

    /**
     * Whether Fieldref {@code fieldCp} names a {@code volatile} field. The compiler then FENCES the access
     * (JSR-133 on ARMv8: a volatile load is {@code ldr; dmb ish}, a store {@code dmb ish; str; dmb ish}). Both
     * worlds must agree, or the self-hosting fixpoint breaks; the default answers false for a symbol source
     * with no field metadata.
     */
    default boolean isVolatileField(int fieldCp, boolean isStatic)
    {
        return false;
    }

    /** Scalar allocation size (bytes) of an instance of the class at {@code classCp} (for {@code new}). */
    /**
     * Scalar instance size of the class at {@code classCp}, or a NEGATIVE value when the class cannot be
     * resolved: {@code -(site + 1)}, where {@code site} identifies the unresolved `new` for
     * {@link #NEW_UNRESOLVED} to name at runtime. Returning a size for an unresolvable class is what let a
     * `new` quietly produce an object carrying the WRONG class's TIB (see Baseline.lowerNew).
     */
    /**
     * True when an {@code invokevirtual} must dispatch through the ITABLE rather than the vtable: the receiver
     * class has no vtable slot of its own for the method but inherits it as an interface DEFAULT.
     *
     * <p>Neither flattener puts interface defaults in a class vtable (this one or the writer's), which is
     * consistent between them — and fine until a class-typed receiver names such a method. javac emits
     * {@code invokevirtual} then, resolution finds no slot, and the name+descriptor fallback returns a slot
     * belonging to an UNRELATED class: an index past the end of this receiver's TIB, read as a code pointer.
     * That is the wild branch behind {@code java/util/jar/Attributes/TestAttrsNL} — {@code attrs.forEach(...)},
     * where {@code Attributes} implements {@code Map} without overriding {@code forEach}.
     *
     * <p>Routing the call through the itable fixes it without renumbering a single vtable, which is what
     * adding defaults to both flatteners would have required — and vtable numbering is asserted equal between
     * the two worlds on every boot ({@code vtparity}).
     */
    boolean defaultDispatch(int methodCp);

    /** Load the Type of the interface declaring the inherited default named by {@code methodCp} into {@code reg}. */
    void defaultIfaceType(CodeBuffer cb, int reg, int methodCp);

    /** The method's slot within that interface's flattened method list. */
    int defaultIfaceSlot(int methodCp);

    int objectSize(int classCp);

    /**
     * Vtable slot of the virtual method at Methodref index {@code methodCp}, or {@code -1} when it cannot be
     * resolved at compile time -- the referenced class is not registered, which happens whenever a method is
     * compiled on demand after RTA has stopped looking (anything reached only reflectively).
     *
     * <p>{@code -1} rather than 0 because 0 IS a valid slot: it used to be returned for a miss, and the call
     * then dispatched through java/lang/Object's first virtual and silently returned the wrong thing. The
     * caller lowers a {@code -1} through {@link #virtualSite} + {@link #VIRTUAL_RESOLVE} instead.
     */
    int vtableSlot(int methodCp);

    /**
     * Record the unresolved virtual call site at {@code methodCp} and emit its index into the scratch register
     * the {@link #VIRTUAL_RESOLVE} trampoline reads (x17 -- outside the 16 argument registers, and already the
     * convention deferral stubs use). Only ever called when {@link #vtableSlot} answered -1.
     */
    void virtualSite(CodeBuffer cb, int methodCp);

    /**
     * Whether {@link #virtualSiteMemo} can be used: the metal JIT keeps a write-once per-site memo of the first
     * receiver Type a late virtual site resolved for and the body it resolved to. The writers have no late
     * sites ({@link #virtualSite} fails there), so they answer false.
     */
    default boolean hasVirtualSiteMemos()
    {
        return false;
    }

    /**
     * Load into {@code reg} the ADDRESS of the late virtual site {@code methodCp}'s memo word: the first receiver
     * Type ({@code body} false) or the body it resolved to ({@code body} true). Fixed width. Only called when
     * {@link #hasVirtualSiteMemos} is true.
     */
    default void virtualSiteMemo(CodeBuffer cb, int reg, int methodCp, boolean body)
    {
        throw new IllegalStateException("no virtual site memos");
    }

    /**
     * Load helper {@code helper}'s entry address into {@code reg}. Unlike {@link #callHelper} this does not
     * branch: the dispatch guard uses it to SUBSTITUTE a resolve trampoline for a null slot, so the call
     * site's own {@code blr} does the calling.
     */
    default void helperInto(CodeBuffer cb, int reg, int helper)
    {
        fail(FAIL_ARG_COUNT, helper, reg);              // only the metal JIT resolves dispatch late
    }

    /** Itable slot of the interface method at InterfaceMethodref index {@code ifaceMethodCp}. */
    int interfaceSlot(int ifaceMethodCp);

    // ----- call classification: which lowering path an invoke takes -----
    // Name identity, resolved per world (writer: String compare; metal: Utf8-offset
    // compare), so the lowering branches on a boolean rather than a String.

    /** Whether the {@code invokestatic} at {@code methodCp} is a {@code magic/Magic} intrinsic. */
    boolean isIntrinsicCall(int methodCp);

    /** Whether that intrinsic itself emits a {@code BL}/{@code BLR} (so the caller is non-leaf). */
    boolean intrinsicEmitsCall(int methodCp);

    /** The {@link Intrinsics} id of the {@code magic/Magic} intrinsic at {@code methodCp}. */
    int intrinsicId(int methodCp);

    /**
     * {@link Intrinsics#SMULH} / {@link Intrinsics#UMULH} if the {@code invokestatic} at {@code methodCp} is
     * exactly {@code java/lang/Math.multiplyHigh(JJ)J} / {@code unsignedMultiplyHigh(JJ)J}, else -1. Each is
     * DEFINED as the high 64 bits of the signed / unsigned 128-bit product, which is the A64 instruction's
     * whole contract, so the call is lowered to it rather than to stock's ~20-operation Java body.
     * {@link Intrinsics#FSQRT} if it is {@code java/lang/Math.sqrt(D)D} or {@code java/lang/StrictMath.sqrt(D)D}:
     * both are specified as the IEEE 754 correctly rounded square root, which is exactly what {@code FSQRT}
     * computes, so the result is bit-identical to stock's software {@code FdLibm.Sqrt} (a ~54-round bit loop).
     */
    int mathIntrinsicId(int methodCp);

    /** Whether the {@code invokespecial} at {@code methodCp} is a root-class {@code <init>} to skip. */
    boolean isSkippableInit(int methodCp);

    // ----- invokedynamic (string concat, M-B slice 1) -----

    /** Whether the {@code invokedynamic} at {@code idx} bootstraps via StringConcatFactory (concat). */
    boolean isConcatIndy(int idx);

    /** Utf8 body offset of the concat recipe (bootstrap arg 0) for the indy at {@code idx}. */
    int concatRecipeOff(int idx);

    /**
     * The concat's {@code SC_END} helper has left the finished {@code java/lang/String} in x0 (it chooses the coder,
     * so nothing is emitted on metal). Kept as a hook because it is where a compiler that cannot lower a concat
     * refuses: the writer never reaches this -- image code has no invokedynamic -- and the metal writer marks the
     * compile failed.
     */
    void concatResult(CodeBuffer cb);

    // ----- invokedynamic (lambda, M-B slice 1c) -----

    /**
     * Whether the {@code invokedynamic} at {@code idx} bootstraps via {@code LambdaMetafactory} in a form the
     * implementation lowers -- {@code metafactory}, or {@code altMetafactory} (a lambda cast to an
     * INTERSECTION type) whose flags tail it can honour. A form it cannot is reported as an unsupported
     * bootstrap by {@code Baseline.lowerInvokeDynamic} rather than lowered wrongly.
     */
    boolean isLambdaIndy(int idx);

    /** Instance size (bytes) of the lambda object at {@code idx} (header + captured fields). */
    int lambdaSize(int idx);

    /** Parameter count of the lambda's functional-interface method (SAM) — slice 1c handles only 0. */
    int lambdaSamArgc(int idx);

    /** Load into {@code reg} the synthetic lambda class's TIB address (building the class on the metal). */
    void lambdaTib(CodeBuffer cb, int reg, int idx);

    // ----- invokedynamic (pattern-matching switch: SwitchBootstraps.typeSwitch) -----

    /** Whether the {@code invokedynamic} at {@code idx} bootstraps via {@code SwitchBootstraps.typeSwitch}. Only
     *  the metal JIT answers true: image code has no invokedynamic. */
    default boolean isTypeSwitchIndy(int idx)
    {
        return false;
    }

    /** Number of case labels ({@code bootstrap_arguments}) of the typeSwitch indy at {@code idx}. */
    default int typeSwitchLabelCount(int idx)
    {
        return 0;
    }

    /** Constant-pool index of label {@code k} if it is a CLASS label; -2 for a PRIMITIVE-class label (a
     *  {@code ConstantBootstraps.primitiveClass} dynamic constant, which javac emits for a record component
     *  pattern such as {@code Rect(int w, int h)}); -1 for anything else (String/Integer/EnumDesc labels are not
     *  lowered yet, and the compiler fails the method by name rather than lowering them wrongly). */
    default int typeSwitchLabelClass(int idx, int k)
    {
        return -1;
    }

    /** Descriptor kind of the typeSwitch SELECTOR (its call site's first parameter): 'L'/'[' for a reference, or a
     *  primitive's char -- javac passes a record's primitive COMPONENT unboxed, e.g. {@code (II)I}. */
    default int typeSwitchSelectorKind(int idx)
    {
        return 'L';
    }

    /** The primitive descriptor char of a primitive-class label {@code k}, else 0. */
    default int typeSwitchPrimitiveLabel(int idx, int k)
    {
        return 0;
    }

    /** Load into {@code reg} the Type a selector must be an instance of to match label {@code k}: the label class,
     *  or for a primitive-class label its WRAPPER (see the metal implementation for why that is exact). */
    default void typeSwitchLabelType(CodeBuffer cb, int reg, int idx, int k)
    {
        type(cb, reg, typeSwitchLabelClass(idx, k));
    }

    // ----- invokedynamic (record ObjectMethods) -----

    /** Whether the {@code invokedynamic} at {@code idx} bootstraps via {@code ObjectMethods.bootstrap} (record). */
    boolean isRecordIndy(int idx);

    /** Emit a runtime trap for an unsupported record {@code equals}/{@code hashCode}/{@code toString}; never returns. */
    void recordTrap(CodeBuffer cb);

    /** Which record method an ObjectMethods indy implements: 1 hashCode, 2 equals, 3 toString, 0 other. */
    default int recordKind(int idx)
    {
        return 0;
    }

    /** BL the VM helper that implements record method {@code kind}. */
    default void recordCall(CodeBuffer cb, int kind)
    {
    }

}
