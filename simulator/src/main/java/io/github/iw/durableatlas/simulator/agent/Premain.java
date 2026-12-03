package io.github.iw.durableatlas.simulator.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.instrument.Instrumentation;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.Security;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The simulator's Java agent, run before the application: it shuts every way out of the JVM but the
 * simulator's own listeners, and points the configuration keys of the application's downstream
 * services at them.
 *
 * <ul>
 * <li>Every name lookup reaches the resolver ({@code networkaddress.cache.negative.ttl=0}), which on
 * JDK 18 and later is the simulation's own ({@link Resolution}); on JDK 17 a temporary hosts file
 * that knows only this machine's loopback names does it.</li>
 * <li>Each configuration key the analysis names as the base of a request (system property
 * {@code durable-atlas.ir}, a {@code durable-atlas run} output or its inventory.json), and each key of
 * {@code durable-atlas.keys}, gets a loopback listener; the key is set, as a system property for no
 * profile and for each profile, to the listener's address followed by the path of its value.</li>
 * <li>One more listener is the proxy that the default proxy selector ({@link DenyingProxySelector})
 * sends HTTP to.</li>
 * <li>On JDK 24 and later, the socket guard ({@link ConnectGuard}) refuses every TCP connection that
 * leaves the machine, whatever proxy it was made with; {@code -Ddurable-atlas.guard=false} leaves it out.</li>
 * </ul>
 */
public final class Premain {
    private static boolean installed;

    private Premain() {
    }

    public static void premain(String args, Instrumentation instrumentation) {
        install(instrumentation);
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        install(instrumentation);
    }

    static synchronized void install(Instrumentation instrumentation) {
        if (installed) {
            return;
        }
        installed = true;
        Security.setProperty("networkaddress.cache.negative.ttl", "0");
        if (System.getProperty("vertx.disableDnsResolver") == null) {
            System.setProperty("vertx.disableDnsResolver", "true");
        }
        int feature = Runtime.version().feature();
        // Before any address is made: the JDK reads its hosts file, and finds its resolver, once.
        if (feature >= 18) {
            Resolution.install(instrumentation);
        } else if (System.getProperty("jdk.net.hosts.file") == null) {
            System.setProperty("jdk.net.hosts.file", hostsFile());
        }
        redirect();
        ServerSocket proxy = bind();
        Shared.SOCKETS.put(Shared.PROXY, proxy);
        ProxySelector.setDefault(new DenyingProxySelector(proxy.getLocalPort()));
        if (feature >= 24 && !"false".equals(System.getProperty("durable-atlas.guard"))) {
            try {
                ConnectGuard.install(instrumentation);
                System.setProperty("durable-atlas.guard.installed", "true");
            } catch (Exception e) {
                throw new IllegalStateException("the socket guard could not be installed", e);
            }
        }
    }

    /** Binds a listener for each key and points the key at it. */
    private static void redirect() {
        Map<String, Map<String, String>> values = Routes.NONE;
        String ir = System.getProperty("durable-atlas.ir", "");
        if (!ir.isEmpty()) {
            Path inventory = Routes.inventory(Paths.get(ir));
            if (inventory != null) {
                values = Routes.keys(inventory);
            }
        }
        Set<String> keys = new LinkedHashSet<>(values.keySet());
        for (String key : System.getProperty("durable-atlas.keys", "").split(",")) {
            if (!key.isBlank()) {
                keys.add(key.trim());
            }
        }
        for (String key : keys) {
            ServerSocket socket = bind();
            Shared.SOCKETS.put(key, socket);
            Map<String, String> properties = Routes.redirection(key, values.getOrDefault(key, Map.of()), socket.getLocalPort());
            properties.forEach(System::setProperty);
            Shared.REDIRECTS.put(key, properties.get(key));
        }
    }

    /** A hosts file of this machine's loopback names, deleted when the JVM ends. */
    private static String hostsFile() {
        try {
            Process process = new ProcessBuilder("hostname").redirectErrorStream(true).start();
            String name = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            process.waitFor();
            Path file = Files.createTempFile("durable-atlas-hosts", "");
            file.toFile().deleteOnExit();
            Files.writeString(file, "127.0.0.1 localhost " + name + "\n::1 localhost " + name + "\n");
            return file.toString();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static ServerSocket bind() {
        try {
            ServerSocket socket = new ServerSocket();
            socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            return socket;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
