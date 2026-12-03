package io.github.iw.durableatlas.simulator

import java.io.File
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path

/**
 * Finds the workflow implementations of the user's own code: the concrete classes in the
 * directories of the classpath (a module's compiled classes, not its libraries) that implement a
 * workflow interface. Classes are loaded without being initialised, so nothing of them runs.
 */
object WorkflowDiscovery {
    fun scan(loader: ClassLoader, classpath: String = System.getProperty("java.class.path")): List<String> =
        classpath.split(File.pathSeparator)
            .map(::File)
            .filter { it.isDirectory }
            .flatMap { root -> classNames(root.toPath()) }
            .filter { name ->
                val type = runCatching { Class.forName(name, false, loader) }.getOrNull() ?: return@filter false
                !type.isInterface && !Modifier.isAbstract(type.modifiers) &&
                    runCatching { WorkflowImplementation.of(type).isNotEmpty() }.getOrDefault(false)
            }
            .distinct()
            .sorted()

    private fun classNames(root: Path): List<String> = Files.walk(root).use { paths ->
        paths.filter { it.toString().endsWith(".class") && !it.fileName.toString().startsWith("module-info") }
            .map { root.relativize(it).toString().removeSuffix(".class").replace(File.separatorChar, '.') }
            .toList()
    }
}
