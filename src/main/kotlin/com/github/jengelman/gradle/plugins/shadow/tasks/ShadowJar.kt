package com.github.jengelman.gradle.plugins.shadow.tasks

import com.github.jengelman.gradle.plugins.shadow.ShadowBasePlugin
import com.github.jengelman.gradle.plugins.shadow.ShadowBasePlugin.Companion.R8_CONFIGURATION_NAME
import com.github.jengelman.gradle.plugins.shadow.ShadowBasePlugin.Companion.shadow
import com.github.jengelman.gradle.plugins.shadow.ShadowDsl
import com.github.jengelman.gradle.plugins.shadow.internal.DefaultDependencyFilter
import com.github.jengelman.gradle.plugins.shadow.internal.DefaultInheritManifest
import com.github.jengelman.gradle.plugins.shadow.internal.DefaultMinimizeSpec
import com.github.jengelman.gradle.plugins.shadow.internal.absentProviderCompat
import com.github.jengelman.gradle.plugins.shadow.internal.classPathAttributeKey
import com.github.jengelman.gradle.plugins.shadow.internal.computeReproducibleTimestamp
import com.github.jengelman.gradle.plugins.shadow.internal.createZipOutputStream
import com.github.jengelman.gradle.plugins.shadow.internal.fileCollection
import com.github.jengelman.gradle.plugins.shadow.internal.fileProperty
import com.github.jengelman.gradle.plugins.shadow.internal.findUnusedClasses
import com.github.jengelman.gradle.plugins.shadow.internal.generateSourcesJar
import com.github.jengelman.gradle.plugins.shadow.internal.getApiJars
import com.github.jengelman.gradle.plugins.shadow.internal.gradleError
import com.github.jengelman.gradle.plugins.shadow.internal.javaPluginExtension
import com.github.jengelman.gradle.plugins.shadow.internal.javaToolchainService
import com.github.jengelman.gradle.plugins.shadow.internal.mainClassAttributeKey
import com.github.jengelman.gradle.plugins.shadow.internal.minimizeWithR8
import com.github.jengelman.gradle.plugins.shadow.internal.multiReleaseAttributeKey
import com.github.jengelman.gradle.plugins.shadow.internal.property
import com.github.jengelman.gradle.plugins.shadow.internal.reproducibleFileTimestampCompat
import com.github.jengelman.gradle.plugins.shadow.internal.setProperty
import com.github.jengelman.gradle.plugins.shadow.internal.sourceSets
import com.github.jengelman.gradle.plugins.shadow.internal.useZip
import com.github.jengelman.gradle.plugins.shadow.relocation.CacheableRelocator
import com.github.jengelman.gradle.plugins.shadow.relocation.Relocator
import com.github.jengelman.gradle.plugins.shadow.relocation.SimpleRelocator
import com.github.jengelman.gradle.plugins.shadow.transformers.AppendingTransformer
import com.github.jengelman.gradle.plugins.shadow.transformers.CacheableTransformer
import com.github.jengelman.gradle.plugins.shadow.transformers.GroovyExtensionModuleTransformer
import com.github.jengelman.gradle.plugins.shadow.transformers.KotlinModuleMetadataTransformer
import com.github.jengelman.gradle.plugins.shadow.transformers.ResourceTransformer
import com.github.jengelman.gradle.plugins.shadow.transformers.ResourceTransformer.Companion.create
import com.github.jengelman.gradle.plugins.shadow.transformers.ServiceFileTransformer
import java.io.File
import java.io.IOException
import java.util.GregorianCalendar
import java.util.jar.JarFile
import java.util.zip.ZipException
import javax.inject.Inject
import kotlin.reflect.full.hasAnnotation
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.CopySpec
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.DuplicatesStrategy.EXCLUDE
import org.gradle.api.file.DuplicatesStrategy.FAIL
import org.gradle.api.file.DuplicatesStrategy.INCLUDE
import org.gradle.api.file.DuplicatesStrategy.INHERIT
import org.gradle.api.file.DuplicatesStrategy.WARN
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskContainer
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.bundling.ZipEntryCompression
import org.gradle.api.tasks.options.Option
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.gradle.process.ExecOperations

@ShadowDsl
@CacheableTask
public abstract class ShadowJar : Jar() {
  private val _minimizeSpec = objectFactory.newInstance(DefaultMinimizeSpec::class.java)

