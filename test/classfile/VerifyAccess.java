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

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.attribute.PermittedSubclassesAttribute;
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
 * The protected check (JVMS 4.10.1.8) and the class-level rules (final, sealed, supertype kind and access),
 * against HotSpot. javac will not compile a class that
 * breaks any of them, so each case is a class built here: a subclass in another package that uses a protected
 * member of its superclass on an object that is not its own, a class that extends a final class, a class that
 * overrides a final method -- and beside each, the nearest classes that break nothing. Every case is built at
 * version 49 (inference) and at the current version (the type checker); the verdict here must be HotSpot's,
 * which is asked by defining the same bytes in a fresh loader and linking the class.
 *
 * <p>{@code VerifyAccess --write dir} writes the classes instead.
 */
public final class VerifyAccess
{
    static final int PUB = ClassFile.ACC_PUBLIC;
    static final int PROT = ClassFile.ACC_PROTECTED;
    static final int PRIV = ClassFile.ACC_PRIVATE;
    static final int STAT = ClassFile.ACC_STATIC;
    static final int FIN = ClassFile.ACC_FINAL;
    static final ClassDesc OBJ = ConstantDescs.CD_Object;
    static final MethodTypeDesc V = MethodTypeDesc.of(ConstantDescs.CD_void);
    static final MethodTypeDesc I = MethodTypeDesc.of(ConstantDescs.CD_int);

    final Map<String, byte[]> classes = new LinkedHashMap<>();
    final int major;
    final String tag;

    VerifyAccess(int major)
    {
        this.major = major;
        this.tag = "V" + major;
    }

    static ClassDesc cd(String internal)
    {
        return internal.startsWith("[") ? ClassDesc.ofDescriptor(internal) : ClassDesc.ofInternalName(internal);
    }

    /** A class named {@code pkg/Name<tag>}; {@code sup} is an internal name. Every class gets a public
     *  no-argument constructor calling {@code superCtor} unless {@code body} is told otherwise. */
    void add(String name, String sup, int flags, Consumer<ClassBuilder> body)
    {
        ClassFile cf = major < 50 ? ClassFile.of(ClassFile.StackMapsOption.DROP_STACK_MAPS) : ClassFile.of();
        byte[] b = cf.build(cd(name), cb ->
        {
            if (major < 50)
            {
                cb.withVersion(major, 0);
            }
            cb.withFlags(flags | ClassFile.ACC_SUPER);
            cb.withSuperclass(cd(sup));
            body.accept(cb);
        });
        classes.put(name, b);
    }

    static void ctor(ClassBuilder cb, int flags, String sup, MethodTypeDesc superDesc)
    {
        cb.withMethodBody("<init>", V, flags, c ->
        {
            c.aload(0);
            if (superDesc.parameterCount() == 1)
            {
                c.iconst_1();
            }
            c.invokespecial(cd(sup), "<init>", superDesc);
            c.return_();
        });
    }

    static void intMethod(ClassBuilder cb, String name, int flags)
    {
        cb.withMethodBody(name, I, flags, c ->
        {
            c.iconst_1();
            c.ireturn();
        });
    }

    /** A subclass of {@code sup} with one static method {@code g(arg)} whose body is {@code code}. */
    void user(String name, String sup, String argType, MethodTypeDesc superCtor, Consumer<CodeBuilder> code)
    {
        add(name, sup, PUB, cb ->
        {
            ctor(cb, PUB, sup, superCtor);
            cb.withMethodBody("g", MethodTypeDesc.of(ConstantDescs.CD_void, cd(argType)), PUB | STAT, c ->
            {
                code.accept(c);
                c.return_();
            });
        });
    }

