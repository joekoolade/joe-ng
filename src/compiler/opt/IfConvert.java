/*
 * Copyright (c) 2027 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2027-01-01
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package compiler.opt;

/**
 * If-conversion: a branch round one or two cheap instructions becomes a compare and a conditional select.
 *
 * <p>The shapes are the triangle ({@code if (k < 0) k += m;}) and the diamond ({@code x = c ? a : b;}): a block
 * {@code A} ending in a two-way compare (integer or floating point), one or two arms that A alone enters, that hold nothing but a few
 * instructions safe to run when their branch would not have been taken ({@link #speculable}), and that meet in
 * a block {@code J} nothing else enters. The arms' instructions move into A, each phi of J becomes a
 * {@link A64Select#CSEL} there, and A jumps to J.
 *
 * <p>MEASURED why (Pi 4, 2027-01-01, a loop with this shape over an int array): 20.8 ns an iteration on random
 * data against 8.7 ns on data that makes both branches predictable -- a mispredict costs the A72 more than the
 * whole loop body. There is no branch profile in this VM to tell the two apart, so the bound on what is hoisted
 * ({@link #MAX_HOIST}) is what keeps a well-predicted branch from paying for it.
 *
 * <p>Runs on the machine IR while it is still in SSA form, after the inliner (an inlined body's arms are arms
 * like any other) and before {@link FpLegal}.
 */
public final class IfConvert
{
    private IfConvert()
    {
    }

    /** The most instructions the arms may hold between them. */
    static final int MAX_HOIST = 3;
    /** The most phis (selects, each with its own compare) a conversion may make. */
    static final int MAX_SELECTS = 2;

    /** Branches the last run converted (a statistic). */
    public static int converted;

    public static void run(MFunc f)
    {
        converted = 0;
        boolean changed = true;
        while (changed)
        {
            changed = false;
            for (int b = 0; b < f.nBlocks; b++)
            {
                if (one(f, f.blocks[b]))
                {
                    changed = true;
                    converted += 1;
                }
            }
        }
    }

    private static boolean one(MFunc f, MBlock a)
    {
        MInstr t = a.last();
        if (t == null || t.targets == null || t.targets.length != 2 || t.targets[0] == t.targets[1] || a.nSuccs != 2)
        {
            return false;
        }
        boolean zeroTest = (t.op == A64Select.CBZ || t.op == A64Select.CBNZ) && t.aux != A64Select.IMPLICIT_NULL;
        boolean fp = t.op == A64Select.FBCMP;
        if (t.op != A64Select.BCMP && !zeroTest && !fp)
        {
            return false;
        }
        MBlock yes = t.targets[0];
        MBlock no = t.targets[1];
        MBlock join;
        boolean yesArm = arm(yes, a);
        boolean noArm = arm(no, a);
        if (yesArm && noArm && yes.succs[0] == no.succs[0])
        {
            join = yes.succs[0];                             // the diamond
        }
        else if (yesArm && yes.succs[0] == no)
        {
            join = no;                                       // a triangle: the taken side is the arm
            noArm = false;
        }
        else if (noArm && no.succs[0] == yes)
        {
            join = yes;
            yesArm = false;
        }
        else
        {
            return false;
        }
        if (join == a || join.handler || join.nPreds != 2)
        {
            return false;
        }
        int hoist = (yesArm ? yes.n - 1 : 0) + (noArm ? no.n - 1 : 0);
        if (hoist > MAX_HOIST)
        {
            return false;
        }
        MBlock fromYes = yesArm ? yes : a;                   // J's predecessor on each side
        MBlock fromNo = noArm ? no : a;
        int py = join.predIndex(fromYes);
        int pn = join.predIndex(fromNo);
        if (py < 0 || pn < 0 || py == pn)
        {
            return false;
        }
        int nPhi = 0;
        while (nPhi < join.n && join.code[nPhi].op == MInstr.PHI)
        {
            nPhi += 1;
        }
        if (nPhi > MAX_SELECTS)
        {
            return false;
        }
        for (int j = 0; j < nPhi; j++)
        {
            MInstr phi = join.code[j];
            int cls = f.vclass[phi.defs[0]];
            if (f.vclass[phi.uses[py]] != cls || f.vclass[phi.uses[pn]] != cls)
            {
                return false;
            }
            for (int k = 0; k < nPhi; k++)
            {
                if (phi.uses[py] == join.code[k].defs[0] || phi.uses[pn] == join.code[k].defs[0])
                {
                    return false;                            // a phi of J read on the way in: not a plain merge
                }
            }
        }
        a.remove(a.n - 1);
        if (yesArm)
        {
            hoist(yes, a);
        }
        if (noArm)
        {
            hoist(no, a);
        }
        int cond = zeroTest ? (t.op == A64Select.CBZ ? asm.A64Enc.EQ : asm.A64Enc.NE) : t.aux;
        if (fp)
        {
            cond |= t.imm == 1L ? A64Select.SEL_FCMP : A64Select.SEL_DCMP;
        }
        for (int j = 0; j < nPhi; j++)
        {
            MInstr phi = join.code[j];
            int[] uses = new int[t.uses.length + 2];
            for (int k = 0; k < t.uses.length; k++)
            {
                uses[k] = t.uses[k];
            }
            uses[t.uses.length] = phi.uses[py];
            uses[t.uses.length + 1] = phi.uses[pn];
            MInstr sel = new MInstr(A64Select.CSEL, new int[] { phi.defs[0] }, uses);
            sel.aux = cond;
            sel.imm = t.op == A64Select.BCMP ? t.imm : 0L;
            sel.bci = t.bci;
            sel.site = t.site;
            sel.siteBci = t.siteBci;
            a.add(sel);
        }
        for (int j = 0; j < nPhi; j++)
        {
            join.remove(0);
        }
        MInstr go = MInstr.jump(join);
        go.bci = t.bci;
        go.site = t.site;
        go.siteBci = t.siteBci;
        a.add(go);
        a.succs[0] = join;
        a.succs[1] = null;
        a.nSuccs = 1;
        join.preds[0] = a;
        join.preds[1] = null;
        join.nPreds = 1;
        if (yesArm)
        {
            drop(f, yes);
        }
        if (noArm)
        {
            drop(f, no);
        }
        return true;
    }