  private val shadowDependencies = project.provider {
    // Find shadow configuration here instead of get, as the ShadowJar tasks could be registered
    // without Shadow plugin applied.
    project.configurations.findByName(ShadowBasePlugin.CONFIGURATION_NAME) ?: project.files()
  }

  init {
    group = LifecycleBasePlugin.BUILD_GROUP
    description = "Create a combined JAR of project and runtime dependencies"

    // https://github.com/gradle/gradle/blob/df5bc230c57db70aa3f6909403e5f89d7efde531/platforms/core-configuration/file-operations/src/main/java/org/gradle/api/internal/file/copy/DuplicateHandlingCopyActionDecorator.java#L55-L64
    duplicatesStrategy = EXCLUDE
    manifest = DefaultInheritManifest(project)

    outputs.doNotCacheIf("Has one or more transforms or relocators that are not cacheable") {
      transformers.get().any { !it::class.hasAnnotation<CacheableTransformer>() } ||
        relocators.get().any { !it::class.hasAnnotation<CacheableRelocator>() }
    }
  }

  /**
   * Minimizes the jar by removing unused classes.
   *
   * Defaults to `false`.
   */
  @Deprecated(
    message = "Use `minimize()` instead. This property will be made non-public in Shadow 10.",
    replaceWith = ReplaceWith("minimize()"),
  )
  @get:Input
  @get:Option(
    option = "minimize-jar",
    description = "Minimizes the jar by removing unused classes.",
  )
  public open val minimizeJar: Property<Boolean> = objectFactory.property(false)

  /** Options for [minimize]. */
  @get:Nested public open val minimizeSpec: MinimizeSpec = _minimizeSpec

  @get:Classpath
  public open val toMinimize: ConfigurableFileCollection = objectFactory.fileCollection {
    // Avoid resolving classpath files during task input snapshotting when minimization is disabled.
    _minimizeJar.flatMap {
      if (it) {
        configurations.map { configs -> _minimizeSpec.resolve(configs) - apiJars }
      } else {
        project.provider { emptySet() }
      }
    }
  }

  @get:Classpath
  public open val apiJars: ConfigurableFileCollection = objectFactory.fileCollection {
    // Avoid resolving classpath files during task input snapshotting when minimization is disabled.
    _minimizeJar.flatMap {
      if (it) project.getApiJars() else project.provider { emptySet() }
    }
  }

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public open val sourceSetsClassesDirs: ConfigurableFileCollection = objectFactory.fileCollection {
    // Avoid snapshotting source sets classes dirs during task input snapshotting when minimization
    // is disabled.
    _minimizeJar.map {
      if (it) {
        project.sourceSets.map { sourceSet ->
          sourceSet.output.classesDirs.filter(File::isDirectory)
        }
      } else {
        emptySet()
      }
    }
  }

  @get:Classpath
  public open val r8Classpath: ConfigurableFileCollection = objectFactory.fileCollection {
    _minimizeJar.zip(minimizeSpec.tool) { enabled, tool ->
      if (enabled && tool == MinimizeTool.R8) {
        // Use findByName so custom ShadowJar tasks can be configured even when shadowR8 isn't
        // registered.
        project.configurations.findByName(R8_CONFIGURATION_NAME)?.apply {
          // Resolve dependencies only when needed.
          isCanBeResolved = true
        } ?: project.files()
      } else {
        emptySet()
      }
    }
  }

  /** Java launcher used when running R8. */
  @get:Nested
  @get:Optional
  public open val javaLauncher: Property<JavaLauncher> = objectFactory.property()

  /** [ResourceTransformer]s to be applied in the shadow steps. */
  @get:Nested
  public open val transformers: SetProperty<ResourceTransformer> = objectFactory.setProperty()

  /** [Relocator]s to be applied in the shadow steps. */
  @get:Nested public open val relocators: SetProperty<Relocator> = objectFactory.setProperty()

  /**
   * The configurations to include dependencies from.
   *
   * Defaults to a set that contains `runtimeClasspath` or `runtime` configuration.
   */
  @get:Classpath
  public open val configurations: SetProperty<Configuration> = objectFactory.setProperty()

  @get:Internal // The resolved result is tracked by includedDependencies.
  public open val dependencyFilter: Property<DependencyFilter> =
    objectFactory.property(objectFactory.newInstance(DefaultDependencyFilter::class.java))

  /** Final dependencies to be shadowed. */
  @get:Classpath
  public open val includedDependencies: ConfigurableFileCollection = objectFactory.fileCollection {
    dependencyFilter.zip(configurations) { df, cs -> df.resolve(cs) }
  }

