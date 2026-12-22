/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-19
 */
package classfile;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Runs {@link BytecodeVerifier} on the host against classes HotSpot has an opinion about.
 *
 * <p>Two instruments. The corpus pass verifies every method of every class in the seed JDK's modules (or just
 * {@code java.base}) and in a directory of compiled classes: javac wrote them and HotSpot accepts them, so any
 * rejection is a verifier bug. The mutation pass changes one byte of a method's Code attribute at a time (the code,
 * the exception table, the StackMapTable) in a class from
 * the directory and asks both this verifier and HotSpot (by defining the class in a fresh loader and linking
 * it); the two verdicts are compared, and the dangerous direction -- accepted here, refused by HotSpot -- is
 * listed.
 *
 * <p>{@code --infer} verifies every class by inference whatever its version, which runs the inference verifier
 * over the whole corpus. {@code --major N} rewrites the mutated class's version first: 49 makes HotSpot use its
 * old (inference) verifier for it, 50 makes HotSpot fail over to it when the StackMapTable is broken.
 *
 * <p>Run: {@code java classfile.VerifyCorpus [--infer] [--major N] [--jrt | --jrt-all] [--dir <classes>]
 * [--mutate <class> <n>]}
 */
public final class VerifyCorpus
{
    private static final String[] WELL_KNOWN =
    {
        "java/lang/Object", "java/lang/String", "java/lang/Class", "java/lang/Throwable",
        "java/lang/invoke/MethodHandle", "java/lang/invoke/MethodType", "java/lang/Cloneable",
        "java/io/Serializable", "[Ljava/lang/Object;", "<init>", "Code", "StackMapTable",
    };

    private static final String[] ERR =
    {
        "ok", "old class", "no code", "code on abstract", "code length", "bad opcode", "truncated", "jsr/ret",
        "constant-pool index", "stack overflow", "stack underflow", "bad type", "local index", "branch target",
        "frame mismatch", "falls off end", "no frame after goto", "bad frame", "handler", "return",
        "init", "descriptor", "missing class", "switch", "uninit return", "args/locals", "invoke", "newarray",
        "frame order", "too large to infer", "too slow to infer", "protected access", "final superclass",
        "final method overridden", "interface as superclass", "class as superinterface", "not permitted by sealed",
        "supertype not accessible",
    };

    /** Class bytes by internal name, from the jrt image and any directories given. */
    static final class Classes implements VerifyHierarchy
    {
        final Map<String, Path> where = new HashMap<>();
        final Map<String, String> superOf = new HashMap<>();
        final Map<String, Boolean> iface = new HashMap<>();
        final Map<String, Integer> flags = new HashMap<>();
        final Map<String, byte[]> given = new HashMap<>();
        final Map<String, java.util.Set<String>> permitted = new HashMap<>();   // sealed classes only
        final byte[][] known = new byte[WELL_KNOWN.length][];

        Classes()
        {
            for (int i = 0; i < WELL_KNOWN.length; i++)
            {
                known[i] = WELL_KNOWN[i].getBytes(StandardCharsets.US_ASCII);
            }
        }

        void addTree(Path root) throws Exception
        {
            try (Stream<Path> s = Files.walk(root))
            {
                for (Path p : (Iterable<Path>) s::iterator)
                {
                    String rel = root.relativize(p).toString();
                    if (rel.endsWith(".class") && !rel.endsWith("module-info.class"))
                    {
                        where.putIfAbsent(rel.substring(0, rel.length() - 6), p);
                    }
                }
            }
        }

        /** Parse the header of {@code name}; false when its bytes are not known. */
        boolean load(String name)
        {
            if (iface.containsKey(name))
            {
                return true;
            }
            Path p = where.get(name);
            if (p == null && !given.containsKey(name))
            {
                return false;
            }
            try
            {
                byte[] b = p == null ? given.get(name) : Files.readAllBytes(p);
                int n = ClassReader.cpCount(b);
                int[] off = new int[n];
                int[] tag = new int[n];
                int after = ClassReader.constantPool(b, off, tag);
                int so = ClassReader.superClassNameOff(b, off, after);
                superOf.put(name, so == 0 ? null : utf8(b, so));
                iface.put(name, ClassReader.isInterface(b, after));
                flags.put(name, ClassReader.u2(b, after));
                members(name, b, off, ClassReader.fieldsStart(b, after), "f ");
                members(name, b, off, ClassReader.methodsStart(b, after), "m ");
                sealed(name, b, off, ClassReader.methodsStart(b, after));
                return true;
            }
            catch (Exception e)
            {
                throw new RuntimeException(name, e);
            }
        }

