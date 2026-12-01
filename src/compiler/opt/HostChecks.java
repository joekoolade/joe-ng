/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-30
 */
package compiler.opt;

/** {@link Checks} on the host: the verifier and the allocation check, on every method compiled. */
public final class HostChecks implements Checks
{
    public String verify(Graph g)
    {
        return Verifier.verify(g);
    }

    public String alloc(MFunc f, RegFile rf)
    {
        return AllocCheck.check(f, rf);
    }
}
