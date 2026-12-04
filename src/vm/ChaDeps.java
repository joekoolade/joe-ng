/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-02
 */
package vm;

import asm.A64Enc;
import compiler.opt.OptCompiler;
import magic.Address;

/**
 * O4-5: the dependencies class hierarchy analysis inlined against, and the patch points that rest on them. A
 * dependency is (named class, vtable slot, declaring blob): no loaded subclass of the named class fills that slot
 * from another declaration. Each optimizing body inlined against one carries a patch point -- a NOP in front of the
 * inlined arm -- and keeps the {@code B} to its dispatch arm here. When a class is registered whose slot breaks a
 * dependency, every patch point on it is rewritten as that branch before the class can have an instance, so a
 * frame already running the body, even in a loop, dispatches from then on (Jikes RVM's patch points). O5-2 D2: with
 * guard traps on, the branch leads to a trap instead, and the body is made not entrant ({@link OptJit#invalidate}).
 *
 * <p>Everything here runs under the loader lock: compiles, recompiles and class registration all hold it. The
 * patched bodies are pinned (an installed optimizing body is never freed), so a recorded address stays code.
 */
final class ChaDeps
{
    private ChaDeps()
    {
    }

    // ---- this compile's dependencies, before its body is installed --------------------------------------------
    private static int[] pReg = new int[16];
    private static int[] pSlot = new int[16];
    private static long[] pDecl = new long[16];
    private static int nPending;

    // ---- installed patch points -----------------------------------------------------------------------------------
    private static int[] dReg = new int[64];
    private static int[] dSlot = new int[64];
    private static long[] dDecl = new long[64];
    private static long[] dNop = new long[64];          // the NOP's address in an installed, pinned body
    private static int[] dBranch = new int[64];         // the B to the dispatch arm (PC-relative)
    private static boolean[] dBroken = new boolean[64];
    private static long[] dBody = new long[64];         // O5-2 D2: the optimizing body the patch point is in
    private static int nDeps;

    static int installed;         // patch points installed
    static int invalidated;       // ... rewritten as a branch: a class that overrides was registered
    static long checkTicks;       // CNTPCT ticks in hierarchy checks: compile-time queries and class registrations
    static int queries;           // compile-time hierarchy queries (each a scan of the registered classes)

    /** Forget the pending dependencies: a recompile is starting. */
    static void clearPending()
    {
        nPending = 0;
    }

    /** Record a dependency this compile inlines against; answers its index (a PATCHPT's aux). */
    static int pend(int reg, int slot, long decl)
    {
        if (nPending == pReg.length)
        {
            int n = nPending * 2;
            int[] r = new int[n];
            int[] s = new int[n];
            long[] d = new long[n];
            for (int i = 0; i < nPending; i++)
            {
                r[i] = pReg[i];
                s[i] = pSlot[i];
                d[i] = pDecl[i];
            }
            pReg = r;
            pSlot = s;
            pDecl = d;
        }
        pReg[nPending] = reg;
        pSlot[nPending] = slot;
        pDecl[nPending] = decl;
        nPending += 1;
        return nPending - 1;
    }

    /**
     * The body {@code oc} generated is installed at {@code base} (its word 0): record its patch points. A dependency
     * already broken -- a class registered between the compile and now -- is patched at once.
     */
    static void commit(OptCompiler oc, long base)
    {
        int n = oc.patchCount();
        for (int i = 0; i < n; i++)
        {
            int p = oc.patchDep(i);
            if (p < 0 || p >= nPending)
            {
                continue;
            }
            grow();
            dReg[nDeps] = pReg[p];
            dSlot[nDeps] = pSlot[p];
            dDecl[nDeps] = pDecl[p];
            dNop[nDeps] = base + 4L * (long) oc.patchWord(i);
            dBranch[nDeps] = oc.patchBranch(i);
            dBroken[nDeps] = false;
            dBody[nDeps] = base;
            nDeps += 1;
            installed += 1;
            if (overriddenBelow(pReg[p], pSlot[p], pDecl[p], -1))
            {
                breakAt(nDeps - 1);
            }
        }
        nPending = 0;
    }

