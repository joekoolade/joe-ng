/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-21
 */
package classfile;

import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.DiscontinuedInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Subroutines ({@code jsr}, {@code ret}) against HotSpot. No compiler has emitted them since 2006, so each case
 * is a method built here, in a class of version 49: the shapes javac once used for {@code finally}, and beside
 * them the ways a subroutine can be wrong. The verdict here must be HotSpot's, whose old verifier still checks
 * these; the same bytes are defined in a fresh loader and linked. Three cases are also tried at version 50
 * (the type checker refuses, inference accepts) and 51 (no subroutines at all).
 *
 * <p>{@code VerifyJsr --write dir} writes the classes instead.
 */
public final class VerifyJsr
{
    static final ClassDesc OBJ = ConstantDescs.CD_Object;
    static final MethodTypeDesc V = MethodTypeDesc.of(ConstantDescs.CD_void);
    static final MethodTypeDesc TAKES_OBJ = MethodTypeDesc.of(ConstantDescs.CD_void, OBJ);

    final Map<String, byte[]> classes = new LinkedHashMap<>();

    static void jsr(CodeBuilder c, Label l)
    {
        c.with(DiscontinuedInstruction.JsrInstruction.of(l));
    }

    static void jsrW(CodeBuilder c, Label l)
    {
        c.with(DiscontinuedInstruction.JsrInstruction.of(Opcode.JSR_W, l));
    }

    static void ret(CodeBuilder c, int slot)
    {
        c.with(DiscontinuedInstruction.RetInstruction.of(slot));
    }

    /** A class {@code j/Name} of version 49 with one static method {@code g(Object)}. */
    void add(String name, Consumer<CodeBuilder> code)
    {
        add(name, 49, code);
    }

