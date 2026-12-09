package io.bazel.kotlin.builder.utils.jars

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The jars one source file uses. [explicitClasses] holds the classes, by their path in the jar
 * (e.g. `com/example/A.class`), the source uses from each explicit jar. The jdeps plugin records
 * them only when class usage tracking is on.
 */
data class SourceDependencies(
  val explicitJars: Set<String>,
  val implicitJars: Set<String>,
  val explicitClasses: Map<String, Set<String>> = emptyMap(),
)

/**
 * The jars each source file of a compilation uses, by the source's path as the compiler reports
 * it. Incremental compilation recompiles some sources only, possibly over several rounds: the jdeps
 * plugin appends a record for each source a round analyzes, without reading the file, and a
 * source's last record replaces its earlier ones.
 *
 * The empty path holds the jars used outside any source file. No source owns them, so a record of
 * the empty path adds to its earlier ones.
 *
 * The plugin appends in place. An interrupted write cuts the last line, and [read] cannot always
 * tell a cut line from a complete one. A consumer that keeps the records across compilations
 * therefore gives the plugin a new file for each compilation, and merges that file into the kept
 * records after the compilation succeeds.
 *
 * The fields of a line are separated by tabs. An append starts with a `jar` line for each jar its
 * sources use: the index of the jar, which counts from 0 in the order of the lines, and the path
 * of the jar. The record of a source is one `src` line: the path of the source, the indexes of
 * the jars it uses explicitly, and the indexes of the jars it needs implicitly, each list
 * separated by commas. The indexes refer to the `jar` lines of the same append, so an append
 * writes the path of a jar once, not once per source that uses it.
 *
 * When class usage tracking is on, an append also has a `cls` line for each class its sources
 * use: the index of the class, which counts from 0 like the jars, the index of its jar, and its
 * path in the jar. The `src` line of a source that uses classes then has a fifth field, the
 * indexes of those classes.
 */
object SourceDependenciesFile {
  private const val JAR = "jar"
  private const val SOURCE = "src"
  private const val CLASS = "cls"

  /**
   * The dependencies of each source, from its last record, and of the empty path, from all its
   * records.
   */
  fun read(path: Path): Map<String, SourceDependencies> {
    if (!Files.isRegularFile(path)) {
      return emptyMap()
    }
    val jars = mutableListOf<String>()
    val classes = mutableListOf<Pair<String, String>>()
    val explicit = linkedMapOf<String, MutableSet<String>>()
    val implicit = linkedMapOf<String, MutableSet<String>>()
    val explicitClasses = linkedMapOf<String, MutableMap<String, MutableSet<String>>>()
    // A jar used in several appends has one String, which the sets of every source share.
    val interned = hashMapOf<String, String>()

    fun jarsOf(
      indexes: String,
      line: String,
    ): MutableSet<String> =
      if (indexes.isEmpty()) {
        linkedSetOf()
      } else {
        indexes.split(',').mapTo(linkedSetOf()) { index ->
          index.toIntOrNull()?.let(jars::getOrNull) ?: error("$path: no jar $index in: $line")
        }
      }
    Files.readAllLines(path, StandardCharsets.UTF_8).forEach { line ->
      val fields = line.split('\t')
      when (fields[0]) {
        JAR -> {
          check(fields.size == 3) {
            "$path: a jar line has 3 fields, not ${fields.size}, in: $line"
          }
          // The jar lines of an append count from 0, so jar 0 starts a new table.
          if (fields[1] == "0") {
            jars.clear()
            classes.clear()
          }
          check(fields[1] == jars.size.toString()) {
            "$path: jar ${jars.size} expected in: $line"
          }
          val jar = fields[2]
          jars.add(interned.getOrPut(jar) { jar })
        }

        CLASS -> {
          check(fields.size == 4) {
            "$path: a class line has 4 fields, not ${fields.size}, in: $line"
          }
          check(fields[1] == classes.size.toString()) {
            "$path: class ${classes.size} expected in: $line"
          }
          val jar =
            fields[2].toIntOrNull()?.let(jars::getOrNull)
              ?: error("$path: no jar ${fields[2]} in: $line")
          classes.add(jar to fields[3])
        }

        SOURCE -> {
          check(fields.size == 4 || fields.size == 5) {
            "$path: a source line has 4 or 5 fields, not ${fields.size}, in: $line"
          }
          val source = fields[1]
          val explicitJars = jarsOf(fields[2], line)
          val implicitJars = jarsOf(fields[3], line)
          val usedClasses = linkedMapOf<String, MutableSet<String>>()
          if (fields.size == 5 && fields[4].isNotEmpty()) {
            fields[4].split(',').forEach { index ->
              val (jar, cls) =
                index.toIntOrNull()?.let(classes::getOrNull)
                  ?: error("$path: no class $index in: $line")
              usedClasses.getOrPut(jar) { linkedSetOf() }.add(cls)
            }
          }
          // The records of the empty path add up.
          if (source.isEmpty() && source in explicit) {
            explicit.getValue(source).addAll(explicitJars)
            implicit.getValue(source).addAll(implicitJars)
            usedClasses.forEach { (jar, used) ->
              explicitClasses.getValue(source).getOrPut(jar) { linkedSetOf() }.addAll(used)
            }
          } else {
            explicit[source] = explicitJars
            implicit[source] = implicitJars
            explicitClasses[source] = usedClasses
          }
        }

        else -> {
          error("$path: unknown line kind in: $line")
        }
      }
    }
    return explicit.keys.associateWith {
      SourceDependencies(explicit.getValue(it), implicit.getValue(it), explicitClasses.getValue(it))
    }
  }

  /**
   * Appends a record for each source, which replaces the source's earlier records. The write is
   * not atomic.
   */
  fun append(
    path: Path,
    dependencies: Map<String, SourceDependencies>,
  ) {
    Files.write(
      path,
      records(dependencies),
      StandardCharsets.UTF_8,
      StandardOpenOption.CREATE,
      StandardOpenOption.APPEND,
    )
  }

  /**
   * The `jar` lines of the jars the sources use, the `cls` lines of the classes they use, then the
   * record of each source.
   */
  private fun records(dependencies: Map<String, SourceDependencies>): List<String> {
    val indexes = linkedMapOf<String, Int>()
    val classIndexes = linkedMapOf<Pair<String, String>, Int>()

    fun indexOf(jar: String): Int = indexes.getOrPut(jar) { indexes.size }

    fun indexesOf(jars: Set<String>): String = jars.joinToString(",") { indexOf(it).toString() }
    val sources =
      dependencies.map { (source, used) ->
        val record = "$SOURCE\t$source\t${indexesOf(
          used.explicitJars,
        )}\t${indexesOf(used.implicitJars)}"
        if (used.explicitClasses.isEmpty()) {
          record
        } else {
          val classes =
            used.explicitClasses.flatMap { (jar, paths) ->
              indexOf(jar)
              paths.map { classIndexes.getOrPut(jar to it) { classIndexes.size } }
            }
          "$record\t${classes.joinToString(",")}"
        }
      }
    return indexes.map { (jar, index) -> "$JAR\t$index\t$jar" } +
      classIndexes.map { (cls, index) ->
        "$CLASS\t$index\t${indexes.getValue(cls.first)}\t${cls.second}"
      } +
      sources
  }
}