  /**
   * If `true`, generates a companion shadowed sources JAR containing project and dependency
   * sources.
   *
   * In projects applying the `shadow` plugin for Java, this convention defaults to `true` when
   * `java.withSourcesJar()` is enabled, and `false` otherwise. In projects applying the `shadow`
   * plugin for Kotlin Multiplatform, this convention defaults to `true` when sources publishing is
   * enabled on the JVM target, and `false` otherwise.
   */
  @get:Input
  @get:Option(
    option = "generate-sources-jar",
    description =
      "Generates a companion shadowed sources JAR containing project and dependency sources.",
  )
  public open val generateSourcesJar: Property<Boolean> = objectFactory.property(false)

  /**
   * Source JARs resolved from bundled dependencies to be merged into the companion shadowed sources
   * JAR.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  public open val includedSourcesJars: ConfigurableFileCollection = objectFactory.fileCollection {
    // Avoid resolving sources JARs during task input snapshotting when sources JAR generation is
    // disabled.
    generateSourcesJar.flatMap {
      if (it) {
        dependencyFilter.zip(configurations) { df, cs ->
          (df as? DefaultDependencyFilter)?.resolveSourcesJars(cs) ?: project.files()
        }
      } else {
        project.provider { emptySet() }
      }
    }
  }

  /**
   * Source directories from project source sets to be included in the companion shadowed sources
   * JAR.
   *
   * In projects applying the `shadow` plugin for Java or Kotlin Multiplatform, this defaults to the
   * relevant source sets' source directories.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public open val sourceSetsSourceDirs: ConfigurableFileCollection = objectFactory.fileCollection()

  /**
   * The destination location of the companion shadowed sources JAR.
   *
   * Defaults to
   * `<destinationDirectory>/<archiveBaseName>-<archiveClassifier>-sources.<archiveExtension>` when
   * [generateSourcesJar] is enabled, and has no value otherwise.
   */
  @get:Optional
  @get:OutputFile
  public open val archiveSourcesFile: RegularFileProperty = objectFactory.fileProperty {
    generateSourcesJar.flatMap { generate ->
      if (generate) {
        destinationDirectory.file(
          archiveFileName.map { name ->
            val idx = name.lastIndexOf('.')
            if (idx != -1) {
              "${name.substring(0, idx)}-sources${name.substring(idx)}"
            } else {
              "$name-sources"
            }
          },
        )
      } else {
        // Leave it absent so it isn't registered as a task output when sources JAR generation
        // is disabled, keeping `outputs.files` to the shadowed JAR only.
        project.absentProviderCompat()
      }
    }
  }

  /**
   * Enables auto relocation of packages in the dependencies.
   *
   * Defaults to `false`.
   *
   * @see relocationPrefix
   */
  @get:Input
  @get:Option(
    option = "enable-auto-relocation",
    description = "Enables auto relocation of packages in the dependencies.",
  )
  public open val enableAutoRelocation: Property<Boolean> = objectFactory.property(false)

  /**
   * Enables remapping of Kotlin module metadata (`.kotlin_module`) files' contents.
   *
   * If you enable this option, the Kotlin module metadata file contents will be relocated if they
   * are matched by any of the configured [relocators]. Note that the file paths of these metadata
   * files are relocated unconditionally regardless of this option. Someone may want to disable this
   * feature and write their own [ResourceTransformer]s to handle Kotlin module metadata files in a
   * custom way.
   *
   * Defaults to `true`.
   */
  @Deprecated(
    "Use `KotlinModuleMetadataTransformer` explicitly instead. This will be removed in Shadow 10.",
    replaceWith =
      ReplaceWith(
        "transform(KotlinModuleMetadataTransformer::class.java)",
        "com.github.jengelman.gradle.plugins.shadow.transformers.KotlinModuleMetadataTransformer",
      ),
  )
  @get:Input
  @get:Option(
    option = "enable-kotlin-module-remapping",
    description = "Enables remapping of Kotlin module metadata files.",
  )
  public open val enableKotlinModuleRemapping: Property<Boolean> = objectFactory.property(true)

  /**
   * Prefix used for auto relocation of packages in the dependencies.
   *
   * Defaults to `shadow`.
   *
   * @see enableAutoRelocation
   */
  @get:Input
  @get:Option(
    option = "relocation-prefix",
    description = "Prefix used for auto relocation of packages in the dependencies.",
  )
  public open val relocationPrefix: Property<String> =
    objectFactory.property(ShadowBasePlugin.SHADOW)

