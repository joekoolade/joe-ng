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
package classfile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import util.StrSet;
import util.Vec;

/**
 * The writer-side classfile model (JVMS §4): the constant pool, fields, methods
 * and their Code attributes, decoded into Strings, records and arrays for the
 * boot-image writer to work with.
 *
 * <p>It no longer walks the format itself. The structure — constant-pool layout,
 * section navigation, attribute skipping — is read by {@link ClassReader}, the
 * shared JDK-free parser that is also compiled into the image and used by the
 * on-metal loader (M5). So the classfile format is understood in exactly one
 * place, and what remains here is only the rich host-side model built on top of
 * it, none of which could exist on the metal.
 */
public final class ClassFile
{

    /** A resolved symbolic reference to a member: owner/name/descriptor. */
    public record MemberRef(String owner, String name, String descriptor) {}

    /** An instance/static field declaration. */
    /** A field: name, descriptor, static-ness, and {@code isVolatile} -- which the compiler fences. */
    public record FieldInfo(String name, String descriptor, boolean isStatic, boolean isVolatile) {}

    private static final int ACC_PRIVATE = 0x0002;
    private static final int ACC_STATIC = 0x0008;
    private static final int ACC_FINAL = 0x0010;
    private static final int ACC_VOLATILE = 0x0040;
    private static final int ACC_SYNCHRONIZED = 0x0020;

    /** A try/catch entry: bytecode range [startPc,endPc), handler, and catch-type cp index (0 = any). */
    public record ExceptionEntry(int startPc, int endPc, int handlerPc, int catchType) {}

    /** A method with its bytecode. */
    public static final class Method
    {
        public final String name;
        public final String descriptor;
        public final int descOff;      // Utf8 body offset of the descriptor, for the shared ClassReader
        public final int maxStack;
        public final int maxLocals;
        public final boolean isStatic;
        /** ACC_SYNCHRONIZED: the method owns a monitor for its whole execution (JVMS 2.11.10). There is no
         *  monitorenter/monitorexit bytecode for it -- javac emits those only for a synchronized BLOCK -- so
         *  the compiler owes the acquire/release itself. */
        public final boolean isSynchronized;
        public final byte[] code;
        public final ExceptionEntry[] exceptions;
        public final int codeBodyOff;  // Code attribute body offset (at max_stack), for the LineNumberTable, or -1
        /** Carries the {@code @magic.Optimize} pragma (a CLASS-retention annotation): opt-compile it. */
        public final boolean optimize;
        /** ACC_FINAL: no subclass overrides it, so a virtual call that resolves here binds here. */
        public final boolean isFinal;
        /** ACC_PRIVATE: an invokevirtual of it (a nestmate call) selects exactly this method (JVMS 6.5). */
        public final boolean isPrivate;
        Method(String name, String descriptor, int descOff, boolean isStatic, boolean isSynchronized,
               int maxStack, int maxLocals,
               byte[] code, ExceptionEntry[] exceptions, int codeBodyOff, boolean optimize, int access)
        {
            this.optimize = optimize;
            this.isFinal = (access & ACC_FINAL) != 0;
            this.isPrivate = (access & ACC_PRIVATE) != 0;
            this.name = name;
            this.descriptor = descriptor;
            this.descOff = descOff;
            this.isStatic = isStatic;
            this.isSynchronized = isSynchronized;
            this.maxStack = maxStack;
            this.maxLocals = maxLocals;
            this.code = code;
            this.exceptions = exceptions;
            this.codeBodyOff = codeBodyOff;
        }
    }

    /** A class name we don't compile (JDK {@code java/*}) — treated as a root, like Object. */
    public static boolean isRoot(String cls)
    {
        return cls == null || cls.startsWith("java/");
    }

    // Constant-pool tags (JVMS Table 4.4-A).
    private static final int UTF8 = 1;
    private static final int INTEGER = 3;
    private static final int FLOAT = 4;
    private static final int LONG = 5;
    private static final int DOUBLE = 6;
    private static final int CLASS = 7;
    private static final int STRING = 8;
    private static final int FIELDREF = 9;
    private static final int METHODREF = 10;
    private static final int IFACEMETHODREF = 11;
    private static final int NAMEANDTYPE = 12;
    private static final int METHODHANDLE = 15;
    private static final int METHODTYPE = 16;
    private static final int DYNAMIC = 17;
    private static final int INVOKEDYNAMIC = 18;
    private static final int MODULE = 19;
    private static final int PACKAGE = 20;

