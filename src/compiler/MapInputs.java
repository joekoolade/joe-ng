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
package compiler;

import asm.CodeBuffer;

/**
 * What one Baseline compile would have handed {@link RefMaps} for its reference map, kept so the map can be built
 * LATER (the board's deferred maps, {@code vm.LazyMaps}) from exactly these inputs and the installed code -- the
 * map an eager compile would have appended, with nothing compiled again. The spill and transient notes and the
 * bci -> word table are the compile's own; the bytecode and exception table are the method's.
 */
public final class MapInputs
{
    private final byte[] code;
    private final int nLoc;
    private final int opSlots;
    private final int[] exStart;
    private final int[] exEnd;
    private final int[] exHandler;
    private final int exCount;
    private final int descOff;
    private final boolean isStatic;
    private final int[] bcToWord;
    private final int localsBase;
    private final int opBase;
    private final int outBase;
    private final int outSlots;
    private final int[] spillW;
    private final int[] spillD;
    private final int spillN;
    private final int[] trW0;
    private final int[] trW1;
    private final int[] trSlot;
    private final int trN;

    MapInputs(byte[] code, int nLoc, int opSlots, int[] exStart, int[] exEnd, int[] exHandler, int exCount,
              int descOff, boolean isStatic, int[] bcToWord, int localsBase, int opBase, int outBase, int outSlots,
              int[] spillW, int[] spillD, int spillN, int[] trW0, int[] trW1, int[] trSlot, int trN)
    {
        this.code = code;
        this.nLoc = nLoc;
        this.opSlots = opSlots;
        this.exStart = exStart;
        this.exEnd = exEnd;
        this.exHandler = exHandler;
        this.exCount = exCount;
        this.descOff = descOff;
        this.isStatic = isStatic;
        this.bcToWord = bcToWord;
        this.localsBase = localsBase;
        this.opBase = opBase;
        this.outBase = outBase;
        this.outSlots = outSlots;
        this.spillW = spillW;
        this.spillD = spillD;
        this.spillN = spillN;
        this.trW0 = trW0;
        this.trW1 = trW1;
        this.trSlot = trSlot;
        this.trN = trN;
    }

    /**
     * The map for {@code codeWords} installed words (the method's code as it runs), in the class context
     * {@code cls}/{@code cpOff}/{@code cpTag}: the code followed by the map words, or null when the method has no
     * map (RefMaps could not solve it, or it has no call site). The map's word offset is {@code codeWords}.
     */
    public int[] build(byte[] cls, int[] cpOff, int[] cpTag, int[] installed)
    {
        RefMaps rm = new RefMaps(cls, cpOff, cpTag, code, nLoc, opSlots, exStart, exEnd, exHandler, exCount);
        if (!rm.solve(descOff, isStatic))
        {
            return null;
        }
        CodeBuffer cb = new CodeBuffer();
        int k = 0;
        while (k < installed.length)
        {
            cb.emit(installed[k]);
            k += 1;
        }
        int at = rm.emitMap(cb, installed.length, bcToWord, localsBase, opBase, outBase, outSlots, spillW, spillD,
                            spillN, trW0, trW1, trSlot, trN);
        return at == 0 ? null : cb.toWords();
    }
}
