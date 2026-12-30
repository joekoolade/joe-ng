/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-29
 */
package compiler;

import asm.A64Enc;
import asm.CodeBuffer;
import objectmodel.ObjectModel;

/**
 * The thin lock's fast path as instructions, for both compilers (vm.VMScheduler has the same two moves in Java and
 * everything else: recursion, contention, the monitor table). Each sequence tries ONE compare-and-swap of the
 * object's status word and leaves a flag: 0 = done, anything else = call {@code monEnter}/{@code monExit}, which
 * starts again from the word as it then is. A failed swap is never retried here.
 *
 * <p>The owner field is the running task's id + 1 from {@code TPIDR_EL0}. LDAXR/STLXR, as {@code Address.attempt}:
 * the acquire orders the critical section after the previous owner's release.
 */
public final class ThinLock
{
    private ThinLock()
    {
    }

    private static final int IP0 = 16;
    private static final int IP1 = 17;
    private static final int SHIFT = ObjectModel.LOCK_OWNER_SHIFT;

    /** Words {@link #emitEnter} emits. */
    public static final int ENTER_WORDS = 8;
    /** Words {@link #emitExit} emits. */
    public static final int EXIT_WORDS = 9;

    /**
     * Take the monitor of the object in {@code obj} if its lock field is 0 (unlocked): {@code t} is 0 afterwards if
     * this task now owns it. Clobbers x16, x17 and {@code t}; {@code obj} is kept. {@code t} is not x16 or x17.
     */
    public static void emitEnter(CodeBuffer cb, int obj, int t)
    {
        cb.emit(A64Enc.mrs(IP0, A64Enc.TPIDR_EL0));
        cb.emit(A64Enc.lslImm(IP0, IP0, SHIFT));             // x16 = this task's owner field
        cb.emit(A64Enc.addImm(IP1, obj, ObjectModel.STATUS_OFFSET));
        cb.emit(A64Enc.ldaxr(t, IP1));
        cb.emit(A64Enc.orrReg(IP0, t, IP0));                 // x16 = the word, owned by this task
        cb.emit(A64Enc.lsrImm(t, t, SHIFT));                 // t = the lock field as it is
        cb.emit(A64Enc.cbnz(t, 2));                          // locked (thin or in the table): t != 0
        cb.emit(A64Enc.stlxr(t, IP0, IP1));                  // t = 0 if the store took
    }

    /**
     * Release the monitor of the object in {@code obj} if its lock field is exactly this task's with no recursion:
     * {@code t} is 0 afterwards if it is now unlocked. Clobbers x16, x17 and {@code t}; {@code obj} is kept.
     */
    public static void emitExit(CodeBuffer cb, int obj, int t)
    {
        cb.emit(A64Enc.mrs(IP0, A64Enc.TPIDR_EL0));
        cb.emit(A64Enc.lslImm(IP0, IP0, SHIFT));
        cb.emit(A64Enc.addImm(IP1, obj, ObjectModel.STATUS_OFFSET));
        cb.emit(A64Enc.ldaxr(t, IP1));
        cb.emit(A64Enc.eorReg(t, t, IP0));                   // t = the word with this task's owner field taken out
        cb.emit(A64Enc.lsrImm(IP0, t, SHIFT));               // x16 = what is left of the lock field
        cb.emit(A64Enc.cbnz(IP0, 3));                        // not ours alone: t != 0 (its high bits are x16)
        cb.emit(A64Enc.stlxr(IP0, t, IP1));                  // t is the unlocked word; x16 = 0 if the store took
        cb.emit(A64Enc.movReg(t, IP0));
    }

    /**
     * Whether {@code code} can store to local 0. A synchronized instance method whose bytecode never does keeps
     * {@code this} in local 0's frame slot for its whole run, so its return and the unwinder can release the
     * monitor from there; one that does keeps the per-call record (VM.monEnterSync).
     */
    public static boolean storesLocal0(byte[] code)
    {
        int pos = 0;
        while (pos < code.length)
        {
            int op = code[pos] & 0xFF;
            if (op == 0x3B || op == 0x3F || op == 0x43 || op == 0x47 || op == 0x4B)
            {
                return true;                                 // istore_0, lstore_0, fstore_0, dstore_0, astore_0
            }
            if (((op >= 0x36 && op <= 0x3A) || op == 0x84) && (code[pos + 1] & 0xFF) == 0)
            {
                return true;                                 // a store or an iinc with index 0
            }
            if (op == 0xC4)
            {
                int wop = code[pos + 1] & 0xFF;
                int index = ((code[pos + 2] & 0xFF) << 8) | (code[pos + 3] & 0xFF);
                if (((wop >= 0x36 && wop <= 0x3A) || wop == 0x84) && index == 0)
                {
                    return true;
                }
            }
            int len = Baseline.opLen(op, code, pos);
            if (len <= 0)
            {
                return true;                                 // not walkable: assume the worst
            }
            pos += len;
        }
        return false;
    }
}