    private final byte[] bytes;   // the raw classfile, retained for the shared ClassReader view
    private final int[] cpOff;    // byte offset of each constant-pool entry body
    private final int afterCp;    // offset just past the constant pool (for the class-level SourceFile attribute)
    private final int[] tag;
    private final int[] ref1;     // first index-ish operand (or int value / utf8 slot)
    private final int[] ref2;     // second index-ish operand
    private final long[] longVal; // for LONG/DOUBLE
    private final String[] utf8;

    private final String thisClass;
    private final String superClass;   // null only for java/lang/Object
    private final String[] interfaces; // directly-implemented interfaces
    private final Method[] methods;
    private final FieldInfo[] fields;

    /** The raw classfile bytes, for reading through the shared {@link ClassReader}. */
    public byte[] bytes()
    {
        return bytes;
    }
    /** Byte offset of each constant-pool entry body (index by cp index). */
    public int[] cpOff()
    {
        return cpOff;
    }
    /** Tag of each constant-pool entry (index by cp index). */
    public int[] cpTag()
    {
        return tag;
    }

    private static final byte[] SOURCE_FILE = "SourceFile".getBytes();

    /** The SourceFile filename (e.g. {@code "Foo.java"}), or null if the class has no SourceFile attribute. */
    public String sourceFile()
    {
        int body = ClassReader.attrBodyByName(bytes, cpOff, ClassReader.classAttrsStart(bytes, afterCp), SOURCE_FILE);
        return body < 0 ? null : utf8(ClassReader.u2(bytes, body));
    }

    public String thisClassName()
    {
        return thisClass;
    }
    public String superClassName()
    {
        return superClass;
    }
    public boolean isInterface()
    {
        return ClassReader.isInterface(bytes(), afterCp);
    }

    /** ACC_FINAL on the class: no subclass exists, so a virtual call on it binds to what lookup finds. */
    public boolean isFinal()
    {
        return (ClassReader.u2(bytes(), afterCp) & ACC_FINAL) != 0;
    }
    public String[] interfaceNames()
    {
        return interfaces;
    }
    public Method[] methods()
    {
        return methods;
    }
    public FieldInfo[] fields()
    {
        return fields;
    }

    /** Number of instance (non-static) fields — the object's field-slot count. */
    public int instanceFieldCount()
    {
        int n = 0;
        for (FieldInfo f : fields)
        {
            if (!f.isStatic())
            {
                n++;
            }
        }
        return n;
    }

    /** Whether this class DECLARES a field {@code name} of the given static-ness: 1 volatile, 0 not, -1 absent. */
    public int declaredFieldVolatile(String name, boolean isStatic)
    {
        for (FieldInfo f : fields)
        {
            if (f.isStatic() == isStatic && f.name().equals(name))
            {
                return f.isVolatile() ? 1 : 0;
            }
        }
        return -1;
    }

    /** Index of instance field {@code name} in declaration order (its slot in the object). */
    public int instanceFieldIndex(String name)
    {
        int i = 0;
        for (FieldInfo f : fields)
        {
            if (f.isStatic())
            {
                continue;
            }
            if (f.name().equals(name))
            {
                return i;
            }
            i++;
        }
        throw new IllegalArgumentException("no instance field " + name + " in " + thisClass);
    }

    /** This class's own virtual methods (non-static, non-constructor), in declaration order. */
    public Vec<Method> virtualMethods()
    {
        Vec<Method> vs = new Vec<>();
        for (Method m : methods)
        {
            if (!m.isStatic && !m.name.equals("<init>"))
            {
                vs.add(m);
            }
        }
        return vs;
    }

    /** One vtable slot: the class providing the implementation, plus name/descriptor. */
    public record VSlot(String owner, String name, String descriptor) {}

    /**
     * Loads a class by internal name — the cross-class hook the flattening walks
     * need. A plain interface (not {@code java.util.function.Function}) so callers
     * pass a resolver object rather than a method-ref lambda: no invokedynamic, so
     * this code compiles into the image (PLAN.md §M5.5a).
     */
    public interface Resolver
    {
        ClassFile resolve(String owner);

        /** Whether {@link #resolve} can supply {@code owner} — false in resolver-less fixture
         *  compiles, where chain flattening/field-chaining fall back to the flat (own-only) view. */
        default boolean canResolve(String owner)
        {
            return true;
        }
    }

