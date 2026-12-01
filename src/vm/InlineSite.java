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

/**
 * An inlined callee's identity on the board ({@code compiler.opt.MFunc#callee}, O4-3): what a trace needs to name
 * its frames without the callee's class context -- the blob its names live in, its source file, and its source line
 * for every bytecode index, taken while that context was current ({@link BoardCallees}).
 */
final class InlineSite
{
    long blob;        // the callee's class blob
    int classOff;     // ... its class name Utf8 offset there
    int nameOff;      // ... its method name Utf8 offset there
    long src;         // its SourceFile Utf8 ({u2 len}{bytes}), 0 when none
    int[] lines;      // line by bci (-1: none)

    /** The source line of {@code bci}, or -1. */
    int lineAt(int bci)
    {
        return lines != null && bci >= 0 && bci < lines.length ? lines[bci] : -1;
    }
}
