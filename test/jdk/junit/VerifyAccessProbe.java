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
import java.util.Base64;

/**
 * The verifier's protected check (JVMS 4.10.1.8) and the final rules, on classes defined at run time. javac
 * compiles none of the broken ones, so the classes are the ones {@code test/classfile/VerifyAccess.java}
 * builds ({@code java classfile.VerifyAccess --write dir}), carried here as Base64. A subclass in another
 * package that reads, writes or calls a protected member of its superclass on an object that is not its own,
 * or makes a superclass object through a protected constructor, is a {@code VerifyError}; extending a final
 * class or overriding a final method is an {@code IncompatibleClassChangeError}. Beside each is the nearest
 * class that breaks nothing, which must run. The expected output is a stock JVM's.
 */
public class VerifyAccessProbe
{
    static class Definer extends ClassLoader
    {
        Definer()
        {
            super(VerifyAccessProbe.class.getClassLoader());
        }

        Class<?> define(String name, String b64)
        {
            byte[] b = Base64.getDecoder().decode(b64);
            return defineClass(name, b, 0, b.length);
        }
    }

    static final Definer DEFINER = new Definer();

    /** Define the classes, in order, and make an object of the last. */
    static void run(String what, String[] names, String[] bytes)
    {
        String got;
        try
        {
            Class<?> c = null;
            for (int i = 0; i < names.length; i++)
            {
                c = DEFINER.define(names[i], bytes[i]);
            }
            c.getDeclaredConstructor().newInstance();
            got = "ok";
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

    static final String PBASE_V70 =
            "yv66vgAAAEYADwEACnAvUEJhc2VWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQABZgEAAUkBAAY8aW5pdD4BAAMoKVYMAAcA" +
            "CAoABAAJAQAEKEkpVgEAAW0BAAMoKUkBAARDb2RlACEAAgAEAAAAAQAEAAUABgAAAAMABAAHAAgAAQAOAAAAEQABAAEAAAAFKrcA" +
            "CrEAAAAAAAEABwALAAEADgAAABEAAQACAAAABSq3AAqxAAAAAAAEAAwADQABAA4AAAAOAAEAAQAAAAIErAAAAAAAAA==";

    static final String PSAME_V70 =
            "yv66vgAAAEYAEAEACnAvUFNhbWVWNzAHAAEBAApwL1BCYXNlVjcwBwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEAAWcBAA8o" +
            "THAvUEJhc2VWNzA7KVYBAAFmAQABSQwACwAMCQAEAA0BAARDb2RlACEAAgAEAAAAAAACAAEABQAGAAEADwAAABEAAQABAAAABSq3" +
            "AAixAAAAAAAJAAkACgABAA8AAAASAAEAAQAAAAYqtAAOV7EAAAAAAAA=";

    static final String QGET_V70 =
            "yv66vgAAAEYAEAEACXEvUUdldFY3MAcAAQEACnAvUEJhc2VWNzAHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQABZwEADyhM" +
            "cC9QQmFzZVY3MDspVgEAAWYBAAFJDAALAAwJAAQADQEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQAPAAAAEQABAAEAAAAFKrcA" +
            "CLEAAAAAAAkACQAKAAEADwAAABIAAQABAAAABiq0AA5XsQAAAAAAAA==";

    static final String QPUT_V70 =
            "yv66vgAAAEYAEAEACXEvUVB1dFY3MAcAAQEACnAvUEJhc2VWNzAHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQABZwEADyhM" +
            "cC9QQmFzZVY3MDspVgEAAWYBAAFJDAALAAwJAAQADQEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQAPAAAAEQABAAEAAAAFKrcA" +
            "CLEAAAAAAAkACQAKAAEADwAAABIAAgABAAAABioEtQAOsQAAAAAAAA==";

    static final String QCALL_V70 =
            "yv66vgAAAEYAEAEACnEvUUNhbGxWNzAHAAEBAApwL1BCYXNlVjcwBwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEAAWcBAA8o" +
            "THAvUEJhc2VWNzA7KVYBAAFtAQADKClJDAALAAwKAAQADQEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQAPAAAAEQABAAEAAAAF" +
            "KrcACLEAAAAAAAkACQAKAAEADwAAABIAAQABAAAABiq2AA5XsQAAAAAAAA==";

    static final String QNEW_V70 =
            "yv66vgAAAEYADAEACXEvUU5ld1Y3MAcAAQEACnAvUEJhc2VWNzAHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQABZwEADyhM" +
            "cC9QQmFzZVY3MDspVgEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcACLEAAAAAAAkACQAKAAEACwAA" +
            "ABUAAgABAAAACbsABFm3AAhXsQAAAAAAAA==";

    static final String QGET_SELF_V70 =
            "yv66vgAAAEYAEAEADXEvUUdldFNlbGZWNzAHAAEBAApwL1BCYXNlVjcwBwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEAAWcB" +
            "ABIoTHEvUUdldFNlbGZWNzA7KVYBAAFmAQABSQwACwAMCQAEAA0BAARDb2RlACEAAgAEAAAAAAACAAEABQAGAAEADwAAABEAAQAB" +
            "AAAABSq3AAixAAAAAAAJAAkACgABAA8AAAASAAEAAQAAAAYqtAAOV7EAAAAAAAA=";

    static final String QCALL_SELF_V70 =
            "yv66vgAAAEYAEAEADnEvUUNhbGxTZWxmVjcwBwABAQAKcC9QQmFzZVY3MAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAEAAcBAAFn" +
            "AQATKExxL1FDYWxsU2VsZlY3MDspVgEAAW0BAAMoKUkMAAsADAoABAANAQAEQ29kZQAhAAIABAAAAAAAAgABAAUABgABAA8AAAAR" +
            "AAEAAQAAAAUqtwAIsQAAAAAACQAJAAoAAQAPAAAAEgABAAEAAAAGKrYADlexAAAAAAAA";

    static final String QCLONE_OBJ_V70 =
            "yv66vgAAAEYAEAEADnEvUUNsb25lT2JqVjcwBwABAQAQamF2YS9sYW5nL09iamVjdAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAE" +
            "AAcBAAFnAQAVKExqYXZhL2xhbmcvT2JqZWN0OylWAQAFY2xvbmUBABQoKUxqYXZhL2xhbmcvT2JqZWN0OwwACwAMCgAEAA0BAARD" +
            "b2RlACEAAgAEAAAAAAACAAEABQAGAAEADwAAABEAAQABAAAABSq3AAixAAAAAAAJAAkACgABAA8AAAASAAEAAQAAAAYqtgAOV7EA" +
            "AAAAAAA=";

    static final String QCLONE_ARR_V70 =
            "yv66vgAAAEYAEAEADnEvUUNsb25lQXJyVjcwBwABAQAQamF2YS9sYW5nL09iamVjdAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAE" +
            "AAcBAAFnAQAFKFtJKVYBAAVjbG9uZQEAFCgpTGphdmEvbGFuZy9PYmplY3Q7DAALAAwKAAQADQEABENvZGUAIQACAAQAAAAAAAIA" +
            "AQAFAAYAAQAPAAAAEQABAAEAAAAFKrcACLEAAAAAAAkACQAKAAEADwAAABIAAQABAAAABiq2AA5XsQAAAAAAAA==";

    static final String FBASE_V70 =
            "yv66vgAAAEYACgEACnAvRkJhc2VWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "BENvZGUAMQACAAQAAAAAAAEAAQAFAAYAAQAJAAAAEQABAAEAAAAFKrcACLEAAAAAAAA=";

    static final String FSUB_V70 =
            "yv66vgAAAEYACgEACXEvRlN1YlY3MAcAAQEACnAvRkJhc2VWNzAHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQAEQ29kZQAh" +
            "AAIABAAAAAAAAQABAAUABgABAAkAAAARAAEAAQAAAAUqtwAIsQAAAAAAAA==";

    static final String MBASE_V70 =
            "yv66vgAAAEYAEQEACnAvTUJhc2VWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "AWEBAAMoKUkBAAFiAQABYwEAAWQBAAFlAQABbgEABENvZGUAIQACAAQAAAAAAAcAAQAFAAYAAQAQAAAAEQABAAEAAAAFKrcACLEA" +
            "AAAAABEACQAKAAEAEAAAAA4AAQABAAAAAgSsAAAAAAAQAAsACgABABAAAAAOAAEAAQAAAAIErAAAAAAAEgAMAAoAAQAQAAAADgAB" +
            "AAEAAAACBKwAAAAAABkADQAKAAEAEAAAAA4AAQAAAAAAAgSsAAAAAAAUAA4ACgABABAAAAAOAAEAAQAAAAIErAAAAAAAAQAPAAoA" +
            "AQAQAAAADgABAAEAAAACBKwAAAAAAAA=";

    static final String MAV70 =
            "yv66vgAAAEYADAEAB3EvTUFWNzAHAAEBAApwL01CYXNlVjcwBwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEAAWEBAAMoKUkB" +
            "AARDb2RlACEAAgAEAAAAAAACAAEABQAGAAEACwAAABEAAQABAAAABSq3AAixAAAAAAABAAkACgABAAsAAAAOAAEAAQAAAAIErAAA" +
            "AAAAAA==";

    static final String MBV70 =
            "yv66vgAAAEYADAEAB3EvTUJWNzAHAAEBAApwL01CYXNlVjcwBwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEAAWIBAAMoKUkB" +
            "AARDb2RlACEAAgAEAAAAAAACAAEABQAGAAEACwAAABEAAQABAAAABSq3AAixAAAAAAABAAkACgABAAsAAAAOAAEAAQAAAAIErAAA" +
            "AAAAAA==";

    static final String MB2_V70 =
            "yv66vgAAAEYADAEACHAvTUIyVjcwBwABAQAKcC9NQmFzZVY3MAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAEAAcBAAFiAQADKClJ" +
            "AQAEQ29kZQAhAAIABAAAAAAAAgABAAUABgABAAsAAAARAAEAAQAAAAUqtwAIsQAAAAAAAQAJAAoAAQALAAAADgABAAEAAAACBKwA" +
            "AAAAAAA=";

    static final String MID_V70 =
            "yv66vgAAAEYACgEACHEvTWlkVjcwBwABAQAKcC9NQmFzZVY3MAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAEAAcBAARDb2RlACEA" +
            "AgAEAAAAAAABAAEABQAGAAEACQAAABEAAQABAAAABSq3AAixAAAAAAAA";

    static final String MGRAND_V70 =
            "yv66vgAAAEYADAEAC3EvTUdyYW5kVjcwBwABAQAIcS9NaWRWNzAHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQABYQEAAygp" +
            "SQEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcACLEAAAAAAAEACQAKAAEACwAAAA4AAQABAAAAAgSs" +
            "AAAAAAAA";

    static final String MWAIT_V70 =
            "yv66vgAAAEYADAEACnEvTVdhaXRWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "CGdldENsYXNzAQATKClMamF2YS9sYW5nL0NsYXNzOwEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcA" +
            "CLEAAAAAAAEACQAKAAEACwAAAA4AAQABAAAAAgGwAAAAAAAA";

    static final String PBASE_V49 =
            "yv66vgAAADEADwEACnAvUEJhc2VWNDkHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQABZgEAAUkBAAY8aW5pdD4BAAMoKVYMAAcA" +
            "CAoABAAJAQAEKEkpVgEAAW0BAAMoKUkBAARDb2RlACEAAgAEAAAAAQAEAAUABgAAAAMABAAHAAgAAQAOAAAAEQABAAEAAAAFKrcA" +
            "CrEAAAAAAAEABwALAAEADgAAABEAAQACAAAABSq3AAqxAAAAAAAEAAwADQABAA4AAAAOAAEAAQAAAAIErAAAAAAAAA==";

    static final String QGET_V49 =
            "yv66vgAAADEAEAEACXEvUUdldFY0OQcAAQEACnAvUEJhc2VWNDkHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQABZwEADyhM" +
            "cC9QQmFzZVY0OTspVgEAAWYBAAFJDAALAAwJAAQADQEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQAPAAAAEQABAAEAAAAFKrcA" +
            "CLEAAAAAAAkACQAKAAEADwAAABIAAQABAAAABiq0AA5XsQAAAAAAAA==";

    static final String QNEW_V49 =
            "yv66vgAAADEADAEACXEvUU5ld1Y0OQcAAQEACnAvUEJhc2VWNDkHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQABZwEADyhM" +
            "cC9QQmFzZVY0OTspVgEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcACLEAAAAAAAkACQAKAAEACwAA" +
            "ABUAAgABAAAACbsABFm3AAhXsQAAAAAAAA==";

    static final String QGET_SELF_V49 =
            "yv66vgAAADEAEAEADXEvUUdldFNlbGZWNDkHAAEBAApwL1BCYXNlVjQ5BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEAAWcB" +
            "ABIoTHEvUUdldFNlbGZWNDk7KVYBAAFmAQABSQwACwAMCQAEAA0BAARDb2RlACEAAgAEAAAAAAACAAEABQAGAAEADwAAABEAAQAB" +
            "AAAABSq3AAixAAAAAAAJAAkACgABAA8AAAASAAEAAQAAAAYqtAAOV7EAAAAAAAA=";

    static final String MBASE_V49 =
            "yv66vgAAADEAEQEACnAvTUJhc2VWNDkHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "AWEBAAMoKUkBAAFiAQABYwEAAWQBAAFlAQABbgEABENvZGUAIQACAAQAAAAAAAcAAQAFAAYAAQAQAAAAEQABAAEAAAAFKrcACLEA" +
            "AAAAABEACQAKAAEAEAAAAA4AAQABAAAAAgSsAAAAAAAQAAsACgABABAAAAAOAAEAAQAAAAIErAAAAAAAEgAMAAoAAQAQAAAADgAB" +
            "AAEAAAACBKwAAAAAABkADQAKAAEAEAAAAA4AAQAAAAAAAgSsAAAAAAAUAA4ACgABABAAAAAOAAEAAQAAAAIErAAAAAAAAQAPAAoA" +
            "AQAQAAAADgABAAEAAAACBKwAAAAAAAA=";

    static final String MAV49 =
            "yv66vgAAADEADAEAB3EvTUFWNDkHAAEBAApwL01CYXNlVjQ5BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEAAWEBAAMoKUkB" +
            "AARDb2RlACEAAgAEAAAAAAACAAEABQAGAAEACwAAABEAAQABAAAABSq3AAixAAAAAAABAAkACgABAAsAAAAOAAEAAQAAAAIErAAA" +
            "AAAAAA==";

    static final String QREF_SELF_V70 =
            "yv66vgAAAEYAEAEADXEvUVJlZlNlbGZWNzAHAAEBAApwL1BCYXNlVjcwBwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEAAWcB" +
            "ABIoTHEvUVJlZlNlbGZWNzA7KVYBAAFmAQABSQwACwAMCQACAA0BAARDb2RlACEAAgAEAAAAAAACAAEABQAGAAEADwAAABEAAQAB" +
            "AAAABSq3AAixAAAAAAAJAAkACgABAA8AAAASAAEAAQAAAAYqtAAOV7EAAAAAAAA=";

    public static void main(String[] args)
    {
        run("protected field read in its own package",
                new String[] { "p.PBaseV70", "p.PSameV70" },
                new String[] { PBASE_V70, PSAME_V70 });
        run("protected field read on a superclass object",
                new String[] { "q.QGetV70" },
                new String[] { QGET_V70 });
        run("protected field written on a superclass object",
                new String[] { "q.QPutV70" },
                new String[] { QPUT_V70 });
        run("protected method called on a superclass object",
                new String[] { "q.QCallV70" },
                new String[] { QCALL_V70 });
        run("protected constructor called for a superclass object",
                new String[] { "q.QNewV70" },
                new String[] { QNEW_V70 });
        run("protected field read on its own object",
                new String[] { "q.QGetSelfV70" },
                new String[] { QGET_SELF_V70 });
        run("protected method called on its own object",
                new String[] { "q.QCallSelfV70" },
                new String[] { QCALL_SELF_V70 });
        run("clone of an Object",
                new String[] { "q.QCloneObjV70" },
                new String[] { QCLONE_OBJ_V70 });
        run("clone of an array",
                new String[] { "q.QCloneArrV70" },
                new String[] { QCLONE_ARR_V70 });
        run("final class extended",
                new String[] { "p.FBaseV70", "q.FSubV70" },
                new String[] { FBASE_V70, FSUB_V70 });
        run("final method overridden",
                new String[] { "p.MBaseV70", "q.MAV70" },
                new String[] { MBASE_V70, MAV70 });
        run("package-private final method, another package",
                new String[] { "q.MBV70" },
                new String[] { MBV70 });
        run("package-private final method, same package",
                new String[] { "p.MB2V70" },
                new String[] { MB2_V70 });
        run("final method of a grandparent overridden",
                new String[] { "q.MidV70", "q.MGrandV70" },
                new String[] { MID_V70, MGRAND_V70 });
        run("Object.getClass overridden",
                new String[] { "q.MWaitV70" },
                new String[] { MWAIT_V70 });
        run("version 49, protected field read on a superclass object",
                new String[] { "p.PBaseV49", "q.QGetV49" },
                new String[] { PBASE_V49, QGET_V49 });
        run("version 49, protected constructor called for a superclass object",
                new String[] { "q.QNewV49" },
                new String[] { QNEW_V49 });
        run("version 49, protected field read on its own object",
                new String[] { "q.QGetSelfV49" },
                new String[] { QGET_SELF_V49 });
        run("version 49, final method overridden",
                new String[] { "p.MBaseV49", "q.MAV49" },
                new String[] { MBASE_V49, MAV49 });
        run("protected field read on its own object, again",
                new String[] { "q.QRefSelfV70" },
                new String[] { QREF_SELF_V70 });
    }
}