    /**
     * The flattened vtable for {@code cls}: superclass slots first (so a subclass
     * shares its parent's slot indices), with overrides replacing the inherited
     * slot in place and new methods appended. {@code resolve} loads each class.
     */
    public static Vec<VSlot> vtable(String cls, Resolver resolve)
    {
        ClassFile cf = resolve.resolve(cls);
        String sup = cf.superClass;
        Vec<VSlot> slots = new Vec<>();
        // M8 world unification: flatten the WHOLE registered super chain -- including java/* supers
        // up to java/lang/Object -- exactly like the on-metal loader, so writer and loader agree on
        // every slot number (Object's virtuals prefix every vtable; overrides land in place). The
        // old isRoot stop discarded java/* supers, shifting every index (the vtparity DIFF map).
        if (sup != null && resolve.canResolve(sup))
        {
            Vec<VSlot> parent = vtable(sup, resolve);
            for (int i = 0; i < parent.size(); i++)
            {
                slots.add(parent.get(i));
            }
        }
        Vec<Method> own = cf.virtualMethods();
        for (int mi = 0; mi < own.size(); mi++)
        {
            Method m = own.get(mi);
            VSlot s = new VSlot(cls, m.name, m.descriptor);
            int idx = -1;
            for (int i = 0; i < slots.size(); i++)
            {
                if (slots.get(i).name().equals(m.name) && slots.get(i).descriptor().equals(m.descriptor))
                {
                    idx = i;
                    break;
                }
            }
            if (idx >= 0)
            {
                slots.set(idx, s);
            }
            else
            {
                slots.add(s);    // override in place, or append
            }
        }
        return slots;
    }

    /** Number of instance-field slots {@code cls} inherits from its super chain — inherited fields
     *  lay out FIRST (before the class's own), matching the on-metal loader's field layout. */
    public static int chainFieldBase(String cls, Resolver resolve)
    {
        String sup = resolve.resolve(cls).superClassName();
        int n = 0;
        while (sup != null)
        {
            ClassFile cf = resolve.resolve(sup);
            n += cf.instanceFieldCount();
            sup = cf.superClassName();
        }
        return n;
    }

    /**
     * The GC reference map for {@code cls}: {@code {word0, word1}} in the layout
     * {@link objectmodel.ObjectModel#TYPE_REFMAP_OFFSET} describes — bit 0 the "computed" marker, bit
     * {@code 1+slot} set when field slot {@code slot} may hold a pointer. Slots are numbered exactly as
     * the object lays out: the whole super chain first (root-most class first), then this class's own
     * fields in declaration order, matching {@link #chainFieldBase} and the on-metal loader.
     *
     * <p>A class with more than {@link objectmodel.ObjectModel#TYPE_REFMAP_MAX_SLOT} slots returns
     * {@code {0,0}} — no marker, so the collector scans it conservatively rather than under-scanning it.
     * See the field's javadoc for why {@code J} counts as pointer-bearing alongside {@code L} and
     * {@code [}.
     */
    public static long[] refMap(String cls, Resolver resolve)
    {
        Vec<String> chain = new Vec<>();          // root-most first: the order the fields lay out in
        String c = cls;
        while (c != null && resolve.canResolve(c))
        {
            chain.add(c);
            c = resolve.resolve(c).superClassName();
        }
        if (c != null)
        {
            return new long[] {0L, 0L};           // chain incomplete: an unseen ancestor's fields would
        }                                         //   shift every slot, so publish no map at all
        long w0 = 1L;                             // bit 0: this map is computed
        long w1 = 0L;
        int slot = 0;
        for (int i = chain.size() - 1; i >= 0; i--)
        {
            ClassFile cf = resolve.resolve(chain.get(i));
            for (FieldInfo f : cf.fields())
            {
                if (f.isStatic())
                {
                    continue;
                }
                if (slot > objectmodel.ObjectModel.TYPE_REFMAP_MAX_SLOT)
                {
                    return new long[] {0L, 0L};   // too wide to describe: stay conservative
                }
                if (mayHoldPointer(f.descriptor()))
                {
                    int bit = slot + 1;
                    if (bit < 64)
                    {
                        w0 |= 1L << bit;
                    }
                    else
                    {
                        w1 |= 1L << (bit - 64);
                    }
                }
                slot++;
            }
        }
        return new long[] {w0, w1};
    }

