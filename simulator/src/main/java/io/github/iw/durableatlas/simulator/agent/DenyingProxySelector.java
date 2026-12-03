package io.github.iw.durableatlas.simulator.agent;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;

/**
 * The default proxy selector of a simulation. HTTP and HTTPS go to the simulator's proxy listener
 * (which answers plain HTTP and refuses the CONNECT of HTTPS); loopback goes direct; every other
 * connection that asks the default selector, such as a {@code java.net.Socket} made without a proxy
 * of its own (a JDBC driver's), is refused and recorded.
 */
public final class DenyingProxySelector extends ProxySelector {
    /** How the socket guard's refusals begin; it reports them through {@link #connectFailed}. */
    public static final String MARK = "durable-atlas simulation refused a connection to ";

    private final int proxyPort;

    public DenyingProxySelector(int proxyPort) {
        this.proxyPort = proxyPort;
    }

    @Override
    public List<Proxy> select(URI uri) {
        String host = uri.getHost();
        if (host == null || isLoopback(host)) {
            return List.of(Proxy.NO_PROXY);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        if ((scheme.equals("http") || scheme.equals("https")) && proxyPort > 0) {
            return List.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), proxyPort)));
        }
        String target = scheme.equals("socket") ? host + ":" + uri.getPort() : uri.toString();
        Shared.deny("connect", target);
        // A checked exception, as a refused connection gives: the JVM does not check, and callers expect it.
        throw Sneaky.<RuntimeException>sneaky(new ConnectException("the simulation lets nothing connect to " + target));
    }

    /**
     * The socket guard calls this with no URI when it refuses a connection, so that the refusal is
     * recorded by code outside java.base.
     */
    @Override
    public void connectFailed(URI uri, SocketAddress address, IOException e) {
        if (uri == null && e != null && e.getMessage() != null && e.getMessage().startsWith(MARK)) {
            // InetAddress's own form, "name/address", with no name before the slash for an address literal.
            String target = e.getMessage().substring(MARK.length());
            Shared.deny("connect", target.startsWith("/") ? target.substring(1) : target);
        }
    }

    public static boolean isLoopback(String host) {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        return h.equals("localhost") || h.startsWith("127.") || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1");
    }

    private static final class Sneaky {
        @SuppressWarnings("unchecked")
        static <E extends Throwable> E sneaky(Throwable e) throws E {
            throw (E) e;
        }
    }
}
