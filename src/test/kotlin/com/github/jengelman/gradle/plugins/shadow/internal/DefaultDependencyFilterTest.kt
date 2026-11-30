package com.github.jengelman.gradle.plugins.shadow.internal

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsOnly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import com.github.jengelman.gradle.plugins.shadow.util.noOpDelegate
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createParentDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.writeText
import org.gradle.api.artifacts.ResolvedDependency
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class DefaultDependencyFilterTest {
  private val filter = project.objects.newInstance(DefaultDependencyFilter::class.java)

  @ParameterizedTest
  @MethodSource("dependencyNotationProvider")
  fun matchesDependencyNotation(
    notation: Any,
    group: String,
    name: String,
    version: String,
    expected: Boolean,
  ) {
    val spec = filter.dependency(notation)
    val dep = TestResolvedDependency(group, name, version)

    assertThat(spec.isSatisfiedBy(dep)).isEqualTo(expected)
  }

  @ParameterizedTest
  @MethodSource("projectNotationProvider")
  fun matchesProjectNotation(notation: Any) {
    val spec = filter.project(notation)
    val dep =
      TestResolvedDependency(
        group = projectDependency.group.orEmpty(),
        name = projectDependency.name,
        version = projectDependency.version ?: "unspecified",
      )

    assertThat(spec.isSatisfiedBy(dep)).isTrue()
  }

  @Test
  fun rejectsUnsupportedProjectNotation() {
    assertFailure { filter.project(42) }
      .isInstanceOf<IllegalArgumentException>()
      .messageContains("Unsupported notation type: class java.lang.Integer")
  }

  @Test
  fun resolveSourcesJarsRespectsFilterAndTransitiveDependencies(@TempDir tempDir: Path) {
    fun publishModule(
      artifact: String,
      dependenciesXml: String = "",
    ) {
      val dir = tempDir.resolve("my/$artifact/1.0")
      dir.resolve("$artifact-1.0.pom").apply {
        createParentDirectories()
        writeText(
          """
          |<project xmlns="http://maven.apache.org/POM/4.0.0">
          |  <modelVersion>4.0.0</modelVersion>
          |  <groupId>my</groupId>
          |  <artifactId>$artifact</artifactId>
          |  <version>1.0</version>
          |  <dependencies>$dependenciesXml</dependencies>
          |</project>
          """
            .trimMargin(),
        )
      }
      for (suffix in listOf("", "-sources")) {
        ZipOutputStream(dir.resolve("$artifact-1.0$suffix.jar").outputStream()).use { zos ->
          zos.putNextEntry(ZipEntry("$artifact$suffix.txt"))
          zos.write(artifact.toByteArray())
          zos.closeEntry()
        }
      }
    }

    val depShared =
      """
      |<dependency>
      |  <groupId>my</groupId>
      |  <artifactId>shared</artifactId>
      |  <version>1.0</version>
      |</dependency>
      """
        .trimMargin()
    publishModule("shared")
    publishModule("a", depShared)
    publishModule("b", depShared)

    val testProject = ProjectBuilder.builder().build()
    testProject.plugins.apply("java")
    testProject.repositories.maven { it.url = tempDir.toUri() }
    val config = testProject.configurations.getByName("runtimeClasspath")
    testProject.dependencies.add("implementation", "my:a:1.0")
    testProject.dependencies.add("implementation", "my:b:1.0")

    val defaultFilter = testProject.objects.newInstance(DefaultDependencyFilter::class.java)
    assertThat(defaultFilter.resolveSourcesJars(listOf(config)).files.map { it.name })
      .containsOnly("a-1.0-sources.jar", "b-1.0-sources.jar", "shared-1.0-sources.jar")

    val excludingFilter =
      testProject.objects.newInstance(DefaultDependencyFilter::class.java).apply {
        exclude(dependency("my:b:1.0"))
      }
    assertThat(excludingFilter.resolveSourcesJars(listOf(config)).files.map { it.name })
      .containsOnly("a-1.0-sources.jar", "shared-1.0-sources.jar")
  }

  private companion object {
    val project = ProjectBuilder.builder().build()
    val subproject = ProjectBuilder.builder().withName("subproject").withParent(project).build()
    val projectDependency = project.dependencies.project(mapOf("path" to subproject.path))

    val stringNotations =
      listOf(
        Arguments.of("foo:bar", "foo", "bar", "1.0", true),
        Arguments.of("f.*:bar", "foo", "bar", "1.0", true),
        Arguments.of("foo:bar:.*", "foo", "bar", "1.0", true),
        Arguments.of("f.*:bar:.*", "foo", "bar", "1.0", true),
        Arguments.of("f.*:bar.*:.*", "foo", "bar", "1.0", true),
        Arguments.of(".*:bar:.*", "foo", "bar", "1.0", true),
        Arguments.of("foo:bar:2.1.0", "foo", "bar", "2.1.0", true),
        Arguments.of("foo:bar:2.1.0", "foo", "baz", "2.1.0", false),
        Arguments.of("foo:bar:2.1.0", "bar", "bar", "2.1.0", false),
        Arguments.of("foo:bar:1.0.0+1", "foo", "bar", "1.0.0+1", true),
        Arguments.of("foo:bar:1.0.0+1", "foo", "bar", "1.0.0+2", false),
        Arguments.of("foo:bar:1\\.0\\..*", "foo", "bar", "1.0.5", true),
        Arguments.of("foo:bar:1\\.0\\..*", "foo", "bar", "2.0.0", false),
        Arguments.of("foo:bar:1.0", "baz", "bar", "1.0", false),
        Arguments.of("foo:bar:1.0", "foo", "bar", "2.0", false),
        Arguments.of("f.*:bar", "zoo", "bar", "1.0", false),
      )

    val providerNotations =
      listOf(Arguments.of(project.provider { "foo:bar:1.0" }, "foo", "bar", "1.0", true))

    val mapNotations =
      listOf(
        Arguments.of(
          mapOf("group" to "foo", "name" to "bar", "version" to "1.0"),
          "foo",
          "bar",
          "1.0",
          true,
        ),
        Arguments.of(mapOf("name" to "bar"), "any.group", "bar", "1.0", true),
      )

    @JvmStatic fun dependencyNotationProvider() = stringNotations + providerNotations + mapNotations

    @JvmStatic
    fun projectNotationProvider() =
      listOf(
        Arguments.of(subproject.path),
        Arguments.of(project.provider { subproject.path }),
        Arguments.of(mapOf("path" to subproject.path)),
        Arguments.of(projectDependency),
      )
  }
}

private class TestResolvedDependency(
  private val group: String,
  private val name: String,
  private val version: String,
) : ResolvedDependency by noOpDelegate() {
  override fun getName(): String = "$group:$name:$version"

  override fun getModuleGroup(): String = group

  override fun getModuleName(): String = name

  override fun getModuleVersion(): String = version

  override fun getConfiguration(): String = "default"
}