    /** Slot kind for {@link #kindMaps}: not an exact pointer (a primitive, or a raw {@code long}/{@code Address}). */
    public static final int KIND_NONE = 0;
    /** Slot kind: an object reference. */
    public static final int KIND_REF = 1;
    /** Slot kind: a code address ({@code magic.CodeAddress}). Encoded as BOTH kind bits (frames/GC arc S6b-3): no slot
     *  is both a reference and a data reference, so the pair is free, and the Type keeps its size. */
    public static final int KIND_CODE = 2;
    /** Slot kind: a data reference ({@code magic.DataReference}, an {@code allocData} payload). */
    public static final int KIND_DATA = 3;

    /**
     * The EXACT kind of a field of this descriptor (frames/GC arc S6). A Java reference is {@link #KIND_REF}, and so
     * are {@code magic.ObjectReference} and the two unboxed arrays ({@code AddressArray}, {@code
     * ObjectReferenceArray}: the array is an object even when its elements are raw); {@code magic.DataReference}
     * is {@link #KIND_DATA}. Every other {@code magic} type ({@code Address}, {@code Word}, {@code Offset},
     * {@code Extent}) and {@code long} are raw: {@link #KIND_NONE}, though {@link #mayHoldPointer} still says yes.
     */
    public static int fieldKind(String descriptor)
    {
        char k = descriptor.charAt(0);
        if (k == '[')
        {
            return KIND_REF;
        }
        if (k != 'L')
        {
            return KIND_NONE;
        }
        if (!descriptor.startsWith("Lmagic/"))
        {
            return KIND_REF;
        }
        if (descriptor.equals("Lmagic/DataReference;"))
        {
            return KIND_DATA;
        }
        if (descriptor.equals("Lmagic/CodeAddress;"))
        {
            return KIND_CODE;
        }
        if (descriptor.equals("Lmagic/ObjectReference;") || descriptor.equals("Lmagic/AddressArray;")
            || descriptor.equals("Lmagic/ObjectReferenceArray;") || descriptor.equals("Lmagic/DataReferenceArray;")
            || descriptor.equals("Lmagic/CodeArray;"))
        {
            return KIND_REF;
        }
        return KIND_NONE;
    }

    /**
     * The exact-kind bitmaps for {@code cls} ({@code {ref0, ref1, data0, data1}}), over the same slot numbering as
     * {@link #refMap}: see {@link objectmodel.ObjectModel#TYPE_REFKIND_OFFSET}. Bit 0 of {@code ref0} marks them
     * computed; all four words are 0 whenever {@link #refMap} publishes no map.
     */
    public static long[] kindMaps(String cls, Resolver resolve)
    {
        long[] none = new long[] {0L, 0L, 0L, 0L};
        if ((refMap(cls, resolve)[0] & 1L) == 0L)
        {
            return none;
        }
        Vec<String> chain = new Vec<>();
        String c = cls;
        while (c != null)
        {
            chain.add(c);
            c = resolve.resolve(c).superClassName();
        }
        long[] out = new long[] {1L, 0L, 0L, 0L};
        int slot = 0;
        for (int i = chain.size() - 1; i >= 0; i--)
        {
            ClassFile cf = resolve.resolve(chain.get(i));
            for (FieldInfo f : cf.fields())
            {
                if (f.isStatic())
                {
                    continue;
                }
                int kind = fieldKind(f.descriptor());
                if (kind != KIND_NONE)
                {
                    int bit = slot + 1;
                    int hi = bit < 64 ? 0 : 1;
                    long m = 1L << (bit < 64 ? bit : bit - 64);
                    if (kind != KIND_DATA)
                    {
                        out[hi] |= m;                   // reference, or code (both bits)
                    }
                    if (kind != KIND_REF)
                    {
                        out[2 + hi] |= m;               // data reference, or code (both bits)
                    }
                }
                slot++;
            }
        }
        return out;
    }

    /** Whether a field of this descriptor may hold a pointer the collector must follow: a reference
     *  ({@code L}/{@code [}) or a {@code long} (the VM's own objects keep raw addresses in those). */
    public static boolean mayHoldPointer(String descriptor)
    {
        char k = descriptor.charAt(0);
        return k == 'L' || k == '[' || k == 'J';
    }