  /**
   * Main class attribute to add to manifest.
   *
   * This property will be used as a fallback if there is no explicit `Main-Class` attribute set for
   * the [ShadowJar] task or the main [Jar] task.
   *
   * Defaults to `null`.
   */
  @get:Optional
  @get:Input
  @get:Option(option = "main-class", description = "Main class attribute to add to manifest.")
  public open val mainClass: Property<String> = objectFactory.property()

  /**
   * Fails build if the ZIP entries in the shadowed JAR are duplicate.
   *
   * This is related to setting [getDuplicatesStrategy] to [FAIL] but there are some differences:
   * - It only checks the entries in the shadowed jar, not the input files.
   * - It works with setting [getDuplicatesStrategy] to any value.
   * - Usually used with setting [getDuplicatesStrategy] to [INCLUDE] or [WARN].
   * - It provides a stricter check before the JAR is created.
   *
   * Defaults to `false`.
   */
  @get:Input
  @get:Option(
    option = "fail-on-duplicate-entries",
    description = "Fails build if the ZIP entries in the shadowed JAR are duplicate.",
  )
  public open val failOnDuplicateEntries: Property<Boolean> = objectFactory.property(false)

  /**
   * Adds the [java.util.jar.Attributes.Name.MULTI_RELEASE] attribute to the manifest of the shadow
   * JAR if any dependencies contain the attribute.
   *
   * Defaults to `true`.
   */
  @get:Input
  @get:Option(
    option = "add-multi-release-attribute",
    description =
      "Adds the multi-release attribute to the manifest if any dependencies contain it.",
  )
  public open val addMultiReleaseAttribute: Property<Boolean> = objectFactory.property(true)

  @Suppress("DEPRECATION")
  @Internal
  override fun getManifest(): InheritManifest = super.getManifest() as InheritManifest

  @Input // Trigger task executions after includes changed.
  override fun getIncludes(): MutableSet<String> = super.getIncludes()

  @Input // Trigger task executions after excludes changed.
  override fun getExcludes(): MutableSet<String> = super.getExcludes()

  /**
   * Returns the strategy to use when trying to copy more than one file to the same destination.
   *
   * This global strategy can be overridden for individual files by using [filesMatching].
   *
   * The default value is [EXCLUDE]. Different strategies will lead to different results for
   * `foo/bar` files in the JARs to be merged:
   * - [EXCLUDE]: The **first** `foo/bar` file will be included in the final JAR.
   * - [FAIL]: **Fail** the build with a `DuplicateFileCopyingException` if there are duplicate
   *   `foo/bar` files.
   * - [INCLUDE]: **Duplicate** `foo/bar` entries will be included in the final JAR.
   * - [INHERIT]: **Inherit** the strategy from the parent copy specification. If explicitly set to
   *   [INHERIT] on the root task (where no parent specification exists to inherit from),
   *   encountering duplicates will fail the build with an exception like `Entry .* is a duplicate
   *   but no duplicate handling strategy has been set`.
   * - [WARN]: **Warn** about duplicates in the build log; this behaves exactly as [INCLUDE]
   *   otherwise.
   *
   * **NOTE:** The strategy takes precedence over transforming and relocating. Some
   * [ResourceTransformer]s like [ServiceFileTransformer] will not work as expected with setting the
   * strategy to [EXCLUDE] (the default), as the duplicate resource files fed for them are excluded
   * beforehand. Want [ResourceTransformer]s and the strategy to work together? See more details in
   * the
   * [Handling Duplicates Strategy](https://gradleup.com/shadow/configuration/merging/#handling-duplicates-strategy)
   * section.
   *
   * @see [eachFile]
   * @see [filesMatching]
   * @see [filesNotMatching]
   * @see [DuplicatesStrategy]
   * @see [CopySpec.duplicatesStrategy]
   */
  override fun getDuplicatesStrategy(): DuplicatesStrategy = super.getDuplicatesStrategy()

  @get:Inject protected abstract val execOperations: ExecOperations

  @get:Inject protected abstract val archiveOperations: ArchiveOperations

  /** Enable minimization and execute the [action] with the [MinimizeSpec] for minimize. */
  @JvmOverloads
  public open fun minimize(action: Action<in MinimizeSpec> = Action {}) {
    _minimizeJar.set(true)
    action.execute(minimizeSpec)
  }