    void build()
    {
        String base = "p/PBase" + tag;
        ClassDesc baseD = cd(base);
        MethodTypeDesc intCtor = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int);
        add(base, "java/lang/Object", PUB, cb ->
        {
            cb.withField("f", ConstantDescs.CD_int, PROT);
            ctor(cb, PROT, "java/lang/Object", V);
            cb.withMethodBody("<init>", intCtor, PUB, c ->
            {
                c.aload(0);
                c.invokespecial(OBJ, "<init>", V);
                c.return_();
            });
            intMethod(cb, "m", PROT);
        });
        // The same package: protected is no restriction there.
        user("p/PSame" + tag, base, base, V, c -> c.aload(0).getfield(baseD, "f", ConstantDescs.CD_int).pop());
        // Another package, on an object typed as the superclass.
        user("q/QGet" + tag, base, base, V, c -> c.aload(0).getfield(baseD, "f", ConstantDescs.CD_int).pop());
        user("q/QPut" + tag, base, base, V, c -> c.aload(0).iconst_1().putfield(baseD, "f", ConstantDescs.CD_int));
        user("q/QCall" + tag, base, base, V, c -> c.aload(0).invokevirtual(baseD, "m", I).pop());
        user("q/QNew" + tag, base, base, V, c -> c.new_(baseD).dup().invokespecial(baseD, "<init>", V).pop());
        // Another package, breaking nothing: on its own type, on null, through the public constructor.
        String self = "q/QGetSelf" + tag;
        user(self, base, self, V, c -> c.aload(0).getfield(baseD, "f", ConstantDescs.CD_int).pop());
        String selfRef = "q/QRefSelf" + tag;
        user(selfRef, base, selfRef, V, c -> c.aload(0).getfield(cd(selfRef), "f", ConstantDescs.CD_int).pop());
        String selfCall = "q/QCallSelf" + tag;
        user(selfCall, base, selfCall, V, c -> c.aload(0).invokevirtual(baseD, "m", I).pop());
        user("q/QNull" + tag, base, base, V, c -> c.aconst_null().getfield(baseD, "f", ConstantDescs.CD_int).pop());
        user("q/QNewPub" + tag, base, base, V,
                c -> c.new_(baseD).dup().iconst_1().invokespecial(baseD, "<init>", intCtor).pop());
        // Object.clone() is protected and Object is everyone's superclass in another package.
        user("q/QCloneObj" + tag, "java/lang/Object", "java/lang/Object", V,
                c -> c.aload(0).invokevirtual(OBJ, "clone", MethodTypeDesc.of(OBJ)).pop());
        user("q/QCloneArr" + tag, "java/lang/Object", "[I", V,
                c -> c.aload(0).invokevirtual(OBJ, "clone", MethodTypeDesc.of(OBJ)).pop());
        user("q/QCloneArr2" + tag, "java/lang/Object", "[Ljava/lang/String;", V,
                c -> c.aload(0).invokevirtual(OBJ, "clone", MethodTypeDesc.of(OBJ)).pop());
        user("q/QFinalizeArr" + tag, "java/lang/Object", "[I", V, c -> c.aload(0).invokevirtual(OBJ, "finalize", V));
        // Not a subclass at all: nothing for the verifier, the failure is resolution's when the code runs.
        user("q/QOther" + tag, "java/lang/Object", base, V,
                c -> c.aload(0).getfield(baseD, "f", ConstantDescs.CD_int).pop());

        // Final classes.
        String fbase = "p/FBase" + tag;
        add(fbase, "java/lang/Object", PUB | FIN, cb -> ctor(cb, PUB, "java/lang/Object", V));
        add("q/FSub" + tag, fbase, PUB, cb -> ctor(cb, PUB, fbase, V));