    /** Vtable slot index of {@code name+descriptor} in {@code cls}'s flattened vtable. */
    public static int vtableSlot(String cls, String name, String descriptor,
                                 Resolver resolve)
    {
        Vec<VSlot> slots = vtable(cls, resolve);
        for (int i = 0; i < slots.size(); i++)
        {
            if (slots.get(i).name().equals(name) && slots.get(i).descriptor().equals(descriptor))
            {
                return i;
            }
        }
        throw new IllegalArgumentException("no virtual method " + name + descriptor + " in " + cls);
    }

    // ----- interfaces ------------------------------------------------------
    /**
     * An interface's itable-slot method list, FLATTENED over its super-interfaces: each
     * super-interface's flattened run first (in {@code interfaces[]} declaration order), then this
     * interface's own virtual methods, deduped by name+descriptor so a redeclaration keeps the
     * inherited position. M8 world unification: the per-interface slot numbering the on-metal
     * loader mirrors — flattening (not own-only lists) is what lets a call typed to a
     * super-interface (a BinaryOperator lambda invoked as BiFunction) index the right slot.
     */
    public static Vec<Method> interfaceMethods(String cls, Resolver resolve)
    {
        ClassFile cf = resolve.resolve(cls);
        Vec<Method> out = new Vec<>();
        for (String j : cf.interfaces)
        {
            Vec<Method> sup = interfaceMethods(j, resolve);
            for (int i = 0; i < sup.size(); i++)
            {
                addIfaceMethod(out, sup.get(i));
            }
        }
        for (Method m : cf.methods)
        {
            if (!m.isStatic && !m.name.equals("<init>") && !m.name.equals("<clinit>"))
            {
                addIfaceMethod(out, m);
            }
        }
        return out;
    }

    /** Append {@code m} to {@code out} unless an entry with its name+descriptor is already there. */
    private static void addIfaceMethod(Vec<Method> out, Method m)
    {
        for (int i = 0; i < out.size(); i++)
        {
            if (out.get(i).name.equals(m.name) && out.get(i).descriptor.equals(m.descriptor))
            {
                return;
            }
        }
        out.add(m);
    }

    /** itable slot of interface method {@code name+descriptor} in {@code cls}'s flattened list. */
    public static int interfaceSlot(String cls, String name, String descriptor, Resolver resolve)
    {
        Vec<Method> ms = interfaceMethods(cls, resolve);
        for (int i = 0; i < ms.size(); i++)
        {
            if (ms.get(i).name.equals(name) && ms.get(i).descriptor.equals(descriptor))
            {
                return i;
            }
        }
        throw new IllegalArgumentException("no interface method " + name + descriptor + " in " + cls);
    }

    /** All interfaces {@code cls} implements, directly or via superclasses (no super-interfaces yet).
     *  M8 world unification: walks the WHOLE registered chain (the old isRoot stop meant a java/*
     *  class reported NO interfaces at all -- its itable directory came out empty). */
    public static StrSet allInterfaces(String cls, Resolver resolve)
    {
        StrSet out = new StrSet();
        for (String c = cls; c != null; c = resolve.resolve(c).superClass)
        {
            for (String i : resolve.resolve(c).interfaces)
            {
                out.add(i);
            }
        }
        return out;
    }

    /** The class providing {@code cls}'s implementation of {@code name+descriptor} (walk supers).
     *  M8 world unification: walks the WHOLE registered chain (the old isRoot stop meant a java/*
     *  class could never provide an itable implementation). */
    public static String findImpl(String cls, String name, String descriptor, Resolver resolve)
    {
        // A CLASS METHOD WINS, and that ordering is JVMS 5.4.3.3 rather than a preference: method resolution
        // searches the class chain first and only then the superinterfaces, so a concrete override must be
        // found before any default that it overrides.
        for (String c = cls; c != null; c = resolve.resolve(c).superClass)
        {
            for (Method m : resolve.resolve(c).methods)
            {
                if (!m.isStatic && m.code != null && m.name.equals(name) && m.descriptor.equals(descriptor))
                {
                    return c;
                }
            }
        }
        // FAILING THAT, AN INTERFACE DEFAULT -- searched TRANSITIVELY, which is the half that was missing.
        // A default lives on an interface, so the class-chain walk above can never find one, and the
        // interface it lives on is routinely a SUPER-interface rather than one the class names directly:
        // ImmutableCollections$List12 gets toArray(IntFunction) from Collection, two links up through List.
        // The writer refused that outright ("no implementation of toArray(Ljava/util/function/IntFunction;)
        // [Ljava/lang/Object; in java/util/ImmutableCollections$List12"), which is what blocked removing the
        // jdk/internal/util/Preconditions overlay -- stock Preconditions.<clinit> reaches List.of.
        //
        // NEAREST-FIRST rather than JVMS 5.4.3.3's full maximally-specific selection, and the limit is
        // stated rather than glossed: with two unrelated superinterfaces both declaring a default of this
        // name+descriptor the specification requires an IncompatibleClassChangeError and this takes the
        // first found. That shape is what the metal-side resolveViaInterfaces already does.
        for (String c = cls; c != null; c = resolve.resolve(c).superClass)
        {
            for (String i : resolve.resolve(c).interfaces)
            {
                String owner = findDefault(i, name, descriptor, resolve, 0);
                if (owner != null)
                {
                    return owner;
                }
            }
        }
        throw new IllegalArgumentException("no implementation of " + name + descriptor + " in " + cls);
    }

