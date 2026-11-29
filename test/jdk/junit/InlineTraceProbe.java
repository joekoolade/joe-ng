/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-11-29
 */
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Stack traces through INLINED code (opt compiler arc O3-2b). Each arm throws from a small java.base callee --
 * {@code Objects.requireNonNull} -- that the optimizing tier inlines into its java.base caller when the image is
 * built with {@code --opt}, so the callee has no frame of its own: the trace must still name it, with its line,
 * and its caller at the line of the call, exactly as the host JVM does. On a Baseline image the same output is
 * the ordinary trace.
 *
 * <p>Each arm prints {@code class.method:line} per frame down to this probe's own frame (a batch runs
 * {@code main} reflectively, so there is more below it).
 */
public final class InlineTraceProbe
{
    public static void main(String[] args)
    {
        // writer-compiled (image) callers that inline Objects.requireNonNull when built with --opt (not
        // Throwable.addSuppressed: Throwable is a guestsrc overlay, whose lines are not the host's)
        arm("Locale.getDefault(null)", () -> Locale.getDefault((Locale.Category) null));
        arm("StackTraceElement(no class)", () -> new StackTraceElement(null, null, null, null, "m", "F.java", 1));
        arm("StackTraceElement(no method)", () -> new StackTraceElement(null, null, null, "C", null, "F.java", 1));
        // List.of(E...) inlines List12's constructor, which CALLS requireNonNull: a real frame under an inlined one
        arm("List.of({null})", () -> List.of(new Object[] { null }));
        arm("List.of({1, null})", () -> List.of(new Object[] { 1, null }));
        // a control: compiled on the board at first call, so never inlined
        arm("ArrayList.forEach(null)", () -> new ArrayList<Integer>().forEach(null));
        System.out.println("InlineTraceProbe done");
    }

    private static void arm(String what, Runnable r)
    {
        try
        {
            r.run();
            System.out.println(what + ": no exception");
        }
        catch (RuntimeException e)
        {
            StringBuilder sb = new StringBuilder(what + ": " + e.getClass().getName());
            for (StackTraceElement f : e.getStackTrace())
            {
                sb.append("\n  ").append(f.getClassName()).append('.').append(f.getMethodName()).append(':')
                  .append(f.getLineNumber());
                if (f.getClassName().startsWith("InlineTraceProbe"))
                {
                    break;
                }
            }
            System.out.println(sb);
        }
    }
}