        void members(String cls, byte[] b, int[] off, int p, String kind)
        {
            int n = ClassReader.u2(b, p);
            p += 2;
            for (int i = 0; i < n; i++)
            {
                String key = kind + cls + " " + utf8(b, off[ClassReader.u2(b, p + 2)]) + " "
                        + utf8(b, off[ClassReader.u2(b, p + 4)]);
                flags.putIfAbsent(key, ClassReader.u2(b, p));
                p = ClassReader.skipAttributes(b, p + 6);
            }
        }

        /** Record the PermittedSubclasses of a class of version 61 or later; {@code p} is at its methods. */
        void sealed(String cls, byte[] b, int[] off, int p)
        {
            if (ClassReader.u2(b, 6) < 61)
            {
                return;
            }
            int n = ClassReader.u2(b, p);
            p += 2;
            for (int i = 0; i < n; i++)
            {
                p = ClassReader.skipAttributes(b, p + 6);
            }
            n = ClassReader.u2(b, p);
            p += 2;
            for (int i = 0; i < n; i++)
            {
                if (utf8(b, off[ClassReader.u2(b, p)]).equals("PermittedSubclasses"))
                {
                    int count = ClassReader.u2(b, p + 6);
                    java.util.Set<String> names = new java.util.HashSet<>();
                    for (int k = 0; k < count; k++)
                    {
                        int ci = ClassReader.u2(b, p + 8 + 2 * k);
                        names.add(utf8(b, off[ClassReader.u2(b, off[ci])]));
                    }
                    if (count > 0)
                    {
                        permitted.put(cls, names);
                    }
                }
                p += 6 + ClassReader.u4(b, p + 2);
            }
        }

        public byte[] wellKnown(int which)
        {
            return known[which];
        }

        public int permits(byte[] sup, int supOff, int supLen, byte[] sub, int subOff, int subLen)
        {
            String n = new String(sup, supOff, supLen, StandardCharsets.UTF_8);
            if (!load(n))
            {
                return -1;
            }
            java.util.Set<String> names = permitted.get(n);
            if (names == null)
            {
                return 0;
            }
            return names.contains(new String(sub, subOff, subLen, StandardCharsets.UTF_8)) ? 1 : 2;
        }

        public int classFlags(byte[] name, int off, int len)
        {
            String n = new String(name, off, len, StandardCharsets.UTF_8);
            return load(n) ? flags.get(n) : -1;
        }

        public int memberFlags(byte[] c, int cOff, int cLen, byte[] name, int nameOff, int nameLen,
                byte[] desc, int descOff, int descLen, boolean method)
        {
            String n = new String(c, cOff, cLen, StandardCharsets.UTF_8);
            if (!load(n))
            {
                return -2;
            }
            Integer f = flags.get((method ? "m " : "f ") + n + " " + new String(name, nameOff, nameLen,
                    StandardCharsets.UTF_8) + " " + new String(desc, descOff, descLen, StandardCharsets.UTF_8));
            return f == null ? -1 : f;
        }

        public int isInterface(byte[] name, int off, int len)
        {
            String n = new String(name, off, len, StandardCharsets.UTF_8);
            return load(n) ? (iface.get(n) ? 1 : 0) : -1;
        }

        public int isSubclass(byte[] sub, int subOff, int subLen, byte[] sup, int supOff, int supLen)
        {
            String want = new String(sup, supOff, supLen, StandardCharsets.UTF_8);
            String at = new String(sub, subOff, subLen, StandardCharsets.UTF_8);
            while (at != null)
            {
                if (at.equals(want))
                {
                    return 1;
                }
                if (!load(at))
                {
                    return -1;
                }
                at = superOf.get(at);
            }
            return 0;
        }

        public int superName(byte[] name, int off, int len, byte[] dst)
        {
            String n = new String(name, off, len, StandardCharsets.UTF_8);
            if (!load(n))
            {
                return -1;
            }
            String sup = superOf.get(n);
            if (sup == null)
            {
                return 0;
            }
            byte[] b = sup.getBytes(StandardCharsets.UTF_8);
            if (b.length > dst.length)
            {
                return -2 - b.length;
            }
            System.arraycopy(b, 0, dst, 0, b.length);
            return b.length;
        }
    }

    static String utf8(byte[] b, int off)
    {
        return new String(b, off + 2, ClassReader.u2(b, off), StandardCharsets.UTF_8);
    }

    static boolean forceInfer;
    static int forceMajor;

    static BytecodeVerifier verifier(byte[] b, VerifyHierarchy h)
    {
        BytecodeVerifier v = verifier0(b, h);
        v.forceInfer = forceInfer;
        return v;
    }

    static BytecodeVerifier verifier0(byte[] b, VerifyHierarchy h)
    {
        int n = ClassReader.cpCount(b);
        int[] off = new int[n];
        int[] tag = new int[n];
        int after = ClassReader.constantPool(b, off, tag);
        return new BytecodeVerifier(b, off, tag, n, after, h);
    }

