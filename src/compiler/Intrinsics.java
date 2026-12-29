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

/**
 * Integer ids for the {@code magic/Magic} intrinsics, shared between the two
 * halves of intrinsic handling: symbol resolution (name+descriptor &rarr; id,
 * done per world behind {@link Symbols#intrinsicId}) and the compiler's dispatch
 * (id &rarr; A64, in {@code BaselineCompiler.lowerIntrinsic}).
 *
 * <p>The point of the id is to keep the dispatch off {@code String} keys: the
 * writer can afford a {@code String} switch, but the metal has neither a
 * {@code String} switch nor {@code ldc}-string, so the shared side must branch on
 * a plain {@code int} (M5.4.4 b.4).
 */
public final class Intrinsics
{
    private Intrinsics() {}

    public static final int WFE = 0;
    public static final int ISB = 1;
    public static final int DSB = 2;
    public static final int GC = 3;
    public static final int CALL0 = 4;
    public static final int CALL2 = 5;
    public static final int CALL_N = 77;             // magic.callN(buf, argsPtr): x0..x15 <- [argsPtr..+120], blr buf, x0 result
    public static final int ERET = 6;
    public static final int DROP_TO_EL1 = 7;
    public static final int WRITE_HCR_EL2 = 8;
    public static final int WRITE_CPTR_EL2 = 9;
    public static final int WRITE_CNTHCTL_EL2 = 10;
    public static final int WRITE_CNTVOFF_EL2 = 11;
    public static final int WRITE_SCTLR_EL1 = 12;
    public static final int WRITE_SPSR_EL2 = 13;
    public static final int WRITE_ELR_EL2 = 14;
    public static final int WRITE_CPACR_EL1 = 15;
    public static final int WRITE_SP = 16;
    public static final int READ_SP = 17;
    public static final int RESUME = 18;
    public static final int STORE32 = 19;
    public static final int STORE8 = 20;
    public static final int STORE64 = 21;
    public static final int LOAD32 = 22;
    public static final int LOAD8 = 23;
    public static final int LOAD64 = 24;
    public static final int BYTES = 25;
    public static final int DC_CVAU = 26;   // clean D-cache line to PoU (JIT publish)
    public static final int IC_IALLU = 27;  // invalidate all I-cache to PoU (JIT publish)
    public static final int WRITE_VBAR_EL1 = 28;  // install EL1 exception vectors
    public static final int READ_ESR_EL1 = 29;    // exception syndrome / PC / fault address
    public static final int READ_ELR_EL1 = 30;
    public static final int READ_FAR_EL1 = 31;
    public static final int READ_MPIDR = 50;        // this core's affinity register (low 2 bits = core id)
    // Scheduler ops the JIT-loaded mini java.base runtime calls; each lowers to a BL to a VM helper.
    public static final int SPAWN = 51;             // magic.spawn(Object) -> VM.startThread
    public static final int SEM_WAIT = 52;          // magic.semWait(int)  -> VM.semWait
    public static final int SEM_POST = 53;          // magic.semPost(int)  -> VM.semPost
    public static final int SLEEP_MS = 54;          // magic.sleepMs(long) -> VM.sleep
    public static final int NEW_SEM = 55;           // magic.newSem(int)   -> VM.newSem
    public static final int REPORT = 56;            // magic.report(int,int) -> VM.philReport
    public static final int PRINT_STR = 57;         // magic.printStr(Object) -> VM.printStr (mini String)
    public static final int ADDR_OF = 58;            // magic.addrOf(Object) -> the object's raw address (reinterpret, no-op)
    public static final int FROM_ADDR = 76;          // magic.fromAddr(long) -> the reference at that address (reinterpret, no-op; inverse of ADDR_OF)
    // Object monitors + Thread.join (the mini java.base runtime's wait/notify/join lower to VM scheduler helpers).
    // NB: 59/60/61 are taken (READ_LR/READ_X0/DC_CIVAC below), so these continue at 66.
    public static final int THREAD_JOIN = 62;        // magic.tjoin(Object)       -> VM.threadJoin
    public static final int STACK_TRACE = 63;        // magic.stacktr(Object)     -> VM.threadStackTrace (pc,sp appended)
    public static final int ALL_THREADS = 64;        // magic.allthr()            -> VM.allThreads (Thread[] of live tasks)
    public static final int HOLDS_LOCK = 65;         // magic.hldlock(Object)     -> VM.holdsLock
    public static final int MON_WAIT = 66;           // magic.mwait(Object,long)  -> VM.objWait (dead: wait() uses monitorOp)
    public static final int MON_NOTIFY = 67;         // magic.mnotify(Object)     -> VM.objNotify (dead)
    public static final int MON_NOTALL = 68;         // magic.mnotall(Object)     -> VM.objNotifyAll (dead)
    public static final int INTR = 69;               // magic.intr(Object)        -> VM.interrupt
    public static final int IS_INTR = 70;            // magic.isintr(Object)      -> VM.isInterrupted
    public static final int WAS_INTR = 71;           // magic.wasintr()           -> VM.checkClearInterrupt
    public static final int IS_ALIVE = 72;           // magic.isalive(Object)     -> VM.isAlive
    public static final int JOIN_TIMED = 73;         // magic.joinms(Object,long) -> VM.joinTimed
    public static final int PARK = 74;               // magic.park()              -> VM.park
    public static final int UNPARK = 75;             // magic.unpark(Object)      -> VM.unpark
    public static final int READ_CURRENT_EL = 32;   // which exception level we are running at
    public static final int READ_CNTFRQ_EL0 = 33;   // generic-timer frequency
    public static final int READ_CNTPCT_EL0 = 34;   // generic-timer physical count
    public static final int WRITE_CNTP_TVAL_EL0 = 35; // arm the EL1 physical timer countdown
    public static final int WRITE_CNTP_CTL_EL0 = 36;  // enable/mask the EL1 physical timer
    public static final int ENABLE_IRQ = 37;        // MSR DAIFClr, #2 (unmask IRQ)
    public static final int READ_DAIF = 38;         // read PSTATE.DAIF (diagnostic)
    public static final int DISABLE_IRQ = 39;       // MSR DAIFSet, #3 (mask IRQ+FIQ)
    public static final int READ_CNTP_CTL_EL0 = 40;  // physical-timer control (bit2 = ISTATUS fired)
    public static final int SVC = 41;                // SVC #0 — supervisor call (cooperative yield)
    public static final int SEV = 42;                // SEV — send event (wake secondary cores)
    public static final int WRITE_MAIR_EL1 = 43;     // MSR MAIR_EL1  (memory attributes)
    public static final int WRITE_TCR_EL1 = 44;      // MSR TCR_EL1   (translation control)
    public static final int WRITE_TTBR0_EL1 = 45;    // MSR TTBR0_EL1 (page table base)
    public static final int TLBI_ALL = 46;           // TLBI VMALLE1  (flush EL1 TLB)
    public static final int CAS64 = 82;              // LDAXR/STLXR compare-and-swap (64-bit), CLREX on failure
    public static final int SPIN_LOCK = 47;          // LDAXR/STLXR test-and-set acquire
    public static final int SPIN_UNLOCK = 48;        // STLR release
    public static final int DC_CVAC = 49;            // clean D-cache line to PoC (cross-core / uncached visibility)
    public static final int READ_LR = 59;            // read x30 (link register) — caller return addr, for trap diagnostics
    public static final int READ_X0 = 60;            // read x0 — the faulting call's receiver, for trap diagnostics
    public static final int READ_X16 = 81;           // read x16 — a dispatch's TARGET, for wild-branch diagnostics