    /** Class {@code reg} was just registered (its vtable entries are in the registry): break what it overrides. */
    static void classAdded(int reg)
    {
        if (nDeps == 0)
        {
            return;
        }
        long t0 = magic.Magic.readCNTPCT_EL0();
        for (int i = 0; i < nDeps; i++)
        {
            if (!dBroken[i] && reg != dReg[i] && subclassOf(reg, dReg[i]) && fillsOtherwise(reg, dSlot[i], dDecl[i]))
            {
                breakAt(i);
            }
        }
        checkTicks += magic.Magic.readCNTPCT_EL0() - t0;
    }

    /**
     * The class registry is being reset, so every recorded class index is about to name another class: turn every
     * patch point into its dispatch. The bodies stay correct, just not inlined; the table is emptied.
     */
    static void breakAll()
    {
        for (int i = 0; i < nDeps; i++)
        {
            if (!dBroken[i])
            {
                breakAt(i);
            }
        }
        nDeps = 0;
        nPending = 0;
    }

    /**
     * Whether a registered subclass of class {@code c} (other than {@code skip}) fills vtable slot {@code slot} from a
     * declaration other than {@code decl} -- or might: an interface-free class with a slot table too short to hold it.
     */
    static boolean overriddenBelow(int c, int slot, long decl, int skip)
    {
        long t0 = magic.Magic.readCNTPCT_EL0();
        boolean found = false;
        int k = 0;
        while (k < ClassRegistry.clCount && !found)
        {
            RVMClass r = ClassRegistry.clTab[k];
            if (r != null && !r.isIface && k != c && k != skip && subclassOf(k, c) && fillsOtherwise(k, slot, decl))
            {
                found = true;
            }
            k += 1;
        }
        checkTicks += magic.Magic.readCNTPCT_EL0() - t0;
        queries += 1;
        return found;
    }

    /** Whether class {@code k}'s slot {@code slot} is filled from a declaration other than {@code decl}. */
    private static boolean fillsOtherwise(int k, int slot, long decl)
    {
        RVMClass r = ClassRegistry.clTab[k];
        if (slot >= r.vtCount)
        {
            return true;                                // no such slot: not sure what it dispatches to
        }
        return VtableLayout.vtNameBase.get(r.vtStart + slot).toLong() != decl;
    }

    /** Whether class {@code k} is {@code c} or a subclass of it, by the registered superclass chain. */
    private static boolean subclassOf(int k, int c)
    {
        int r = k;
        int depth = 0;
        while (r >= 0 && depth < 64)
        {
            if (r == c)
            {
                return true;
            }
            r = ClassRegistry.superRegOf(r);
            depth += 1;
        }
        return false;
    }

    /** Rewrite patch point {@code i}'s NOP as its branch to the dispatch arm, on every core. */
    private static void breakAt(int i)
    {
        Address at = Address.fromLong(dNop[i]);
        if (at.loadInt() == A64Enc.nop())
        {
            at.store(dBranch[i]);
            Heap.publishCode(at, at.plus(4L));          // by VA: cleaned and invalidated on every core
        }
        dBroken[i] = true;
        invalidated += 1;
        if (Deopt.guards)
        {
            // O5-2 D2: the patch now leads to a trap, so the body is made not entrant (HotSpot invalidates the
            // dependent nmethod); a frame already in it deoptimizes there, and the recompile sees the new class
            OptJit.invalidate(dBody[i]);
            Osr.forget(dBody[i]);                       // D3: an OSR body is dropped from the cache
        }
    }

    private static void grow()
    {
        if (nDeps < dReg.length)
        {
            return;
        }
        int n = nDeps * 2;
        int[] r = new int[n];
        int[] s = new int[n];
        long[] d = new long[n];
        long[] a = new long[n];
        int[] b = new int[n];
        boolean[] x = new boolean[n];
        long[] o = new long[n];
        for (int i = 0; i < nDeps; i++)
        {
            r[i] = dReg[i];
            s[i] = dSlot[i];
            d[i] = dDecl[i];
            a[i] = dNop[i];
            b[i] = dBranch[i];
            x[i] = dBroken[i];
            o[i] = dBody[i];
        }
        dReg = r;
        dSlot = s;
        dDecl = d;
        dNop = a;
        dBranch = b;
        dBroken = x;
        dBody = o;
    }
}
