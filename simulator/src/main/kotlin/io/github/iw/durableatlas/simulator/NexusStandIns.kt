package io.github.iw.durableatlas.simulator

import io.temporal.common.converter.RawValue
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.function.BiFunction
import javax.tools.FileObject
import javax.tools.ForwardingJavaFileManager
import javax.tools.JavaFileManager
import javax.tools.JavaFileObject
import javax.tools.SimpleJavaFileObject
import javax.tools.StandardLocation
import javax.tools.ToolProvider

/**
 * Handlers for Nexus services that answer from the scenario.
 *
 * The SDK registers a Nexus service only as an object whose class carries `@ServiceImpl` naming an
 * interface with `@Service`, and checks the generic types of each handler against that interface.
 * It has no dynamic handler. So for each service the simulation writes such a pair of classes, with
 * the service's and operations' names and raw values in and out, and compiles them with the JDK's
 * compiler. The caller's own interface is never needed: the service only has to have its name.
 */
object NexusStandIns {
    private val compiled = ConcurrentHashMap<Map<String, Set<String>>, Map<String, Class<*>>>()

    /** One handler object per service, each passing every call of an operation to [dispatch]. */
    fun handlers(services: Map<String, Set<String>>, dispatch: (service: String, operation: String, input: RawValue) -> RawValue): List<Any> {
        val classes = compiled.computeIfAbsent(services.toSortedMap()) { compile(it) }
        return classes.map { (service, type) ->
            type.getConstructor(BiFunction::class.java)
                .newInstance(BiFunction<String, RawValue, RawValue> { operation, input -> dispatch(service, operation, input) })
        }
    }

    private fun compile(services: Map<String, Set<String>>): Map<String, Class<*>> {
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) {
            "Nexus operations are answered by handlers that are compiled when the simulation starts, which needs a JDK, not a JRE"
        }
        val sources = services.keys.mapIndexed { index, service ->
            val name = "NexusStandIn$index"
            name to source(name, service, services.getValue(service).sorted())
        }
        val output = InMemoryOutput(compiler.getStandardFileManager(null, null, Charsets.UTF_8))
        val units = sources.map { (name, text) ->
            object : SimpleJavaFileObject(URI.create("string:///${PACKAGE.replace('.', '/')}/$name.java"), JavaFileObject.Kind.SOURCE) {
                override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence = text
            }
        }
        val messages = java.io.StringWriter()
        val options = listOf("-classpath", System.getProperty("java.class.path"), "-proc:none", "-nowarn")
        check(compiler.getTask(messages, output, null, options, null, units).call()) { "could not compile the Nexus stand-ins:\n$messages" }
        val loader = object : ClassLoader(RawValue::class.java.classLoader) {
            override fun findClass(name: String): Class<*> {
                val bytes = output.classes[name] ?: throw ClassNotFoundException(name)
                return defineClass(name, bytes, 0, bytes.size)
            }
        }
        return services.keys.mapIndexed { index, service -> service to loader.loadClass("$PACKAGE.NexusStandIn$index\$Impl") }.toMap()
    }

    private fun source(name: String, service: String, operations: List<String>): String = buildString {
        val raw = RawValue::class.java.name
        appendLine("package $PACKAGE;")
        appendLine("public final class $name {")
        appendLine("  @io.nexusrpc.Service(name = ${literal(service)})")
        appendLine("  public interface Definition {")
        operations.forEachIndexed { i, operation ->
            appendLine("    @io.nexusrpc.Operation(name = ${literal(operation)}) $raw op$i($raw input);")
        }
        appendLine("  }")
        appendLine("  @io.nexusrpc.handler.ServiceImpl(service = Definition.class)")
        appendLine("  public static final class Impl {")
        appendLine("    private final java.util.function.BiFunction<String, $raw, $raw> dispatch;")
        appendLine("    public Impl(java.util.function.BiFunction<String, $raw, $raw> dispatch) { this.dispatch = dispatch; }")
        operations.forEachIndexed { i, operation ->
            appendLine("    @io.nexusrpc.handler.OperationImpl")
            appendLine("    public io.nexusrpc.handler.OperationHandler<$raw, $raw> op$i() {")
            appendLine("      return io.nexusrpc.handler.OperationHandler.sync((context, details, input) -> dispatch.apply(${literal(operation)}, input));")
            appendLine("    }")
        }
        appendLine("  }")
        appendLine("}")
    }

    private fun literal(text: String): String =
        "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private const val PACKAGE = "io.github.iw.durableatlas.simulator.generated"

    private class InMemoryOutput(delegate: JavaFileManager) : ForwardingJavaFileManager<JavaFileManager>(delegate) {
        val classes = ConcurrentHashMap<String, ByteArray>()

        override fun getJavaFileForOutput(location: JavaFileManager.Location, className: String, kind: JavaFileObject.Kind, sibling: FileObject?): JavaFileObject {
            if (location != StandardLocation.CLASS_OUTPUT) return super.getJavaFileForOutput(location, className, kind, sibling)
            return object : SimpleJavaFileObject(URI.create("mem:///${className.replace('.', '/')}.class"), kind) {
                override fun openOutputStream(): OutputStream = object : ByteArrayOutputStream() {
                    override fun close() {
                        super.close()
                        classes[className] = toByteArray()
                    }
                }
            }
        }
    }
}
