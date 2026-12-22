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
import java.util.Base64;

/**
 * The class-level rules beyond final (a supertype of the wrong kind, one that is not accessible, a sealed one
 * that does not permit the class) and the verifier's subroutines ({@code jsr}/{@code ret}), on classes defined
 * at run time. javac compiles none of these, so the classes are the ones
 * {@code test/classfile/VerifyAccess.java} and {@code test/classfile/VerifyJsr.java} build ({@code --write dir}),
 * carried here as Base64. Each class is linked by making an object of it. Only unsound subroutines are here:
 * a sound one runs on a stock JVM and is refused on the metal, whose compilers do not compile subroutines. The
 * expected output is a stock JVM's.
 */
public class VerifyRulesProbe
{
    static class Definer extends ClassLoader
    {
        Definer()
        {
            super(VerifyRulesProbe.class.getClassLoader());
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
            java.lang.reflect.Constructor<?> k = c.getDeclaredConstructor();
            k.setAccessible(true);                       // one class is not public: the rule is what must stop it
            k.newInstance();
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

    static final String HBASE_V70 =
            "yv66vgAAAEYACgEACnAvSEJhc2VWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "BENvZGUAIAACAAQAAAAAAAEAAQAFAAYAAQAJAAAAEQABAAEAAAAFKrcACLEAAAAAAAA=";

    static final String HSAME_V70 =
            "yv66vgAAAEYACgEACnAvSFNhbWVWNzAHAAEBAApwL0hCYXNlVjcwBwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEABENvZGUA" +
            "IQACAAQAAAAAAAEAAQAFAAYAAQAJAAAAEQABAAEAAAAFKrcACLEAAAAAAAA=";

    static final String HOTHER_V70 =
            "yv66vgAAAEYACgEAC3EvSE90aGVyVjcwBwABAQAKcC9IQmFzZVY3MAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAEAAcBAARDb2Rl" +
            "ACEAAgAEAAAAAAABAAEABQAGAAEACQAAABEAAQABAAAABSq3AAixAAAAAAAA";

    static final String HIFACE_V70 =
            "yv66vgAAAEYABQEAC3AvSElmYWNlVjcwBwABAQAQamF2YS9sYW5nL09iamVjdAcAAwYAAAIABAAAAAAAAAAA";

    static final String HIMPL_SAME_V70 =
            "yv66vgAAAEYADAEADnAvSEltcGxTYW1lVjcwBwABAQAQamF2YS9sYW5nL09iamVjdAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAE" +
            "AAcBAAtwL0hJZmFjZVY3MAcACQEABENvZGUAIQACAAQAAQAKAAAAAQABAAUABgABAAsAAAARAAEAAQAAAAUqtwAIsQAAAAAAAA==";

    static final String HIMPL_OTHER_V70 =
            "yv66vgAAAEYADAEAD3EvSEltcGxPdGhlclY3MAcAAQEAEGphdmEvbGFuZy9PYmplY3QHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoA" +
            "BAAHAQALcC9ISWZhY2VWNzAHAAkBAARDb2RlACEAAgAEAAEACgAAAAEAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcACLEAAAAAAAA=";

    static final String PUB_IFACE_V70 =
            "yv66vgAAAEYABQEADXAvUHViSWZhY2VWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADBgEAAgAEAAAAAAAAAAA=";

    static final String KIMPL_V70 =
            "yv66vgAAAEYADAEACnEvS0ltcGxWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "DXAvUHViSWZhY2VWNzAHAAkBAARDb2RlACEAAgAEAAEACgAAAAEAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcACLEAAAAAAAA=";

    static final String KEXTENDS_IFACE_V70 =
            "yv66vgAAAEYADAEAEnEvS0V4dGVuZHNJZmFjZVY3MAcAAQEADXAvUHViSWZhY2VWNzAHAAMBAAY8aW5pdD4BAAMoKVYBABBqYXZh" +
            "L2xhbmcvT2JqZWN0BwAHDAAFAAYKAAgACQEABENvZGUAIQACAAQAAAAAAAEAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcACrEAAAAA" +
            "AAA=";

    static final String MBASE_V70 =
            "yv66vgAAAEYAEQEACnAvTUJhc2VWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "AWEBAAMoKUkBAAFiAQABYwEAAWQBAAFlAQABbgEABENvZGUAIQACAAQAAAAAAAcAAQAFAAYAAQAQAAAAEQABAAEAAAAFKrcACLEA" +
            "AAAAABEACQAKAAEAEAAAAA4AAQABAAAAAgSsAAAAAAAQAAsACgABABAAAAAOAAEAAQAAAAIErAAAAAAAEgAMAAoAAQAQAAAADgAB" +
            "AAEAAAACBKwAAAAAABkADQAKAAEAEAAAAA4AAQAAAAAAAgSsAAAAAAAUAA4ACgABABAAAAAOAAEAAQAAAAIErAAAAAAAAQAPAAoA" +
            "AQAQAAAADgABAAEAAAACBKwAAAAAAAA=";

    static final String KIMPL_CLASS_V70 =
            "yv66vgAAAEYADAEAD3EvS0ltcGxDbGFzc1Y3MAcAAQEAEGphdmEvbGFuZy9PYmplY3QHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoA" +
            "BAAHAQAKcC9NQmFzZVY3MAcACQEABENvZGUAIQACAAQAAQAKAAAAAQABAAUABgABAAsAAAARAAEAAQAAAAUqtwAIsQAAAAAAAA==";

    static final String SBASE_V70 =
            "yv66vgAAAEYAEwEACnAvU0Jhc2VWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "BENvZGUBABNQZXJtaXR0ZWRTdWJjbGFzc2VzAQAIcC9TT2tWNzAHAAsBAA5xL1NQdWJPdGhlclY3MAcADQEADHEvU0hpZGRlblY3" +
            "MAcADwEAEHAvU0hpZGRlblNhbWVWNzAHABEAIQACAAQAAAAAAAEAAQAFAAYAAQAJAAAAEQABAAEAAAAFKrcACLEAAAAAAAEACgAA" +
            "AAoABAAMAA4AEAAS";

    static final String SOK_V70 =
            "yv66vgAAAEYACgEACHAvU09rVjcwBwABAQAKcC9TQmFzZVY3MAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAEAAcBAARDb2RlACEA" +
            "AgAEAAAAAAABAAEABQAGAAEACQAAABEAAQABAAAABSq3AAixAAAAAAAA";

    static final String SNOT_V70 =
            "yv66vgAAAEYACgEACXAvU05vdFY3MAcAAQEACnAvU0Jhc2VWNzAHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQAEQ29kZQAh" +
            "AAIABAAAAAAAAQABAAUABgABAAkAAAARAAEAAQAAAAUqtwAIsQAAAAAAAA==";

    static final String SPUB_OTHER_V70 =
            "yv66vgAAAEYACgEADnEvU1B1Yk90aGVyVjcwBwABAQAKcC9TQmFzZVY3MAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAEAAcBAARD" +
            "b2RlACEAAgAEAAAAAAABAAEABQAGAAEACQAAABEAAQABAAAABSq3AAixAAAAAAAA";

    static final String SHIDDEN_V70 =
            "yv66vgAAAEYACgEADHEvU0hpZGRlblY3MAcAAQEACnAvU0Jhc2VWNzAHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQAEQ29k" +
            "ZQAgAAIABAAAAAAAAQABAAUABgABAAkAAAARAAEAAQAAAAUqtwAIsQAAAAAAAA==";

    static final String SIFACE_V70 =
            "yv66vgAAAEYACAEAC3AvU0lmYWNlVjcwBwABAQAQamF2YS9sYW5nL09iamVjdAcAAwEAE1Blcm1pdHRlZFN1YmNsYXNzZXMBAAxx" +
            "L1NJbXBsT2tWNzAHAAYGAQACAAQAAAAAAAAAAQAFAAAABAABAAc=";

    static final String SIMPL_OK_V70 =
            "yv66vgAAAEYADAEADHEvU0ltcGxPa1Y3MAcAAQEAEGphdmEvbGFuZy9PYmplY3QHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAH" +
            "AQALcC9TSWZhY2VWNzAHAAkBAARDb2RlACEAAgAEAAEACgAAAAEAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcACLEAAAAAAAA=";

    static final String SIMPL_NOT_V70 =
            "yv66vgAAAEYADAEADXEvU0ltcGxOb3RWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQA" +
            "BwEAC3AvU0lmYWNlVjcwBwAJAQAEQ29kZQAhAAIABAABAAoAAAABAAEABQAGAAEACwAAABEAAQABAAAABSq3AAixAAAAAAAA";

    static final String SIMPL_JDK_V70 =
            "yv66vgAAAEYADAEADXEvU0ltcGxKZGtWNzAHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQA" +
            "BwEAH2phdmEvbGFuZy9jb25zdGFudC9Db25zdGFudERlc2MHAAkBAARDb2RlACEAAgAEAAEACgAAAAEAAQAFAAYAAQALAAAAEQAB" +
            "AAEAAAAFKrcACLEAAAAAAAA=";

    static final String SBASE_V49 =
            "yv66vgAAADEAEwEACnAvU0Jhc2VWNDkHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "BENvZGUBABNQZXJtaXR0ZWRTdWJjbGFzc2VzAQAIcC9TT2tWNDkHAAsBAA5xL1NQdWJPdGhlclY0OQcADQEADHEvU0hpZGRlblY0" +
            "OQcADwEAEHAvU0hpZGRlblNhbWVWNDkHABEAIQACAAQAAAAAAAEAAQAFAAYAAQAJAAAAEQABAAEAAAAFKrcACLEAAAAAAAEACgAA" +
            "AAoABAAMAA4AEAAS";

    static final String SNOT_V49 =
            "yv66vgAAADEACgEACXAvU05vdFY0OQcAAQEACnAvU0Jhc2VWNDkHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQAEQ29kZQAh" +
            "AAIABAAAAAAAAQABAAUABgABAAkAAAARAAEAAQAAAAUqtwAIsQAAAAAAAA==";

    static final String HBASE_V49 =
            "yv66vgAAADEACgEACnAvSEJhc2VWNDkHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQABwEA" +
            "BENvZGUAIAACAAQAAAAAAAEAAQAFAAYAAQAJAAAAEQABAAEAAAAFKrcACLEAAAAAAAA=";

    static final String HOTHER_V49 =
            "yv66vgAAADEACgEAC3EvSE90aGVyVjQ5BwABAQAKcC9IQmFzZVY0OQcAAwEABjxpbml0PgEAAygpVgwABQAGCgAEAAcBAARDb2Rl" +
            "ACEAAgAEAAAAAAABAAEABQAGAAEACQAAABEAAQABAAAABSq3AAixAAAAAAAA";

    static final String PLAIN51 =
            "yv66vgAAADMADAEACWovUGxhaW41MQcAAQEAEGphdmEvbGFuZy9PYmplY3QHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQAB" +
            "ZwEAFShMamF2YS9sYW5nL09iamVjdDspVgEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcACLEAAAAA" +
            "AAkACQAKAAEACwAAABgAAgADAAAADAM9qAAEsUyEAgGpAQAAAAAAAA==";

    static final String SUB_WRITES =
            "yv66vgAAADEADAEAC2ovU3ViV3JpdGVzBwABAQAQamF2YS9sYW5nL09iamVjdAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAEAAcB" +
            "AAFnAQAVKExqYXZhL2xhbmcvT2JqZWN0OylWAQAEQ29kZQAhAAIABAAAAAAAAgABAAUABgABAAsAAAARAAEAAQAAAAUqtwAIsQAA" +
            "AAAACQAJAAoAAQALAAAAGQACAAQAAAANKk6oAAYtV7FMBD6pAQAAAAAAAA==";

    static final String RECURSIVE =
            "yv66vgAAADEADAEAC2ovUmVjdXJzaXZlBwABAQAQamF2YS9sYW5nL09iamVjdAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAEAAcB" +
            "AAFnAQAVKExqYXZhL2xhbmcvT2JqZWN0OylWAQAEQ29kZQAhAAIABAAAAAAAAgABAAUABgABAAsAAAARAAEAAQAAAAUqtwAIsQAA" +
            "AAAACQAJAAoAAQALAAAAFgACAAIAAAAKqAAEsUyo//+pAQAAAAAAAA==";

    static final String TWO_RETS =
            "yv66vgAAADEADAEACWovVHdvUmV0cwcAAQEAEGphdmEvbGFuZy9PYmplY3QHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoABAAHAQAB" +
            "ZwEAFShMamF2YS9sYW5nL09iamVjdDspVgEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcACLEAAAAA" +
            "AAkACQAKAAEACwAAABkAAwACAAAADagABLFMKsYABakBqQEAAAAAAAA=";

    static final String LOAD_ADDRESS =
            "yv66vgAAADEADAEADWovTG9hZEFkZHJlc3MHAAEBABBqYXZhL2xhbmcvT2JqZWN0BwADAQAGPGluaXQ+AQADKClWDAAFAAYKAAQA" +
            "BwEAAWcBABUoTGphdmEvbGFuZy9PYmplY3Q7KVYBAARDb2RlACEAAgAEAAAAAAACAAEABQAGAAEACwAAABEAAQABAAAABSq3AAix" +
            "AAAAAAAJAAkACgABAAsAAAAVAAIAAgAAAAmoAASxTCtXqQEAAAAAAAA=";

    static final String UNINIT_ACROSS =
            "yv66vgAAADEADAEADmovVW5pbml0QWNyb3NzBwABAQAQamF2YS9sYW5nL09iamVjdAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAE" +
            "AAcBAAFnAQAVKExqYXZhL2xhbmcvT2JqZWN0OylWAQAEQ29kZQAhAAIABAAAAAAAAgABAAUABgABAAsAAAARAAEAAQAAAAUqtwAI" +
            "sQAAAAAACQAJAAoAAQALAAAAGQAEAAIAAAANuwAEqAAHtwAIsUypAQAAAAAAAA==";

    static final String STACK_CHANGED =
            "yv66vgAAADEADAEADmovU3RhY2tDaGFuZ2VkBwABAQAQamF2YS9sYW5nL09iamVjdAcAAwEABjxpbml0PgEAAygpVgwABQAGCgAE" +
            "AAcBAAFnAQAVKExqYXZhL2xhbmcvT2JqZWN0OylWAQAEQ29kZQAhAAIABAAAAAAAAgABAAUABgABAAsAAAARAAEAAQAAAAUqtwAI" +
            "sQAAAAAACQAJAAoAAQALAAAAFgAEAAIAAAAKKqgABVexTFepAQAAAAAAAA==";

    static final String UNINIT_MONITOR =
            "yv66vgAAADEADAEAD2ovVW5pbml0TW9uaXRvcgcAAQEAEGphdmEvbGFuZy9PYmplY3QHAAMBAAY8aW5pdD4BAAMoKVYMAAUABgoA" +
            "BAAHAQABZwEAFShMamF2YS9sYW5nL09iamVjdDspVgEABENvZGUAIQACAAQAAAAAAAIAAQAFAAYAAQALAAAAEQABAAEAAAAFKrcA" +
            "CLEAAAAAAAkACQAKAAEACwAAABEAAQABAAAABbsABMKxAAAAAAAA";

    public static void main(String[] args)
    {
        run("package-private superclass, same package",
                new String[] { "p.HBaseV70", "p.HSameV70" },
                new String[] { HBASE_V70, HSAME_V70 });
        run("package-private superclass, another package",
                new String[] { "q.HOtherV70" },
                new String[] { HOTHER_V70 });
        run("package-private superinterface, same package",
                new String[] { "p.HIfaceV70", "p.HImplSameV70" },
                new String[] { HIFACE_V70, HIMPL_SAME_V70 });
        run("package-private superinterface, another package",
                new String[] { "q.HImplOtherV70" },
                new String[] { HIMPL_OTHER_V70 });
        run("public superinterface",
                new String[] { "p.PubIfaceV70", "q.KImplV70" },
                new String[] { PUB_IFACE_V70, KIMPL_V70 });
        run("interface as superclass",
                new String[] { "q.KExtendsIfaceV70" },
                new String[] { KEXTENDS_IFACE_V70 });
        run("class as superinterface",
                new String[] { "p.MBaseV70", "q.KImplClassV70" },
                new String[] { MBASE_V70, KIMPL_CLASS_V70 });
        run("sealed class, permitted subclass",
                new String[] { "p.SBaseV70", "p.SOkV70" },
                new String[] { SBASE_V70, SOK_V70 });
        run("sealed class, subclass not listed",
                new String[] { "p.SNotV70" },
                new String[] { SNOT_V70 });
        run("sealed class, listed public subclass in another package",
                new String[] { "q.SPubOtherV70" },
                new String[] { SPUB_OTHER_V70 });
        run("sealed class, listed hidden subclass in another package",
                new String[] { "q.SHiddenV70" },
                new String[] { SHIDDEN_V70 });
        run("sealed interface, permitted class",
                new String[] { "p.SIfaceV70", "q.SImplOkV70" },
                new String[] { SIFACE_V70, SIMPL_OK_V70 });
        run("sealed interface, class not listed",
                new String[] { "q.SImplNotV70" },
                new String[] { SIMPL_NOT_V70 });
        run("sealed JDK interface",
                new String[] { "q.SImplJdkV70" },
                new String[] { SIMPL_JDK_V70 });
        run("version 49, the sealed attribute means nothing",
                new String[] { "p.SBaseV49", "p.SNotV49" },
                new String[] { SBASE_V49, SNOT_V49 });
        run("version 49, package-private superclass, another package",
                new String[] { "p.HBaseV49", "q.HOtherV49" },
                new String[] { HBASE_V49, HOTHER_V49 });
        run("subroutine: version 51",
                new String[] { "j.Plain51" },
                new String[] { PLAIN51 });
        run("subroutine: writes a local its caller reads as a reference",
                new String[] { "j.SubWrites" },
                new String[] { SUB_WRITES });
        run("subroutine: calls itself",
                new String[] { "j.Recursive" },
                new String[] { RECURSIVE });
        run("subroutine: two rets for one jsr",
                new String[] { "j.TwoRets" },
                new String[] { TWO_RETS });
        run("subroutine: return address loaded",
                new String[] { "j.LoadAddress" },
                new String[] { LOAD_ADDRESS });
        run("subroutine: new object carried across a jsr",
                new String[] { "j.UninitAcross" },
                new String[] { UNINIT_ACROSS });
        run("subroutine: stack changed",
                new String[] { "j.StackChanged" },
                new String[] { STACK_CHANGED });
        run("monitorenter on an uninitialized object, version 49",
                new String[] { "j.UninitMonitor" },
                new String[] { UNINIT_MONITOR });
    }
}
