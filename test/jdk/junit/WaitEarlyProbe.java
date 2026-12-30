/**
 * A timed {@code wait} with nobody to notify it, and nothing else for the machine to do, lasts its timeout.
 *
 * <p>Core 0 has no idle task: a task that blocks there with no other task ready is resumed by the scheduler, and
 * {@code VMScheduler.objWait} yielded once, so {@code wait(1000)} returned in 2 us -- 30,000 times in 3 s on a Pi,
 * millions on QEMU -- and a caller looping on a condition polled the whole time. Java allows a spurious wake-up, so
 * nothing was wrong in the answers; the count is what this probe prints. The second round has a spinning thread,
 * which never showed it.
 */
public class WaitEarlyProbe
{
    static volatile boolean stop;
    static volatile long sink;

    static void round(String what, boolean spinner) throws Exception
    {
        stop = false;
        Thread t = new Thread(() ->
        {
            long x = 1L;
            while (!stop)
            {
                x = x * 6364136223846793005L + 1442695040888963407L;
                sink = x;
            }
        });
        if (spinner)
        {
            t.start();
        }
        Object lock = new Object();
        int waits = 0;
        int early = 0;
        long end = System.nanoTime() + 1_000_000_000L;
        synchronized (lock)
        {
            while (System.nanoTime() < end)
            {
                long a = System.nanoTime();
                lock.wait(200L);
                if (System.nanoTime() - a < 150_000_000L)
                {
                    early += 1;
                }
                waits += 1;
            }
        }
        stop = true;
        if (spinner)
        {
            t.join();
        }
        System.out.println(what + ": wait(200) for 1 s returned " + (waits <= 6 ? "a few times" : waits + " times")
            + ", early " + early);
    }

    public static void main(String[] args) throws Exception
    {
        round("idle", false);
        round("one thread spinning", true);
        System.out.println("WaitEarlyProbe done");
    }
}