        // Final methods.
        String mbase = "p/MBase" + tag;
        add(mbase, "java/lang/Object", PUB, cb ->
        {
            ctor(cb, PUB, "java/lang/Object", V);
            intMethod(cb, "a", PUB | FIN);
            intMethod(cb, "b", FIN);
            intMethod(cb, "c", PRIV | FIN);
            intMethod(cb, "d", PUB | STAT | FIN);
            intMethod(cb, "e", PROT | FIN);
            intMethod(cb, "n", PUB);
        });
        over("q/MA" + tag, mbase, "a", PUB);
        over("q/MB" + tag, mbase, "b", PUB);              // package-private in another package: not overridden
        over("p/MB2" + tag, mbase, "b", PUB);
        over("q/MC" + tag, mbase, "c", PUB);
        over("q/MD" + tag, mbase, "d", PUB);
        over("q/ME" + tag, mbase, "e", PUB);
        over("q/MN" + tag, mbase, "n", PUB);
        over("q/MAStatic" + tag, mbase, "a", PUB | STAT);
        over("q/MAPrivate" + tag, mbase, "a", PRIV);
        String mid = "q/Mid" + tag;
        add(mid, mbase, PUB, cb -> ctor(cb, PUB, mbase, V));
        over("q/MGrand" + tag, mid, "a", PUB);
        over("q/MWait" + tag, "java/lang/Object", "getClass", PUB, MethodTypeDesc.of(ConstantDescs.CD_Class));

        // Supertypes that are not accessible: package-private, in another package.
        String hbase = "p/HBase" + tag;
        add(hbase, "java/lang/Object", 0, cb -> ctor(cb, PUB, "java/lang/Object", V));
        add("p/HSame" + tag, hbase, PUB, cb -> ctor(cb, PUB, hbase, V));
        add("q/HOther" + tag, hbase, PUB, cb -> ctor(cb, PUB, hbase, V));
        String hif = "p/HIface" + tag;
        iface(hif, 0);
        impl("p/HImplSame" + tag, PUB, hif);
        impl("q/HImplOther" + tag, PUB, hif);

        // Supertypes of the wrong kind.
        String pif = "p/PubIface" + tag;
        iface(pif, PUB);
        impl("q/KImpl" + tag, PUB, pif);
        add("q/KExtendsIface" + tag, pif, PUB, cb -> ctor(cb, PUB, "java/lang/Object", V));
        impl("q/KImplClass" + tag, PUB, mbase);

