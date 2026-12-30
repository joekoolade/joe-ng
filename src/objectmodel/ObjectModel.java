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
package objectmodel;

/**
 * The guest object model — the single source of truth for how joe-ng lays objects
 * out in memory (PLAN.md "Decided", CLAUDE.md). Every offset and size lives here
 * so the model is a one-file change: the compiler and the boot-image writer ask
 * this class, never hardcode a {@code +8}. That keeps the layout auditable and
 * lets the writer's layout-dump/diff catch relocation bugs early (PLAN.md §6).
 *
 * <p><b>Decided shape.</b> References are direct 64-bit pointers, 8-byte aligned,
 * {@code null == 0}. The header is two words: TIB pointer, then a status word
 * (block size, GC state, thin lock: see {@link #STATUS_SIZE_MASK}). Objects reach their type through {@code header → TIB → Type}.
 */
public final class ObjectModel
{
    private ObjectModel() {}

    /** Machine word / reference size on AArch64. */
    public static final int WORD  = 8;
    /** Object alignment. 8-byte alignment also frees the 3 low bits of any ref. */
    public static final int ALIGN = 8;

    // ----- object header (two words) ---------------------------------------
    /** Header offset of the TIB pointer (type info block). */
    public static final int TIB_OFFSET    = 0;
    /** Header offset of the status word: block size, GC flags, thin lock. */
    public static final int STATUS_OFFSET = WORD;         // 8
    /** The status word's size field (bits 3..39): a heap block's size. Bits 0..2 are the allocator's and the
     *  collector's flags; bits 40..63 are the lock field below. EVERY size read of a status word masks with this,
     *  never with {@code -8}: a locked object's word has high bits set. A forwarding word ({@code copy | FWD}) has no
     *  lock field -- the copy's own status word carries it. */
    public static final long STATUS_SIZE_MASK = 0x0000_00FF_FFFF_FFF8L;
    /** The status word's lock field (bits 40..63), a thin lock: 0 = unlocked. Otherwise bits 40..55 are the owning
     *  task's id + 1 and bits 56..62 the recursions beyond the first, or bit 63 alone ({@link #LOCK_FAT}) says the
     *  monitor is in the scheduler's table (contended, waited on, or too deep). Mutators change the field only by
     *  compare-and-swap of the whole word; a collection (stop-the-world) carries it over when it moves or sweeps. */
    public static final long STATUS_LOCK_MASK = 0xFFFF_FF00_0000_0000L;
    public static final int  LOCK_OWNER_SHIFT = 40;
    public static final long LOCK_OWNER_MASK  = 0x00FF_FF00_0000_0000L;
    public static final long LOCK_COUNT_ONE   = 0x0100_0000_0000_0000L;
    public static final long LOCK_COUNT_MASK  = 0x7F00_0000_0000_0000L;
    public static final long LOCK_FAT         = 0x8000_0000_0000_0000L;
    /** Total header size; instance fields and array length begin here. */
    public static final int HEADER_SIZE   = 2 * WORD;     // 16

    // ----- scalar objects --------------------------------------------------
    /** Byte offset of instance field {@code index} (one 8-byte slot each for now). */
    public static int fieldOffset(int index)
    {
        return HEADER_SIZE + index * WORD;
    }
    /** Allocation size of a scalar with {@code fieldCount} fields, aligned. */
    public static int scalarSize(int fieldCount)
    {
        return align(HEADER_SIZE + fieldCount * WORD);
    }

    // ----- arrays: [header][length][elements...] ---------------------------
    /** Offset of the array length (kept in an 8-byte slot for alignment simplicity). */
    public static final int ARRAY_LENGTH_OFFSET = HEADER_SIZE;            // 16
    /** Offset of element 0. */
    public static final int ARRAY_BASE_OFFSET   = ARRAY_LENGTH_OFFSET + WORD; // 24
    /** Byte offset of array element {@code index} for an element of {@code elemSize} bytes. */
    public static int arrayElementOffset(int index, int elemSize)
    {
        return ARRAY_BASE_OFFSET + index * elemSize;
    }
    /** Allocation size of an array of {@code length} elements of {@code elemSize} bytes, aligned. */
    public static int arraySize(int length, int elemSize)
    {
        return align(ARRAY_BASE_OFFSET + length * elemSize);
    }

