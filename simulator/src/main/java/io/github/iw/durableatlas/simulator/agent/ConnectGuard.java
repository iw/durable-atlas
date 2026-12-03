package io.github.iw.durableatlas.simulator.agent;

import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.security.ProtectionDomain;
import java.util.function.Predicate;

/**
 * JDK 24 and later: a guard at the one place where the JDK's TCP sockets connect,
 * {@code sun.nio.ch.Net.connect(ProtocolFamily, FileDescriptor, InetAddress, int)}, which
 * {@code Socket} (with or without a proxy), {@code SocketChannel} and {@code HttpClient} all reach.
 * A connection to an address that is neither loopback nor the wildcard is refused with a
 * {@code ConnectException} whose message starts with {@link DenyingProxySelector#MARK}; the default
 * proxy selector is told of it first, which records it.
 *
 * <p>The method is rewritten with the JDK's class-file API (final in JDK 24). The simulator is built
 * for Java 17, so the API is called by reflection. The added code uses java.base only, so java.base
 * needs no new module edge.
 */
public final class ConnectGuard implements ClassFileTransformer {
    static final String NET = "sun/nio/ch/Net";
    private static final String CONNECT = "(Ljava/net/ProtocolFamily;Ljava/io/FileDescriptor;Ljava/net/InetAddress;I)I";
    private static final ClassDesc INET = ClassDesc.of("java.net.InetAddress");
    private static final ClassDesc REFUSED = ClassDesc.of("java.net.ConnectException");
    private static final ClassDesc SELECTOR = ClassDesc.of("java.net.ProxySelector");

    /** Why the last rewrite failed, if it did; a transformer cannot throw. */
    static volatile Throwable failure;

    private ConnectGuard() {
    }

    static void install(Instrumentation instrumentation) throws Exception {
        instrumentation.addTransformer(new ConnectGuard(), true);
        instrumentation.retransformClasses(Class.forName("sun.nio.ch.Net"));
        if (failure != null) {
            throw new IllegalStateException("the socket guard could not be installed", failure);
        }
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
        if (!NET.equals(name)) {
            return null;
        }
        try {
            return rewrite(bytes);
        } catch (Throwable e) {
            failure = e;
            return null;
        }
    }

    /** sun.nio.ch.Net with the guard at the start of its connect method. */
    static byte[] rewrite(byte[] bytes) throws ReflectiveOperationException {
        Class<?> classFile = Class.forName("java.lang.classfile.ClassFile");
        Class<?> classModel = Class.forName("java.lang.classfile.ClassModel");
        Class<?> classTransform = Class.forName("java.lang.classfile.ClassTransform");
        Class<?> codeTransform = Class.forName("java.lang.classfile.CodeTransform");
        Class<?> methodModel = Class.forName("java.lang.classfile.MethodModel");
        Method methodName = methodModel.getMethod("methodName");
        Method methodType = methodModel.getMethod("methodTypeSymbol");
        Method equalsString = Class.forName("java.lang.classfile.constantpool.Utf8Entry").getMethod("equalsString", String.class);

        Predicate<Object> isConnect = method -> {
            try {
                return (Boolean) equalsString.invoke(methodName.invoke(method), "connect")
                    && ((MethodTypeDesc) methodType.invoke(method)).descriptorString().equals(CONNECT);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        };
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "atStart":
                    guard(new Code(args[0]));
                    return null;
                case "accept":
                    new Code(args[0]).call("with", new Class<?>[] {Class.forName("java.lang.classfile.ClassFileElement")}, args[1]);
                    return null;
                case "atEnd":
                    return null;
                case "toString":
                    return "the simulation's socket guard";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        };
        Object transform = Proxy.newProxyInstance(codeTransform.getClassLoader(), new Class<?>[] {codeTransform}, handler);
        Object classTransformation = classTransform.getMethod("transformingMethodBodies", Predicate.class, codeTransform)
            .invoke(null, isConnect, transform);
        Object files = classFile.getMethod("of").invoke(null);
        Object model = classFile.getMethod("parse", byte[].class).invoke(files, (Object) bytes);
        return (byte[]) classFile.getMethod("transformClass", classModel, classTransform).invoke(files, model, classTransformation);
    }

