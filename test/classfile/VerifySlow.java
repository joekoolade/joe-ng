/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-20
 */
package classfile;

import java.lang.classfile.ClassFile;
import java.lang.classfile.Label;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The bound on inference time ({@link BytecodeVerifier#MAX_INFER_PASSES}). A version 49 method is built whose
 * one loop copies local i+1 to local i for k locals of one class and then stores a superclass in the last, so
 * each walk of the loop widens one more local and inference walks it k + 1 times. Below the bound the class
 * must verify; above it, it must be refused as too slow rather than walked to the end.
 *
 * <p>{@code VerifySlow --write dir k} writes the class {@code Slow<k>} instead, for timing it elsewhere.
 */
public final class VerifySlow
{
    static byte[] slow(String name, int k)
    {
        ClassDesc integer = ClassDesc.of("java.lang.Integer");
        ClassDesc number = ClassDesc.of("java.lang.Number");
        ClassDesc out = ClassDesc.of("java.io.PrintStream");
        MethodTypeDesc mt = MethodTypeDesc.of(ConstantDescs.CD_void, integer, number);
        return ClassFile.of(ClassFile.StackMapsOption.DROP_STACK_MAPS).build(ClassDesc.of(name), cb ->
        {
            cb.withVersion(49, 0);
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withMethodBody("m", mt, ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, c ->
            {
                for (int i = 0; i < k; i++)
                {
                    c.aload(0);
                    c.astore(2 + i);
                }
                Label top = c.newLabel();
                Label done = c.newLabel();
                c.labelBinding(top);
                for (int i = 0; i + 1 < k; i++)
                {
                    c.aload(2 + i + 1);
                    c.astore(2 + i);
                }
                c.aload(1);
                c.astore(2 + k - 1);
                c.aload(0);
                c.ifnull(done);
                c.goto_w(top);
                c.labelBinding(done);
                c.return_();
            });
            cb.withMethodBody("main", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String.arrayType()),
                    ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, c ->
            {
                c.getstatic(ClassDesc.of("java.lang.System"), "out", out);
                c.ldc(name + ": ran");
                c.invokevirtual(out, "println", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
                c.return_();
            });
        });
    }

    static int failures;

    static void check(VerifyCorpus.Classes classes, int k, int want)
    {
        BytecodeVerifier v = VerifyCorpus.verifier0(slow("Slow" + k, k), classes);
        long t0 = System.nanoTime();
        int r = v.verifyClass();
        long us = (System.nanoTime() - t0) / 1000;
        boolean ok = r == want;
        System.out.println("  " + k + " locals: result " + r + ", most walks from one frame " + v.statMaxPasses
                + ", " + v.statInsns + " instructions stepped, " + us + " us" + (ok ? "" : "  WRONG, wanted " + want));
        if (!ok)
        {
            failures += 1;
        }
    }

    public static void main(String[] args) throws Exception
    {
        if (args.length == 3 && args[0].equals("--write"))
        {
            int k = Integer.parseInt(args[2]);
            Files.write(Path.of(args[1], "Slow" + k + ".class"), slow("Slow" + k, k));
            return;
        }
        VerifyCorpus.Classes classes = new VerifyCorpus.Classes();
        classes.addTree(FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules/java.base"));
        int max = BytecodeVerifier.MAX_INFER_PASSES;
        System.out.println("verify slow: at most " + max + " walks from one frame");
        check(classes, max - 2, BytecodeVerifier.OK);
        check(classes, max + 2, BytecodeVerifier.E_TOO_SLOW);
        check(classes, 5000, BytecodeVerifier.E_TOO_SLOW);
        if (failures != 0)
        {
            System.out.println("verify slow: FAILED " + failures);
            System.exit(1);
        }
        System.out.println("verify slow: all ok");
    }
}
