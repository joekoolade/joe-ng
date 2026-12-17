/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-16
 */
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

/**
 * The JVMS runtime checks in java.base code. Each case makes a stock method fail a check the bytecode leaves to the
 * VM (no explicit test in the method): a null dereference, an array index, a divide by zero, a negative array
 * length, an array store of the wrong type, a failed cast. Each must arrive here as the exception the JVMS names,
 * and the VM must keep running. Most of these methods are compiled on the board, which always had the checks; the
 * last four go through methods the IMAGE holds compiled, which had none before 2026-12-16 (a build with
 * JOENG_IMAGE_CHECKS=0 is the control).
 */
public final class ImageCheckProbe
{
    interface Case
    {
        Object run();
    }

    static void expect(String what, Case c)
    {
        try
        {
            Object r = c.run();
            System.out.println(what + ": no exception, answered " + r);
        }
        catch (RuntimeException e)
        {
            System.out.println(what + ": " + e.getClass().getName());
        }
    }

    static void message(String what, Case c)
    {
        try
        {
            Object r = c.run();
            System.out.println(what + ": no exception, answered " + r);
        }
        catch (RuntimeException e)
        {
            System.out.println(what + ": " + e.getClass().getName() + ": " + e.getMessage());
        }
    }

    public static void main(String[] args)
    {
        String none = args.length > 100 ? "x" : null;
        int[] noInts = args.length > 100 ? new int[1] : null;
        Integer[] two = { 1, 2 };
        List<Integer> view = Arrays.asList(two);
        int zero = args.length > 100 ? 1 : 0;
        int minus = zero - 1;

        expect("String.concat(null)", () -> "abc".concat(none));
        expect("Arrays.fill(null int[])", () ->
        {
            Arrays.fill(noInts, 7);
            return "filled";
        });
        expect("String.compareTo(null)", () -> "abc".compareTo(none));
        message("Arrays.asList.get(5)", () -> view.get(5 + zero));
        message("Arrays.asList.get(-1)", () -> view.get(minus));
        message("Math.floorMod(7, 0)", () -> Math.floorMod(7, zero));
        message("Math.floorDiv(7L, 0L)", () -> Math.floorDiv(7L, (long) zero));
        message("Integer.remainderUnsigned", () -> Integer.remainderUnsigned(7, zero));
        message("Arrays.copyOf(int[], -1)", () -> Arrays.copyOf(new int[3], minus).length);
        message("Arrays.copyOf(Object[], -1)", () -> Arrays.copyOf(two, minus).length);
        expect("Arrays.fill(Integer[], String)", () ->
        {
            Object[] objs = two;
            Arrays.fill(objs, "three");
            return objs[0];
        });
        expect("Arrays.asList.set wrong type", () ->
        {
            @SuppressWarnings({"unchecked", "rawtypes"})
            List<Object> raw = (List) view;
            return raw.set(0, "one");
        });
        expect("TreeMap.put(Object)", () ->
        {
            @SuppressWarnings({"unchecked", "rawtypes"})
            TreeMap<Object, Object> m = new TreeMap();
            m.put(new Object(), 1);
            return m.size();
        });
        expect("Arrays.sort(Object[])", () ->
        {
            Object[] objs = { new Object(), new Object(), new Object() };
            Arrays.sort(objs);
            return objs.length;
        });
        // Methods the image holds compiled (2026-12-16: `JOENG_IMAGE_METHODS=<file> make image` lists them).
        char[] noChars = args.length > 100 ? new char[1] : null;
        Integer noInteger = args.length > 100 ? 1 : null;
        expect("new String(null char[])", () -> new String(noChars));
        expect("Integer.compareTo(null)", () -> Integer.valueOf(5).compareTo(noInteger));
        message("new StringBuilder(-1)", () -> new StringBuilder(minus).length());
        expect("Integer.compareTo(Object) of a String", () ->
        {
            @SuppressWarnings({"unchecked", "rawtypes"})
            Comparable<Object> c = (Comparable) Integer.valueOf(5);
            return c.compareTo("five");
        });
        System.out.println("still here: " + two[0] + " " + two[1] + " " + view.size());
        System.out.println("ImageCheckProbe done");
    }
}