    /** The interface declaring a DEFAULT {@code name+descriptor}, searching {@code iface} then its
     *  super-interfaces. Null when there is none. Depth-bounded: an interface hierarchy is a DAG, and a
     *  malformed classfile must not spin the writer. */
    private static String findDefault(String iface, String name, String descriptor, Resolver resolve,
                                      int depth)
    {
        if (depth > MAX_IFACE_DEPTH)
        {
            return null;
        }
        ClassFile cf = resolve.resolve(iface);
        if (cf == null)
        {
            return null;                    // not resolvable here (denied, or absent): not an error to search
        }
        for (Method m : cf.methods)
        {
            if (!m.isStatic && m.code != null && m.name.equals(name) && m.descriptor.equals(descriptor))
            {
                return iface;
            }
        }
        for (String s : cf.interfaces)
        {
            String owner = findDefault(s, name, descriptor, resolve, depth + 1);
            if (owner != null)
            {
                return owner;
            }
        }
        return null;
    }

    /** Bound on the super-interface walk in {@link #findDefault}. java.base's deepest is ~5. */
    private static final int MAX_IFACE_DEPTH = 16;

    public Method method(String name, String descriptor)
    {
        for (Method m : methods)
        {
            if (m.name.equals(name) && m.descriptor.equals(descriptor))
            {
                return m;
            }
        }
        throw new IllegalArgumentException("no method " + name + descriptor + " in " + thisClass);
    }

    /** True if this class has a static initializer {@code <clinit>()V}. */
    public boolean hasClinit()
    {
        for (Method m : methods)
        {
            if (m.name.equals("<clinit>") && m.descriptor.equals("()V"))
            {
                return true;
            }
        }
        return false;
    }

    // ----- constant-pool accessors -----------------------------------------
    public String utf8(int i)
    {
        require(i, UTF8);
        return utf8[i];
    }
    public int intAt(int i)
    {
        require(i, INTEGER);
        return ref1[i];
    }
    public long longAt(int i)
    {
        require(i, LONG);
        return longVal[i];
    }
    public String stringAt(int i)
    {
        require(i, STRING);
        return utf8(ref1[i]);
    }
    public boolean isIntConst(int i)
    {
        return tag[i] == INTEGER;
    }
    public boolean isStringConst(int i)
    {
        return tag[i] == STRING;
    }
    public String classAt(int i)
    {
        require(i, CLASS);
        return utf8(ref1[i]);
    }

    /** Resolve a Methodref/InterfaceMethodref/Fieldref index to owner/name/descriptor. */
    public MemberRef memberRef(int i)
    {
        int t = tag[i];
        if (t != METHODREF && t != IFACEMETHODREF && t != FIELDREF)
        {
            throw new IllegalStateException("cp#" + i + " is not a member ref (tag " + t + ")");
        }
        String owner = classAt(ref1[i]);
        int nat = ref2[i];
        return new MemberRef(owner, utf8(ref1[nat]), utf8(ref2[nat]));
    }

    private void require(int i, int expected)
    {
        if (i <= 0 || i >= tag.length || tag[i] != expected)
        {
            throw new IllegalStateException("cp#" + i + " expected tag " + expected + " got "
                                            + (i < tag.length ? tag[i] : "oob"));
        }
    }