    static String methodName(byte[] b, int m)
    {
        int n = ClassReader.cpCount(b);
        int[] off = new int[n];
        int[] tag = new int[n];
        ClassReader.constantPool(b, off, tag);
        return utf8(b, off[ClassReader.u2(b, m + 2)]) + utf8(b, off[ClassReader.u2(b, m + 4)]);
    }

    public static void main(String[] args) throws Exception
    {
        Classes classes = new Classes();
        List<Path> roots = new ArrayList<>();
        String mutate = null;
        int mutations = 0;
        FileSystem jrt = FileSystems.getFileSystem(URI.create("jrt:/"));
        boolean jrtBase = false;
        boolean jrtAll = false;
        for (int i = 0; i < args.length; i++)
        {
            if (args[i].equals("--jrt"))
            {
                jrtBase = true;
            }
            else if (args[i].equals("--jrt-all"))
            {
                jrtAll = true;
            }
            else if (args[i].equals("--infer"))
            {
                forceInfer = true;
            }
            else if (args[i].equals("--major"))
            {
                i += 1;
                forceMajor = Integer.parseInt(args[i]);
            }
            else if (args[i].equals("--dir"))
            {
                i += 1;
                roots.add(Path.of(args[i]));
            }
            else if (args[i].equals("--mutate"))
            {
                mutate = args[i + 1];
                mutations = Integer.parseInt(args[i + 2]);
                i += 2;
            }
        }
        // Directories first: a class the build overlays shadows the JDK's, as it does in the image.
        for (Path r : roots)
        {
            classes.addTree(r);
        }
        List<Path> modules = new ArrayList<>();
        try (Stream<Path> s = Files.list(jrt.getPath("/modules")))
        {
            s.forEach(modules::add);
        }
        for (Path m : modules)
        {
            classes.addTree(m);
        }
        int bad = 0;
        if (jrtBase || jrtAll)
        {
            for (Path m : modules)
            {
                if (jrtAll || m.getFileName().toString().equals("java.base"))
                {
                    bad += corpus(m, classes);
                }
            }
        }
        for (Path r : roots)
        {
            bad += corpus(r, classes);
        }
        if (mutate != null)
        {
            bad += mutate(mutate, mutations, classes);
        }
        if (bad != 0)
        {
            System.out.println("verify: FAILED " + bad);
            System.exit(1);
        }
        System.out.println("verify: all ok");
    }

    static int corpus(Path root, Classes classes) throws Exception
    {
        long nClasses = 0;
        long nOld = 0;
        long nMethods = 0;
        long nInsns = 0;
        long maxPasses = 0;
        String maxPassesIn = "";
        int bad = 0;
        Map<String, Integer> byReason = new TreeMap<>();
        long t0 = System.nanoTime();
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.walk(root))
        {
            s.filter(p -> p.toString().endsWith(".class") && !p.toString().endsWith("module-info.class"))
                    .forEach(files::add);
        }
        for (Path p : files)
        {
            byte[] b = Files.readAllBytes(p);
            BytecodeVerifier v = verifier(b, classes);
            int r = v.verifyClass();
            nClasses += 1;
            nMethods += v.statMethods;
            nInsns += v.statInsns;
            if (v.statMaxPasses > maxPasses)
            {
                maxPasses = v.statMaxPasses;
                maxPassesIn = root.relativize(p).toString();
            }
            if (v.inferred)
            {
                nOld += 1;
            }
            if (r != BytecodeVerifier.OK)
            {
                bad += 1;
                byReason.merge(ERR[r], 1, Integer::sum);
                if (bad <= 25)
                {
                    System.out.println("  REJECTED " + root.relativize(p) + " " + methodName(b, v.errMethod)
                            + " pc " + v.errPc + ": " + ERR[r] + " (a " + v.errA + ", b " + v.errB + ")");
                }
            }
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("verify corpus " + root + ": " + nClasses + " classes, " + nMethods + " methods, "
                + nInsns + " instructions, " + nOld + " verified by inference, " + bad
                + " rejected " + byReason + ", " + ms + " ms");
        if (maxPasses != 0)
        {
            System.out.println("  most walks from one frame: " + maxPasses + " (" + maxPassesIn + ")");
        }
        return bad;
    }

    /** A loader that defines one class from bytes and leaves every other name to its parent. */
    static final class OneClass extends ClassLoader
    {
        OneClass()
        {
            super(VerifyCorpus.class.getClassLoader());
        }

        Class<?> define(String name, byte[] b)
        {
            return defineClass(name, b, 0, b.length);
        }
    }

    static String lastRefusal;

