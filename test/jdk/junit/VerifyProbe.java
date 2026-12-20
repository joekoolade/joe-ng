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

import java.util.Base64;
import java.util.function.IntSupplier;

/**
 * The bytecode verifier refuses a class whose code is not type-safe, and still runs a sound one.
 *
 * <p>Two small classes are defined from bytes, first as javac wrote them and then with one instruction changed:
 * an {@code iadd} made an {@code ladd} (two ints used as a long), an {@code aload_0} made an {@code iload_0}
 * (an int passed where the callee takes an object -- the forged pointer verification exists to stop), a
 * {@code goto} whose target is moved off the frame the StackMapTable declares, and a {@code newarray} with an
 * element type that does not exist, inside a static initializer. A JVM answers {@code VerifyError} to each of the
 * four, wherever the class is first linked; the sound classes are run again afterwards, since a refusal that
 * left the loader locked or the compiler half set up would show there.
 *
 * <p>Then the older class versions, whose frames a JVM infers instead of reading: the same class marked version
 * 49 runs, the same two forgeries marked version 49 are refused, a version 49 class whose paths leave different
 * classes in one local runs (the verifier has to find their common superclass), and a version 50 class with its
 * frames dropped runs where the same class at the current version is refused.
 *
 * <p>Each variant gets its own class name (the VM keeps one namespace under every loader), by rewriting the
 * digit that ends the name.
 */
public class VerifyProbe
{
    static class Definer extends ClassLoader
    {
        Definer()
        {
            super(VerifyProbe.class.getClassLoader());
        }

        Class<?> define(String name, byte[] b)
        {
            return defineClass(name, b, 0, b.length);
        }
    }

    /**
     * {@code VerifyTarget0}, compiled by javac 26 with {@code -g:none}, embedded because a probe's classes are
     * baked into the image and are not readable as resources there:
     * <pre>
     * public class VerifyTarget0 implements java.util.function.IntSupplier
     * {
     *     public VerifyTarget0() { }
     *     public static int add(int a, int b) { return a + b; }
     *     public static String name(Object o) { return o.toString(); }
     *     public int loop(int n) { int s = 0; for (int i = 0; i < n; i++) { s += i; } return s; }
     *     public int getAsInt() { return add(3, 4) * 1000 + loop(10) + name("ab").length(); }
     * }
     * </pre>
     */
    static final String TARGET_CLASS =
              "yv66vgAAAEYAJgoAAgADBwAEDAAFAAYBABBqYXZhL2xhbmcvT2JqZWN0AQAGPGluaXQ+AQADKClWCgACAAgMAAkACgEACHRvU3Ry"
            + "aW5nAQAUKClMamF2YS9sYW5nL1N0cmluZzsKAAwADQcADgwADwAQAQANVmVyaWZ5VGFyZ2V0MAEAA2FkZAEABShJSSlJCgAMABIM"
            + "ABMAFAEABGxvb3ABAAQoSSlJCAAWAQACYWIKAAwAGAwAGQAaAQAEbmFtZQEAJihMamF2YS9sYW5nL09iamVjdDspTGphdmEvbGFu"
            + "Zy9TdHJpbmc7CgAcAB0HAB4MAB8AIAEAEGphdmEvbGFuZy9TdHJpbmcBAAZsZW5ndGgBAAMoKUkHACIBAB5qYXZhL3V0aWwvZnVu"
            + "Y3Rpb24vSW50U3VwcGxpZXIBAARDb2RlAQANU3RhY2tNYXBUYWJsZQEACGdldEFzSW50ACEADAACAAEAIQAAAAUAAQAFAAYAAQAj"
            + "AAAAEQABAAEAAAAFKrcAAbEAAAAAAAkADwAQAAEAIwAAABAAAgACAAAABBobYKwAAAAAAAkAGQAaAAEAIwAAABEAAQABAAAABSq2"
            + "AAewAAAAAAABABMAFAABACMAAAAxAAIABAAAABUDPQM+HRuiAA0cHWA9hAMBp//0HKwAAAABACQAAAAKAAL9AAQBAfoADgABACUA"
            + "IAABACMAAAAmAAMAAQAAABoGB7gACxED6GgqEAq2ABFgEhW4ABe2ABtgrAAAAAAAAA==";

