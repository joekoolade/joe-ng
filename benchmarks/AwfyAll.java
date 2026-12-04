public final class AwfyAll
{
    public static void main(String[] args)
    {
        String[] spec = {"DeltaBlue:12000", "Richards:100", "Json:100", "CD:250", "Havlak:1500", "Bounce:1500",
            "List:1500", "Mandelbrot:500", "NBody:250000", "Permute:1000", "Queens:1000", "Sieve:3000",
            "Storage:1000", "Towers:600"};
        String iters = args.length > 0 ? args[0] : "10";
        for (String s : spec)
        {
            String name = s.substring(0, s.indexOf(':'));
            String inner = s.substring(s.indexOf(':') + 1);
            if (args.length > 1 && !args[1].equals(name))
            {
                continue;
            }
            System.out.println("== AWFY " + name + " " + iters + " " + inner);
            long t0 = System.nanoTime();
            try
            {
                Harness.main(new String[] {name, iters, inner});
            }
            catch (Throwable t)
            {
                System.out.println("== AWFY FAILED " + name + ": " + t);
            }
            System.out.println("== AWFY DONE " + name + " wall " + (System.nanoTime() - t0) / 1000 + "us");
        }
        System.out.println("== AWFY ALL DONE");
    }
}
