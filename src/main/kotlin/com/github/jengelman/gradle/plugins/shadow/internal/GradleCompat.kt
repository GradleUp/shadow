package com.github.jengelman.gradle.plugins.shadow.internal

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import com.gradle.develocity.agent.gradle.DevelocityConfiguration
import java.io.InputStream
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.distribution.DistributionContainer
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileTreeElement
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.plugins.ExtraPropertiesExtension
import org.gradle.api.plugins.JavaApplication
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.util.GradleVersion

@Suppress("NOTHING_TO_INLINE")
internal inline fun gradleError(message: String, cause: Throwable? = null): Nothing =
  throw GradleException(message, cause)

/** Return `runtimeClasspath` or `runtime` configuration. */
internal inline val Project.runtimeConfiguration: Configuration
  get() =
    configurations.findByName(JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME)
      ?: configurations.getByName("runtime")

internal inline val Project.sourceSets: SourceSetContainer
  get() = extensions.getByType(SourceSetContainer::class.java)

internal inline val Project.distributions: DistributionContainer
  get() = extensions.getByType(DistributionContainer::class.java)

internal inline val Project.applicationExtension: JavaApplication
  get() = extensions.getByType(JavaApplication::class.java)

internal inline val Project.javaPluginExtension: JavaPluginExtension
  get() = extensions.getByType(JavaPluginExtension::class.java)

internal inline val Project.javaToolchainService: JavaToolchainService
  get() = extensions.getByType(JavaToolchainService::class.java)

// ExtraPropertiesExtension is IP safe and contains properties from both the
// root `gradle.properties` and the subproject's `gradle.properties`. See
// https://github.com/gradle/gradle/issues/29600#issuecomment-3580868326.
internal fun Project.findOptionalProperty(propertyName: String): String? {
  val extras = checkNotNull(extensions.findByType(ExtraPropertiesExtension::class.java))
  return if (extras.has(propertyName)) extras.get(propertyName)?.toString() else null
}

internal fun Project.addBuildScanCustomValues() {
  val develocity = extensions.findByType(DevelocityConfiguration::class.java) ?: return
  val buildScan = develocity.buildScan
  tasks.withType(ShadowJar::class.java).configureEach { task ->
    buildScan.buildFinished {
      buildScan.value("shadow.${task.path}.executed", "true")
      buildScan.value("shadow.${task.path}.didWork", task.didWork.toString())
    }
  }
}

/** TODO: this could be removed after bumping the min Gradle requirement to 9.9 or above. */
internal fun <T : Any> Project.absentProviderCompat(): Provider<T> =
  if (GradleVersion.current() >= GradleVersion.version("9.9.0")) {
    providers.absent()
  } else {
    provider { null }
  }

/** TODO: this could be removed after bumping the min Gradle requirement to 9.7 or above. */
internal val AbstractArchiveTask.reproducibleFileTimestampCompat: Long?
  get() =
    if (GradleVersion.current() >= GradleVersion.version("9.7.0")) {
      reproducibleFileTimestamp.orNull
    } else {
      null
    }

internal fun FileTreeElement.inputStream(): InputStream =
  try {
    // Open is more performant than getFile, it doesn't extract the zip files.
    open()
  } catch (_: UnsupportedOperationException) {
    file.inputStream()
  }

internal fun FileTreeElement.readBytes(): ByteArray = inputStream().use(InputStream::readBytes)

internal inline fun <reified V : Any> ObjectFactory.property(
  defaultValue: Any? = null,
): Property<V> =
  property(V::class.java).apply {
    defaultValue ?: return@apply
    if (defaultValue is Provider<*>) {
      @Suppress("UNCHECKED_CAST") convention(defaultValue as Provider<V>)
    } else {
      convention(defaultValue as V)
    }
  }

@Suppress("UNCHECKED_CAST")
internal inline fun <reified V : Any> ObjectFactory.listProperty(
  defaultValue: Any? = null,
): ListProperty<V> =
  listProperty(V::class.java).apply {
    defaultValue ?: return@apply
    if (defaultValue is Provider<*>) {
      convention(defaultValue as Provider<Iterable<V>>)
    } else {
      convention(defaultValue as Iterable<V>)
    }
  }

@Suppress("UNCHECKED_CAST")
internal inline fun <reified V : Any> ObjectFactory.setProperty(
  defaultValue: Any? = null,
): SetProperty<V> =
  setProperty(V::class.java).apply {
    defaultValue ?: return@apply
    if (defaultValue is Provider<*>) {
      convention(defaultValue as Provider<Iterable<V>>)
    } else {
      convention(defaultValue as Iterable<V>)
    }
  }

@Suppress("UNCHECKED_CAST")
internal inline fun <reified V : Any> ObjectFactory.mapProperty(
  defaultValue: Any? = null,
): MapProperty<String, V> =
  mapProperty(String::class.java, V::class.java).apply {
    defaultValue ?: return@apply
    if (defaultValue is Provider<*>) {
      convention(defaultValue as Provider<Map<String, V>>)
    } else {
      convention(defaultValue as Map<String, V>)
    }
  }

internal inline fun ObjectFactory.fileCollection(path: () -> Any): ConfigurableFileCollection =
  @Suppress("UnstableApiUsage") fileCollection().convention(path())

@Suppress("UNCHECKED_CAST")
internal inline fun ObjectFactory.fileProperty(path: () -> Any): RegularFileProperty =
  fileProperty().apply {
    when (val value = path()) {
      is Provider<*> -> convention(value as Provider<RegularFile>)
      else -> convention(value as RegularFile)
    }
  }