    // ----- Type object (pointed to by TIB[0]) ------------------------------
    /** Type field: instance size in bytes. */
    public static final int TYPE_INSTANCE_SIZE_OFFSET = 0;
    /** Type field: pointer to the superclass's Type (0 at the root / Object). */
    public static final int TYPE_SUPER_OFFSET = WORD;      // 8
    /** Type field: pointer to the itable directory ({interfaceType, itable} entries, 0-terminated). */
    public static final int TYPE_ITABLE_DIR_OFFSET = 2 * WORD; // 16
    // (offset 3*WORD is ARRAY_TYPE_ELEMENT_OFFSET below -- scalar Types leave it 0)
    /** Type field: superclass-chain depth (Object = 0); -1 for interface Types (never in a chain). */
    public static final int TYPE_DEPTH_OFFSET = 4 * WORD;  // 32
    /** Type field: pointer to the superclass DISPLAY -- an array of depth+1 Type addrs, display[d] =
     *  this chain's ancestor at depth d (display[depth] = self). O(1) subclass test: T is assignable
     *  from S iff S.depth >= T.depth and S.display[T.depth] == T. 0 = no display (walk fallback). */
    public static final int TYPE_DISPLAY_OFFSET = 5 * WORD; // 40
    /** Type field, dual-purpose by kind (an OBJECT's Type is never an interface -- but Class.isAssignableFrom
     *  passes interface Types as the receiver, so VM.typeAssignable checks the kind before reading a bitmap):
     *  - class/array Type: doesImplement BITMAP, two 64-bit words (this word + the next). Bit 0 =
     *    "bitmap computed" marker; bit i (i = 1..127) = implements the interface with ID i. O(1)
     *    interface test: S implements I iff S.bitmap[I.id] (definitive only for NUMBERED targets;
     *    unnumbered interfaces keep the itable-dir walk).
     *  - interface Type: its global interface ID (1..127; 0 = unnumbered). Writer-baked interfaces
     *    get build-time IDs; the loader numbers new ones from the shared VM.ifaceIdNext counter. */
    public static final int TYPE_IMPLEMENTS_OFFSET = 6 * WORD; // 48 (+56 = bitmap word 1)
    /** Type field: the REFERENCE MAP — which of an instance's field slots the collector must scan.
     *  Two 64-bit words (this word + the next). Bit 0 = "map computed" marker; bit {@code 1+slot} = slot
     *  {@code slot} may hold a pointer. A Type with bit 0 clear (a zeroed node, a lambda Type, a class
     *  with more than 126 slots) means "no map" and the collector scans that object's whole payload
     *  conservatively — so an absent map is always safe.
     *
     *  <p>"May hold a pointer" is wider than "is a Java reference": it covers descriptors {@code L} and
     *  {@code [} AND {@code J}. The VM's own reified objects ({@code RVMClass.tib}/{@code type}/{@code
     *  statics}, {@code RVMMethod}, {@code DynLink}) keep raw addresses in {@code long} fields — those
     *  words are the ONLY root a metal-built TIB, Type or statics block has, and a map that skipped them
     *  would sweep the live metadata out from under the running program. Slots of every other kind
     *  ({@code I}/{@code Z}/{@code C}/{@code B}/{@code S}/{@code F}/{@code D}) are skipped: an {@code int}
     *  in [0x04000000,0x10000000) — a size, an offset, a hash — is a plausible false root today, and this
     *  is what stops it being one. */
    public static final int TYPE_REFMAP_OFFSET = 8 * WORD; // 64 (+72 = map word 1)
    /** Highest instance-field slot the two-word reference map can describe (bit 0 is the marker). */
    public static final int TYPE_REFMAP_MAX_SLOT = 126;
    /** Frames/GC arc S6: the EXACT kinds of the slots the reference map above marks, same bit numbering. Two
     *  64-bit bitmaps, two words each: {@code +80/+88} = the slot holds an object REFERENCE (a Java reference,
     *  {@code magic.ObjectReference}, or one of the unboxed arrays, which are objects), {@code +96/+104} = the slot
     *  holds a DATA REFERENCE ({@code magic.DataReference}: an {@code allocData} payload, its block one header
     *  lower). A slot BOTH bitmaps mark holds a CODE ADDRESS ({@code magic.CodeAddress}, S6b-3): recorded in the code
     *  bitmap, never a heap mark. A slot the reference map marks and neither bitmap does is RAW -- a {@code long}, {@code Address},
     *  {@code Word}, {@code Offset} or {@code Extent} -- which a precise trace does not follow. Bit 0 of the
     *  reference bitmap is the "kinds computed" marker; a Type without it has no exact kinds. */
    public static final int TYPE_REFKIND_OFFSET = 10 * WORD;   // 80 (+88)
    public static final int TYPE_DATAKIND_OFFSET = 12 * WORD;  // 96 (+104)
    /** Total Type size (one uniform record for class AND array Types). */
    public static final int TYPE_SIZE = 14 * WORD;         // 112