  /** Extra dependency operations to be applied in the shadow steps. */
  public open fun dependencies(action: Action<DependencyFilter>) {
    action.execute(dependencyFilter.get())
  }

  /**
   * Merge Java services files with [rootPath].
   *
   * *Warning*: In most cases, this should be used with the correct [getDuplicatesStrategy] to
   * ensure duplicate service files are handled properly. See more details in the
   * [Handling Duplicates Strategy](https://gradleup.com/shadow/configuration/merging/#handling-duplicates-strategy)
   * section.
   *
   * @see [getDuplicatesStrategy]
   */
  public open fun mergeServiceFiles(rootPath: String) {
    mergeServiceFiles { it.path = rootPath }
  }

  /**
   * Merge Java services files with [action].
   *
   * *Warning*: In most cases, this should be used with the correct [getDuplicatesStrategy] to
   * ensure duplicate service files are handled properly. See more details in the
   * [Handling Duplicates Strategy](https://gradleup.com/shadow/configuration/merging/#handling-duplicates-strategy)
   * section.
   *
   * @see [getDuplicatesStrategy]
   */
  @JvmOverloads
  public open fun mergeServiceFiles(action: Action<ServiceFileTransformer> = Action {}) {
    transform(ServiceFileTransformer::class.java, action)
  }