    /**
     * {@code VerifyInit0}, the same way:
     * <pre>
     * public class VerifyInit0 implements java.util.function.IntSupplier
     * {
     *     static final int[] TABLE = new int[4];
     *     public VerifyInit0() { }
     *     public int getAsInt() { return TABLE.length; }
     * }
     * </pre>
     */
    static final String INIT_CLASS =
              "yv66vgAAAEYAEwoAAgADBwAEDAAFAAYBABBqYXZhL2xhbmcvT2JqZWN0AQAGPGluaXQ+AQADKClWCQAIAAkHAAoMAAsADAEAC1Zl"
            + "cmlmeUluaXQwAQAFVEFCTEUBAAJbSQcADgEAHmphdmEvdXRpbC9mdW5jdGlvbi9JbnRTdXBwbGllcgEABENvZGUBAAhnZXRBc0lu"
            + "dAEAAygpSQEACDxjbGluaXQ+ACEACAACAAEADQABABgACwAMAAAAAwABAAUABgABAA8AAAARAAEAAQAAAAUqtwABsQAAAAAAAQAQ"
            + "ABEAAQAPAAAAEQABAAEAAAAFsgAHvqwAAAAAAAgAEgAGAAEADwAAABMAAQAAAAAABwe8CrMAB7EAAAAAAAA=";

    /**
     * Three classes that name each other, the same way. {@code VerifyUser0.make} returns a {@code VerifySub0} as a
     * {@code VerifyBase0}, so verifying it means finding one class defined at run time among another's
     * superclasses -- the lookup that refused every benchmark on the Pi when it could only see the image's classes.
     * <pre>
     * public class VerifyBase0 { public VerifyBase0() { } public int value() { return 5; } }
     * public class VerifySub0 extends VerifyBase0 { public VerifySub0() { } public int value() { return 6; } }
     * public class VerifyUser0 implements java.util.function.IntSupplier
     * {
     *     public VerifyUser0() { }
     *     static VerifyBase0 make() { return new VerifySub0(); }
     *     public int getAsInt() { return make().value(); }
     * }
     * </pre>
     */
    static final String BASE_CLASS =
              "yv66vgAAAEYADAoAAgADBwAEDAAFAAYBABBqYXZhL2xhbmcvT2JqZWN0AQAGPGluaXQ+AQADKClWBwAIAQALVmVyaWZ5QmFzZTAB"
            + "AARDb2RlAQAFdmFsdWUBAAMoKUkAIQAHAAIAAAAAAAIAAQAFAAYAAQAJAAAAEQABAAEAAAAFKrcAAbEAAAAAAAEACgALAAEACQAA"
            + "AA4AAQABAAAAAgisAAAAAAAA";

    static final String SUB_CLASS =
              "yv66vgAAAEYADAoAAgADBwAEDAAFAAYBAAtWZXJpZnlCYXNlMAEABjxpbml0PgEAAygpVgcACAEAClZlcmlmeVN1YjABAARDb2Rl"
            + "AQAFdmFsdWUBAAMoKUkAIQAHAAIAAAAAAAIAAQAFAAYAAQAJAAAAEQABAAEAAAAFKrcAAbEAAAAAAAEACgALAAEACQAAAA8AAQAB"
            + "AAAAAxAGrAAAAAAAAA==";

    static final String USER_CLASS =
              "yv66vgAAAEYAGgoAAgADBwAEDAAFAAYBABBqYXZhL2xhbmcvT2JqZWN0AQAGPGluaXQ+AQADKClWBwAIAQAKVmVyaWZ5U3ViMAoA"
            + "BwADCgALAAwHAA0MAA4ADwEAC1ZlcmlmeVVzZXIwAQAEbWFrZQEADygpTFZlcmlmeUJhc2UwOwoAEQASBwATDAAUABUBAAtWZXJp"
            + "ZnlCYXNlMAEABXZhbHVlAQADKClJBwAXAQAeamF2YS91dGlsL2Z1bmN0aW9uL0ludFN1cHBsaWVyAQAEQ29kZQEACGdldEFzSW50"
            + "ACEACwACAAEAFgAAAAMAAQAFAAYAAQAYAAAAEQABAAEAAAAFKrcAAbEAAAAAAAgADgAPAAEAGAAAABQAAgAAAAAACLsAB1m3AAmw"
            + "AAAAAAABABkAFQABABgAAAATAAEAAQAAAAe4AAq2ABCsAAAAAAAA";

