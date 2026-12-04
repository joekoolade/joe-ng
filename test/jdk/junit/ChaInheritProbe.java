/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * Created: 2026-12-03
 */

/**
 * A CHA site whose method is INHERITED: the call names Mid, the method is declared in Base, and Base is never
 * instantiated itself -- only through Mid. No loaded class overrides it, so the optimizing tier should inline it
 * behind a patch point (O4-5) the same as when the named class declares it (Leaf). The sums must equal the host's.
 */
public final class ChaInheritProbe
{
    static class Base
    {
        int f(int x)
        {
            return x + 1;
        }
    }

    static class Mid extends Base
    {
    }

    static class Leaf
    {
        int g(int x)
        {
            return x + 2;
        }
    }

    static long inherited(Mid m, int x)
    {
        return m.f(x) * 3L;
    }

    static long declared(Leaf l, int x)
    {
        return l.g(x) * 3L;
    }

    public static void main(String[] args)
    {
        Mid m = new Mid();
        Leaf l = new Leaf();
        long s = 0L;
        for (int i = 0; i < 60000; i++)
        {
            s += inherited(m, i & 63);
            s += declared(l, i & 63);
        }
        System.out.println("sum " + s);
        System.out.println("ChaInheritProbe done");
    }
}
