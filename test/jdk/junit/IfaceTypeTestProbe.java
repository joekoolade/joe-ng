/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-07
 */
import java.io.Serializable;
import java.util.function.Supplier;

/**
 * Interface type tests answered inline by the implements bitmap (A64Select.ifaceTest): {@code instanceof} and
 * {@code checkcast} against interfaces whose IDs fall in the bitmap's first word, its second word, and past 127
 * (unnumbered: the helper answers), reached directly, through a superinterface and through a superclass; arrays
 * (every array is a Cloneable and a Serializable, which the bitmap does not say), null, lambdas, and failing casts.
 * Every answer is folded into one line, which must equal the host's.
 */
public final class IfaceTypeTestProbe
{
    interface I0
    {
    }

    interface I1
    {
    }

    interface I2
    {
    }

    interface I3
    {
    }

    interface I4
    {
    }

    interface I5
    {
    }

    interface I6
    {
    }

    interface I7
    {
    }

    interface I8
    {
    }

    interface I9
    {
    }

    interface I10
    {
    }

    interface I11
    {
    }

    interface I12
    {
    }

    interface I13
    {
    }

    interface I14
    {
    }

    interface I15
    {
    }

    interface I16
    {
    }

    interface I17
    {
    }

    interface I18
    {
    }

    interface I19
    {
    }

    interface I20
    {
    }

    interface I21
    {
    }

    interface I22
    {
    }

    interface I23
    {
    }

    interface I24
    {
    }

    interface I25
    {
    }

    interface I26
    {
    }

    interface I27
    {
    }

    interface I28
    {
    }

    interface I29
    {
    }

    interface I30
    {
    }

    interface I31
    {
    }

    interface I32
    {
    }

    interface I33
    {
    }

    interface I34
    {
    }

    interface I35
    {
    }

    interface I36
    {
    }

    interface I37
    {
    }

    interface I38
    {
    }

    interface I39
    {
    }

    interface I40
    {
    }

    interface I41
    {
    }

    interface I42
    {
    }

    interface I43
    {
    }

    interface I44
    {
    }

    interface I45
    {
    }

    interface I46
    {
    }

    interface I47
    {
    }

    interface I48
    {
    }

    interface I49
    {
    }

    interface I50
    {
    }

    interface I51
    {
    }

    interface I52
    {
    }

    interface I53
    {
    }

    interface I54
    {
    }

    interface I55
    {
    }

    interface I56
    {
    }

    interface I57
    {
    }

    interface I58
    {
    }

    interface I59
    {
    }

    interface I60
    {
    }

    interface I61
    {
    }

    interface I62
    {
    }

    interface I63
    {
    }

    interface I64
    {
    }

    interface I65
    {
    }

    interface I66
    {
    }

    interface I67
    {
    }

    interface I68
    {
    }

    interface I69
    {
    }

    interface I70
    {
    }

    interface I71
    {
    }

    interface I72
    {
    }

    interface I73
    {
    }

    interface I74
    {
    }

    interface I75
    {
    }

    interface I76
    {
    }

    interface I77
    {
    }

    interface I78
    {
    }

    interface I79
    {
    }

    interface I80
    {
    }

    interface I81
    {
    }

    interface I82
    {
    }

    interface I83
    {
    }

    interface I84
    {
    }

    interface I85
    {
    }

    interface I86
    {
    }

    interface I87
    {
    }

    interface I88
    {
    }

    interface I89
    {
    }

    interface I90
    {
    }

    interface I91
    {
    }

    interface I92
    {
    }

    interface I93
    {
    }

    interface I94
    {
    }

    interface I95
    {
    }

    interface I96
    {
    }

    interface I97
    {
    }

    interface I98
    {
    }

    interface I99
    {
    }

    interface I100
    {
    }

    interface I101
    {
    }

    interface I102
    {
    }

    interface I103
    {
    }

    interface I104
    {
    }

    interface I105
    {
    }

    interface I106
    {
    }

    interface I107
    {
    }

    interface I108
    {
    }

    interface I109
    {
    }

    interface I110
    {
    }

    interface I111
    {
    }

    interface I112
    {
    }

    interface I113
    {
    }

    interface I114
    {
    }

    interface I115
    {
    }

    interface I116
    {
    }

    interface I117
    {
    }

    interface I118
    {
    }

    interface I119
    {
    }

    interface I120
    {
    }

    interface I121
    {
    }

    interface I122
    {
    }

    interface I123
    {
    }

    interface I124
    {
    }

    interface I125
    {
    }