    /** Whether {@code b} is an arm of {@code a}'s branch: entered from a alone, leaving by a plain jump, and
     *  holding only instructions that may run unconditionally. */
    private static boolean arm(MBlock b, MBlock a)
    {
        if (b == a || b.handler || b.nPreds != 1 || b.preds[0] != a || b.nSuccs != 1 || b.n == 0)
        {
            return false;
        }
        MInstr last = b.last();
        if (last.op != MInstr.JUMP || last.uses.length != 0 || last.targets[0] != b.succs[0])
        {
            return false;
        }
        for (int i = 0; i + 1 < b.n; i++)
        {
            if (!speculable(b.code[i]))
            {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code x} may run when its branch would not have been taken: it has one result and no other
     * effect, cannot fault, and costs about a cycle. No load (the branch may be the test that makes its address
     * valid), no divide, nothing pinned to a register or destroying one.
     */
    static boolean speculable(MInstr x)
    {
        if (x.pinned || x.term || x.defs.length != 1 || x.fixedDefs != null || x.fixedUses != null
            || x.clobbers != null || x.tied >= 0)
        {
            return false;
        }
        int op = x.op;
        if (op == A64Select.FPOP)
        {
            int c = x.aux;
            return c != 0x6E && c != 0x6F && c != 0x72 && c != 0x73;   // not fdiv, ddiv, frem, drem
        }
        return op == MInstr.MOVE || op == A64Select.LIMM || op == A64Select.ADD || op == A64Select.SUB
               || op == A64Select.AND || op == A64Select.ORR || op == A64Select.EOR
               || (op >= A64Select.LSLV && op <= A64Select.ASRV) || (op >= A64Select.NEG && op <= A64Select.ADDLSL)
               || op == A64Select.LOGI || op == A64Select.CSET || op == A64Select.UBNOT || op == A64Select.CSEL
               || op == A64Select.FTOG || op == A64Select.GTOF;
    }

    private static void hoist(MBlock arm, MBlock a)
    {
        for (int i = 0; i + 1 < arm.n; i++)
        {
            a.add(arm.code[i]);
        }
    }

    /** Take the emptied arm out of the layout. */
    private static void drop(MFunc f, MBlock arm)
    {
        arm.nPreds = 0;
        arm.nSuccs = 0;
        int at = 0;
        while (at < f.nBlocks && f.blocks[at] != arm)
        {
            at += 1;
        }
        if (at < f.nBlocks)
        {
            for (int k = at; k + 1 < f.nBlocks; k++)
            {
                f.blocks[k] = f.blocks[k + 1];
            }
            f.nBlocks -= 1;
            f.blocks[f.nBlocks] = null;
        }
    }
}
