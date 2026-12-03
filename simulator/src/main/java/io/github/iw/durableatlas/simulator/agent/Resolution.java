package io.github.iw.durableatlas.simulator.agent;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * Name resolution in a simulation on JDK 18 and later: a resolver that answers the loopback names
 * and refuses every other name, recording it with the thread and the code that asked.
 *
 * <p>The JDK finds resolvers as services of {@code java.net.spi.InetAddressResolverProvider}, an
 * abstract class that Java 17 does not have, and the simulator is built for Java 17. So the provider
 * is a class of three short methods written here as class-file bytes, which hands over to
 * {@link #resolver}; the resolver itself is a {@link Proxy} of the JDK's interface. The class and
 * its service file go into a temporary jar that the agent adds to the system class loader before
 * the first name is looked up.
 */
public final class Resolution {
    static final String PROVIDER = "io/github/iw/durableatlas/simulator/agent/LoopbackOnlyResolverProvider";
    static final String NAME = "durable-atlas-simulation";

    private Resolution() {
    }

    /** Puts the provider where the JDK looks for it. */
    static void install(Instrumentation instrumentation) {
        try {
            Path jar = Files.createTempFile("durable-atlas-resolver", ".jar");
            jar.toFile().deleteOnExit();
            try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
                out.putNextEntry(new JarEntry(PROVIDER + ".class"));
                out.write(providerClass());
                out.closeEntry();
                out.putNextEntry(new JarEntry("META-INF/services/java.net.spi.InetAddressResolverProvider"));
                out.write((PROVIDER.replace('/', '.') + "\n").getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
            instrumentation.appendToSystemClassLoaderSearch(new java.util.jar.JarFile(jar.toFile()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The resolver for a provider's {@code get(Configuration)}: loopback names through the JDK's own
     * resolver, every other name refused. The configuration is read by reflection.
     */
    public static Object resolver(Object configuration) {
        try {
            // Through the public interface where the object has it: the JDK's own class of it is not open to reflection.
            Class<?> jdkType = Class.forName("java.net.spi.InetAddressResolverProvider$Configuration");
            Class<?> configurationType = jdkType.isInstance(configuration) ? jdkType : configuration.getClass();
            Object builtin = configurationType.getMethod("builtinResolver").invoke(configuration);
            String localName = (String) configurationType.getMethod("lookupLocalHostName").invoke(configuration);
            Class<?> type = Class.forName("java.net.spi.InetAddressResolver");
            InvocationHandler handler = (proxy, method, args) -> {
                switch (method.getName()) {
                    case "lookupByName": {
                        String host = (String) args[0];
                        if (host.equals("localhost") || host.equals(localName)) {
                            return call(method, builtin, "localhost", args[1]);
                        }
                        Shared.deny("resolve", host);
                        throw new UnknownHostException(host + ": the simulation resolves no name but localhost");
                    }
                    case "lookupByAddress": {
                        byte[] address = (byte[]) args[0];
                        if (address.length == 4 && address[0] == 127) {
                            return "localhost";
                        }
                        throw new UnknownHostException("the simulation resolves no address");
                    }
                    case "toString":
                        return NAME;
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        throw new UnsupportedOperationException(method.getName());
                }
            };
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("the JDK's resolver configuration could not be read", e);
        }
    }

    private static Object call(Method method, Object target, Object... args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /**
     * The provider class:
     * <pre>
     * public final class LoopbackOnlyResolverProvider extends InetAddressResolverProvider {
     *     public InetAddressResolver get(Configuration c) { return (InetAddressResolver) Resolution.resolver(c); }
     *     public String name() { return "durable-atlas-simulation"; }
     * }
     * </pre>
     * No method branches, so the class needs no stack map frames.
     */
    static byte[] providerClass() {
        ConstantPool pool = new ConstantPool();
        int self = pool.type(PROVIDER);
        int base = pool.type("java/net/spi/InetAddressResolverProvider");
        int baseInit = pool.method("java/net/spi/InetAddressResolverProvider", "<init>", "()V");
        int resolver = pool.method("io/github/iw/durableatlas/simulator/agent/Resolution", "resolver", "(Ljava/lang/Object;)Ljava/lang/Object;");
        int resolverType = pool.type("java/net/spi/InetAddressResolver");
        int name = pool.string(NAME);
        int code = pool.utf8("Code");
        Map<String[], byte[]> methods = new LinkedHashMap<>();
        // aload_0, invokespecial, return
        methods.put(new String[] {"<init>", "()V", "1", "1"}, new byte[] {0x2a, (byte) 0xb7, hi(baseInit), lo(baseInit), (byte) 0xb1});
        // aload_1, invokestatic, checkcast, areturn
        methods.put(new String[] {"get", "(Ljava/net/spi/InetAddressResolverProvider$Configuration;)Ljava/net/spi/InetAddressResolver;", "1", "2"},
            new byte[] {0x2b, (byte) 0xb8, hi(resolver), lo(resolver), (byte) 0xc0, hi(resolverType), lo(resolverType), (byte) 0xb0});
        // ldc_w, areturn
        methods.put(new String[] {"name", "()Ljava/lang/String;", "1", "1"}, new byte[] {0x13, hi(name), lo(name), (byte) 0xb0});
        Map<String[], int[]> names = new LinkedHashMap<>();
        for (String[] m : methods.keySet()) {
            names.put(m, new int[] {pool.utf8(m[0]), pool.utf8(m[1])});
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(0xCAFEBABE);
            out.writeShort(0);
            out.writeShort(61);
            pool.write(out);
            out.writeShort(0x0001 | 0x0010 | 0x0020);  // public final super
            out.writeShort(self);
            out.writeShort(base);
            out.writeShort(0);  // interfaces
            out.writeShort(0);  // fields
            out.writeShort(methods.size());
            for (Map.Entry<String[], byte[]> m : methods.entrySet()) {
                byte[] body = m.getValue();
                out.writeShort(0x0001);  // public
                out.writeShort(names.get(m.getKey())[0]);
                out.writeShort(names.get(m.getKey())[1]);
                out.writeShort(1);  // one attribute: Code
                out.writeShort(code);
                out.writeInt(2 + 2 + 4 + body.length + 2 + 2);
                out.writeShort(Integer.parseInt(m.getKey()[2]));  // max stack
                out.writeShort(Integer.parseInt(m.getKey()[3]));  // max locals
                out.writeInt(body.length);
                out.write(body);
                out.writeShort(0);  // exception table
                out.writeShort(0);  // attributes
            }
            out.writeShort(0);  // class attributes
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    private static byte hi(int index) {
        return (byte) (index >> 8);
    }

    private static byte lo(int index) {
        return (byte) index;
    }

    /** A class file's constant pool, each entry made once. */
    private static final class ConstantPool {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final DataOutputStream out = new DataOutputStream(bytes);
        private final Map<String, Integer> made = new LinkedHashMap<>();
        private int next = 1;

        int utf8(String text) {
            return entry("U" + text, () -> {
                out.writeByte(1);
                out.writeUTF(text);
            });
        }

        int type(String internalName) {
            int name = utf8(internalName);
            return entry("C" + internalName, () -> {
                out.writeByte(7);
                out.writeShort(name);
            });
        }

        int string(String text) {
            int value = utf8(text);
            return entry("S" + text, () -> {
                out.writeByte(8);
                out.writeShort(value);
            });
        }

        int method(String owner, String name, String descriptor) {
            int type = type(owner);
            int n = utf8(name);
            int d = utf8(descriptor);
            int nameAndType = entry("N" + name + descriptor, () -> {
                out.writeByte(12);
                out.writeShort(n);
                out.writeShort(d);
            });
            return entry("M" + owner + "." + name + descriptor, () -> {
                out.writeByte(10);
                out.writeShort(type);
                out.writeShort(nameAndType);
            });
        }

        void write(DataOutputStream to) throws IOException {
            to.writeShort(next);
            to.write(bytes.toByteArray());
        }

        private int entry(String key, Writer writer) {
            Integer known = made.get(key);
            if (known != null) {
                return known;
            }
            try {
                writer.write();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            made.put(key, next);
            return next++;
        }

        private interface Writer {
            void write() throws IOException;
        }
    }
}
