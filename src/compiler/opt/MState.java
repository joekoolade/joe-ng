/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-03
 */
package compiler.opt;

/**
 * O5-2: the bytecode state a {@link A64Select#TRAP} hands to deoptimization -- per JVM slot (the locals, then the
 * operand stack, a long or double taking two with the second dead) its kind ({@code compiler.Baseline.DEOPT_*}, 0
 * when dead) and where its value is. A live slot's value is the trap's use {@link #useIdx}, read in that use's
 * register; once the allocator spills it, {@link #slotOf} names the spill slot instead and the use is gone (a trap
 * reads its state in place, so a spilled value is never reloaded for it). Indices into the uses, not vregs, so a pass
 * that renames registers in the uses keeps this right.
 */
public final class MState
{
    /** Why a trap deoptimizes (its record's reason word, and {@code MInstr.imm} of the TRAP): {@code optdeopt=N}'s
     *  countdown, a profile guard's other receiver type, a CHA patch point an overriding class broke. */
    public static final int STRESS = 1;
    public static final int CLASS_CHECK = 2;
    public static final int CHA = 3;

    public final int bci;
    public final int nLocals;
    public final int nStack;
    public final byte[] kind;
    public final int[] useIdx;
    public final int[] slotOf;

    MState(int bci, int nLocals, int nStack)
    {
        this.bci = bci;
        this.nLocals = nLocals;
        this.nStack = nStack;
        int n = nLocals + nStack;
        this.kind = new byte[n];
        this.useIdx = new int[n];
        this.slotOf = new int[n];
        for (int j = 0; j < n; j++)
        {
            useIdx[j] = -1;
            slotOf[j] = -1;
        }
    }
}