    // ----- parsing ---------------------------------------------------------
    // The classfile *structure* is walked by the shared, JDK-free ClassReader —
    // the same code compiled into the image and used by the on-metal loader (M5),
    // so the format is understood in exactly one place. What stays here is the
    // writer-side model built on top of it: decoded Strings, records and arrays,
    // none of which exist on the metal.

    public static ClassFile parse(Path classFile) throws IOException
    {
        return new ClassFile(Files.readAllBytes(classFile));
    }

    public ClassFile(byte[] b) throws IOException
    {
        if (ClassReader.u4(b, 0) != 0xCAFEBABE)
        {
            throw new IOException("bad classfile magic");
        }
        int n = ClassReader.cpCount(b);
        bytes = b;
        cpOff = new int[n];
        tag = new int[n];
        afterCp = ClassReader.constantPool(b, cpOff, tag);

        ref1 = new int[n];
        ref2 = new int[n];
        longVal = new long[n];
        utf8 = new String[n];
        for (int i = 1; i < n; i++)
        {
            decodeEntry(b, i, cpOff[i]);
        }

        thisClass = classAt(ClassReader.u2(b, afterCp + 2));    // after access_flags
        int sup = ClassReader.u2(b, afterCp + 4);
        superClass = sup == 0 ? null : classAt(sup);
        int ifaceCount = ClassReader.u2(b, afterCp + 6);
        interfaces = new String[ifaceCount];
        for (int i = 0; i < ifaceCount; i++)
        {
            interfaces[i] = classAt(ClassReader.u2(b, afterCp + 8 + i * 2));
        }

        fields = readFields(b, ClassReader.fieldsStart(b, afterCp));
        methods = readMethods(b, ClassReader.methodsStart(b, afterCp));
        // class attributes ignored
    }

    /** Decode one constant-pool entry whose body starts at {@code o}. */
    private void decodeEntry(byte[] b, int i, int o) throws IOException
    {
        switch (tag[i])
        {
        case 0 -> { }                                           // second half of a Long/Double
        case UTF8 -> utf8[i] = utf8At(b, o);
        case INTEGER, FLOAT -> ref1[i] = ClassReader.u4(b, o);
        case LONG, DOUBLE ->
            longVal[i] = ((long) ClassReader.u4(b, o) << 32) | (ClassReader.u4(b, o + 4) & 0xFFFFFFFFL);
        case CLASS, STRING, METHODTYPE, MODULE, PACKAGE -> ref1[i] = ClassReader.u2(b, o);
        case FIELDREF, METHODREF, IFACEMETHODREF, NAMEANDTYPE, DYNAMIC, INVOKEDYNAMIC ->
        {
            ref1[i] = ClassReader.u2(b, o);
            ref2[i] = ClassReader.u2(b, o + 2);
        }
        case METHODHANDLE ->
        {
            ref1[i] = ClassReader.u1(b, o);
            ref2[i] = ClassReader.u2(b, o + 1);
        }
        default -> throw new IOException("unknown constant-pool tag " + tag[i] + " at #" + i);
        }
    }

    /**
     * Decode a Utf8 entry to a String. Classfiles use <em>modified</em> UTF-8, so
     * this is the same 1/2/3-byte decoding {@code DataInputStream.readUTF} did —
     * supplementary characters arrive as a surrogate pair of three-byte forms and
     * decode correctly as two chars.
     */
    private static String utf8At(byte[] b, int off)
    {
        int len = ClassReader.u2(b, off);
        StringBuilder sb = new StringBuilder(len);
        int i = off + 2;
        int end = i + len;
        while (i < end)
        {
            int c = ClassReader.u1(b, i);
            if (c < 0x80)
            {
                sb.append((char) c);
                i += 1;
            }
            else if ((c & 0xE0) == 0xC0)
            {
                sb.append((char) (((c & 0x1F) << 6) | (ClassReader.u1(b, i + 1) & 0x3F)));
                i += 2;
            }
            else
            {
                sb.append((char) (((c & 0x0F) << 12)
                                  | ((ClassReader.u1(b, i + 1) & 0x3F) << 6)
                                  | (ClassReader.u1(b, i + 2) & 0x3F)));
                i += 3;
            }
        }
        return sb.toString();
    }