    // NOTE: the max id over the WHOLE file + 1. Ids are one namespace but NOT one contiguous block, so
    // "append after the last line" picks a used number; 82 is taken and 83 is next.
    public static final int READ_X19 = 83;           // read x19: a callee-saved copy of a wild-branch receiver
    public static final int DC_CIVAC = 61;           // clean+invalidate D-cache line to PoC (read DMA/mailbox replies)
    public static final int IC_IVAU = 78;            // invalidate I-cache line by VA to PoU -- BROADCAST to every core
    public static final int SET_PRIO = 79;           // magic.setprio(Object,int) -> VMScheduler.setPriority
    public static final int GET_PRIO = 80;           // magic.getprio(Object)     -> VMScheduler.getPriority

    // java/lang/Math methods lowered to a single instruction (not magic/Magic: see Symbols.mathIntrinsicId).
    public static final int SMULH = 84;              // Math.multiplyHigh(JJ)J         -> SMULH
    public static final int UMULH = 85;              // Math.unsignedMultiplyHigh(JJ)J -> UMULH
    public static final int FSQRT = 86;              // Math.sqrt(D)D, StrictMath.sqrt(D)D -> FSQRT Dd

    // The unboxed types (magic.Address/Word/Offset/Extent), classified by compiler.Unboxed. Loads and stores without
    // an Offset reuse LOAD8/LOAD32/LOAD64/STORE8/STORE32/STORE64 above; attempt reuses CAS64; fromObject/toObject
    // reuse ADDR_OF/FROM_ADDR. A block of its own from 100, so it can grow without colliding.
    public static final int UB_MOVE = 100;           // reinterpret: the value is already the 64-bit word
    public static final int UB_ZEXT32 = 101;         // fromIntZeroExtend: UXTW
    public static final int UB_SXTW = 102;           // toInt, fromIntSignExtend: SXTW (canonical low 32 bits)
    public static final int UB_ZERO = 103;
    public static final int UB_ONE = 104;
    public static final int UB_MAX = 105;            // all ones
    public static final int UB_SMAX = 106;           // Offset.max: 0x7FFF_FFFF_FFFF_FFFF
    public static final int UB_IS_ZERO = 107;
    public static final int UB_IS_MAX = 108;
    public static final int UB_IS_SMAX = 109;
    public static final int UB_ADD = 110;
    public static final int UB_SUB = 111;
    public static final int UB_AND = 112;
    public static final int UB_OR = 113;
    public static final int UB_XOR = 114;
    public static final int UB_NOT = 115;
    public static final int UB_LSL = 116;
    public static final int UB_LSR = 117;
    public static final int UB_ASR = 118;
    public static final int UB_EQ = 119;
    public static final int UB_NE = 120;
    public static final int UB_LO = 121;             // unsigned <
    public static final int UB_LS = 122;             // unsigned <=
    public static final int UB_HI = 123;             // unsigned >
    public static final int UB_HS = 124;             // unsigned >=
    public static final int UB_SLT = 125;            // signed (Offset)
    public static final int UB_SLE = 126;
    public static final int UB_SGT = 127;
    public static final int UB_SGE = 128;
    public static final int UB_LD8S = 129;           // loadByte: LDRSB
    public static final int UB_LD16U = 130;          // loadChar: LDRH
    public static final int UB_LD16S = 131;          // loadShort: LDRSH
    public static final int UB_ST16 = 132;           // store(char|short): STRH
    public static final int UB_LD8S_OFF = 133;       // the same, at address + Offset
    public static final int UB_LD8U_OFF = 134;
    public static final int UB_LD16U_OFF = 135;
    public static final int UB_LD16S_OFF = 136;
    public static final int UB_LD32_OFF = 137;
    public static final int UB_LD64_OFF = 138;
    public static final int UB_ST8_OFF = 139;
    public static final int UB_ST16_OFF = 140;
    public static final int UB_ST32_OFF = 141;
    public static final int UB_ST64_OFF = 142;

