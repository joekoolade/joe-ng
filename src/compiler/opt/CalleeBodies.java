/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-28
 */
package compiler.opt;

/** Where {@link Inliner} gets a callee's body: the world that can resolve a Methodref (the writer, for now). */
public interface CalleeBodies
{
    /**
     * The selected machine IR of the method a direct call names -- Methodref {@code cp} of the caller's class -- when
     * it may be inlined (O3-1: a LEAF: no call, poll, allocation or throw, so its frame could never be seen), else
     * null. Its constant-pool-relocated instructions must name the caller's pool: the same class, or none at all.
     */
    MFunc leafBody(int cp, boolean hasReceiver);

    /**
     * O3-3: the body an invokevirtual of Methodref {@code cp} BINDS to without a guard -- the method lookup from
     * the named class finds is final, or private, or the named class is final -- under {@link #leafBody}'s rules,
     * else null. Nothing is speculated: no class loaded later can override it.
     */
    default MFunc virtualBody(int cp)
    {
        return null;
    }

    /**
     * Lock elision: whether the method a call of Methodref {@code cp} BINDS to (an invokespecial, or an
     * invokevirtual under {@link #virtualBody}'s rule) keeps its receiver local -- {@link Escape}'s test on its
     * own parameter 0, its callees asked in turn. False whenever that cannot be shown: no code (native,
     * abstract), not bound, too big or too deep to look at.
     */
    default boolean keepsReceiver(int cp, boolean virtual)
    {
        return false;
    }

    /**
     * Lock elision: the body of the SYNCHRONIZED instance method a call of {@code cp} binds to, selected WITHOUT
     * its monitor, under {@link #leafBody}'s other rules (its size cap may be higher: the two exclusive pairs it
     * saves outweigh a larger body), else null. Asked only where {@link Escape} showed the receiver local.
     */
    default MFunc unlockedBody(int cp, boolean virtual)
    {
        return null;
    }

    /**
     * O4-4b: the body of the method a dispatch of {@code cp} at bytecode {@code bci} selects for the ONE receiver
     * type the site's profile saw, under {@link #leafBody}'s rules, else null; {@link #receiverTib} is then that
     * type's TIB. Speculative: the {@link Inliner} puts it behind a TIB compare, with the dispatch on the other arm.
     */
    default MFunc receiverBody(int cp, int bci)
    {
        return null;
    }

    /** O4-4b: the TIB {@link #receiverBody}'s last answer was selected for. */
    default long receiverTib()
    {
        return 0L;
    }

    /**
     * O4-5: the body every receiver of an invokevirtual of {@code cp} selects AS THE LOADED CLASSES STAND -- no loaded
     * subclass of the named class overrides the method (class hierarchy analysis) -- under {@link #leafBody}'s rules,
     * else null; {@link #chaDep} then names the dependency. Speculative: the {@link Inliner} puts it behind a patch
     * point, a NOP that loading an overriding class rewrites as a branch to the dispatch on the other arm.
     */
    default MFunc chaBody(int cp)
    {
        return null;
    }

    /** O4-5: the dependency {@link #chaBody}'s last answer rests on (a {@code PATCHPT}'s aux). */
    default int chaDep()
    {
        return -1;
    }

    /**
     * O5-2 D2: whether the call at bytecode {@code bci} of the method being compiled may be speculated on (a guarded
     * or CHA inline). False once a trap there kept firing: the recompile dispatches (HotSpot's too_many_traps).
     */
    default boolean speculate(int bci)
    {
        return true;
    }
}