  /**
   * Merge Groovy extension modules (`META-INF/**/org.codehaus.groovy.runtime.ExtensionModule`).
   *
   * *Warning*: In most cases, this should be used with the correct [getDuplicatesStrategy] to
   * ensure duplicate extension module files are handled properly. See more details in the
   * [Handling Duplicates Strategy](https://gradleup.com/shadow/configuration/merging/#handling-duplicates-strategy)
   * section.
   *
   * @see [getDuplicatesStrategy]
   */
  @Deprecated(
    message =
      "Use `transform<GroovyExtensionModuleTransformer>()` instead. This will be removed in Shadow 10.",
    replaceWith =
      ReplaceWith(
        "transform<GroovyExtensionModuleTransformer>()",
        "com.github.jengelman.gradle.plugins.shadow.transformers.GroovyExtensionModuleTransformer",
      ),
  )
  public open fun mergeGroovyExtensionModules() {
    transform(GroovyExtensionModuleTransformer::class.java, action = {})
  }

  /**
   * Append contents to a resource in the jar.
   *
   * e.g. `append("resources/application.yml", "\n---\n")` for merging `resources/application.yml`
   * files.
   *
   * *Warning*: In most cases, this should be used with the correct [getDuplicatesStrategy] to
   * ensure duplicate extension module files are handled properly. See more details in the
   * [Handling Duplicates Strategy](https://gradleup.com/shadow/configuration/merging/#handling-duplicates-strategy)
   * section.
   *
   * @param resourcePath The path to the resource in the jar.
   * @param separator The separator to use between the original content and the appended content,
   *   defaults to [AppendingTransformer.DEFAULT_SEPARATOR] (`\n`).
   */
  @Deprecated(
    message = "Use `transform<AppendingTransformer>()` instead. This will be removed in Shadow 10.",
    replaceWith =
      ReplaceWith(
        "transform<AppendingTransformer> { resource.set(resourcePath); separator.set(separator) }",
        "com.github.jengelman.gradle.plugins.shadow.transformers.AppendingTransformer",
      ),
  )
  @JvmOverloads
  public open fun append(
    resourcePath: String,
    separator: String = AppendingTransformer.DEFAULT_SEPARATOR,
  ) {
    transform(AppendingTransformer::class.java) {
      it.resource.set(resourcePath)
      it.separator.set(separator)
    }
  }

  /** Relocate classes and resources matching [pattern] to [destination] using [SimpleRelocator]. */
  @JvmOverloads
  public open fun relocate(
    pattern: String,
    destination: String,
    action: Action<SimpleRelocator> = Action {},
  ) {
    val relocator = SimpleRelocator(pattern, destination)
    relocate(relocator = relocator, action = action)
  }

  @Deprecated(
    message =
      "Construct a Relocator instance and use relocate(Relocator, Action) instead. This will be removed in Shadow 10.",
  )
  @JvmOverloads
  public open fun <R : Relocator> relocate(clazz: Class<R>, action: Action<R> = Action {}) {
    val relocator = clazz.getDeclaredConstructor().newInstance()
    addRelocator(relocator, action)
  }

  /** Relocate classes and resources using a [Relocator]. */
  @JvmOverloads
  public open fun <R : Relocator> relocate(relocator: R, action: Action<R> = Action {}) {
    addRelocator(relocator, action)
  }

  @Suppress("DeprecatedCallableAddReplaceWith")
  @Deprecated(
    message =
      "Construct a Relocator instance and use relocate(Relocator, Action) instead. This will be removed in Shadow 10.",
  )
  @JvmSynthetic
  public inline fun <reified R : Relocator> relocate(action: Action<R> = Action {}) {
    @Suppress("DEPRECATION") relocate(R::class.java, action)
  }

  /**
   * Transform resources using a [ResourceTransformer].
   *
   * *Warning*: Most of the [ResourceTransformer]s should be used with the correct
   * [getDuplicatesStrategy] to ensure duplicate resource files are handled properly. See more
   * details in the
   * [Handling Duplicates Strategy](https://gradleup.com/shadow/configuration/merging/#handling-duplicates-strategy)
   * section.
   *
   * @see [getDuplicatesStrategy]
   */
  @JvmOverloads
  public open fun <T : ResourceTransformer> transform(
    clazz: Class<T>,
    action: Action<T> = Action {},
  ) {
    addTransform(clazz.create(objectFactory), action)
  }

  /**
   * Transform resources using a [ResourceTransformer].
   *
   * *Warning*: Most of the [ResourceTransformer]s should be used with the correct
   * [getDuplicatesStrategy] to ensure duplicate resource files are handled properly. See more
   * details in the
   * [Handling Duplicates Strategy](https://gradleup.com/shadow/configuration/merging/#handling-duplicates-strategy)
   * section.
   *
   * @see [getDuplicatesStrategy]
   */
  @JvmOverloads
  public open fun <T : ResourceTransformer> transform(
    transformer: T,
    action: Action<T> = Action {},
  ) {
    addTransform(transformer, action)
  }

  /**
   * Transform resources using a [ResourceTransformer].
   *
   * *Warning*: Most of the [ResourceTransformer]s should be used with the correct
   * [getDuplicatesStrategy] to ensure duplicate resource files are handled properly. See more
   * details in the
   * [Handling Duplicates Strategy](https://gradleup.com/shadow/configuration/merging/#handling-duplicates-strategy)
   * section.
   *
   * @see [getDuplicatesStrategy]
   */
  @JvmSynthetic
  public inline fun <reified T : ResourceTransformer> transform(action: Action<T> = Action {}) {
    transform(clazz = T::class.java, action = action)
  }

  @TaskAction
  override fun copy() {
    addIncludedDependencies()
    injectManifestAttributes()
    super.copy()
    generateShadowedSourcesJar()
    runR8Minimization()
  }

  @Suppress("InternalGradleApiUsage") // For creating ShadowCopyAction.
  override fun createCopyAction(): org.gradle.api.internal.file.copy.CopyAction {
    val actualTransformers =
      transformers.get().let { set ->
        if (
          @Suppress("DEPRECATION") enableKotlinModuleRemapping.get() &&
            set.none { it is KotlinModuleMetadataTransformer }
        ) {
          set + KotlinModuleMetadataTransformer::class.java.create(objectFactory)
        } else {
          set
        }
      }
    val reproducibleFileTimestamp = reproducibleFileTimestampCompat
    val fixedTimestamp =
      computeReproducibleTimestamp(
        isPreserveFileTimestamps = isPreserveFileTimestamps,
        reproducibleFileTimestamp = reproducibleFileTimestamp,
      )
    val zipFile = archiveFile.get().asFile
    val zipOutStream =
      try {
        zipFile.createZipOutputStream(
          entryCompression =
            if (isR8Enabled) {
              // R8 rewrites the final JAR; disabling compression makes the whole action faster.
              ZipEntryCompression.STORED
            } else {
              entryCompression
            },
          isZip64 = isZip64,
          encoding = metadataCharset,
          fixedTimestamp = fixedTimestamp,
        )
      } catch (e: Exception) {
        throw IOException("Unable to create ZIP output stream for file $zipFile.", e)
      }
    @Suppress("DEPRECATION")
    return ShadowCopyAction(
      zipFile = zipFile,
      zipOutStream = zipOutStream,
      transformers = actualTransformers,
      relocators = relocators.get() + packageRelocators,
      unusedClasses = unusedClasses,
      isPreserveFileTimestamps = isPreserveFileTimestamps,
      reproducibleFileTimestamp = reproducibleFileTimestamp,
      failOnDuplicateEntries = failOnDuplicateEntries.get(),
    )
  }

  private fun <R : Relocator> addRelocator(relocator: R, action: Action<R>) {
    action.execute(relocator)
    relocators.add(relocator)
  }

  private fun <T : ResourceTransformer> addTransform(transformer: T, action: Action<T>) {
    action.execute(transformer)
    transformers.add(transformer)
  }

  private val _minimizeJar
    get() = @Suppress("DEPRECATION") minimizeJar

  private val isR8Enabled: Boolean
    get() = _minimizeJar.get() && minimizeSpec.tool.get() == MinimizeTool.R8

  private val packageRelocators: List<SimpleRelocator>
    get() {
      if (!enableAutoRelocation.get()) return emptyList()
      val prefix = relocationPrefix.get()
      return includedDependencies.flatMap { file ->
        file.useZip {
          entries()
            .toList()
            .filter { it.name.endsWith(".class") && it.name != "module-info.class" }
            .map { it.name.substringBeforeLast('/').replace('/', '.') }
            .toSet()
            .map { SimpleRelocator(it, "$prefix.$it") }
        }
      }
    }

  // We can't cache these classes due to CC serialization.
  private val unusedClasses: Set<String>
    get() {
      return if (
        _minimizeJar.get() && minimizeSpec.tool.get() == MinimizeTool.DEPENDENCY_ANALYZER
      ) {
        findUnusedClasses(
          sourceSetsClassesDirs = sourceSetsClassesDirs,
          classJars = apiJars,
          toMinimize = toMinimize,
          dependencies = includedDependencies,
        )
      } else {
        emptySet()
      }
    }

  private fun addIncludedDependencies() {
    val isAar: File.() -> Boolean = {
      try {
        extension.equals("aar", ignoreCase = true) &&
          useZip { getEntry("AndroidManifest.xml") != null }
      } catch (_: ZipException) {
        // File is not a valid ZIP, so it cannot be an AAR.
        false
      }
    }

    includedDependencies.forEach { file ->
      when {
        !file.exists() -> {
          logger.info("Skipping non-existent dependency: {}", file)
        }
        file.isDirectory -> {
          logger.debug("Including dependency: {}", file)
          from(file)
        }
        file.isAar() -> {
          val message =
            """
            Shadowing AAR file is not supported.
            Please exclude dependency artifact: $file
            or use Android Fused Library plugin instead. See https://developer.android.com/build/publish-library/fused-library.
          """
              .trimIndent()
          gradleError(message)
        }
        else -> {
          logger.debug("Including dependency: {}", file)
          from(archiveOperations.zipTree(file))
        }
      }
    }
  }

  private fun injectManifestAttributes() {
    val mainClassValue = mainClass.orNull
    when {
      manifest.attributes.contains(mainClassAttributeKey) -> {
        logger.info(
          "Skipping adding {} attribute to the manifest as it is already set.",
          mainClassAttributeKey,
        )
      }
      mainClassValue.isNullOrEmpty() -> {
        logger.info(
          "Skipping adding {} attribute to the manifest as it is empty.",
          mainClassAttributeKey,
        )
      }
      else -> {
        manifest.attributes[mainClassAttributeKey] = mainClassValue
        logger.info(
          "Adding {} attribute to the manifest with value '{}'.",
          mainClassAttributeKey,
          mainClassValue,
        )
      }
    }

    val classPathAttr = manifest.attributes[classPathAttributeKey]?.toString().orEmpty()
    val shadowFiles = shadowDependencies.get()
    if (!shadowFiles.isEmpty) {
      val attrs = listOf(classPathAttr) + shadowFiles.map { it.name }
      val classPathValue = attrs.joinToString(" ").trim()
      manifest.attributes[classPathAttributeKey] = classPathValue
      logger.info(
        "Adding {} attribute to the manifest with value '{}'.",
        classPathAttributeKey,
        classPathValue,
      )
    }

    if (!addMultiReleaseAttribute.get()) return
    val includeMultiReleaseAttr = includedDependencies.any {
      try {
        JarFile(it).use { jarFile ->
          // Manifest might be null or the attribute name is invalid, or any other case.
          runCatching { jarFile.manifest.mainAttributes.getValue(multiReleaseAttributeKey) }
            .getOrNull()
        } == "true"
      } catch (_: IOException) {
        // If the jar file is not valid, ignore it.
        false
      }
    }
    if (includeMultiReleaseAttr) {
      manifest.attributes[multiReleaseAttributeKey] = true
      logger.info("Adding {} attribute to the manifest.", multiReleaseAttributeKey)
    }
  }

  private fun runR8Minimization() {
    if (!isR8Enabled) return
    minimizeWithR8(
      inputJar = archiveFile.get().asFile,
      temporaryDir = temporaryDir,
      execOperations = execOperations,
      logger = logger,
      r8Classpath = r8Classpath,
      r8Spec = _minimizeSpec.r8Spec,
      javaLauncher = javaLauncher,
      sourceSetsClassesDirs = sourceSetsClassesDirs,
      keptDependencyFiles = includedDependencies - toMinimize,
      relocators = relocators.get() + packageRelocators,
    )
  }

  private fun generateShadowedSourcesJar() {
    if (!generateSourcesJar.get() || !archiveSourcesFile.isPresent) return
    val reproducibleFileTimestamp = reproducibleFileTimestampCompat
    val fixedTimestamp =
      computeReproducibleTimestamp(
        isPreserveFileTimestamps = isPreserveFileTimestamps,
        reproducibleFileTimestamp = reproducibleFileTimestamp,
      )
    val sourcesJarFile = archiveSourcesFile.get().asFile.apply { parentFile?.mkdirs() }
    generateSourcesJar(
      sourcesJarFile = sourcesJarFile,
      zipOutStream =
        sourcesJarFile.createZipOutputStream(
          entryCompression = entryCompression,
          isZip64 = isZip64,
          encoding = metadataCharset,
          fixedTimestamp = fixedTimestamp,
        ),
      sourceSetsSourceDirs = sourceSetsSourceDirs,
      includedSourcesJars = includedSourcesJars.files,
      classesDirs = sourceSetsClassesDirs.files,
      dependencies = includedDependencies.files,
      relocators = relocators.get() + packageRelocators,
      unusedClasses = unusedClasses,
      isPreserveFileTimestamps = isPreserveFileTimestamps,
      reproducibleFileTimestamp = reproducibleFileTimestamp,
    )
  }

  public companion object {
    public const val SHADOW_JAR_TASK_NAME: String = "shadowJar"

    /**
     * The minimum timestamp that can be stored in a zip entry, as a UTC instant. MS-DOS date/time
     * cannot represent dates before 1980, so smaller values are raised to this minimum.
     *
     * A copy of
     * [org.gradle.api.internal.file.archive.ZipEntryConstants.CONSTANT_TIME_FOR_ZIP_ENTRIES].
     */
    @JvmField
    public val CONSTANT_TIME_FOR_ZIP_ENTRIES: Long =
      GregorianCalendar(1980, 1, 1, 0, 0, 0).timeInMillis

    @get:JvmSynthetic
    public inline val TaskContainer.shadowJar: TaskProvider<ShadowJar>
      get() = named(SHADOW_JAR_TASK_NAME, ShadowJar::class.java)

    internal fun Project.registerShadowJarCommon(
      jarTask: TaskProvider<Jar>,
      action: Action<ShadowJar>,
    ): TaskProvider<ShadowJar> {
      return tasks
        .register(SHADOW_JAR_TASK_NAME, ShadowJar::class.java) { task ->
          task.archiveClassifier.set("all")
          task.exclude(
            "META-INF/INDEX.LIST",
            "META-INF/*.SF",
            "META-INF/*.DSA",
            "META-INF/*.RSA",
            // module-info.class in Multi-Release folders.
            "META-INF/versions/**/module-info.class",
            "module-info.class",
          )

          task.manifest =
            DefaultInheritManifest(
              project,
              @Suppress("EagerGradleConfiguration") // The ctor doesn't support Provider.
              jarTask.get().manifest,
            )

          project.plugins.withId("org.gradle.java") {
            task.javaLauncher.convention(
              project.javaToolchainService.launcherFor(project.javaPluginExtension.toolchain),
            )
          }

          action.execute(task)
        }
        .also { task ->
          // Can't use `named` directly as the task is optional or may not exist when the plugin
          // is applied. Using Spec<String> applies the action to the task if it is added later.
          tasks.named(LifecycleBasePlugin.ASSEMBLE_TASK_NAME::equals).configureEach {
            if (shadow.addShadowJarToAssembleLifecycle.get()) {
              it.dependsOn(task)
            }
          }
        }
    }
  }
}