    void add(String name, int major, Consumer<CodeBuilder> code)
    {
        ClassFile cf = ClassFile.of(ClassFile.StackMapsOption.DROP_STACK_MAPS,
                ClassFile.DeadCodeOption.KEEP_DEAD_CODE);
        byte[] b = cf.build(ClassDesc.ofInternalName("j/" + name), cb ->
        {
            cb.withVersion(49, 0);
            cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER);
            cb.withSuperclass(OBJ);
            cb.withMethodBody("<init>", V, ClassFile.ACC_PUBLIC, c ->
            {
                c.aload(0);
                c.invokespecial(OBJ, "<init>", V);
                c.return_();
            });
            cb.withMethodBody("g", TAKES_OBJ, ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code);
        });
        b[7] = (byte) major;                             // the builder will not write jsr into a newer class
        classes.put("j/" + name, b);
    }

    void build()
    {
        // What javac wrote for try/finally: the subroutine saves its return address and returns through it.
        Consumer<CodeBuilder> plain = c ->
        {
            Label sub = c.newLabel();
            jsr(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.iinc(2, 1);
            ret(c, 1);
        };
        Consumer<CodeBuilder> plainInit = c ->
        {
            c.iconst_0();
            c.istore(2);
            plain.accept(c);
        };
        add("Plain", plainInit);
        add("Plain50", 50, plainInit);
        add("Plain51", 51, plainInit);
        // Called from two places; local 3 is an int at one and a reference at the other, and the subroutine
        // does not touch it, so each caller still has its own after the return.
        add("TwoCallers", c ->
        {
            Label sub = c.newLabel();
            c.iconst_1();
            c.istore(3);
            jsr(c, sub);
            c.iload(3);
            c.pop();
            c.aload(0);
            c.astore(3);
            jsr(c, sub);
            c.aload(3);
            c.pop();
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            ret(c, 1);
        });
        // The same, but the subroutine writes local 3: after the return it is what the subroutine left.
        add("SubWrites", c ->
        {
            Label sub = c.newLabel();
            c.aload(0);
            c.astore(3);
            jsr(c, sub);
            c.aload(3);
            c.pop();
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.iconst_1();
            c.istore(3);
            ret(c, 1);
        });
        add("SubWritesUsedRight", c ->
        {
            Label sub = c.newLabel();
            c.aload(0);
            c.astore(3);
            jsr(c, sub);
            c.iload(3);
            c.pop();
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.iconst_1();
            c.istore(3);
            ret(c, 1);
        });
        // The subroutine only reads local 3: a read marks it too, so both callers must agree on its type.
        add("SubReadsTwoTypes", c ->
        {
            Label sub = c.newLabel();
            c.aload(0);
            c.astore(3);
            jsr(c, sub);
            c.iconst_1();
            c.istore(3);
            jsr(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.aload(3);
            c.pop();
            ret(c, 1);
        });
        add("Nested", c ->
        {
            Label outer = c.newLabel();
            Label inner = c.newLabel();
            jsr(c, outer);
            c.return_();
            c.labelBinding(outer);
            c.astore(1);
            jsr(c, inner);
            ret(c, 1);
            c.labelBinding(inner);
            c.astore(2);
            ret(c, 2);
        });
        // The inner subroutine returns straight to the outer one's caller.
        add("ReturnTwoLevels", c ->
        {
            Label outer = c.newLabel();
            Label inner = c.newLabel();
            jsr(c, outer);
            c.return_();
            c.labelBinding(outer);
            c.astore(1);
            jsr(c, inner);
            c.return_();
            c.labelBinding(inner);
            c.astore(2);
            ret(c, 1);
        });
        add("Recursive", c ->
        {
            Label sub = c.newLabel();
            jsr(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            jsr(c, sub);
            ret(c, 1);
        });
        add("RetNotAddress", c ->
        {
            Label sub = c.newLabel();
            jsr(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.pop();
            ret(c, 0);
        });
        add("LoadAddress", c ->
        {
            Label sub = c.newLabel();
            jsr(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.aload(1);
            c.pop();
            ret(c, 1);
        });
        add("AddressAsInt", c ->
        {
            Label sub = c.newLabel();
            jsr(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.istore(1);
            c.return_();
        });
        // One subroutine with two ret instructions: the old verifier allows one ret for each jsr.
        add("TwoRets", c ->
        {
            Label sub = c.newLabel();
            Label other = c.newLabel();
            jsr(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.aload(0);
            c.ifnull(other);
            ret(c, 1);
            c.labelBinding(other);
            ret(c, 1);
        });
        // Leaving a subroutine by a branch, never returning.
        add("BranchOut", c ->
        {
            Label sub = c.newLabel();
            Label out = c.newLabel();
            jsr(c, sub);
            c.labelBinding(out);
            c.return_();
            c.labelBinding(sub);
            c.pop();
            c.goto_(out);
        });
        // An object made by new does not survive a jsr.
        add("UninitAcross", c ->
        {
            Label sub = c.newLabel();
            c.new_(OBJ);
            jsr(c, sub);
            c.invokespecial(OBJ, "<init>", V);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            ret(c, 1);
        });
        add("UninitLocalAcross", c ->
        {
            Label sub = c.newLabel();
            c.new_(OBJ);
            c.astore(3);
            jsr(c, sub);
            c.aload(3);
            c.invokespecial(OBJ, "<init>", V);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            ret(c, 1);
        });
        add("UninitLocalTouched", c ->
        {
            Label sub = c.newLabel();
            c.new_(OBJ);
            c.astore(3);
            jsr(c, sub);
            c.aload(3);
            c.invokespecial(OBJ, "<init>", V);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.aload(3);
            c.pop();
            ret(c, 1);
        });
        add("WideForms", c ->
        {
            Label sub = c.newLabel();
            jsrW(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.astore(300);
            ret(c, 300);
        });
        // A jsr that is the last instruction: its ret has nowhere to return to.
        add("JsrLast", c ->
        {
            Label sub = c.newLabel();
            Label call = c.newLabel();
            c.goto_(call);
            c.labelBinding(sub);
            c.astore(1);
            ret(c, 1);
            c.labelBinding(call);
            jsr(c, sub);
        });
        // The stack the subroutine was called with comes back with it.
        add("StackAcross", c ->
        {
            Label sub = c.newLabel();
            c.aload(0);
            jsr(c, sub);
            c.pop();
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            ret(c, 1);
        });
        add("StackChanged", c ->
        {
            Label sub = c.newLabel();
            c.aload(0);
            jsr(c, sub);
            c.pop();
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.pop();
            ret(c, 1);
        });
        // A handler inside the subroutine, and a throw out of it.
        add("HandlerRets", c ->
        {
            Label sub = c.newLabel();
            Label start = c.newLabel();
            Label end = c.newLabel();
            Label handler = c.newLabel();
            jsr(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.labelBinding(start);
            c.aload(0);
            c.invokevirtual(OBJ, "hashCode", MethodTypeDesc.of(ConstantDescs.CD_int));
            c.pop();
            c.labelBinding(end);
            ret(c, 1);
            c.labelBinding(handler);
            c.pop();
            ret(c, 1);
            c.exceptionCatchAll(start, end, handler);
        });
        add("HandlerThrows", c ->
        {
            Label sub = c.newLabel();
            Label start = c.newLabel();
            Label end = c.newLabel();
            Label handler = c.newLabel();
            jsr(c, sub);
            c.return_();
            c.labelBinding(sub);
            c.astore(1);
            c.labelBinding(start);
            c.aload(0);
            c.invokevirtual(OBJ, "hashCode", MethodTypeDesc.of(ConstantDescs.CD_int));
            c.pop();
            c.labelBinding(end);
            ret(c, 1);
            c.labelBinding(handler);
            c.athrow();
            c.exceptionCatchAll(start, end, handler);
        });
        // A handler outside catches what the subroutine throws, and calls the subroutine itself: javac's
        // finally, whole.
        add("Finally", c ->
        {
            Label sub = c.newLabel();
            Label start = c.newLabel();
            Label end = c.newLabel();
            Label handler = c.newLabel();
            c.labelBinding(start);
            c.aload(0);
            c.invokevirtual(OBJ, "hashCode", MethodTypeDesc.of(ConstantDescs.CD_int));
            c.pop();
            c.labelBinding(end);
            jsr(c, sub);
            c.return_();
            c.labelBinding(handler);
            c.astore(2);
            jsr(c, sub);
            c.aload(2);
            c.athrow();
            c.labelBinding(sub);
            c.astore(3);
            c.aload(0);
            c.invokevirtual(OBJ, "hashCode", MethodTypeDesc.of(ConstantDescs.CD_int));
            c.pop();
            ret(c, 3);
            c.exceptionCatchAll(start, end, handler);
        });
        // Not subroutines, but found by mutating these classes: the old verifier lets an object that is not
        // yet initialized be stored, loaded and tested for null, and nothing else.
        add("UninitMonitor", c ->
        {
            c.new_(OBJ);
            c.monitorenter();
            c.return_();
        });
        add("UninitCompare", c ->
        {
            Label l = c.newLabel();
            c.new_(OBJ);
            c.aload(0);
            c.if_acmpeq(l);
            c.labelBinding(l);
            c.return_();
        });
        add("UninitNullTest", c ->
        {
            Label l = c.newLabel();
            c.new_(OBJ);
            c.ifnull(l);
            c.labelBinding(l);
            c.return_();
        });
        // The address of one subroutine used to return from another.
        add("WrongAddress", c ->
        {
            Label a = c.newLabel();
            Label b = c.newLabel();
            jsr(c, a);
            jsr(c, b);
            c.return_();
            c.labelBinding(a);
            c.astore(1);
            ret(c, 1);
            c.labelBinding(b);
            c.pop();
            ret(c, 1);
        });
        // Two addresses meet at one place.
        add("AddressesMerge", c ->
        {
            Label a = c.newLabel();
            Label b = c.newLabel();
            Label join = c.newLabel();
            jsr(c, a);
            jsr(c, b);
            c.return_();
            c.labelBinding(a);
            c.goto_(join);
            c.labelBinding(b);
            c.labelBinding(join);
            c.astore(1);
            ret(c, 1);
        });
    }

    final class Family extends ClassLoader
    {
        Family()
        {
            super(VerifyJsr.class.getClassLoader());
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException
        {
            byte[] b = classes.get(name.replace('.', '/'));
            if (b == null)
            {
                throw new ClassNotFoundException(name);
            }
            return defineClass(name, b, 0, b.length);
        }
    }

    String hotspot(String name)
    {
        try
        {
            Class<?> c = new Family().loadClass(name.replace('/', '.'));
            c.getDeclaredConstructors();                 // links, so verifies; initializes nothing
            c.getDeclaredMethods();
            return "ok";
        }
        catch (LinkageError e)
        {
            return e.getClass().getSimpleName();
        }
        catch (ClassNotFoundException e)
        {
            throw new RuntimeException(e);
        }
    }

    int run(VerifyCorpus.Classes hier)
    {
        hier.given.putAll(classes);
        int wrong = 0;
        int refused = 0;
        for (Map.Entry<String, byte[]> e : classes.entrySet())
        {
            BytecodeVerifier v = VerifyCorpus.verifier0(e.getValue(), hier);
            int r = v.verifyClass();
            String ours = r == BytecodeVerifier.OK ? "ok" : "VerifyError";
            String theirs = hotspot(e.getKey());
            boolean same = ours.equals(theirs);
            if (r != BytecodeVerifier.OK)
            {
                refused += 1;
            }
            if (!same)
            {
                wrong += 1;
            }
            System.out.println("  " + e.getKey() + ": " + ours + (r == BytecodeVerifier.OK ? "" : " (error " + r
                    + " at pc " + v.errPc + ")") + (same ? "" : "  WRONG, HotSpot: " + theirs));
        }
        System.out.println("verify jsr: " + classes.size() + " classes, " + refused + " refused, " + wrong
                + " unlike HotSpot");
        return wrong;
    }

    public static void main(String[] args) throws Exception
    {
        VerifyCorpus.Classes hier = new VerifyCorpus.Classes();
        hier.addTree(FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules/java.base"));
        VerifyJsr j = new VerifyJsr();
        j.build();
        if (args.length == 2 && args[0].equals("--write"))
        {
            for (Map.Entry<String, byte[]> e : j.classes.entrySet())
            {
                Path p = Path.of(args[1], e.getKey() + ".class");
                Files.createDirectories(p.getParent());
                Files.write(p, e.getValue());
            }
            return;
        }
        if (j.run(hier) != 0)
        {
            System.out.println("verify jsr: FAILED");
            System.exit(1);
        }
        System.out.println("verify jsr: all ok");
    }
}
