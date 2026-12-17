/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-07-18
 */
package writer;

import asm.CodeBuffer;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * M2: build the multi-class runtime image. Starting from {@code vm.VM.boot},
 * {@link ImageBuilder} discovers and compiles every reachable method across
 * classes (here {@code VM} + {@code board.Uart}), lays them out, and
 * relocates the calls between them — a multi-method, multi-class Java program
 * booting on bare metal (PLAN.md §4 M2). It still prints "hello from joe-ng",
 * now driven by real cross-class {@code BL} calls rather than one inlined method.
 *
 * Usage: {@code java writer.BuildRuntimeImage [classesDir] [output]}.
 */
public final class BuildRuntimeImage
{

    private static final String ENTRY = "vm/VM.boot()V";

    // Embed ALL of stock java.base into the class table (~28.5 MiB image); the on-metal demand-loader pulls
    // any of it by name, reachability-gated. ON and green: all demos run with the full java.base embedded.
    // Prerequisites that made it work (see embedAllJavaBase): reachable-mode migration + the memory-map
    // relocation above the image; java.lang.constant.{Constable,ConstantDesc} override stubs; skipClinit on the
    // demand-load demos; single-core heap reclaim between batches (VM.SMP_ENABLED off) so demand-load code
    // stays within the A64 bl +-128 MiB reach; and the bumped loader caps.
    private static final boolean EMBED_ALL_JAVABASE = true;

    /**
     * {@code --init <file>}: the bytes baked as {@code /etc/init} in place of {@code ramfs/etc/init}, which is left
     * untouched. This lets several images with different manifests build from one checkout at once (the
     * regression harness runs probe images in parallel); null bakes the tree's own file.
     */
    private static byte[] initOverride;

    public static CodeBuffer build(Path classesDir) throws IOException
    {
        ClassRegistry registry = populateRegistry(classesDir);

        ImageBuilder ib = new ImageBuilder(registry);
        CodeBuffer cb = buildImage(ib, registry);
        buildIdWord = ib.buildIdWord;
        return cb;
    }

    /** Word offset of {@code vm/VM.buildId} in the image {@link #build} made last; -1 if nothing reads it. */
    private static int buildIdWord = -1;

    /** The trailer's first 16 bytes; the build id's 16 lowercase hex digits follow. */
    static final String TRAILER_MAGIC = "joe-ng build id\n";

    /** Bytes the trailer adds at the end of {@code kernel8.img}. */
    static final int TRAILER_BYTES = 32;

    /**
     * Stamp the build id and append its trailer. The id is the first 8 bytes of the SHA-256 of {@code image} as
     * built -- the {@code vm/VM.buildId} cell still zero, no trailer -- so it names the code, the baked objects
     * and the RAMFS together, and is reproducible from the file: zero the cell, drop the trailer, hash.
     *
     * <p>The id is written twice. The static cell is how the RUNNING VM knows its own id; the trailer
     * ({@link #TRAILER_MAGIC} plus 16 hex digits, the last 32 bytes of the file) is how anything else reads it
     * WITHOUT booting the image -- the web server reading a staged {@code kernel8.new}, or {@code push.sh}
     * reading the image it is about to send ({@code tail -c 16}). The image has no header (byte 0 is the first
     * instruction), so the end of the file is the one offset fixed across builds.
     */
    /**
     * Append {@link VirtPrelude} (16-byte aligned) and point word 0 at it: on QEMU {@code virt} the routine runs
     * first, turns the MMU on so the image's 0x80000-based addresses hold, restores word 0 and enters the image.
     */
    static byte[] appendPrelude(byte[] image)
    {
        int at = (image.length + 15) & ~15;
        int word0 = (image[0] & 0xFF) | ((image[1] & 0xFF) << 8) | ((image[2] & 0xFF) << 16) | ((image[3] & 0xFF) << 24);
        int[] prelude;                                     // the board's start-up routine (raw words, before any Java)
        if (ImageBuilder.boardVirt)
        {
            prelude = VirtPrelude.build(at, word0);        // MMU on at a load offset of 0x4000_0000
        }
        else
        {
            prelude = Bcm2711Prelude.build(at, word0);     // EL2 -> EL1
        }
        byte[] out = java.util.Arrays.copyOf(image, at + prelude.length * 4);
        int k = 0;
        while (k < prelude.length)
        {
            putWord(out, at + k * 4, prelude[k]);
            k += 1;
        }
        putWord(out, 0, asm.A64Enc.b(at / 4));
        System.out.printf("board %s: start-up routine at +0x%x (%d words)%n", ImageBuilder.boardVirt ? "virt" : "pi4",
                at, prelude.length);
        return out;
    }

