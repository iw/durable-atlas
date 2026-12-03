package io.github.iw.durableatlas.simulator

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

/**
 * The Durable Atlas diagrams of a directory, by workflow type: every `<workflowType>.svg` in it or
 * below it (a few levels, as `durable-atlas run` writes `diagrams/<commit>/`) whose metadata names
 * that workflow type. Coverage and execution overlays carry the same metadata under other names
 * (`<workflowType>.coverage.svg`), and are left out. Where several files draw one type, the file
 * changed last is taken.
 */
class Diagrams(private val files: Map<String, Path>) {
    val types: Set<String> get() = files.keys

    fun list(): List<Pair<String, Path>> = files.entries.sortedBy { it.key }.map { it.key to it.value }

    fun svg(type: String): ByteArray? = files[type]?.let(Files::readAllBytes)

    companion object {
        val NONE = Diagrams(emptyMap())

        private const val DEPTH = 4
        private val TYPE = Regex("""<atlas:diagram\b[^>]*\bworkflowType="([^"]+)"""")

        fun scan(dir: Path): Diagrams {
            require(Files.isDirectory(dir)) { "$dir is not a directory" }
            val found = Files.walk(dir, DEPTH).use { paths ->
                paths.filter { it.isRegularFile() && it.extension == "svg" }.toList()
            }
            val byType = found.mapNotNull { file -> typeOf(file)?.takeIf { file.fileName.toString() == "$it.svg" }?.let { it to file } }
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, paths) -> paths.sortedWith(compareBy({ Files.getLastModifiedTime(it) }, { it.toString() })).last() }
            return Diagrams(byType)
        }

        /** The workflow type in a diagram's metadata, which comes before its drawing. */
        private fun typeOf(file: Path): String? {
            val head = Files.newInputStream(file).use { String(it.readNBytes(8192), Charsets.UTF_8) }
            return TYPE.find(head)?.groupValues?.get(1)
        }
    }
}