    /**
     * {@code VerifyMerge0}, the same way. Each of its first two methods joins two paths that leave different
     * classes in one local and returns it as their common superclass, which the inference verifier has to find:
     * for {@code pick} among classes defined at run time, for {@code num} among the image's.
     * <pre>
     * public class VerifyMerge0 implements java.util.function.IntSupplier
     * {
     *     public VerifyMerge0() { }
     *     static VerifyBase0 pick(boolean b)
     *     { VerifyBase0 r; if (b) { r = new VerifySub0(); } else { r = new VerifyBase0(); } return r; }
     *     static Number num(boolean b)
     *     { Number n; if (b) { n = Integer.valueOf(3); } else { n = Long.valueOf(4L); } return n; }
     *     public int getAsInt() { return pick(true).value() * 10 + pick(false).value() + num(true).intValue(); }
     * }
     * </pre>
     */
    static final String MERGE_CLASS =
            "yv66vgAAAEYAMgoAAgADBwAEDAAFAAYBABBqYXZhL2xhbmcvT2JqZWN0AQAGPGluaXQ+AQADKClWBwAIAQAKVmVyaWZ5U3ViMAoA"
            + "BwADBwALAQALVmVyaWZ5QmFzZTAKAAoAAwoADgAPBwAQDAARABIBABFqYXZhL2xhbmcvSW50ZWdlcgEAB3ZhbHVlT2YBABYoSSlM"
            + "amF2YS9sYW5nL0ludGVnZXI7BQAAAAAAAAAECgAWABcHABgMABEAGQEADmphdmEvbGFuZy9Mb25nAQATKEopTGphdmEvbGFuZy9M"
            + "b25nOwoAGwAcBwAdDAAeAB8BAAxWZXJpZnlNZXJnZTABAARwaWNrAQAQKFopTFZlcmlmeUJhc2UwOwoACgAhDAAiACMBAAV2YWx1"
            + "ZQEAAygpSQoAGwAlDAAmACcBAANudW0BABUoWilMamF2YS9sYW5nL051bWJlcjsKACkAKgcAKwwALAAjAQAQamF2YS9sYW5nL051"
            + "bWJlcgEACGludFZhbHVlBwAuAQAeamF2YS91dGlsL2Z1bmN0aW9uL0ludFN1cHBsaWVyAQAEQ29kZQEADVN0YWNrTWFwVGFibGUB"
            + "AAhnZXRBc0ludAAhABsAAgABAC0AAAAEAAEABQAGAAEALwAAABEAAQABAAAABSq3AAGxAAAAAAAIAB4AHwABAC8AAAA0AAIAAgAA"
            + "ABkamQAOuwAHWbcACUynAAu7AApZtwAMTCuwAAAAAQAwAAAACQACD/wABwcACgAIACYAJwABAC8AAAAwAAIAAgAAABUamQALBrgA"
            + "DUynAAoUABO4ABVMK7AAAAABADAAAAAJAAIM/AAGBwApAAEAMQAjAAEALwAAACcAAgABAAAAGwS4ABq2ACAQCmgDuAAatgAgYAS4"
            + "ACS2AChgrAAAAAAAAA==";

    /** The class with the digit ending its name changed to {@code digit}. */
    static byte[] renamed(String b64, String name, char digit)
    {
        return renamed(Base64.getDecoder().decode(b64), name, digit);
    }

    static byte[] renamed(byte[] b, String name, char digit)
    {
        byte[] n = name.getBytes();
        for (int i = 0; i + n.length <= b.length; i++)
        {
            boolean match = true;
            for (int j = 0; j < n.length && match; j++)
            {
                match = b[i + j] == n[j];
            }
            if (match)
            {
                b[i + n.length - 1] = (byte) digit;
            }
        }
        return b;
    }

    /** Add {@code delta} to the byte {@code at} places into the one occurrence of {@code pattern}. */
    static void change(byte[] b, int[] pattern, int at, int delta)
    {
        int found = -1;
        int count = 0;
        for (int i = 0; i + pattern.length <= b.length; i++)
        {
            boolean match = true;
            for (int j = 0; j < pattern.length && match; j++)
            {
                match = (b[i + j] & 0xFF) == pattern[j];
            }
            if (match)
            {
                found = i;
                count += 1;
            }
        }
        if (count != 1)
        {
            throw new IllegalStateException("pattern found " + count + " times");
        }
        b[found + at] = (byte) (b[found + at] + delta);
    }

    static void run(String what, String name, byte[] b)
    {
        String got;
        try
        {
            Class<?> c = new Definer().define(name, b);
            IntSupplier s = (IntSupplier) c.getDeclaredConstructor().newInstance();
            got = Integer.toString(s.getAsInt());
        }
        catch (Throwable t)
        {
            Throwable cause = t;
            while (cause.getCause() != null)
            {
                cause = cause.getCause();
            }
            got = cause.getClass().getName();
        }
        System.out.println(what + ": " + got);
    }