    // magic.AddressArray: a long[] at run time, so each op is the array bytecode's own lowering -- NOT in the
    // UB_MOVE..UB_ST64_OFF range, because unlike those it checks null/bounds and (create) calls the allocator.
    public static final int AA_NEW = 143;            // create(int): newarray long
    public static final int AA_GET = 144;            // get(int): laload
    public static final int AA_SET = 145;            // set(int, Address): lastore
    public static final int AA_LENGTH = 146;         // length(): arraylength
    public static final int SAVE_CALLEE_SAVED = 149; // magic.saveCalleeSaved(buf): x19..x28 -> [buf..buf+80) (O2-3 unwind)
    public static final int LOG_REF = 150;           // magic.logRef(holder, value): the write barrier, object log
    public static final int LOG_SLOT = 151;          // magic.logSlot(slot, value): the write barrier, slot log
    public static final int COPY_WORDS = 148;        // magic.copyWords(dst, src, bytes): ldp/stp loop, bytes % 8 == 0
    public static final int READ_TPIDR_EL1 = 152;    // MRS TPIDR_EL1: this core's running task's stack limit
    public static final int WRITE_TPIDR_EL1 = 153;   // MSR TPIDR_EL1 (vm.StackGuard, on every task switch)
    public static final int READ_TPIDR_EL0 = 155;    // MRS TPIDR_EL0: the running task's id + 1 (thin-lock owner)
    public static final int WRITE_TPIDR_EL0 = 156;   // MSR TPIDR_EL0 (vm.VMScheduler, on every task switch)
    public static final int PREFETCH = 154;          // magic.prefetch(addr): prfm pldl1keep, [addr]
    public static final int CALL3 = 147;             // magic.call3(addr, a, b, c): x0..x2 <- a..c, blr addr, x0 result
}
