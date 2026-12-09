package io.bazel.kotlin.builder.tasks.jvm

import com.google.common.truth.Truth.assertThat
import com.google.devtools.build.lib.view.proto.Deps.Dependency.Kind
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.nio.file.Files
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

@RunWith(JUnit4::class)
class JDepsGeneratorTest {
  private fun kindsByPath(
    explicitJars: List<String>,
    implicitJars: List<String>,
  ): List<Pair<String, Kind>> =
    jdepsOf("//pkg:target", explicitJars, implicitJars)
      .dependencyList
      .map { it.path to it.kind }

  @Test
  fun `jdeps list the used jars sorted by path`() {
    assertThat(
      kindsByPath(
        explicitJars = listOf("c.jar", "a.jar"),
        implicitJars = listOf("b.jar", "c.jar"),
      ),
    ).containsExactly(
      "a.jar" to Kind.EXPLICIT,
      "b.jar" to Kind.IMPLICIT,
      "c.jar" to Kind.EXPLICIT,
    ).inOrder()
  }

  @Test
  fun `an explicit jar lists the used classes sorted by path with the sha-256 of their bytecode`() {
    val jar = Files.createTempDirectory("JDepsGeneratorTest").resolve("a.jar")
    val classes = mapOf("p/B.class" to byteArrayOf(2), "p/A.class" to byteArrayOf(1), "p/Unused.class" to byteArrayOf(3))
    JarOutputStream(Files.newOutputStream(jar)).use { out ->
      classes.forEach { (path, bytes) ->
        out.putNextEntry(JarEntry(path))
        out.write(bytes)
        out.closeEntry()
      }
    }

    val dependency =
      jdepsOf("//pkg:target", listOf(jar.toString()), emptyList(), mapOf(jar.toString() to setOf("p/B.class", "p/A.class")))
        .dependencyList
        .single()

    assertThat(dependency.usedClassesList.map { Triple(it.fullyQualifiedName, it.internalPath, it.hash.toByteArray().toList()) })
      .containsExactly(
        Triple("p.A", "p/A.class", MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1)).toList()),
        Triple("p.B", "p/B.class", MessageDigest.getInstance("SHA-256").digest(byteArrayOf(2)).toList()),
      ).inOrder()
  }

  @Test
  fun `jdeps list no used classes when none are recorded`() {
    assertThat(jdepsOf("//pkg:target", listOf("a.jar"), emptyList()).dependencyList.single().usedClassesCount)
      .isEqualTo(0)
  }

  @Test
  fun `jdeps record the label and success`() {
    val jdeps = jdepsOf("//pkg:target", emptyList(), emptyList())

    assertThat(jdeps.ruleLabel).isEqualTo("//pkg:target")
    assertThat(jdeps.success).isTrue()
    assertThat(jdeps.dependencyList).isEmpty()
  }
}
