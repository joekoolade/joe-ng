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
}