    private static void putWord(byte[] b, int at, int v)
    {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >>> 8);
        b[at + 2] = (byte) (v >>> 16);
        b[at + 3] = (byte) (v >>> 24);
    }

    static byte[] stampBuildId(byte[] image) throws IOException
    {
        java.security.MessageDigest md;
        try
        {
            md = java.security.MessageDigest.getInstance("SHA-256");
        }
        catch (java.security.NoSuchAlgorithmException e)
        {
            throw new IOException(e);
        }
        byte[] h = md.digest(image);
        long id = 0L;
        int i = 0;
        while (i < 8)
        {
            id = (id << 8) | (h[i] & 0xFFL);
            i = i + 1;
        }
        if (buildIdWord >= 0)
        {
            int at = buildIdWord * 4;
            int b = 0;
            while (b < 8)
            {
                image[at + b] = (byte) (id >>> (8 * b));             // little-endian, as the VM reads a long
                b = b + 1;
            }
        }
        else
        {
            System.out.println("  build id: no reader of vm/VM.buildId -- the cell is absent, trailer only");
        }
        String hex = String.format("%016x", id);
        byte[] out = java.util.Arrays.copyOf(image, image.length + TRAILER_BYTES);
        byte[] t = (TRAILER_MAGIC + hex).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(t, 0, out, image.length, TRAILER_BYTES);
        System.out.println("build id " + hex);
        System.out.println("gc maps: " + (compiler.Baseline.gcMapWords * 4 / 1024) + " KB after "
                + (compiler.Baseline.gcMapCodeWords * 4 / 1024) + " KB of code; " + compiler.Baseline.gcMapsUnsolved
                + " methods unsolved; methods=" + compiler.RefMaps.statMethods + " sites=" + compiler.RefMaps.statSites
                + " uniqueWords=" + compiler.RefMaps.statUniqueWords);
        System.out.println("runtime checks: " + ImageBuilder.checkedMethods + " methods (" + (ImageBuilder.checkedWords * 4 / 1024)
                + " KB) compiled with the JVMS checks; " + ImageBuilder.uncheckedMethods + " methods ("
                + (ImageBuilder.uncheckedWords * 4 / 1024) + " KB) without");
        System.out.println("yieldpoints: " + compiler.Baseline.yieldPollsEmitted + " baked");
        return out;
    }

    /**
     * A class resolver over the same set {@link #populateRegistry} builds, for compiling a single method outside
     * an image build (CompilerTest's deep-stack-handler guard asks the compiler how deep a method really runs).
     */
    public static compiler.BaselineCompiler.ClassResolver classResolver(Path classesDir) throws IOException
    {
        ClassRegistry registry = populateRegistry(classesDir);
        return registry::resolve;
    }

    /**
     * Fill a {@link ClassRegistry} with the exact class set the image embeds: the compiled tree (guest
     * overrides + demos), the stock java.base classes, and the stock-collection overwrites. Factored out so
     * the closure probe ({@link ClosureProbe}) can measure a demo's reachable closure over the identical set.
     */
    static ClassRegistry populateRegistry(Path classesDir) throws IOException
    {
        // The registry is the writer's class source (PLAN.md §M5.5c): a pure name->bytes
        // lookup ImageBuilder can run on metal. The seed host fills it from the compiled
        // tree here; over-inclusion is harmless (parsing is lazy, only reachable classes
        // are ever parsed). The metal harness will fill it from embedded blobs instead.
        ClassRegistry registry = new ClassRegistry();
        registerTree(classesDir, registry);
        // Real, unmodified classes from the JDK's java.base module (not in the compiled tree).
        try (var in = Integer.class.getResourceAsStream("/java/lang/Math.class"))
        {
            registry.add("java/lang/Math", in.readAllBytes());
        }
        try (var in = Integer.class.getResourceAsStream("/java/lang/Integer.class"))
        {
            registry.add("java/lang/Integer", in.readAllBytes());
        }
        try (var in = Integer.class.getResourceAsStream("/java/lang/Long.class"))
        {
            registry.add("java/lang/Long", in.readAllBytes());
        }
        try (var in = Integer.class.getResourceAsStream("/java/util/Objects.class"))
        {
            registry.add("java/util/Objects", in.readAllBytes());
        }
        try (var in = Integer.class.getResourceAsStream("/java/util/Arrays.class"))
        {
            registry.add("java/util/Arrays", in.readAllBytes());
        }
        try (var in = Integer.class.getResourceAsStream("/java/lang/Integer$IntegerCache.class"))
        {
            registry.add("java/lang/Integer$IntegerCache", in.readAllBytes());
        }

        // Embed the ENTIRE stock java.base so the on-metal demand-loader can pull any of it by name (the
        // reachability-gated closure keeps each program to only what it reaches). Walk the seed JVM's own
        // java.base via the jrt filesystem; guest overrides + the classes above already registered win
        // (addIfAbsent), so the mini runtime shadows the stock class where we provide one.
        // GATED OFF until the compile-all mini demos are migrated to reachable-mode (or retired): with stock
        // classes present, those demos compile unreached stubs whose dangling refs to stock classes (e.g. mini
        // Thread -> UnsupportedOperationException) now resolve and MIX stock-with-mini -> breakage. Flipping
        // this to true is the embed-all step, paired with that migration.
        if (EMBED_ALL_JAVABASE)
        {
            embedAllJavaBase(registry);
        }

        // Retire the mini java.util collections: prefer the UNMODIFIED stock java.base classes for the
        // collection API, shadowing the mini overrides that registerTree registered first. The demand-loader
        // (two-phase, load-order-robust) pulls each one's real closure (AbstractList/AbstractCollection,
        // ArrayList$Itr, HashMap$Node, ...). The mini sources remain but their bytes are no longer embedded.
        for (String c : new String[]{
                "java/util/ArrayList", "java/util/List", "java/util/Collection", "java/util/Iterator",
                "java/util/HashMap", "java/util/Map", "java/lang/Iterable"})
        {
            try (var in = Integer.class.getResourceAsStream("/" + c + ".class"))
            {
                registry.overwrite(c, in.readAllBytes());
            }
        }
        return registry;
    }

    /** Embed the runtime blobs and compile {@code vm/VM.boot} + its reachable closure into the image. */
    static CodeBuffer buildImage(ImageBuilder ib, ClassRegistry registry) throws IOException
    {
        // Embed raw .class bytes for the on-metal loader (M4) — NOT compiled here.
        ib.addBlob("vm/VM.guestBytes",   "vm/VM.guestLen",   "vm/Guest",       registry.rawBytes("vm/Guest"));
        ib.addBlob("vm/VM.greeterBytes", "vm/VM.greeterLen", "vm/Greeter",     registry.rawBytes("vm/Greeter"));
        ib.addBlob("vm/VM.alphaBytes",   "vm/VM.alphaLen",   "vm/Alpha",       registry.rawBytes("vm/Alpha"));
        ib.addBlob("vm/VM.betaBytes",    "vm/VM.betaLen",    "vm/Beta",        registry.rawBytes("vm/Beta"));
        ib.addBlob("vm/VM.myExcBytes",   "vm/VM.myExcLen",   "vm/MyExc",       registry.rawBytes("vm/MyExc"));
        ib.addBlob("vm/VM.mathBytes",    "vm/VM.mathLen",    "java/lang/Math", registry.rawBytes("java/lang/Math"));
        // The mini java.base + the demand-loaded program (embedded raw; loaded on the metal by vm/Loader).
        // Order here must match VM.blobClass (the metal writer's self-build model of the blob region).
        ib.addBlob("vm/VM.runnableBytes",    "vm/VM.runnableLen",    "java/lang/Runnable",             registry.rawBytes("java/lang/Runnable"));
        ib.addBlob("vm/VM.threadBytes",      "vm/VM.threadLen",      "java/lang/Thread",               registry.rawBytes("java/lang/Thread"));
        ib.addBlob("vm/VM.semBytes",         "vm/VM.semLen",         "java/util/concurrent/Semaphore", registry.rawBytes("java/util/concurrent/Semaphore"));
        ib.addBlob("vm/VM.philosopherBytes", "vm/VM.philosopherLen", "demo/Philosopher",               registry.rawBytes("demo/Philosopher"));
        // invokedynamic slice 1: a mini java/lang/String (concat result) + the concat demo program.
        ib.addBlob("vm/VM.stringBytes",      "vm/VM.stringLen",      "java/lang/String",               registry.rawBytes("java/lang/String"));
        // invokedynamic slice 1c/1d: the lambda demo program + a SAM-with-arg functional interface.
        ib.addBlob("vm/VM.intOpBytes",       "vm/VM.intOpLen",       "demo/IntOp",                     registry.rawBytes("demo/IntOp"));
        // Experiment: a real, unmodified java.base class (java/lang/Integer) to map the loader's reach.
        ib.addBlob("vm/VM.integerBytes",     "vm/VM.integerLen",     "java/lang/Integer",              registry.rawBytes("java/lang/Integer"));
        // real-shaped String + StringBuilder + their demo.
        ib.addBlob("vm/VM.stringBuilderBytes", "vm/VM.stringBuilderLen", "java/lang/StringBuilder",     registry.rawBytes("java/lang/StringBuilder"));
        // implicit exceptions: the mini exception hierarchy (Type chain for catch) + the demo. Order matches VM.blobClass.
        ib.addBlob("vm/VM.throwableBytes",   "vm/VM.throwableLen",   "java/lang/Throwable",                     registry.rawBytes("java/lang/Throwable"));
        ib.addBlob("vm/VM.exceptionBytes",   "vm/VM.exceptionLen",   "java/lang/Exception",                     registry.rawBytes("java/lang/Exception"));
        ib.addBlob("vm/VM.runtimeExcBytes",  "vm/VM.runtimeExcLen",  "java/lang/RuntimeException",              registry.rawBytes("java/lang/RuntimeException"));
        ib.addBlob("vm/VM.npeBytes",         "vm/VM.npeLen",         "java/lang/NullPointerException",          registry.rawBytes("java/lang/NullPointerException"));
        ib.addBlob("vm/VM.ioobeBytes",       "vm/VM.ioobeLen",       "java/lang/IndexOutOfBoundsException",     registry.rawBytes("java/lang/IndexOutOfBoundsException"));
        ib.addBlob("vm/VM.aioobeBytes",      "vm/VM.aioobeLen",      "java/lang/ArrayIndexOutOfBoundsException", registry.rawBytes("java/lang/ArrayIndexOutOfBoundsException"));
        // mini collections: java/util/ArrayList + its demo. Order matches VM.blobClass.
        ib.addBlob("vm/VM.arrayListBytes",   "vm/VM.arrayListLen",   "java/util/ArrayList",                     registry.rawBytes("java/util/ArrayList"));
        // java/util/HashMap + the mini java/lang/Object root (its hashCode/equals slots) + the demo.
        ib.addBlob("vm/VM.objectBytes",      "vm/VM.objectLen",      "java/lang/Object",                        registry.rawBytes("java/lang/Object"));
        ib.addBlob("vm/VM.hashMapBytes",     "vm/VM.hashMapLen",     "java/util/HashMap",                       registry.rawBytes("java/util/HashMap"));
        // real-java.base probe: a second unmodified class (java/lang/Long); Integer is already embedded above.
        ib.addBlob("vm/VM.longBytes",        "vm/VM.longLen",        "java/lang/Long",                          registry.rawBytes("java/lang/Long"));
        // dep/native surface for real Integer.parseInt: mini Character.digit + NumberFormatException hierarchy.
        ib.addBlob("vm/VM.characterBytes",   "vm/VM.characterLen",   "java/lang/Character",                     registry.rawBytes("java/lang/Character"));
        ib.addBlob("vm/VM.illegalArgBytes",  "vm/VM.illegalArgLen",  "java/lang/IllegalArgumentException",      registry.rawBytes("java/lang/IllegalArgumentException"));
        ib.addBlob("vm/VM.numberFmtBytes",   "vm/VM.numberFmtLen",   "java/lang/NumberFormatException",         registry.rawBytes("java/lang/NumberFormatException"));
        // reachable-loadAll demo: loads the real Integer via the closure path and calls parseInt.
        // real Integer.toString surface: mini StringLatin1 + DecimalDigits + the demo.
        ib.addBlob("vm/VM.stringLatin1Bytes","vm/VM.stringLatin1Len","java/lang/StringLatin1",                  registry.rawBytes("java/lang/StringLatin1"));
        ib.addBlob("vm/VM.decimalDigitsBytes","vm/VM.decimalDigitsLen","jdk/internal/util/DecimalDigits",       registry.rawBytes("jdk/internal/util/DecimalDigits"));
        // Integer.toHexString + Long.toString demo (real Integer.digits seeded by the loader; DecimalDigits long overloads).
        // Long.parseLong + Long.toHexString demo (formatUnsignedLong0 also indexes the seeded Integer.digits).
        // integer Math methods (floorDiv/floorMod/addExact) + the ArithmeticException addExact throws on overflow.
        ib.addBlob("vm/VM.arithExcBytes",    "vm/VM.arithExcLen",    "java/lang/ArithmeticException",           registry.rawBytes("java/lang/ArithmeticException"));
        // real java.util.Objects (equals/hashCode dispatch through the Object root; requireNonNull) + its demo.
        ib.addBlob("vm/VM.objectsBytes",     "vm/VM.objectsLen",     "java/util/Objects",                       registry.rawBytes("java/util/Objects"));
        // real java.util.Arrays (fill/equals/binarySearch) + mini ArraysSupport.mismatch (for equals) + demo.
        ib.addBlob("vm/VM.arraysBytes",      "vm/VM.arraysLen",      "java/util/Arrays",                        registry.rawBytes("java/util/Arrays"));
        ib.addBlob("vm/VM.arraysSupportBytes","vm/VM.arraysSupportLen","jdk/internal/util/ArraysSupport",        registry.rawBytes("jdk/internal/util/ArraysSupport"));
        // Integer.valueOf autoboxing via HashMap: mini java/lang/Number (Integer's super) + real
        // Integer$IntegerCache (its statics read as 0 with <clinit> skipped -> valueOf takes new Integer) + demo.
        ib.addBlob("vm/VM.numberBytes",      "vm/VM.numberLen",      "java/lang/Number",                        registry.rawBytes("java/lang/Number"));
        ib.addBlob("vm/VM.integerCacheBytes","vm/VM.integerCacheLen","java/lang/Integer$IntegerCache",           registry.rawBytes("java/lang/Integer$IntegerCache"));
        // String indexOf/substring (methods added to the mini String) + its demo.
        ib.addBlob("vm/VM.listBytes",        "vm/VM.listLen",        "java/util/List",                          registry.rawBytes("java/util/List"));
        ib.addBlob("vm/VM.iterableBytes",    "vm/VM.iterableLen",    "java/lang/Iterable",                      registry.rawBytes("java/lang/Iterable"));
        ib.addBlob("vm/VM.iteratorBytes",    "vm/VM.iteratorLen",    "java/util/Iterator",                      registry.rawBytes("java/util/Iterator"));
        // (#34 teardown: mini ArrayListIterator / LinkedList{,Node,Iterator} retired -- stock ArrayList$Itr /
        //  LinkedList$Node etc. are demand-loaded from the embedded java.base; stock LinkedList too.)
        ib.addBlob("vm/VM.mapBytes",         "vm/VM.mapLen",         "java/util/Map",                           registry.rawBytes("java/util/Map"));
        ib.addBlob("vm/VM.collectionBytes",  "vm/VM.collectionLen",  "java/util/Collection",                    registry.rawBytes("java/util/Collection"));
        ib.addBlob("vm/VM.collectionsBytes", "vm/VM.collectionsLen", "java/util/Collections",                   registry.rawBytes("java/util/Collections"));
        ib.addBlob("vm/VM.comparableBytes",  "vm/VM.comparableLen",  "java/lang/Comparable",                    registry.rawBytes("java/lang/Comparable"));
        ib.addBlob("vm/VM.numBytes",         "vm/VM.numLen",         "demo/Num",                                registry.rawBytes("demo/Num"));
        ib.addBlob("vm/VM.comparatorBytes",  "vm/VM.comparatorLen",  "java/util/Comparator",                    registry.rawBytes("java/util/Comparator"));
        ib.addBlob("vm/VM.orderBytes",       "vm/VM.orderLen",       "demo/Order",                              registry.rawBytes("demo/Order"));
        ib.addBlob("vm/VM.factoryBytes",     "vm/VM.factoryLen",     "demo/Factory",                            registry.rawBytes("demo/Factory"));
        ib.addBlob("vm/VM.predicateBytes",   "vm/VM.predicateLen",   "java/util/function/Predicate",            registry.rawBytes("java/util/function/Predicate"));
        ib.addBlob("vm/VM.functionBytes",    "vm/VM.functionLen",    "java/util/function/Function",             registry.rawBytes("java/util/function/Function"));
        ib.addBlob("vm/VM.consumerBytes",    "vm/VM.consumerLen",    "java/util/function/Consumer",             registry.rawBytes("java/util/function/Consumer"));
        ib.addBlob("vm/VM.streamBytes",      "vm/VM.streamLen",      "demo/Stream",                             registry.rawBytes("demo/Stream"));
        ib.addBlob("vm/VM.binaryOpBytes",    "vm/VM.binaryOpLen",    "java/util/function/BinaryOperator",       registry.rawBytes("java/util/function/BinaryOperator"));
        ib.addBlob("vm/VM.biConsumerBytes",  "vm/VM.biConsumerLen",  "java/util/function/BiConsumer",           registry.rawBytes("java/util/function/BiConsumer"));
        // M3: java.io demo (guest FileInputStream overlay over the embedded RAMFS).
        // M4: Thread identity + Class reflection demo.
        // Real-program milestone: WordCount from main(String[]).
        // GC milestone: allocation churn far beyond the arena size.
        // Charset closure: stock new String(byte[]) / getBytes() via the UTF-8 fast path.
        // Long-running-program milestone: the Lisp interpreter.
        embedRamfs(ib);
        return ib.build(ENTRY);
    }

    /**
     * M3: bake the repo's {@code ramfs/} tree into the image's read-only file table, each file keyed by its absolute
     * path (e.g. {@code ramfs/etc/motd} -> {@code "/etc/motd"}).
     *
     * <p>macOS's {@code .DS_Store} files are left out ({@link #isHostClutter}): Finder writes one into any folder it
     * shows, so the image's tree used to change with whatever the Mac had browsed -- FileProbe's root listing gained
     * a {@code .DS_Store} that way (2026-11-14), a regression failure the code never caused.
     */
    private static void embedRamfs(ImageBuilder ib) throws IOException
    {
        Path root = Path.of("ramfs");
        if (!Files.isDirectory(root))
        {
            return;
        }
        boolean initBaked = false;
        try (var paths = Files.walk(root))
        {
            for (Path p : (Iterable<Path>) paths.filter(Files::isRegularFile).sorted()::iterator)
            {
                if (isHostClutter(p))
                {
                    continue;
                }
                String name = "/" + root.relativize(p).toString().replace(File.separatorChar, '/');
                if (initOverride != null && name.equals("/etc/init"))
                {
                    ib.addFile(name, initOverride);                // same place in the table as the tree's file
                    initBaked = true;
                }
                else
                {
                    ib.addFile(name, Files.readAllBytes(p));
                }
            }
        }
        if (initOverride != null && !initBaked)
        {
            ib.addFile("/etc/init", initOverride);
        }
    }

    /** A file the host's desktop left in {@code ramfs/}, not one the image is meant to carry: {@code .DS_Store}. */
    static boolean isHostClutter(Path p)
    {
        Path f = p.getFileName();
        return f != null && f.toString().equals(".DS_Store");
    }

    /** Register every {@code .class} under {@code dir}, keyed by its internal name. */
    private static void registerTree(Path dir, ClassRegistry registry) throws IOException
    {
        try (var paths = Files.walk(dir))
        {
            for (Path p : (Iterable<Path>) paths::iterator)
            {
                if (!p.toString().endsWith(".class"))
                {
                    continue;
                }
                String rel = dir.relativize(p).toString().replace(File.separatorChar, '/');
                registry.add(rel.substring(0, rel.length() - ".class".length()), Files.readAllBytes(p));
            }
        }
    }

    /**
     * Register every class of the seed JVM's stock {@code java.base} (via the {@code jrt:/} filesystem) that
     * is not already registered — so a guest override or an explicitly-added class keeps priority. Skips
     * {@code module-info}. This is what makes the whole stock library demand-loadable on metal.
     */
    private static void embedAllJavaBase(ClassRegistry registry) throws IOException
    {
        FileSystem jrt = FileSystems.getFileSystem(URI.create("jrt:/"));
        Path base = jrt.getPath("/modules/java.base");
        try (Stream<Path> paths = Files.walk(base))
        {
            for (Path p : (Iterable<Path>) paths::iterator)
            {
                String s = p.toString();
                if (!s.endsWith(".class"))
                {
                    continue;
                }
                String name = base.relativize(p).toString();               // jrt separator is '/'
                name = name.substring(0, name.length() - ".class".length());
                if (name.equals("module-info") || registry.has(name))
                {
                    continue;
                }
                registry.add(name, Files.readAllBytes(p));
            }
        }
    }

    public static void main(String[] args) throws IOException
    {
        Path classesDir = Path.of("out");
        Path out = Path.of("kernel8.img");
        String mainClass = null;             // --main <class>: the program the image runs from main(String[])
        String mainArgs = "";                // --args "<...>": its command-line args (space-separated)
        String classpath = null;             // --classpath <path>: a RAMFS archive the guest loads classes from
        int pos = 0;
        int i = 0;
        while (i < args.length)
        {
            String a = args[i];
            if (a.equals("--main") && i + 1 < args.length)
            {
                mainClass = args[i + 1];
                i += 2;
            }
            else if (a.equals("--args") && i + 1 < args.length)
            {
                mainArgs = args[i + 1];
                i += 2;
            }
            else if (a.equals("--classpath") && i + 1 < args.length)
            {
                classpath = args[i + 1];
                i += 2;
            }
            else if (a.equals("--board") && i + 1 < args.length)
            {
                String which = args[i + 1];
                if (which.equals("virt"))
                {
                    ImageBuilder.boardVirt = true;
                }
                else if (!which.equals("pi4"))
                {
                    throw new IllegalArgumentException("--board: pi4 or virt, not " + which);
                }
                i += 2;
            }
            else if (a.equals("--opt") && i + 1 < args.length)
            {
                OptTier.spec = args[i + 1];      // the optimizing tier: all, or keys / owner.* / pkg/** globs
                i += 2;
            }
            else if (a.equals("--init") && i + 1 < args.length)
            {
                initOverride = Files.readAllBytes(Path.of(args[i + 1]));
                i += 2;
            }
            else
            {
                if (pos == 0)
                {
                    classesDir = Path.of(a);
                }
                else if (pos == 1)
                {
                    out = Path.of(a);
                }
                pos += 1;
                i += 1;
            }
        }

        // --main writes the /etc/init manifest that VM.boot reads to launch the image's application. Written
        // before build() so the normal RAMFS embed picks it up (this is the "imager arg AND RAMFS manifest").
        if (mainClass != null)
        {
            Path init = Path.of("ramfs/etc/init");
            Files.createDirectories(init.getParent());
            Files.writeString(init, "main=" + mainClass + "\n"
                    + (mainArgs.isEmpty() ? "" : "args=" + mainArgs + "\n")
                    + (classpath == null ? "" : "classpath=" + classpath + "\n"));
            System.out.println("wrote " + init + " (main=" + mainClass
                    + (mainArgs.isEmpty() ? "" : " args=" + mainArgs)
                    + (classpath == null ? "" : " classpath=" + classpath) + ")");
        }

        ImageBuilder.bindTarget();                  // before ANY compile: Baseline lowers the timer by board
        CodeBuffer code = build(classesDir);
        OptTier.report();
        BootImageWriter writer = new BootImageWriter(code);
        byte[] bytes = code.toBytes();
        bytes = appendPrelude(bytes);
        writer.writeImage(out, stampBuildId(bytes));

        System.out.printf("wrote %s (%s + reachable methods, %d bytes)%n",
                          out.toAbsolutePath(), ENTRY, code.wordCount() * 4);
    }
}