    // ----- array Type (a Type node whose objects are arrays) ---------------
    // An array's header TIB slot (@0) holds either a small element size (1/2/4/8 — a raw, untyped array, the
    // boot-time default) OR a pointer to an array TIB whose TIB[0] is an array Type. Discriminate by magnitude:
    // a real TIB is a heap pointer (large); a raw element size is <= WORD. An array Type reuses the class-Type
    // {instanceSize, super, itableDir} prefix (super = Object, so `arr instanceof Object` walks correctly), plus
    // an element-Type field; its instanceSize slot carries a tag (so it is recognisable) with the element size.
    /** Tag in an array Type's instanceSize slot (high bits); the low 16 bits hold the element size. */
    public static final long ARRAY_TYPE_TAG = 0xA55A0000L;
    /** Flag in an array Type's instanceSize word, above the tag: the elements are DATA references (payload addresses
     *  of allocData blocks), not object references -- the Type of {@code vm.DataRefElem[]}, the run-time class of a
     *  {@code magic.DataReferenceArray} (frames/GC arc S6b). Outside {@link #ARRAY_TYPE_TAG_MASK} and the element
     *  size, so every existing reader of the word is unaffected. */
    public static final long ARRAY_DATA_ELEMS = 1L << 32;
    /** Flag in an array Type's instanceSize word, beside {@link #ARRAY_DATA_ELEMS}: the elements are CODE addresses --
     *  the Type of {@code vm.CodeElem[]}, the run-time class of a {@code magic.CodeArray} (frames/GC arc S6b-3). A
     *  precise trace records each in the code bitmap and marks nothing on the heap. */
    public static final long ARRAY_CODE_ELEMS = 1L << 33;
    /** Flag in an array Type's instanceSize word: the elements are REFERENCES, whether or not the element Type is known
     *  (frames/GC arc S6c). A reference array whose element class was unresolved when its Type was built has element
     *  Type 0 -- which, without this, reads exactly like a {@code long[]}, and a precise trace would not follow it
     *  (a {@code multianewarray} outer level lost its {@code LambdaForm$Name[]} rows that way). Set on every
     *  reference-array Type, baked and metal-built. */
    public static final long ARRAY_REF_ELEMS = 1L << 34;
    /** Mask to read the tag (identify an array or primitive Type). */
    public static final long ARRAY_TYPE_TAG_MASK = 0xFFFF0000L;
    /** Tag in a PRIMITIVE Type's instanceSize slot; the low bits hold the JVMS descriptor char ('I', 'Z', ...).
     *  A primitive Type exists only to back {@code int.class} and friends: nothing is ever allocated from it,
     *  its super is 0 (so an instanceof walk terminates at once) and it has no itable. Distinct tag from
     *  {@link #ARRAY_TYPE_TAG} so the array test stays exact. */
    public static final long PRIM_TYPE_TAG = 0xA55B0000L;
    /** Array Type field: the element's Type (0 for a primitive element); used for reference-array covariance. */
    public static final int ARRAY_TYPE_ELEMENT_OFFSET = 3 * WORD;   // 24
    /** Total array Type size (= TYPE_SIZE: one uniform record, arrays fill the element word). */
    public static final int ARRAY_TYPE_SIZE = TYPE_SIZE;   // = TYPE_SIZE (arrays leave the refMap zero:
                                                           //   element size drives array scanning)
    /** A TIB slot value at or below this is a raw array's element size, not a TIB pointer. */
    public static final int MAX_RAW_ARRAY_TIB = WORD;      // 8

