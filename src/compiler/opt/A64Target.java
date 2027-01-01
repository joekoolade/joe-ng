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

/**
 * AArch64, the first target. The registers the allocator may use are the ones Baseline code already treats as
 * free across a bytecode: x0..x15 (arguments, results, temporaries; every one destroyed by a call). Never
 * allocated: x16/x17 (IP0/IP1, the scratch veneers and helper sequences use), x18 (platform), x19..x28 (the
 * image entry's locals -- no other method may touch them, PLAN.md frames/GC S1; callee-saved allocation is a
 * later phase), x29 (frame pointer), x30 (link register), sp. Floating point: v0..v7 and v16..v31, which a call
 * destroys; v8..v15 are callee-saved in their low halves and stay out until callee-saved allocation exists.
 */
public final class A64Target extends OptTarget implements ReloadReuse.Overwrites
{
    private static final String[] X_NAMES = {
        "x0", "x1", "x2", "x3", "x4", "x5", "x6", "x7", "x8", "x9", "x10", "x11", "x12", "x13", "x14", "x15", "x16", "x17", "x18", "x19", "x20", "x21", "x22", "x23", "x24", "x25", "x26", "x27", "x28", "x29", "x30", "sp"
    };
    private static final String[] V_NAMES = {
        "v0", "v1", "v2", "v3", "v4", "v5", "v6", "v7", "v8", "v9", "v10", "v11", "v12", "v13", "v14", "v15", "v16", "v17", "v18", "v19", "v20", "v21", "v22", "v23", "v24", "v25", "v26", "v27", "v28", "v29", "v30", "v31"
    };

    private static final RegFile REGS = build();   // after the names: initializers run in order

    /** The write barrier consumes its two operand registers (they are copies, A64Select.barrier), and copyWords its
     *  three, and arraycopy's inline byte copy its three. */
    public boolean overwritesUses(MInstr x)
    {
        return x.op == A64Select.BARRIER || x.op == A64Select.COPYW || x.op == A64Select.COPYB;
    }

    public boolean pure(MInstr x)
    {
        return A64Select.pure(x);
    }

    private static RegFile build()
    {
        String[] x = X_NAMES;                        // literals: the tier runs on the board, where the writer
        String[] v = V_NAMES;                        //   bakes no string concatenation (O4-1b)
        long intCallerSaved = RegFile.range(0, 18) | RegFile.mask(30);
        long fpCallerSaved = RegFile.range(0, 7) | RegFile.range(16, 31);
        // x19..x28 are allocatable from O2-3, callee-saved: an opt method that uses one saves its caller's copy in
        // its frame (A64Emit) and VMUnwind restores it when an exception pops the frame. Only NON-reference values
        // go there (LinearScan); a reference in a callee-saved register needs register GC maps (option 2).
        // Floating point: v2..v7 and v16..v31, every one of them caller-saved (as HotSpot's compiled code has
        // them) -- no prologue saves one and no unwinder restores one. v0 and v1 stay out: Baseline's sequences
        // and the VM's helpers compute through them.
        return new RegFile(x, RegFile.range(0, 15) | RegFile.range(19, 28), intCallerSaved, v,
                           RegFile.range(2, 7) | RegFile.range(16, 31), fpCallerSaved);
    }

    public String name()
    {
        return "aarch64";
    }

    public RegFile regs()
    {
        return REGS;
    }

    public int wordBytes()
    {
        return 8;
    }

    public boolean returnAddressOnStack()
    {
        return false;
    }

    public int stackAlign()
    {
        return 16;
    }
}
