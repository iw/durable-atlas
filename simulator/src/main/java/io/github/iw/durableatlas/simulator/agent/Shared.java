package io.github.iw.durableatlas.simulator.agent;

import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What the agent shares with the simulator. The agent's classes are held by the system class loader;
 * an application's test mode may load the simulator again in a class loader of its own, so the
 * simulator reaches this class through the system class loader, and only JDK types cross.
 */
public final class Shared {
    /** The listening sockets bound before the application starts, by route: a configuration key, or {@link #PROXY}. */
    public static final Map<String, ServerSocket> SOCKETS = new ConcurrentHashMap<>();

    /** For each redirected key, the value it was given (the listener's address, with the original path). */
    public static final Map<String, String> REDIRECTS = new ConcurrentHashMap<>();

    /** Every attempt to reach something outside the simulation, in order: kind, target, thread, component, by tabs. */
    public static final List<String> DENIALS = new CopyOnWriteArrayList<>();

    /** Told after each denial is recorded; the simulator sets it. */
    public static volatile Runnable listener;

    /** The route of the proxy listener. */
    public static final String PROXY = "@proxy";

    private Shared() {
    }

    /** Records that something tried to reach [target] and was refused, with the thread and the code that tried. */
    public static void deny(String kind, String target) {
        DENIALS.add(kind + '\t' + target + '\t' + Thread.currentThread().getName() + '\t' + component());
        Runnable told = listener;
        if (told != null) {
            told.run();
        }
    }

    /** The first frame of the stack outside the JDK, Kotlin's library and the simulator: the code that tried. */
    static String component() {
        Optional<StackWalker.StackFrame> frame = StackWalker.getInstance().walk(frames -> frames
            .filter(f -> !platform(f.getClassName()))
            .findFirst());
        return frame.map(f -> f.getClassName() + '.' + f.getMethodName()).orElse("");
    }

    private static boolean platform(String name) {
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.") || name.startsWith("sun.")
            || name.startsWith("com.sun.") || name.startsWith("kotlin.") || name.startsWith("io.github.iw.durableatlas.simulator.");
    }
}