    /** Read the fields table; {@code p} points at {@code fields_count}. */
    private FieldInfo[] readFields(byte[] b, int p)
    {
        int n = ClassReader.u2(b, p);
        p += 2;
        FieldInfo[] fs = new FieldInfo[n];
        for (int i = 0; i < n; i++)
        {
            int access = ClassReader.u2(b, p);
            String name = utf8(ClassReader.u2(b, p + 2));
            String desc = utf8(ClassReader.u2(b, p + 4));
            p = ClassReader.skipAttributes(b, p + 6);
            fs[i] = new FieldInfo(name, desc, (access & ACC_STATIC) != 0, (access & ACC_VOLATILE) != 0);
        }
        return fs;
    }

    /** Read the methods table; {@code p} points at {@code methods_count}. */
    private Method[] readMethods(byte[] b, int p)
    {
        int n = ClassReader.u2(b, p);
        p += 2;
        Method[] ms = new Method[n];
        for (int i = 0; i < n; i++)
        {
            int access = ClassReader.u2(b, p);
            String name = utf8(ClassReader.u2(b, p + 2));
            int descIndex = ClassReader.u2(b, p + 4);
            String desc = utf8(descIndex);
            int descOff = cpOff[descIndex];                 // Utf8 body offset, for the core's prologue
            int attrs = ClassReader.u2(b, p + 6);
            p += 8;
            int maxStack = 0;
            int maxLocals = 0;
            byte[] code = null;
            int codeBodyOff = -1;
            ExceptionEntry[] exceptions = new ExceptionEntry[0];
            boolean optimize = false;
            for (int a = 0; a < attrs; a++)
            {
                int body = p + 6;                               // name(2) + length(4)
                if (utf8(ClassReader.u2(b, p)).equals("RuntimeInvisibleAnnotations"))
                {
                    optimize = hasAnnotation(b, body, "Lmagic/Optimize;");
                }
                if (utf8(ClassReader.u2(b, p)).equals("Code"))
                {
                    codeBodyOff = body;
                    maxStack = ClassReader.u2(b, body);
                    maxLocals = ClassReader.u2(b, body + 2);
                    int codeLen = ClassReader.u4(b, body + 4);
                    code = new byte[codeLen];
                    for (int ci = 0; ci < codeLen; ci++)
                    {
                        code[ci] = b[body + 8 + ci];
                    }
                    exceptions = readExceptions(b, body + 8 + codeLen);
                }
                p = body + ClassReader.u4(b, p + 2);            // next attribute
            }
            ms[i] = new Method(name, desc, descOff, (access & ACC_STATIC) != 0,
                               (access & ACC_SYNCHRONIZED) != 0, maxStack, maxLocals, code, exceptions, codeBodyOff,
                               optimize, access);
        }
        return ms;
    }

    /** Whether the annotations table at {@code p} (num_annotations first) names the type {@code desc}. */
    private boolean hasAnnotation(byte[] b, int p, String desc)
    {
        int n = ClassReader.u2(b, p);
        p += 2;
        for (int i = 0; i < n; i++)
        {
            if (utf8(ClassReader.u2(b, p)).equals(desc))
            {
                return true;
            }
            p = skipAnnotation(b, p);
        }
        return false;
    }

    /** Offset just past the annotation at {@code p} (JVMS 4.7.16). */
    private static int skipAnnotation(byte[] b, int p)
    {
        int pairs = ClassReader.u2(b, p + 2);
        p += 4;
        for (int i = 0; i < pairs; i++)
        {
            p = skipElementValue(b, p + 2);
        }
        return p;
    }

    private static int skipElementValue(byte[] b, int p)
    {
        int tag = ClassReader.u1(b, p);
        if (tag == 'e')
        {
            return p + 5;
        }
        if (tag == '@')
        {
            return skipAnnotation(b, p + 1);
        }
        if (tag == '[')
        {
            int n = ClassReader.u2(b, p + 1);
            p += 3;
            for (int i = 0; i < n; i++)
            {
                p = skipElementValue(b, p);
            }
            return p;
        }
        return p + 3;                                       // const_value_index or class_info_index
    }

    /** Read a Code attribute's exception table; {@code p} points at its length. */
    private static ExceptionEntry[] readExceptions(byte[] b, int p)
    {
        int n = ClassReader.u2(b, p);
        ExceptionEntry[] es = new ExceptionEntry[n];
        for (int e = 0; e < n; e++)
        {
            int q = p + 2 + e * 8;
            es[e] = new ExceptionEntry(ClassReader.u2(b, q), ClassReader.u2(b, q + 2),
                                       ClassReader.u2(b, q + 4), ClassReader.u2(b, q + 6));
        }
        return es;
    }
}