    /** Define the three classes in one loader and run the third. */
    static void runTrio(String what)
    {
        String got;
        try
        {
            Definer d = new Definer();
            d.define("VerifyBase0", Base64.getDecoder().decode(BASE_CLASS));
            d.define("VerifySub0", Base64.getDecoder().decode(SUB_CLASS));
            Class<?> c = d.define("VerifyUser0", Base64.getDecoder().decode(USER_CLASS));
            IntSupplier s = (IntSupplier) c.getDeclaredConstructor().newInstance();
            got = Integer.toString(s.getAsInt());
        }
        catch (Throwable t)
        {
            got = t.getClass().getName() + " " + t.getMessage();
        }
        System.out.println(what + ": " + got);
    }

    /** Make the class one of classfile version {@code major}. */
    static byte[] version(byte[] b, int major)
    {
        b[6] = (byte) (major >> 8);
        b[7] = (byte) major;
        return b;
    }

    /** Define the two hierarchy classes and the class that merges them, all as version 49, and run it. */
    static void runMerge(String what)
    {
        String got;
        try
        {
            Definer d = new Definer();
            d.define("VerifyBase1", version(renamed(BASE_CLASS, "VerifyBase0", '1'), 49));
            d.define("VerifySub1",
                    version(renamed(renamed(SUB_CLASS, "VerifySub0", '1'), "VerifyBase0", '1'), 49));
            byte[] m = renamed(renamed(MERGE_CLASS, "VerifyBase0", '1'), "VerifySub0", '1');
            Class<?> c = d.define("VerifyMerge0", version(m, 49));
            IntSupplier s = (IntSupplier) c.getDeclaredConstructor().newInstance();
            got = Integer.toString(s.getAsInt());
        }
        catch (Throwable t)
        {
            got = t.getClass().getName() + " " + t.getMessage();
        }
        System.out.println(what + ": " + got);
    }

    public static void main(String[] args)
    {
        run("sound", "VerifyTarget0", renamed(TARGET_CLASS, "VerifyTarget0", '0'));

        byte[] b = renamed(TARGET_CLASS, "VerifyTarget0", '1');
        change(b, new int[] { 0x1A, 0x1B, 0x60, 0xAC }, 2, 1);              // iadd -> ladd
        run("ints added as a long", "VerifyTarget1", b);

        b = renamed(TARGET_CLASS, "VerifyTarget0", '2');
        change(b, new int[] { 0x2A, 0xB6, 0x00, 0x07, 0xB0 }, 0, -16);      // aload_0 -> iload_0
        run("int passed as an object", "VerifyTarget2", b);

        b = renamed(TARGET_CLASS, "VerifyTarget0", '3');
        change(b, new int[] { 0x84, 0x03, 0x01, 0xA7 }, 5, 1);              // the goto's target, one byte on
        run("branch to no frame", "VerifyTarget3", b);

        run("sound initializer", "VerifyInit0", renamed(INIT_CLASS, "VerifyInit0", '0'));

        b = renamed(INIT_CLASS, "VerifyInit0", '1');
        change(b, new int[] { 0x07, 0xBC, 0x0A, 0xB3 }, 2, -7);             // newarray int -> newarray of type 3
        run("bad initializer", "VerifyInit1", b);

        runTrio("a defined class as a defined class's superclass");

        // Classes older than version 50 carry no StackMapTable that counts: their frames are inferred.
        run("version 49, sound", "VerifyTarget5", version(renamed(TARGET_CLASS, "VerifyTarget0", '5'), 49));

        b = version(renamed(TARGET_CLASS, "VerifyTarget0", '6'), 49);
        change(b, new int[] { 0x1A, 0x1B, 0x60, 0xAC }, 2, 1);
        run("version 49, ints added as a long", "VerifyTarget6", b);

        b = version(renamed(TARGET_CLASS, "VerifyTarget0", '7'), 49);
        change(b, new int[] { 0x2A, 0xB6, 0x00, 0x07, 0xB0 }, 0, -16);
        run("version 49, int passed as an object", "VerifyTarget7", b);

        runMerge("version 49, two classes merged to their superclass");

        // A table declaring no frames leaves the loop's branch target without one. At version 50 a JVM then
        // verifies the class by inference instead; at any later version it refuses it.
        int[] frames = { 0x00, 0x02, 0xFD, 0x00, 0x04, 0x01, 0x01 };
        b = version(renamed(TARGET_CLASS, "VerifyTarget0", '8'), 50);
        change(b, frames, 1, -2);
        run("version 50, frames dropped", "VerifyTarget8", b);

        b = renamed(TARGET_CLASS, "VerifyTarget0", '9');
        change(b, frames, 1, -2);
        run("current version, frames dropped", "VerifyTarget9", b);

        run("sound again", "VerifyTarget4", renamed(TARGET_CLASS, "VerifyTarget0", '4'));
        run("sound initializer again", "VerifyInit2", renamed(INIT_CLASS, "VerifyInit0", '2'));
    }
}
