/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-06
 */
package writer;

import asm.A64Enc;
import compiler.BaselineCompiler.CompiledMethod;
import compiler.BaselineCompiler.HandlerRange;
import compiler.BaselineCompiler.Relocations;
import objectmodel.ObjectModel;
import util.Vec;

/**
 * Method bodies the writer bakes by hand instead of compiling their bytecode: the JDK's {@code @IntrinsicCandidate}
 * methods HotSpot replaces with its own code, where the bytecode's shape costs real time on the board. Every caller --
 * image code and board-compiled code alike -- calls the baked body, so replacing the body reaches them all with no
 * change at a call site.
 *
 * <p><b>{@code StringLatin1.equals([B[B)Z}</b> (HotSpot's {@code _equalsL}): the bytecode compares one byte per
 * iteration with an index, two loads and bounds; it and {@code String.equals} were ~21% of AWFY Json's core on the Pi
 * with the image optimized (board profiler, 2026-12-06). This leaf compares eight bytes a load: the same array, or
 * equal lengths and equal bytes. The last partial word is loaded whole -- an array's block is rounded up to 8 bytes,
 * so the word holding its last byte lies inside it -- and its bytes past the length are shifted out before the test
 * (little-endian: they are the word's high bytes), so the padding's contents never matter.
 *
 * <p>A frameless leaf: no stack, no call, no poll, no allocation, no throw (the writer's code is check-free, and a
 * String's {@code value} is never null), so it needs no frame-table entry, reference map or handler. Clobbers x0..x5.
 */
final class BodyIntrinsics
{
    private BodyIntrinsics()
    {
    }

    static final String LATIN1_EQUALS = "java/lang/StringLatin1.equals([B[B)Z";

    /** The hand-made body for {@code key}, or null to compile its bytecode. */
    static CompiledMethod forKey(String key)
    {
        if (LATIN1_EQUALS.equals(key))
        {
            return latin1Equals();
        }
        return null;
    }

    /** x0 = a, x1 = b (byte[]); x0 = 1 when they hold the same bytes, else 0. */
    static int[] latin1EqualsWords()
    {
        final int len = ObjectModel.ARRAY_LENGTH_OFFSET;
        final int data = ObjectModel.ARRAY_BASE_OFFSET;
        int[] w = new int[31];
        w[0] = A64Enc.cmpReg(0, 1);
        w[1] = A64Enc.bcond(A64Enc.EQ, 27 - 1);             // the same array
        w[2] = A64Enc.ldrx(2, 0, len);                       // x2 = a.length
        w[3] = A64Enc.ldrx(3, 1, len);
        w[4] = A64Enc.cmpReg(2, 3);
        w[5] = A64Enc.bcond(A64Enc.NE, 29 - 5);             // lengths differ
        w[6] = A64Enc.addImm(0, 0, data);                    // x0, x1 = the bytes
        w[7] = A64Enc.addImm(1, 1, data);
        // loop: x2 = the bytes left; a whole word while eight or more remain
        w[8] = A64Enc.subsImm(2, 2, 8);
        w[9] = A64Enc.bcond(A64Enc.LT, 17 - 9);             // fewer than eight left: the tail
        w[10] = A64Enc.ldrx(4, 0, 0);
        w[11] = A64Enc.ldrx(5, 1, 0);
        w[12] = A64Enc.addImm(0, 0, 8);
        w[13] = A64Enc.addImm(1, 1, 8);
        w[14] = A64Enc.cmpReg(4, 5);
        w[15] = A64Enc.bcond(A64Enc.NE, 29 - 15);
        w[16] = A64Enc.b(8 - 16);
        // tail: x2 + 8 bytes left, 0..7
        w[17] = A64Enc.addImm(2, 2, 8);
        w[18] = A64Enc.cbz(2, 27 - 18);                      // none: equal
        w[19] = A64Enc.ldrx(4, 0, 0);
        w[20] = A64Enc.ldrx(5, 1, 0);
        w[21] = A64Enc.eorReg(4, 4, 5);                      // the differing bits
        w[22] = A64Enc.lslImm(2, 2, 3);                      // x2 = the tail's bits, 8..56
        w[23] = A64Enc.movz(3, 64, 0);
        w[24] = A64Enc.subReg(3, 3, 2);                      // x3 = 64 - those: the bits past the length
        w[25] = A64Enc.lslv(4, 4, 3);                        // shift them out
        w[26] = A64Enc.cbnz(4, 29 - 26);
        w[27] = A64Enc.movz(0, 1, 0);                        // equal
        w[28] = A64Enc.ret();
        w[29] = A64Enc.movz(0, 0, 0);                        // not equal
        w[30] = A64Enc.ret();
        return w;
    }

    private static CompiledMethod latin1Equals()
    {
        return new CompiledMethod(latin1EqualsWords(), new Relocations(), 0, 0, new Vec<HandlerRange>(), null);
    }
}
