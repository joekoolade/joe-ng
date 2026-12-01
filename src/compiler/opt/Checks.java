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

/**
 * The tier's self-checks -- the IR {@link Verifier} after the builder and {@link AllocCheck} after allocation -- behind
 * a seam the HOST installs ({@link OptCompiler#checks}): the writer, OptDiff and the corpus run them on every method, as
 * PLAN.md's O1 decided. The board's compile (O4-1b) runs without them, as a production JIT's product build does, so
 * they and their failure messages never reach the image -- the board's opt code is the code the host checked, per
 * method shape, on every build.
 */
public interface Checks
{
    /** The IR's problem, or null. */
    String verify(Graph g);

    /** The allocation's problem, or null. */
    String alloc(MFunc f, RegFile rf);
}
