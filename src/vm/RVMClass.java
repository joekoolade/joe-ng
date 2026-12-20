/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-08-17
 */
package vm;

import magic.Address;
import magic.DataReference;

/**
 * M8 Stage 3 (reified loader): one loaded class -- its TIB, {@code Type} node, static block, field/vtable
 * counts, superclass link and modifiers. Reifies the eleven scalar per-class {@code cl*} static arrays in
 * {@link Loader} into one object (an RVMClass). The direct-interface list ({@code clIfaceReg}/{@code
 * clIfaceRegN}, a flattened 2D side-table) and the {@code <clinit>} dependency arrays stay separate.
 * JDK-free (primitive fields only); {@code Loader.clTab} is a GC root.
 */
final class RVMClass
{
    DataReference base;        // class blob base (holds Utf8 strings)
    int     nameOff;     // this class's own name Utf8 offset (in base)
    int     nameHash;    // FNV-1a of that name, folded ONCE at registration. Immutable by construction: `base`
                         //   and `nameOff` are written here and never re-pointed. It exists because the method
                         //   registry's index is keyed on class+name and FNV is a fold, so the CLASS half is a
                         //   cacheable PREFIX -- and `refillImaps` re-folded it per closure interface, per
                         //   still-empty itable slot, on every batch. MEASURED on the demo suite: 916k of the
                         //   1,420k steps inside the refill were exactly this, against 38k of actual slot reads.
    DataReference tib;         // its TIB { Type, vtable... }
    DataReference type;        // its Type node (for instanceof/checkcast)
    DataReference statics;     // its static block base (gBuild.statics), reused across load phases
    int     fieldCount;  // instance-field count (for subclass field layout)
    int     vtCount;     // flattened vtable size (for subclass vtable copy)
    int     vtStart;     // start index of its slots in the vt registry
    int     superReg;    // superclass registry index (-1 = none), for the full-chain itable closure
    int     superNameOff;// ... and its NAME offset in `base`, so a super registered LATER can still be found:
                         //   superReg is resolved once at registration and is -1 for ever if the superclass
                         //   was not yet registered then. The blob does not move, so the offset stays valid.
    int     modifiers;   // Class.getModifiers() value, computed at load (ACC_SUPER stripped)
    boolean isIface;     // interface? (phase B compiles only its default/static bodies, no TIB fill)
    int     ifmStart;    // interfaces only: start of the FLATTENED per-interface method run in ifBase/ifNameOff/ifDescOff
    int     ifmCount;    // ... its length = this interface's itable slot count (0 for classes)
    boolean superInited; // has the SUPERCLASS chain been initialized for this class? (JVMS 5.5) -- tracked
                         //   separately from `state` because a class with no <clinit> of its own reaches
                         //   ST_INITIALIZED at LOAD, which says nothing about its superclass.
    int     state;       // 4-phase lifecycle position (ST_*), advanced by the loader, never regressed
    int     absentSuperOff; // name offset (in base) of a SUPERTYPE that can never load, 0 if none: the superclass
                         //   or a direct superinterface is unregistered, in neither the classDir nor the classpath
                         //   jar, and not denylisted (javax/net/ssl/HttpsURLConnection under the https handler).
                         //   Kept below ST_INITIALIZED so every use reaches ensureClinit, which throws
                         //   NoClassDefFoundError naming that supertype -- what a JVM throws at load time.
    boolean initFailed;  // ERRONEOUS (JVMS 12.4.2 steps 7 and 10-12): its <clinit>, or its superclass's, threw.
                         //   Every later initialization attempt throws NoClassDefFoundError. A flag beside
                         //   `state` rather than a state value, because `state` only advances and a failed class
                         //   is still below ST_INITIALIZED -- which is what keeps the init guards firing for it.

    boolean verified;    // its bytecode passed ClassVerify (or it is a class the image trusts). Checked at every
                         //   compile entry; a refused class stays false and is refused again each time.

    // ----- JikesRVM 4-phase class lifecycle: load -> resolve -> instantiate -> initialize -----
    /** Classfile parsed, RVMClass created (registration in progress). */
    static final int ST_LOADED = 1;
    /** Structure complete: fields/vtable laid out, statics adopted, Type + TIB allocated (phase A done). */
    static final int ST_RESOLVED = 2;
    /** Bodies compiled or celled, TIB + itables filled -- ready for new/dispatch (phase B done). */
    static final int ST_INSTANTIATED = 3;
    /** Queued {@code <clinit>} has run (or was deliberately skipped with seeded statics). */
    static final int ST_INITIALIZED = 4;

    /**
     * Re-enter this class's build context so one of its bodies can be compiled after phase A: the caller has just
     * parsed {@code blob} ({@code parseConstPool} + {@code parseFields}, which leaves {@code Loader.gBuild} with a
     * fresh field layout); this puts back what phase A made and the compiler reads -- the statics block that
     * cross-class {@code getstatic} keys on, the BootstrapMethods location, the vtable scratch, and the Type and
     * TIB. Before increment P2-4c this was the same five statements, copied at four on-demand compile entries.
     */
    void resumeBuild(Address blob)
    {
        Loader.gBuild.statics = statics;                // the phase-A block, not parseFields' throwaway one
        Indy.findBootstrapMethods();
        VtableLayout.parseVtable(blob);                 // gvImplBuf/gvImplCode (for any invokevirtual in the body)
        Loader.gBuild.type = type;
        Loader.gBuild.tib = tib;                        // 0 for an interface
    }
}