    /**
     * <pre>
     * if (!remote.isLoopbackAddress() && !remote.isAnyLocalAddress()) {
     *     ProxySelector.getDefault().connectFailed(null, null, new ConnectException(MARK + remote + ":" + port));
     *     throw new ConnectException(MARK + remote + ":" + port);
     * }
     * </pre>
     */
    private static void guard(Code code) throws ReflectiveOperationException {
        MethodTypeDesc test = MethodTypeDesc.of(ConstantDescs.CD_boolean);
        Object allowed = code.call("newLabel", new Class<?>[0]);
        Class<?> label = Class.forName("java.lang.classfile.Label");
        code.load("aload", 2).invoke("invokevirtual", INET, "isLoopbackAddress", test).call("ifne", new Class<?>[] {label}, allowed);
        code.load("aload", 2).invoke("invokevirtual", INET, "isAnyLocalAddress", test).call("ifne", new Class<?>[] {label}, allowed);
        code.invoke("invokestatic", SELECTOR, "getDefault", MethodTypeDesc.of(SELECTOR));
        code.call("aconst_null", new Class<?>[0]);
        code.call("aconst_null", new Class<?>[0]);
        refusal(code);
        code.invoke("invokevirtual", SELECTOR, "connectFailed", MethodTypeDesc.of(ConstantDescs.CD_void,
            ClassDesc.of("java.net.URI"), ClassDesc.of("java.net.SocketAddress"), ClassDesc.of("java.io.IOException")));
        refusal(code);
        code.call("athrow", new Class<?>[0]);
        code.call("labelBinding", new Class<?>[] {label}, allowed);
    }

    /** Leaves a new ConnectException that names the address and port on the stack. */
    private static void refusal(Code code) throws ReflectiveOperationException {
        MethodTypeDesc concat = MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_String);
        code.call("new_", new Class<?>[] {ClassDesc.class}, REFUSED);
        code.call("dup", new Class<?>[0]);
        code.call("ldc", new Class<?>[] {ConstantDesc.class}, DenyingProxySelector.MARK);
        code.load("aload", 2).invoke("invokestatic", ConstantDescs.CD_String, "valueOf", MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_Object));
        code.invoke("invokevirtual", ConstantDescs.CD_String, "concat", concat);
        code.call("ldc", new Class<?>[] {ConstantDesc.class}, ":");
        code.invoke("invokevirtual", ConstantDescs.CD_String, "concat", concat);
        code.load("iload", 3).invoke("invokestatic", ConstantDescs.CD_String, "valueOf", MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_int));
        code.invoke("invokevirtual", ConstantDescs.CD_String, "concat", concat);
        code.invoke("invokespecial", REFUSED, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String));
    }

    /** A CodeBuilder, reached by reflection. */
    private static final class Code {
        private final Object builder;
        private final Class<?> type;

        Code(Object builder) throws ClassNotFoundException {
            this.builder = builder;
            this.type = Class.forName("java.lang.classfile.CodeBuilder");
        }

        Object call(String name, Class<?>[] parameters, Object... args) throws ReflectiveOperationException {
            try {
                return type.getMethod(name, parameters).invoke(builder, args);
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException) {
                    throw (RuntimeException) e.getCause();
                }
                throw e;
            }
        }

        Code load(String instruction, int slot) throws ReflectiveOperationException {
            call(instruction, new Class<?>[] {int.class}, slot);
            return this;
        }

        Code invoke(String instruction, ClassDesc owner, String name, MethodTypeDesc type) throws ReflectiveOperationException {
            call(instruction, new Class<?>[] {ClassDesc.class, String.class, MethodTypeDesc.class}, owner, name, type);
            return this;
        }
    }
}
