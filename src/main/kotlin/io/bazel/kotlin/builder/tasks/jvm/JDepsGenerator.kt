/*
 * Copyright 2018 The Bazel Authors. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.bazel.kotlin.builder.tasks.jvm

import com.google.devtools.build.lib.view.proto.Deps
import com.google.protobuf.ByteString
import io.bazel.kotlin.builder.toolchain.CompilationStatusException
import io.bazel.kotlin.builder.toolchain.CompilationTaskContext
import io.bazel.kotlin.builder.utils.jars.JarOwner
import io.bazel.kotlin.builder.utils.jars.SourceDependencies
import io.bazel.kotlin.model.JvmCompilationTask
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.jar.JarFile

object JDepsGenerator {
  internal fun writeJdeps(
    path: String,
    jdepsContent: Deps.Dependencies,
  ) {
    Paths.get(path).also {
      Files.deleteIfExists(it)
      FileOutputStream(Files.createFile(it).toFile()).use(jdepsContent::writeTo)
    }
  }

  internal fun emptyJdeps(label: String): Deps.Dependencies =
    Deps.Dependencies.newBuilder().let {
      it.ruleLabel = label
      it.build()
    }

  /**
   * The file the jdeps plugin records the dependencies of each source in, see
   * [io.bazel.kotlin.builder.utils.jars.SourceDependenciesFile]. The plugin appends to it, so the
   * file is deleted: the compilation analyzes every source.
   */
  internal fun newSourceDependencies(task: JvmCompilationTask): Path =
    Paths.get(task.directories.temp, "source_dependencies").also(Files::deleteIfExists)

  /**
   * Writes the jdeps of [task] from the dependencies of each of its sources, which the jdeps plugin
   * records, and checks them against the strict deps level.
   *
   * @throws CompilationStatusException on strict deps violations at the `error` level.
   */
  internal fun writeJdeps(
    context: CompilationTaskContext,
    task: JvmCompilationTask,
    sourceDependencies: Collection<SourceDependencies>,
  ) {
    val explicitJars = sourceDependencies.flatMapTo(LinkedHashSet()) { it.explicitJars }
    val usedClasses =
      if (task.info.trackClassUsage == "on") {
        sourceDependencies.fold(mutableMapOf<String, MutableSet<String>>()) { byJar, source ->
          source.explicitClasses.forEach { (jar, classes) ->
            byJar.getOrPut(jar) { sortedSetOf() }.addAll(classes)
          }
          byJar
        }
      } else {
        emptyMap()
      }
    writeJdeps(
      task.outputs.jdeps,
      jdepsOf(
        task.info.label,
        explicitJars,
        sourceDependencies.flatMapTo(LinkedHashSet()) { it.implicitJars },
        usedClasses,
      ),
    )
    when (task.info.strictKotlinDeps) {
      "warn" -> {
        checkStrictDeps(context, task, explicitJars)
      }

      "error" -> {
        if (checkStrictDeps(context, task, explicitJars)) {
          throw CompilationStatusException("Strict Deps Violations - please fix", 1)
        }
      }
    }
  }

  /**
   * Prints strict deps warnings and returns true if violations were found.
   */
  private fun checkStrictDeps(
    context: CompilationTaskContext,
    task: JvmCompilationTask,
    explicitJars: Set<String>,
  ): Boolean {
    val targetLabel = task.info.label
    val missingStrictDeps =
      explicitJars
        .filter { !task.inputs.directDependenciesList.contains(it) }
        .map { JarOwner.readJarOwnerFromManifest(Paths.get(it)) }

    if (missingStrictDeps.isNotEmpty()) {
      val missingStrictLabels = missingStrictDeps.mapNotNull { it.label }

      val open = "\u001b[35m\u001b[1m"
      val close = "\u001b[0m"

      var command =
        """
        $open ** Please add the following dependencies:$close
        ${
          missingStrictDeps.map { it.label ?: it.jar }.joinToString(" ")
        } to $targetLabel
        """

      if (missingStrictLabels.isNotEmpty()) {
        command += """$open ** You can use the following buildozer command:$close
        buildozer 'add deps ${
          missingStrictLabels.joinToString(" ")
        }' $targetLabel
        """
      }

      context.printCompilerOutput(command.trimIndent().lines())
      return true
    }
    return false
  }
}

/**
 * The jdeps of a compilation: the jars the sources use explicitly, and the ones they need only
 * implicitly, e.g. for a supertype. Direct dependencies no source uses are left out, to keep the
 * jdeps small. An explicit jar lists the [usedClasses] the sources use from it, each with the
 * SHA-256 of its bytecode, for per-class compilation avoidance. The builder writes
 * them from the dependencies of each source, see
 * [io.bazel.kotlin.builder.utils.jars.SourceDependenciesFile], so that a compilation of some of
 * the sources writes the bytes a compilation of all of them writes.
 */
fun jdepsOf(
  label: String,
  explicitJars: Collection<String>,
  implicitJars: Collection<String>,
  usedClasses: Map<String, Set<String>> = emptyMap(),
): Deps.Dependencies {
  val explicit = explicitJars.toSet()

  fun dependency(
    kind: Deps.Dependency.Kind,
    jar: String,
  ) = Deps.Dependency
    .newBuilder()
    .setKind(kind)
    .setPath(jar)
    .build()
  val dependencies =
    explicit.map { jar ->
      dependency(Deps.Dependency.Kind.EXPLICIT, jar).let { dependency ->
        val classes = usedClasses[jar]
        if (classes.isNullOrEmpty()) {
          dependency
        } else {
          dependency
            .toBuilder()
            .addAllUsedClasses(
              usedClassesOf(jar, classes),
            ).build()
        }
      }
    } +
      implicitJars.distinct().filterNot(explicit::contains).map {
        dependency(Deps.Dependency.Kind.IMPLICIT, it)
      }
  return Deps.Dependencies
    .newBuilder()
    .setSuccess(true)
    .setRuleLabel(label)
    .addAllDependency(dependencies.sortedBy { it.path })
    .build()
}

/**
 * The classes at [internalPaths] in [jar], sorted by path, each with the SHA-256 of its bytecode.
 * Opens the jar once for all of them.
 */
private fun usedClassesOf(
  jar: String,
  internalPaths: Set<String>,
): List<Deps.UsedClass> =
  JarFile(jar).use { jarFile ->
    internalPaths.sorted().mapNotNull { internalPath ->
      val entry = jarFile.getJarEntry(internalPath) ?: return@mapNotNull null
      val hash =
        MessageDigest.getInstance("SHA-256").digest(
          jarFile.getInputStream(entry).use {
            it.readAllBytes()
          },
        )
      Deps.UsedClass
        .newBuilder()
        .setFullyQualifiedName(internalPath.removeSuffix(".class").replace('/', '.'))
        .setInternalPath(internalPath)
        .setHash(ByteString.copyFrom(hash))
        .build()
    }
  }
