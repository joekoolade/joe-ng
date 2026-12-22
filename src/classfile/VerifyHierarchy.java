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

/**
 * What {@link BytecodeVerifier} asks about classes other than the one it is verifying. The writer answers from
 * parsed classfiles on the host; the loader answers from its registry and class directory on the metal. Names
 * are internal names ({@code java/lang/String}) given as a range of a byte array, never a {@code String}.
 *
 * <p>The verifier answers for the class under verification itself, from its own bytes, so an implementation is
 * never asked about a class that is still being defined.
 */
public interface VerifyHierarchy
{
    int W_OBJECT = 0;
    int W_STRING = 1;
    int W_CLASS = 2;
    int W_THROWABLE = 3;
    int W_METHOD_HANDLE = 4;
    int W_METHOD_TYPE = 5;
    int W_CLONEABLE = 6;
    int W_SERIALIZABLE = 7;
    int W_OBJECT_ARRAY = 8;        // [Ljava/lang/Object;
    int W_INIT = 9;                // <init>
    int W_CODE = 10;               // Code
    int W_STACK_MAP_TABLE = 11;    // StackMapTable
    int W_COUNT = 12;

    /** The ASCII bytes of a name the verifier needs: shared code cannot write a byte-string literal that works
     *  in both worlds, so each world supplies them. */
    byte[] wellKnown(int which);

    /** 1 when the named class is an interface, 0 when it is a class, -1 when it cannot be found. */
    int isInterface(byte[] name, int off, int len);

    /** 1 when the class {@code sub} is {@code sup} or has it among its superclasses, 0 when it does not, -1 when a
     *  class on {@code sub}'s superclass chain cannot be found. Interfaces are not followed. */
    int isSubclass(byte[] sub, int subOff, int subLen, byte[] sup, int supOff, int supLen);

    /** Copy the name of the named class's superclass into {@code dst} and answer its length; 0 when it has none
     *  ({@code java/lang/Object}), -1 when the class cannot be found, and {@code -2 - length} when {@code dst}
     *  is too short for it. */
    int superName(byte[] name, int off, int len, byte[] dst);

    /** The {@code access_flags} of the named class, or -1 when it cannot be found. */
    int classFlags(byte[] name, int off, int len);

    /** Whether the named class, {@code sup}, permits {@code sub} as a direct subclass: 0 when {@code sup} is not
     *  sealed (it has no {@code PermittedSubclasses} attribute, an empty one, or is older than version 61, in
     *  which the attribute means nothing), 1 when it is sealed and lists {@code sub}, 2 when it is sealed and
     *  does not, -1 when {@code sup} cannot be found. */
    int permits(byte[] sup, int supOff, int supLen, byte[] sub, int subOff, int subLen);

    /** The {@code access_flags} of the field (or, with {@code method}, the method) of this name and descriptor
     *  that the named class itself declares; -1 when it declares none, -2 when the class cannot be found. Its
     *  superclasses are not searched: the verifier walks them. */
    int memberFlags(byte[] cls, int clsOff, int clsLen, byte[] name, int nameOff, int nameLen,
            byte[] desc, int descOff, int descLen, boolean method);
}
