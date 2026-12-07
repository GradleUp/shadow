package com.github.jengelman.gradle.plugins.shadow

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.each
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotEqualTo
import assertk.assertions.prop
import assertk.fail
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar.Companion.CONSTANT_TIME_FOR_ZIP_ENTRIES
import com.github.jengelman.gradle.plugins.shadow.testkit.classLoader
import com.github.jengelman.gradle.plugins.shadow.testkit.containsOnly
import com.github.jengelman.gradle.plugins.shadow.testkit.getBytes
import com.github.jengelman.gradle.plugins.shadow.testkit.getContent
import com.github.jengelman.gradle.plugins.shadow.testkit.isAssignableFrom
import com.github.jengelman.gradle.plugins.shadow.testkit.loadClass
import com.github.jengelman.gradle.plugins.shadow.testkit.requireResourceAsPath
import com.github.jengelman.gradle.plugins.shadow.testkit.runMain
import com.github.jengelman.gradle.plugins.shadow.testkit.testGradleVersion
import com.github.jengelman.gradle.plugins.shadow.testkit.toEntries
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.jar.JarEntry
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds
import org.gradle.util.GradleVersion
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

class RelocationTest : BasePluginTest() {
  @ParameterizedTest
  @ValueSource(strings = ["foo", "new.pkg", "new/path"])
  fun autoRelocation(relocationPrefix: String) {
    val mainClassEntry = writeClass()
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'junit:junit:3.8.2'
      |}
      |$shadowJarTask {
      |  enableAutoRelocation = true
      |  relocationPrefix = '$relocationPrefix'
      |}
      """
        .trimMargin(),
    )
    val entryPrefix = relocationPrefix.replace('.', '/')
    val relocatedEntries = buildSet {
      addAll(
        junitEntries
          .map { "$entryPrefix/$it" }
          .filterNot { it.startsWith("$entryPrefix/META-INF/") },
      )
      var parent = entryPrefix
      while (parent.isNotEmpty()) {
        add("$parent/")
        parent = parent.substringBeforeLast('/', "")
      }
    }
      .toTypedArray()

    val result = runWithSuccess(shadowJarPath, infoArgument)

    assertThat(outputShadowedJar).useAll {
      containsOnly(
        "my/",
        mainClassEntry,
        *relocatedEntries,
        "META-INF/",
        "META-INF/MANIFEST.MF",
      )
      classLoader {
        val pkg = relocationPrefix.replace('/', '.')
        loadClass("my.Main")
        loadClass("$pkg.junit.framework.Test")
      }
    }
    // Make sure the relocator count is aligned with the number of unique packages in junit jar.
    assertThat(result.output).contains("Relocator count: 6.")
  }

  @Test // #58
  fun relocateDependencyFiles() {
    val mainClassEntry = writeClass()
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'junit:junit:3.8.2'
      |}
      |$shadowJarTask {
      |  relocate 'junit.runner', 'a'
      |  relocate 'junit.framework', 'b'
      |}
      """
        .trimMargin(),
    )
    val runnerFilter = { it: String -> it.startsWith("junit/runner/") }
    val frameworkFilter = { it: String -> it.startsWith("junit/framework/") }
    val runnerEntries =
      junitEntries.filter(runnerFilter).map { it.replace("junit/runner/", "a/") }.toTypedArray()
    val frameworkEntries =
      junitEntries
        .filter(frameworkFilter)
        .map { it.replace("junit/framework/", "b/") }
        .toTypedArray()
    val otherJunitEntries =
      junitEntries.filterNot { runnerFilter(it) || frameworkFilter(it) }.toTypedArray()

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      containsOnly(
        "my/",
        mainClassEntry,
        *runnerEntries,
        *frameworkEntries,
        *otherJunitEntries,
        "META-INF/",
        "META-INF/MANIFEST.MF",
      )
      classLoader {
        loadClass("a.BaseTestRunner")
        loadClass("b.Test")
      }
    }
  }

  @Test
  fun relocateDependencyFilesWithFiltering() {
    val mainClassEntry = writeClass()
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'junit:junit:3.8.2'
      |}
      |$shadowJarTask {
      |  relocate('junit.runner', 'a') {
      |    exclude 'junit.runner.BaseTestRunner'
      |  }
      |  relocate('junit.framework', 'b') {
      |    include 'junit.framework.Test*'
      |  }
      |}
      """
        .trimMargin(),
    )
    val runnerFilter = { it: String ->
      it.startsWith("junit/runner/") && it != "junit/runner/BaseTestRunner.class"
    }
    val frameworkFilter = { it: String -> it.startsWith("junit/framework/Test") }
    val runnerEntries =
      junitEntries.filter(runnerFilter).map { it.replace("junit/runner/", "a/") }.toTypedArray()
    val frameworkEntries =
      junitEntries
        .filter(frameworkFilter)
        .map { it.replace("junit/framework/", "b/") }
        .toTypedArray()
    val otherJunitEntries =
      junitEntries.filterNot { runnerFilter(it) || frameworkFilter(it) }.toTypedArray()

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      containsOnly(
        "b/",
        "my/",
        "junit/runner/",
        mainClassEntry,
        *runnerEntries,
        *frameworkEntries,
        *otherJunitEntries,
        "META-INF/",
        "META-INF/MANIFEST.MF",
      )
      classLoader {
        loadClass("junit.runner.BaseTestRunner")
        loadClass("a.StandardTestSuiteLoader")
        loadClass("b.Test")
        loadClass("junit.framework.Assert")
      }
    }
  }

  @Test // #53, #55
  fun remapClassNamesForRelocatedFilesInProjectSource() {
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'junit:junit:3.8.2'
      |}
      |$shadowJarTask {
      |  relocate 'junit.framework', 'shadow.junit'
      |}
      """
        .trimMargin(),
    )
    val relocatedEntries =
      junitEntries.map { it.replace("junit/framework/", "shadow/junit/") }.toTypedArray()

    path("src/main/java/my/MyTest.java")
      .writeText(
        """
        |package my;
        |import junit.framework.Test;
        |import junit.framework.TestResult;
        |public class MyTest implements Test {
        |  public int countTestCases() { return 0; }
        |  public void run(TestResult result) { }
        |}
        """
          .trimMargin(),
      )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      containsOnly(
        "my/",
        "shadow/",
        "my/MyTest.class",
        *relocatedEntries,
        "META-INF/",
        "META-INF/MANIFEST.MF",
      )
      classLoader {
        val myTest = loadClass("my.MyTest")
        val test = loadClass("shadow.junit.Test")
        test.isAssignableFrom(myTest)
      }
    }
  }

  @Test // #93, #114
  fun relocateResourceFiles() {
    val depJar = buildJar("foo.jar") { insert("foo/dep.properties", "c") }
    writeClass(packageName = "foo", className = "Foo")
    path("src/main/resources/foo/foo.properties").writeText("name=foo")

    projectScript.appendText(
      """
      |dependencies {
      |  ${implementationFiles(depJar)}
      |}
      |$shadowJarTask {
      |  relocate 'foo', 'bar'
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      containsOnly(
        "bar/",
        "bar/Foo.class",
        "bar/foo.properties",
        "bar/dep.properties",
        "META-INF/",
        "META-INF/MANIFEST.MF",
      )
      classLoader {
        loadClass("bar.Foo")
      }
    }
  }

  @ParameterizedTest
  @MethodSource("preserveFileTimestampsProvider")
  fun preserveFileTimestampsCorrectly(
    enableAutoRelocation: Boolean,
    preserveFileTimestamps: Boolean,
  ) {
    // Minus 3 sec to avoid the time difference between the file system and the JVM.
    val currentTimeMillis = System.currentTimeMillis() - 3.seconds.inWholeMilliseconds
    val junitEntryTimeRange = junitRawEntries.map { it.time }.let { it.min()..it.max() }
    writeClass(withImports = true)
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'junit:junit:3.8.2'
      |}
      |$shadowJarTask {
      |  enableAutoRelocation = $enableAutoRelocation
      |  preserveFileTimestamps = $preserveFileTimestamps
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    if (enableAutoRelocation) {
      val (relocatedEntries, otherEntries) =
        outputShadowedJar.use {
          it.entries().toList().partition { entry -> entry.name.startsWith("shadow/") }
        }
      assertThat(relocatedEntries).isNotEmpty()
      assertThat(otherEntries).isNotEmpty()
      val (relocatedDirs, relocatedClasses) = relocatedEntries.partition { it.isDirectory }
      assertThat(relocatedDirs).isNotEmpty()
      assertThat(relocatedClasses).isNotEmpty()

      if (preserveFileTimestamps) {
        relocatedClasses.forEach { entry ->
          // Relocated files should preserve the last modified time of the original files.
          if (entry.time !in junitEntryTimeRange) {
            fail("Relocated file ${entry.name} has an invalid last modified time: ${entry.time}")
          }
        }
        (relocatedDirs + otherEntries).forEach { entry ->
          // Relocated directories and other entries are newly created, so they should be in now
          // time.
          if (entry.time < currentTimeMillis) {
            fail(
              "Relocated directory ${entry.name} has an invalid last modified time: ${entry.time}",
            )
          }
        }
      } else {
        (relocatedEntries + otherEntries).forEach { entry ->
          // All entries should be newly modified, that default to CONSTANT_TIME_FOR_ZIP_ENTRIES.
          if (entry.time != CONSTANT_TIME_FOR_ZIP_ENTRIES) {
            fail("Entry ${entry.name} has an invalid last modified time: ${entry.time}")
          }
        }
      }
    } else {
      val (shadowedEntries, otherEntries) =
        outputShadowedJar.use {
          it.entries().toList().partition { entry -> entry.name.startsWith("junit/") }
        }
      assertThat(shadowedEntries).isNotEmpty()
      assertThat(otherEntries).isNotEmpty()

      if (preserveFileTimestamps) {
        shadowedEntries.forEach { entry ->
          // Shadowed entries should preserve the last modified time of the original entries.
          if (entry.time !in junitEntryTimeRange) {
            fail("Shadowed entry ${entry.name} has an invalid last modified time: ${entry.time}")
          }
        }
        otherEntries.forEach { entry ->
          // Other entries are newly created, so they should be in now time.
          if (entry.time < currentTimeMillis) {
            fail("Entry ${entry.name} has an invalid last modified time: ${entry.time}")
          }
        }
      } else {
        (shadowedEntries + otherEntries).forEach { entry ->
          // All entries should be newly modified, defaults to CONSTANT_TIME_FOR_ZIP_ENTRIES.
          if (entry.time != CONSTANT_TIME_FOR_ZIP_ENTRIES) {
            fail("Entry ${entry.name} has an invalid last modified time: ${entry.time}")
          }
        }
      }
    }
  }

  @EnabledIf("isReproducibleFileTimestampSupported")
  @Test
  fun honorReproducibleFileTimestamp() {
    val timestamp = Instant.ofEpochSecond(1_248_072_216).toEpochMilli()
    val expectedTime =
      LocalDateTime.ofInstant(Instant.ofEpochMilli(timestamp), ZoneOffset.UTC)
        .atZone(ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()

    writeClass(withImports = true)
    path("src/main/resources/META-INF/services/my.Service").apply {
      parent.createDirectories()
      writeText("my.Main\n")
    }
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'junit:junit:3.8.2'
      |}
      |$shadowJarTask {
      |  enableAutoRelocation = true
      |  generateSourcesJar = true
      |  mergeServiceFiles()
      |  reproducibleFileTimestamp = $timestamp
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      toEntries().isNotEmpty()
      toEntries().each { it.prop(JarEntry::getTime).isEqualTo(expectedTime) }
    }
    assertThat(outputShadowedSourcesJar).useAll {
      toEntries().isNotEmpty()
      toEntries().each { it.prop(JarEntry::getTime).isEqualTo(expectedTime) }
    }
  }

  @Test // #295, #562, #884
  fun excludeKotlinBuiltinsFromRelocation() {
    val kotlinJar =
      buildJar("kotlin.jar") {
        insert("kotlin/kotlin.kotlin_builtins", "This is a Kotlin builtins file.")
      }
    projectScript.appendText(
      """
      |dependencies {
      |  ${implementationFiles(kotlinJar)}
      |}
      |$shadowJarTask {
      |  relocate('kotlin.', 'foo.kotlin.') {
      |    exclude('kotlin/kotlin.kotlin_builtins')
      |  }
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      containsOnly(
        "kotlin/",
        "kotlin/kotlin.kotlin_builtins",
        "META-INF/",
        "META-INF/MANIFEST.MF",
      )
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun relocateAllPackagesButCertainOne(exclude: Boolean) {
    val relocateConfig =
      if (exclude) {
        """
        |exclude 'junit/**'
        |exclude 'META-INF/**'
        """
          .trimMargin()
      } else {
        ""
      }
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'junit:junit:3.8.2'
      |}
      |$shadowJarTask {
      |  relocate('', 'foo/') {
      |    $relocateConfig
      |  }
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      if (exclude) {
        containsOnly(*junitEntries, "META-INF/", "META-INF/MANIFEST.MF")
      } else {
        containsOnly(
          "foo/",
          "foo/META-INF/MANIFEST.MF",
          *junitEntries.map { "foo/$it" }.toTypedArray(),
        )
      }
    }
  }

  @Test
  fun relocateProjectResourcesOnly() {
    val mainClassEntry = writeClass()
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'junit:junit:3.8.2'
      |}
      |$shadowJarTask {
      |  configurations = []
      |  relocate('', 'foo/')
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      containsOnly(
        "foo/",
        "foo/my/",
        "foo/META-INF/",
        "foo/$mainClassEntry",
        "foo/META-INF/MANIFEST.MF",
      )
    }
  }

  @Test
  fun relocateStringConstantsByDefault() {
    writeClassWithStringRef()
    projectScript.appendText(
      """
      |$shadowJarTask {
      |  relocate('foo', 'shadow.foo')
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      classLoader {
        runMain("my.Main")
          .isEqualTo(
            """
            |shadow.foo.Foo
            |shadow.foo.Bar
            |"""
              .trimMargin(),
          )
      }
    }
  }

  @ParameterizedTest // #232, #606
  @ValueSource(booleans = [false, true])
  fun disableStringConstantsRelocation(skipStringConstants: Boolean) {
    writeClassWithStringRef()
    projectScript.appendText(
      """
      |$shadowJarTask {
      |  relocate('foo', 'shadow.foo') {
      |    skipStringConstants = $skipStringConstants
      |  }
      |}
      """
        .trimMargin(),
    )
    val expected =
      if (skipStringConstants) {
          """
        |foo.Foo
        |foo.Bar
        |"""
        } else {
          """
        |shadow.foo.Foo
        |shadow.foo.Bar
        |"""
        }
        .trimMargin()

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      classLoader {
        runMain("my.Main").isEqualTo(expected)
      }
    }
  }

  @Test // #1403
  fun relocateMultiClassSignatureStringConstants() {
    writeClass {
      """
      |package my;
      |public class Main {
      |  public static void main(String[] args) {
      |    System.out.println("Lorg/package/ClassA;Lorg/package/ClassB;");
      |    System.out.println("(Lorg/package/ClassC;Lorg/package/ClassD;)");
      |    System.out.println("()Lorg/package/ClassE;Lorg/package/ClassF;");
      |  }
      |}
      """
        .trimMargin()
    }
    projectScript.appendText(
      """
      |$shadowJarTask {
      |  relocate('org.package', 'shadow.org.package')
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      classLoader {
        runMain("my.Main")
          .isEqualTo(
            """
            |Lshadow/org/package/ClassA;Lshadow/org/package/ClassB;
            |(Lshadow/org/package/ClassC;Lshadow/org/package/ClassD;)
            |()Lshadow/org/package/ClassE;Lshadow/org/package/ClassF;
            |"""
              .trimMargin(),
          )
      }
    }
  }

  @Test
  fun classBytesUnchangedIfPossible() {
    val mainClassEntry = writeClass()
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'junit:junit:3.8.2'
      |}
      |$shadowJarTask {
      |  enableAutoRelocation = true
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(":jar", shadowJarPath)

    val originalBytes = outputJar.use { it.getBytes(mainClassEntry) }
    val relocatedBytes = outputShadowedJar.use { it.getBytes(mainClassEntry) }
    assertThat(relocatedBytes).isEqualTo(originalBytes)
  }

  @ParameterizedTest // #843
  @ValueSource(booleans = [false, true])
  fun relocateKotlinModuleFiles(enableKotlinModuleRemapping: Boolean) {
    val originalModuleFilePath = "META-INF/kotlin-stdlib.kotlin_module"
    val originalModuleFileBytes = requireResourceAsPath(originalModuleFilePath).readBytes()
    val stdlibJar =
      buildJar("stdlib.jar") { insert(originalModuleFilePath, originalModuleFileBytes) }
    projectScript.appendText(
      """
      |dependencies {
      |  ${implementationFiles(stdlibJar)}
      |}
      |$shadowJarTask {
      |  relocate('kotlin', 'my.kotlin')
      |  enableKotlinModuleRemapping = $enableKotlinModuleRemapping
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    val relocatedModuleFilePath = "META-INF/kotlin-stdlib.shadow.kotlin_module"

    if (enableKotlinModuleRemapping) {
      assertThat(outputShadowedJar).useAll {
        containsOnly(relocatedModuleFilePath, "META-INF/", "META-INF/MANIFEST.MF")
        getBytes(relocatedModuleFilePath).isNotEqualTo(originalModuleFileBytes)
      }
    } else {
      assertThat(outputShadowedJar).useAll {
        containsOnly(originalModuleFilePath, "META-INF/", "META-INF/MANIFEST.MF")
        getBytes(originalModuleFilePath).isEqualTo(originalModuleFileBytes)
      }
      return
    }
  }

  @Test
  fun relocateWithR8() {
    writeClass(packageName = "my", withImports = false) {
      """
      |package my;
      |import foo.Foo;
      |public class Main {
      |  public static void main(String[] args) {
      |    System.out.println(Foo.class);
      |  }
      |}
      """
        .trimMargin()
    }
    val fooJar =
      buildJar("foo.jar") {
        insert("foo/Foo.class", createEmptyClassBytes("foo/Foo"))
      }

    projectScript.appendText(
      """
      |dependencies {
      |  ${implementationFiles(fooJar)}
      |}
      |$shadowJarTask {
      |  minimize {
      |    r8 {
      |      proguardRules.addAll(
      |        "-repackageclasses 'relocated'",
      |      )
      |    }
      |  }
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      containsOnly(
        "my/Main.class",
        "relocated/foo/Foo.class",
        "META-INF/MANIFEST.MF",
      )
      classLoader {
        loadClass("my.Main")
        loadClass("relocated.foo.Foo")
      }
    }
  }

  @Test // #1534
  fun relocateCaseSensitiveAndInsensitiveClassesInJar() {
    val fooJar =
      buildJar("foo.jar") {
        insert("foo/Bar.class", createEmptyClassBytes("foo/Bar"))
        insert("foo/bar.class", createEmptyClassBytes("foo/bar"))
      }
    projectScript.appendText(
      """
      |dependencies {
      |  ${implementationFiles(fooJar)}
      |}
      |$shadowJarTask {
      |  relocate 'foo', 'shadow.foo'
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedJar).useAll {
      containsOnly(
        "shadow/",
        "shadow/foo/",
        "shadow/foo/Bar.class",
        "shadow/foo/bar.class",
        "META-INF/",
        "META-INF/MANIFEST.MF",
      )

      val upperBytes = getBytes("shadow/foo/Bar.class")
      val lowerBytes = getBytes("shadow/foo/bar.class")
      assertThat(upperBytes).isNotEqualTo(lowerBytes)

      classLoader {
        loadClass("shadow.foo.Bar")
        loadClass("shadow.foo.bar")
      }
    }
  }

  private fun writeClassWithStringRef() {
    writeClass {
      """
      |package my;
      |public class Main {
      |  public static void main(String[] args) {
      |    String s1;
      |    switch (1) {
      |      default:
      |        s1 = "foo.Foo"; // Test case for string constants used in switch statements.
      |        break;
      |    }
      |    System.out.println(s1);
      |    System.out.println("foo.Bar");
      |  }
      |}
      """
        .trimMargin()
    }
  }

  @Test
  fun generateShadowedSourcesJarWithRelocation() {
    path("src/main/java/my/Main.java")
      .writeText(
        """
        |package my;
        |import g.G;
        |public class Main {
        |  G g;
        |}
        """
          .trimMargin(),
      )
    projectScript.appendText(
      """
      |dependencies {
      |  implementation 'my:g:1.0'
      |}
      |$shadowJarTask {
      |  generateSourcesJar = true
      |  relocate('g', 'shadow.g')
      |}
      """
        .trimMargin(),
    )

    runWithSuccess(shadowJarPath)

    assertThat(outputShadowedSourcesJar).useAll {
      containsOnly(
        "my/",
        "my/Main.java",
        "shadow/",
        "shadow/g/",
        "shadow/g/G.java",
        "META-INF/",
        "META-INF/MANIFEST.MF",
      )
      getContent("my/Main.java")
        .isEqualTo(
          """
          |package my;
          |import shadow.g.G;
          |public class Main {
          |  G g;
          |}
          """
            .trimMargin(),
        )
      getContent("shadow/g/G.java")
        .isEqualTo(
          """
          |package shadow.g;
          |public class G {}
          """
            .trimMargin(),
        )
    }
  }

  private companion object {
    @JvmStatic
    fun preserveFileTimestampsProvider() =
      listOf(
        Arguments.of(false, false),
        Arguments.of(true, false),
        Arguments.of(false, true),
        Arguments.of(true, true),
      )

    // TODO: this could be removed after bumping the min Gradle requirement to 9.7 or above.
    @JvmStatic
    fun isReproducibleFileTimestampSupported(): Boolean =
      testGradleVersion >= GradleVersion.version("9.7.0")
  }
}
