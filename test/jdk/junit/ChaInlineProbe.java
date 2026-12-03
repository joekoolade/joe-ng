/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-12-02
 */

/**
 * O4-5: inlining by class hierarchy analysis, behind patch points. Animal's methods have no override among the
 * classes loaded while the callers run hot, so the recompile inlines them with no receiver test at all. Then classes
 * that DO override are loaded -- by name, so no compile pulls them early -- and the same compiled sites must
 * dispatch: Bird after the callers are compiled, and Snake (a subclass of Dog, two levels down) from INSIDE a loop
 * whose optimizing frame is running, so the patch must reach a frame that never returns. A null receiver must still
 * throw, and a throw from inside the inlined body must still name its frame. Under Baseline (opthot=0, optcha=0)
 * the same output comes from plain dispatch, which is the control.
 */
public final class ChaInlineProbe
{
    static class Animal
    {
        int legs()
        {
            return 4;
        }

        int perLeg(int total)
        {
            return total / legs();
        }

        int age = 3;

        int years()
        {
            return age * 7;
        }
    }

    static class Dog extends Animal
    {
        int tail()
        {
            return 1;
        }
    }

    static class Bird extends Animal
    {
        int legs()
        {
            return 2;
        }
    }

    static class Snake extends Dog
    {
        int legs()
        {
            return 0;
        }

        int tail()
        {
            return 5;
        }
    }

    static int callLegs(Animal a)
    {
        int r = a.legs();
        return r;
    }

    static int callYears(Animal a)
    {
        int r = a.years();
        return r;
    }

    static int callPerLeg(Animal a, int total)
    {
        int r = a.perLeg(total);
        return r;
    }

    /**
     * Sums tails over {@code arr}; at iteration {@code swapAt}, puts a Snake (loaded then) into arr[0]. Only Snake
     * overrides Dog.tail, so the patch point this loop's compiled body inlines behind is broken by that load, while
     * the body is running.
     */
    static int loop(Dog[] arr, int n, int swapAt)
    {
        int s = 0;
        for (int i = 0; i < n; i++)
        {
            if (i == swapAt)
            {
                arr[0] = (Dog) make("ChaInlineProbe$Snake");
            }
            s += arr[i % arr.length].tail();
        }
        return s;
    }

    /** A new instance of the class named {@code name}, loaded now if it was not. */
    static Animal make(String name)
    {
        try
        {
            return (Animal) Class.forName(name).getDeclaredConstructor().newInstance();
        }
        catch (ReflectiveOperationException e)
        {
            throw new RuntimeException(e);
        }
    }

    public static void main(String[] args)
    {
        Dog dog = new Dog();
        Animal[] pack = { dog, new Dog(), new Animal() };
        Dog[] dogs = { dog, new Dog() };
        long sum = 0L;
        for (int i = 0; i < 50000; i++)
        {
            sum += callLegs(dog);
            sum += callYears(i % 2 == 0 ? dog : pack[2]);
            sum += callPerLeg(dog, 8);
        }
        for (int i = 0; i < 2000; i++)
        {
            sum += loop(dogs, 30, -1);
        }
        System.out.println("warm " + sum);
        System.out.println("dog " + callLegs(dog) + " " + callYears(dog) + " " + callPerLeg(dog, 8));
        Animal bird = make("ChaInlineProbe$Bird");
        System.out.println("bird " + callLegs(bird) + " " + callYears(bird) + " " + callPerLeg(bird, 8));
        System.out.println("dog again " + callLegs(dog) + " " + callPerLeg(dog, 8));
        System.out.println("loop with snake " + loop(dogs, 30, 10));
        System.out.println("snake " + callLegs(dogs[0]) + " " + callYears(dogs[0]) + " " + dogs[0].tail());
        try
        {
            callLegs(null);
            System.out.println("null: no exception");
        }
        catch (NullPointerException e)
        {
            System.out.println("null: NullPointerException");
        }
        try
        {
            callPerLeg(dogs[0], 8);
            System.out.println("perLeg snake: no exception");
        }
        catch (ArithmeticException e)
        {
            StringBuilder sb = new StringBuilder("perLeg snake: " + e.getClass().getName());
            for (StackTraceElement f : e.getStackTrace())
            {
                sb.append("\n  ").append(f.getClassName()).append('.').append(f.getMethodName()).append(':')
                  .append(f.getLineNumber());
                if (f.getMethodName().equals("main"))
                {
                    break;
                }
            }
            System.out.println(sb);
        }
        System.out.println("ChaInlineProbe done");
    }
}
