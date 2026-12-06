/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-01
 */
package vm;

import magic.Address;
import magic.DataReference;

/**
 * O4-3c: the pool of a callee inlined from ANOTHER class on the board. {@link MetalSymbols} resolves through the
 * loader's one current class context, which is the caller's when the opt emitter runs; this pool makes the callee's
 * class current around each of its pool-resolving instructions ({@link #enterPool}) and the caller's again after
 * ({@link #leavePool}), so a call, a static's address, a literal or a type load names what the CALLEE's constant
 * pool names. What those resolvers record for later (relocations, static refs) carries its blob and Utf8 offsets,
 * so it is settled in whatever context it is patched from.
 */
final class ForeignPool extends MetalSymbols
{
    static long swaps;            // context changes made for inlined instructions (enter and leave each count)

    private final Address base;
    private final int len;
    private final int reg;
    private Address callerBase;
    private int callerLen;
    private int callerReg;

    ForeignPool(Address base, int len, int reg, Address callerBase, int callerLen, int callerReg)
    {
        this.base = base;
        this.len = len;
        this.reg = reg;
        this.callerBase = callerBase;
        this.callerLen = callerLen;
        this.callerReg = callerReg;
    }

    /**
     * Leave to {@code outer}'s caller instead: this pool's instructions were inlined into a callee that is itself being
     * inlined, and they are emitted in the OUTERMOST method's context, which is the one to go back to.
     */
    void reparent(ForeignPool outer)
    {
        callerBase = outer.callerBase;
        callerLen = outer.callerLen;
        callerReg = outer.callerReg;
    }

    public void enterPool()
    {
        LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(base), len, reg);
        swaps += 1;
    }

    public void leavePool()
    {
        LazyCompiler.restoreCtxForCompile(DataReference.fromAddress(callerBase), callerLen, callerReg);
        swaps += 1;
    }
}