    /** HotSpot's verdict on the class: true when it defines and links. Nothing of the mutant is run. */
    static boolean hotspotAccepts(String dotted, byte[] b)
    {
        try
        {
            Class<?> c = new OneClass().define(dotted, b);
            c.getDeclaredConstructors();                 // links the class (so verifies it) without initializing it
            c.getDeclaredMethods();                      // ... and this links an interface, which that does not
            return true;
        }
        catch (LinkageError e)
        {
            lastRefusal = String.valueOf(e).replace('\n', ' ');
            return false;
        }
    }

    /** Change one byte of a Code attribute at a time and compare this verifier's verdict with HotSpot's. The mutant
     *  is linked, never initialized. */
    static int mutate(String name, int count, Classes classes) throws Exception
    {
        byte[] orig = Files.readAllBytes(classes.where.get(name));   // --major N then makes it version N
        String dotted = name.replace('/', '.');
        if (forceMajor != 0)
        {
            orig = orig.clone();
            orig[6] = (byte) (forceMajor >> 8);
            orig[7] = (byte) forceMajor;
        }
        int n = ClassReader.cpCount(orig);
        int[] off = new int[n];
        int[] tag = new int[n];
        int after = ClassReader.constantPool(orig, off, tag);
        // The code ranges of every method.
        List<int[]> ranges = new ArrayList<>();
        int p = ClassReader.methodsStart(orig, after);
        int nm = ClassReader.u2(orig, p);
        p += 2;
        byte[] code = "Code".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < nm; i++)
        {
            int body = ClassReader.attrBodyByName(orig, off, p + 6, code);
            if (body >= 0)
            {
                // What the verifier reads: max_stack, max_locals, the code and the exception table, then the
                // StackMapTable. The debug tables beside it are the class parser's to refuse, not a verifier's.
                int codeLen = ClassReader.u4(orig, body + 4);
                int exN = ClassReader.u2(orig, body + 8 + codeLen);
                int attrs = body + 8 + codeLen + 2 + 8 * exN;
                ranges.add(new int[] { body, attrs - body, p, body });
                int sm = ClassReader.attrBodyByName(orig, off, attrs, "StackMapTable".getBytes(StandardCharsets.US_ASCII));
                if (sm >= 0 && ClassReader.u2(orig, 6) >= 50)
                {
                    ranges.add(new int[] { sm, ClassReader.u4(orig, sm - 4), p, body });
                }
            }
            p = ClassReader.skipAttributes(orig, p + 6);
        }
        if (!hotspotAccepts(dotted, orig) || verifier(orig, classes).verifyClass() != BytecodeVerifier.OK)
        {
            System.out.println("  mutate: the unchanged class " + name + " is not accepted by both");
            return 1;
        }
        Random rnd = new Random(20261219L);
        int bothAccept = 0;
        int bothReject = 0;
        int onlyWeAccept = 0;
        int onlyWeReject = 0;
        for (int k = 0; k < count; k++)
        {
            int[] r = ranges.get(rnd.nextInt(ranges.size()));
            int at = r[0] + rnd.nextInt(r[1]);
            byte[] b = orig.clone();
            int was = b[at] & 0xFF;
            int now = rnd.nextInt(256);
            if (now == was)
            {
                now = (was + 1) & 0xFF;
            }
            b[at] = (byte) now;
            BytecodeVerifier v = verifier(b, classes);
            int ours = v.verifyClass();
            boolean theirs = hotspotAccepts(dotted, b);
            if (ours == BytecodeVerifier.OK && theirs)
            {
                bothAccept += 1;
            }
            else if (ours != BytecodeVerifier.OK && !theirs)
            {
                bothReject += 1;
            }
            else if (ours == BytecodeVerifier.OK)
            {
                onlyWeAccept += 1;
                if (onlyWeAccept <= 12)
                {
                    System.out.println("  ACCEPTED HERE, REFUSED BY HOTSPOT: " + methodName(orig, r[2])
                            + " Code+" + (at - r[3]) + " byte " + was + " -> " + now + ": "
                            + lastRefusal.substring(0, Math.min(200, lastRefusal.length())));
                }
            }
            else
            {
                onlyWeReject += 1;
                if (onlyWeReject <= 12)
                {
                    System.out.println("  refused here, accepted by HotSpot: " + methodName(orig, r[2])
                            + " Code+" + (at - r[3]) + " byte " + was + " -> " + now + ": " + ERR[ours] + " at pc " + v.errPc
                            + " (a " + v.errA + ", b " + v.errB + ")");
                }
            }
        }
        System.out.println("verify mutate " + name + ": " + count + " mutants, both accept " + bothAccept
                + ", both refuse " + bothReject + ", accepted here only " + onlyWeAccept + ", refused here only "
                + onlyWeReject);
        return onlyWeAccept;
    }
}