        // Sealed: the subclass must be listed, and public or in the sealed class's package. The attribute means
        // nothing in a class older than version 61, so at version 49 all of these are accepted.
        String sbase = "p/SBase" + tag;
        add(sbase, "java/lang/Object", PUB, cb ->
        {
            ctor(cb, PUB, "java/lang/Object", V);
            cb.with(PermittedSubclassesAttribute.ofSymbols(cd("p/SOk" + tag), cd("q/SPubOther" + tag),
                    cd("q/SHidden" + tag), cd("p/SHiddenSame" + tag)));
        });
        add("p/SOk" + tag, sbase, PUB, cb -> ctor(cb, PUB, sbase, V));
        add("p/SNot" + tag, sbase, PUB, cb -> ctor(cb, PUB, sbase, V));
        add("q/SPubOther" + tag, sbase, PUB, cb -> ctor(cb, PUB, sbase, V));
        add("q/SHidden" + tag, sbase, 0, cb -> ctor(cb, PUB, sbase, V));
        add("p/SHiddenSame" + tag, sbase, 0, cb -> ctor(cb, PUB, sbase, V));
        String sif = "p/SIface" + tag;
        ifaceWith(sif, PUB, cb -> cb.with(PermittedSubclassesAttribute.ofSymbols(cd("q/SImplOk" + tag))));
        impl("q/SImplOk" + tag, PUB, sif);
        impl("q/SImplNot" + tag, PUB, sif);
        // A sealed JDK interface: nothing outside it is listed.
        impl("q/SImplJdk" + tag, PUB, "java/lang/constant/ConstantDesc");
    }

    void iface(String name, int flags)
    {
        ifaceWith(name, flags, cb -> { });
    }

    void ifaceWith(String name, int flags, Consumer<ClassBuilder> body)
    {
        ClassFile cf = ClassFile.of();
        classes.put(name, cf.build(cd(name), cb ->
        {
            if (major < 50)
            {
                cb.withVersion(major, 0);
            }
            cb.withFlags(flags | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT);
            cb.withSuperclass(OBJ);
            body.accept(cb);
        }));
    }

    /** A class extending Object that names {@code itf} as a superinterface. */
    void impl(String name, int flags, String itf)
    {
        add(name, "java/lang/Object", flags, cb ->
        {
            cb.withInterfaceSymbols(cd(itf));
            ctor(cb, PUB, "java/lang/Object", V);
        });
    }

    void over(String name, String sup, String method, int flags)
    {
        add(name, sup, PUB, cb ->
        {
            ctor(cb, PUB, sup, V);
            intMethod(cb, method, flags);
        });
    }

    void over(String name, String sup, String method, int flags, MethodTypeDesc desc)
    {
        add(name, sup, PUB, cb ->
        {
            ctor(cb, PUB, sup, V);
            cb.withMethodBody(method, desc, flags, c ->
            {
                c.aconst_null();
                c.areturn();
            });
        });
    }

    /** Defines the family's classes by name, all in this one loader, so a package here is one run-time package. */
    final class Family extends ClassLoader
    {
        Family()
        {
            super(VerifyAccess.class.getClassLoader());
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

    /** What HotSpot says to the class: "ok", or the name of the error linking it throws. */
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

    static String here(int r)
    {
        if (r == BytecodeVerifier.OK)
        {
            return "ok";
        }
        if (r == BytecodeVerifier.E_PROTECTED)
        {
            return "VerifyError";
        }
        if (r == BytecodeVerifier.E_FINAL_CLASS || r == BytecodeVerifier.E_FINAL_METHOD
                || r == BytecodeVerifier.E_SUPER_INTERFACE || r == BytecodeVerifier.E_NOT_INTERFACE
                || r == BytecodeVerifier.E_SEALED)
        {
            return "IncompatibleClassChangeError";
        }
        if (r == BytecodeVerifier.E_SUPER_ACCESS)
        {
            return "IllegalAccessError";
        }
        return "error " + r;
    }

    int run(VerifyCorpus.Classes hier)
    {
        hier.given.putAll(classes);
        int wrong = 0;
        int refused = 0;
        for (Map.Entry<String, byte[]> e : classes.entrySet())
        {
            BytecodeVerifier v = VerifyCorpus.verifier0(e.getValue(), hier);
            String ours = here(v.verifyClass());
            String theirs = hotspot(e.getKey());
            boolean same = ours.equals(theirs);
            if (!ours.equals("ok"))
            {
                refused += 1;
            }
            if (!same)
            {
                wrong += 1;
            }
            System.out.println("  " + e.getKey() + ": " + ours + (same ? "" : "  WRONG, HotSpot: " + theirs));
        }
        System.out.println("verify access, version " + major + ": " + classes.size() + " classes, " + refused
                + " refused, " + wrong + " unlike HotSpot");
        return wrong;
    }

    public static void main(String[] args) throws Exception
    {
        VerifyCorpus.Classes hier = new VerifyCorpus.Classes();
        hier.addTree(FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules/java.base"));
        int wrong = 0;
        for (int major : new int[] { 49, ClassFile.latestMajorVersion() })
        {
            VerifyAccess a = new VerifyAccess(major);
            a.build();
            if (args.length == 2 && args[0].equals("--write"))
            {
                for (Map.Entry<String, byte[]> e : a.classes.entrySet())
                {
                    Path p = Path.of(args[1], e.getKey() + ".class");
                    Files.createDirectories(p.getParent());
                    Files.write(p, e.getValue());
                }
                continue;
            }
            wrong += a.run(hier);
        }
        if (wrong != 0)
        {
            System.out.println("verify access: FAILED " + wrong);
            System.exit(1);
        }
        System.out.println("verify access: all ok");
    }
}