    interface I126
    {
    }

    interface I127
    {
    }

    interface I128
    {
    }

    interface I129
    {
    }

    interface I130
    {
    }

    interface I131
    {
    }

    interface I132
    {
    }

    interface I133
    {
    }

    interface I134
    {
    }

    interface I135
    {
    }

    interface I136
    {
    }

    interface I137
    {
    }

    interface I138
    {
    }

    interface I139
    {
    }

    interface Sub extends I3, I70
    {
    }

    static class A implements I0, I65, I139, Comparable<A>
    {
        public int compareTo(A o)
        {
            return 0;
        }
    }

    static class B extends A implements Sub
    {
    }

    static final class C implements I64, I127, I128, Runnable
    {
        public void run()
        {
        }
    }

    static int bits(Object o)
    {
        int r = 0;
        if (o instanceof I0)
        {
            r |= 1 << 0;
        }
        if (o instanceof I3)
        {
            r |= 1 << 1;
        }
        if (o instanceof I63)
        {
            r |= 1 << 2;
        }
        if (o instanceof I64)
        {
            r |= 1 << 3;
        }
        if (o instanceof I65)
        {
            r |= 1 << 4;
        }
        if (o instanceof I70)
        {
            r |= 1 << 5;
        }
        if (o instanceof I127)
        {
            r |= 1 << 6;
        }
        if (o instanceof I128)
        {
            r |= 1 << 7;
        }
        if (o instanceof I139)
        {
            r |= 1 << 8;
        }
        if (o instanceof Sub)
        {
            r |= 1 << 9;
        }
        if (o instanceof Comparable)
        {
            r |= 1 << 10;
        }
        if (o instanceof Runnable)
        {
            r |= 1 << 11;
        }
        if (o instanceof Cloneable)
        {
            r |= 1 << 12;
        }
        if (o instanceof Serializable)
        {
            r |= 1 << 13;
        }
        if (o instanceof Supplier)
        {
            r |= 1 << 14;
        }
        return r;
    }

    static int casts(Object o)
    {
        int r = 0;
        try
        {
            I0 x = (I0) o;
            r |= x == null ? 0 : 1 << 0;
        }
        catch (ClassCastException e)
        {
            r |= 1 << (0 + 16);
        }
        try
        {
            I65 x = (I65) o;
            r |= x == null ? 0 : 1 << 1;
        }
        catch (ClassCastException e)
        {
            r |= 1 << (1 + 16);
        }
        try
        {
            I139 x = (I139) o;
            r |= x == null ? 0 : 1 << 2;
        }
        catch (ClassCastException e)
        {
            r |= 1 << (2 + 16);
        }
        try
        {
            Sub x = (Sub) o;
            r |= x == null ? 0 : 1 << 3;
        }
        catch (ClassCastException e)
        {
            r |= 1 << (3 + 16);
        }
        try
        {
            Comparable x = (Comparable) o;
            r |= x == null ? 0 : 1 << 4;
        }
        catch (ClassCastException e)
        {
            r |= 1 << (4 + 16);
        }
        try
        {
            Runnable x = (Runnable) o;
            r |= x == null ? 0 : 1 << 5;
        }
        catch (ClassCastException e)
        {
            r |= 1 << (5 + 16);
        }
        try
        {
            Cloneable x = (Cloneable) o;
            r |= x == null ? 0 : 1 << 6;
        }
        catch (ClassCastException e)
        {
            r |= 1 << (6 + 16);
        }
        try
        {
            Serializable x = (Serializable) o;
            r |= x == null ? 0 : 1 << 7;
        }
        catch (ClassCastException e)
        {
            r |= 1 << (7 + 16);
        }
        return r;
    }

    public static void main(String[] args)
    {
        Supplier<String> lam = () -> "x";
        Object[] objs = { new A(), new B(), new C(), "str", Integer.valueOf(7), new int[3], new String[2], new A[1],
                          lam, (Runnable) () -> { }, null, new Object(), new StringBuilder() };
        long acc = 0;
        StringBuilder line = new StringBuilder();
        for (int round = 0; round < 3000; round++)
        {
            for (int i = 0; i < objs.length; i++)
            {
                int b = bits(objs[i]);
                int c = casts(objs[i]);
                acc = acc * 31 + b * 7L + c;
                if (round == 0)
                {
                    line.append(i).append(':').append(Integer.toHexString(b)).append('/').append(Integer.toHexString(c)).append(' ');
                }
            }
        }
        System.out.println(line.toString().trim());
        System.out.println("acc " + acc);
    }
}
