package tricatch.oe.proxy.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tricatch.oe.proxy.pass.Stopable;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

public class VThreadExecutor {

    private static final Logger logger = LoggerFactory.getLogger(VThreadExecutor.class);

    private static final AtomicLong threadCounter = new AtomicLong(0);

    private static final Map<String, Stopable> runningExecutors  = new ConcurrentHashMap<>();

    public static Thread run(Stopable stopable) {

        long threadNumber = threadCounter.incrementAndGet();

        return run(stopable, "vt-pass-" + threadNumber + "x0");
    }

    public static Thread run(Stopable stopable, String name) {

        Thread thread = Thread.ofVirtual().name(name).unstarted(stopable);

        // Before it starts: a short one could end, and be removed, before it was put.
        runningExecutors.put(name, stopable);
        thread.start();

        return thread;
    }

    /** For tests: whether a thread of this name is registered. */
    static boolean isRegistered(String name) {
        return runningExecutors.containsKey(name);
    }

    public static void removeVirtualThread(Thread thread){
        runningExecutors.remove(thread.getName());
    }

    public static void stopAll(){

        Set<String> names = runningExecutors.keySet();

        for (String name : names) {

            Stopable stopable = runningExecutors.get(name);

            if (stopable == null) continue;

            // Each stop() is isolated: one failing Stopable must not prevent the rest of the
            // registered threads from being told to stop.
            try {
                if (logger.isDebugEnabled()) logger.debug("stopped running vt - {}", stopable.getName());

                stopable.stop();
            } catch (Exception e){
                logger.error("errorVtStopAll - " + e.getMessage(), e);
            }
        }

    }

    /** @deprecated not used by the library; {@code Thread.ofVirtual().start(...)} does the same. */
    @Deprecated
    public static Executor getExecutor() {
        return runnable -> Thread.ofVirtual().start(runnable);
    }
}