    /** itable-directory entry: interface Type pointer, then the itable pointer. */
    public static final int ITABLE_ENTRY_IFACE_OFFSET = 0;
    public static final int ITABLE_ENTRY_TABLE_OFFSET = WORD;  // 8
    public static final int ITABLE_ENTRY_SIZE = 2 * WORD;      // 16

    // ----- allocData struct layouts (frames/GC arc S6b-2) ------------------
    // An allocData block's header word (@0) is 0 for a struct that holds no pointer (a byte buffer, a classfile copy).
    // A struct that DOES hold pointers -- the VM's own metadata -- carries a LAYOUT WORD there instead, saying which
    // payload words a precise trace follows and how: (param << 8) | (kind << 3) | LAYOUT_TAG. The low bits 0b100 keep
    // it apart from a TIB pointer (8-aligned) and from a raw array's element size (<= MAX_RAW_ARRAY_TIB: kind >= 1
    // makes the word >= 12), so every reader that tells those two apart is unaffected.
    /** Low three bits of a layout word. */
    public static final long LAYOUT_TAG = 4L;
    /** Mask for {@link #LAYOUT_TAG}. */
    public static final long LAYOUT_TAG_MASK = 7L;
    /** A Type node: data references at {@code TYPE_SUPER_OFFSET}, {@code TYPE_ITABLE_DIR_OFFSET},
     *  {@code ARRAY_TYPE_ELEMENT_OFFSET} and {@code TYPE_DISPLAY_OFFSET}; every other word is raw. */
    public static final int LAYOUT_TYPE = 1;
    /** A TIB: slot 0 a data reference (the Type), every later slot a code address. */
    public static final int LAYOUT_TIB = 2;
    /** Every word a data reference (or 0): an itable directory's {interface Type, itable} pairs, a display. */
    public static final int LAYOUT_DATA_REFS = 3;
    /** Every word a code address (or 0): an itable, a lazy-compile cell. */
    public static final int LAYOUT_CODE = 4;
    /** A statics block of {@code param} slots, then one spare word, then its kind bitmaps IN THE BLOCK: {@code
     *  statics_words(param)} words of object-reference bits, the same number of data-reference bits (bit {@code s %
     *  64} of word {@code s / 64} = slot {@code s}). A slot neither bitmap marks is raw or primitive. */
    public static final int LAYOUT_STATICS = 5;

    /** The layout word for a struct of {@code kind} with parameter {@code param}. */
    public static long layoutWord(int kind, long param)
    {
        return (param << 8) | ((long) kind << 3) | LAYOUT_TAG;
    }

    /** Words in each of a statics block's two kind bitmaps, for {@code slots} statics. */
    public static int staticsMapWords(int slots)
    {
        return (slots + 63) >> 6;
    }

    /** Payload bytes of a statics block of {@code slots} statics: the slots, the spare word, both bitmaps. */
    public static int staticsBlockSize(int slots)
    {
        return slots * WORD + WORD + 2 * staticsMapWords(slots) * WORD;
    }

    // ----- TIB (a word array) ----------------------------------------------
    /** TIB slot 0 → the {@code Type} metadata object. */
    public static final int TIB_TYPE_SLOT    = 0;
    /** TIB slot of the first virtual method entry; the vtable is slots 1... */
    public static final int TIB_VTABLE_BASE  = 1;
    /** TIB slot holding the code address for virtual-method index {@code vindex}. */
    public static int tibVMethodSlot(int vindex)
    {
        return TIB_VTABLE_BASE + vindex;
    }
    /** Byte offset of TIB slot {@code slot} (the TIB is a plain word array). */
    public static int tibSlotOffset(int slot)
    {
        return slot * WORD;
    }
    /** TIB allocation size for a vtable of {@code vmethodCount} entries. */
    public static int tibSize(int vmethodCount)
    {
        return align((TIB_VTABLE_BASE + vmethodCount) * WORD);
    }

    /** Round {@code n} up to {@link #ALIGN}. */
    public static int align(int n)
    {
        return (n + (ALIGN - 1)) & ~(ALIGN - 1);
    }
}
