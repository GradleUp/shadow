@file:Suppress(
  "InternalGradleApiUsage",
) // We have to use internal Gradle APIs to implement a CopyAction.

package com.github.jengelman.gradle.plugins.shadow.tasks

import com.github.jengelman.gradle.plugins.shadow.internal.OrderedParallelWriter
import com.github.jengelman.gradle.plugins.shadow.internal.UnixMode
import com.github.jengelman.gradle.plugins.shadow.internal.computeReproducibleTimestamp
import com.github.jengelman.gradle.plugins.shadow.internal.entries
import com.github.jengelman.gradle.plugins.shadow.internal.gradleError
import com.github.jengelman.gradle.plugins.shadow.internal.inputStream
import com.github.jengelman.gradle.plugins.shadow.internal.readBytes
import com.github.jengelman.gradle.plugins.shadow.internal.remapClass
import com.github.jengelman.gradle.plugins.shadow.internal.writeEntry
import com.github.jengelman.gradle.plugins.shadow.internal.writeParentDirectoryEntries
import com.github.jengelman.gradle.plugins.shadow.relocation.Relocator
import com.github.jengelman.gradle.plugins.shadow.relocation.relocatePath
import com.github.jengelman.gradle.plugins.shadow.transformers.ResourceTransformer
import com.github.jengelman.gradle.plugins.shadow.transformers.TransformerContext
import java.io.File
import kotlinx.coroutines.runBlocking
import org.apache.tools.zip.Zip64RequiredException
import org.apache.tools.zip.ZipOutputStream
import org.gradle.api.file.FileCopyDetails
import org.gradle.api.internal.file.CopyActionProcessingStreamAction
import org.gradle.api.internal.file.copy.CopyAction
import org.gradle.api.internal.file.copy.CopyActionProcessingStream
import org.gradle.api.internal.file.copy.FileCopyDetailsInternal
import org.gradle.api.logging.Logging
import org.gradle.api.tasks.WorkResult
import org.gradle.api.tasks.WorkResults

/**
 * Modified from
 * [org.gradle.api.internal.file.archive.ZipCopyAction.java](https://github.com/gradle/gradle/blob/b893c2b085046677cf858fb3d5ce00e68e556c3a/platforms/core-configuration/file-operations/src/main/java/org/gradle/api/internal/file/archive/ZipCopyAction.java).
 */
@Deprecated("This should not be used as a public API. Will be made internal in Shadow 10.")
public open class ShadowCopyAction
internal constructor(
  private val zipFile: File,
  private val zipOutStream: ZipOutputStream,
  private val transformers: Set<ResourceTransformer>,
  private val relocators: Set<Relocator>,
  private val unusedClasses: Set<String>,
  reproducibleFileTimestamp: Long? = null,
  private val isPreserveFileTimestamps: Boolean,
  private val failOnDuplicateEntries: Boolean,
) : CopyAction {
  private val fixedTimestamp: Long? =
    computeReproducibleTimestamp(
      isPreserveFileTimestamps = isPreserveFileTimestamps,
      reproducibleFileTimestamp = reproducibleFileTimestamp,
    )

  @Suppress("unused") // For binary compatibility.
  public constructor(
    zipFile: File,
    zosProvider: (File) -> ZipOutputStream,
    transformers: Set<ResourceTransformer>,
    relocators: Set<Relocator>,
    unusedClasses: Set<String>,
    enableKotlinModuleRemapping: Boolean,
    preserveFileTimestamps: Boolean,
    failOnDuplicateEntries: Boolean,
    encoding: String?,
  ) : this(
    zipFile = zipFile,
    zipOutStream =
      try {
        zosProvider(zipFile)
      } catch (e: Exception) {
        gradleError("Could not create ZIP '$zipFile'.", e)
      },
    transformers = transformers,
    relocators = relocators,
    unusedClasses = unusedClasses,
    isPreserveFileTimestamps = preserveFileTimestamps,
    reproducibleFileTimestamp = null,
    failOnDuplicateEntries = failOnDuplicateEntries,
  )

  private val visitedDirs = mutableMapOf<String, FileCopyDetails>()

  override fun execute(stream: CopyActionProcessingStream): WorkResult {
    try {
      zipOutStream.use { zos ->
        runBlocking {
          val parallelWriter = OrderedParallelWriter(this)
          stream.process(StreamAction(zos, parallelWriter))
          parallelWriter.flush()
        }

        processTransformers(zos)
        zos.writeParentDirectoryEntries(
          isPreserveFileTimestamps = isPreserveFileTimestamps,
          fixedTimestamp = fixedTimestamp,
          visitedDirs = visitedDirs,
        )
        checkDuplicateEntries(zos)
      }
    } catch (e: Exception) {
      if (e is Zip64RequiredException || e.cause is Zip64RequiredException) {
        val message = if (e is Zip64RequiredException) e.message else e.cause?.message
        throw Zip64RequiredException(
          """
            $message

            To build this archive, please enable the zip64 extension. e.g.
            ```kts
            tasks.shadowJar {
              isZip64 = true
            }
            ```
            See: https://docs.gradle.org/current/dsl/org.gradle.api.tasks.bundling.Zip.html#org.gradle.api.tasks.bundling.Zip:zip64 for more details.
          """
            .trimIndent(),
        )
      }
      zipFile.delete()
      throw e
    }
    return WorkResults.didWork(true)
  }

  private fun processTransformers(zos: ZipOutputStream) {
    transformers.forEach { transformer ->
      if (transformer.hasTransformedResource()) {
        transformer.modifyOutputStream(zos, isPreserveFileTimestamps)
      }
    }
  }

  private fun checkDuplicateEntries(zos: ZipOutputStream) {
    val entries = zos.entries.map { it.name }
    val duplicates = entries.groupingBy { it }.eachCount().filter { it.value > 1 }
    if (duplicates.isNotEmpty()) {
      val dupEntries =
        duplicates.entries.joinToString(separator = "\n") { "${it.key} (${it.value} times)" }
      val message = "Duplicate entries found in the shadowed JAR: \n$dupEntries"
      if (failOnDuplicateEntries) {
        gradleError(message)
      } else {
        logger.warn(message)
      }
    }
  }

  private inner class StreamAction(
    private val zipOutStr: ZipOutputStream,
    private val parallelWriter: OrderedParallelWriter,
  ) : CopyActionProcessingStreamAction {
    init {
      logger.info("Relocator count: {}.", relocators.size)
    }

    override fun processFile(details: FileCopyDetailsInternal) {
      if (details.isDirectory) {
        visitedDirs[details.path] = details
      } else {
        visitFile(details)
      }
    }

    private fun visitFile(fileDetails: FileCopyDetails) {
      val path = fileDetails.path
      when {
        path.endsWith(".class") -> {
          if (runForEntry(fileDetails) { isUnused(path) }) return
          if (relocators.isEmpty()) {
            runForEntry(fileDetails) { fileDetails.writeToZip(path) }
          } else {
            val detailDescription = fileDetails.toString()
            var relocatedPath = ""
            var rawBytes = ByteArray(0)
            var lastModified = 0L
            var unixMode = UnixMode.file()
            runForEntry(fileDetails) {
              // Temporarily remove the multi-release prefix.
              val multiReleasePrefix = multiReleaseRegex.find(path)?.value.orEmpty()
              val pathSuffix = path.removePrefix(multiReleasePrefix)
              relocatedPath = multiReleasePrefix + relocators.relocatePath(pathSuffix)
              rawBytes = fileDetails.readBytes()
              lastModified = fileDetails.lastModified
              unixMode = UnixMode.file(fileDetails.permissions.toUnixNumeric())
            }
            parallelWriter.submit(
              compute = {
                runForEntry(detailDescription) {
                  rawBytes.remapClass(relocators = relocators, path = path)
                }
              },
              write = {
                runForEntry(detailDescription) {
                  writeToZip(
                    entryName = relocatedPath,
                    lastModified = lastModified,
                    unixMode = unixMode,
                    bytes = it,
                  )
                }
              },
            )
          }
        }
        else -> {
          val relocated =
            runForEntry(fileDetails) {
              val relocated = relocators.relocatePath(path)
              if (transform(fileDetails, relocated)) return
              relocated
            }
          // Flush instead of using `submitDirect`: `CopyActionProcessingStream` may close the
          // underlying stream once `processFile` returns, so `fileDetails.copyTo` must run now.
          parallelWriter.flush()
          runForEntry(fileDetails) { fileDetails.writeToZip(relocated) }
        }
      }
    }

    private inline fun <T> runForEntry(details: Any, action: () -> T): T =
      try {
        action()
      } catch (e: Exception) {
        gradleError("Could not add $details to ZIP '$zipFile'.", e)
      }

    private fun isUnused(classPath: String): Boolean {
      val className = classPath.substringBeforeLast(".").replace('/', '.')
      return unusedClasses.contains(className).also {
        if (it) {
          logger.info("Dropping unused class: {}", className)
        }
      }
    }

    private fun transform(fileDetails: FileCopyDetails, path: String): Boolean {
      val transformer = transformers.find { it.canTransformResource(fileDetails) } ?: return false
      logger.debug("Transforming resource '{}' using {}.", path, transformer::class.simpleName)
      fileDetails.inputStream().use { inputStream ->
        transformer.transform(
          TransformerContext(path = path, inputStream = inputStream, relocators = relocators),
        )
      }
      return true
    }

    private fun FileCopyDetails.writeToZip(entryName: String) {
      zipOutStr.writeEntry(
        name = entryName,
        isPreserveFileTimestamps = isPreserveFileTimestamps,
        fixedTimestamp = fixedTimestamp,
        lastModified = lastModified,
        unixMode = UnixMode.file(permissions.toUnixNumeric()),
      ) {
        copyTo(this)
      }
    }

    private fun writeToZip(
      entryName: String,
      lastModified: Long,
      unixMode: UnixMode,
      bytes: ByteArray,
    ) {
      zipOutStr.writeEntry(
        name = entryName,
        preserveLastModified = isPreserveFileTimestamps,
        lastModified = lastModified,
        unixMode = unixMode,
      ) {
        write(bytes)
      }
    }
  }

  public companion object {
    private val logger = Logging.getLogger(@Suppress("DEPRECATION") ShadowCopyAction::class.java)
    private val multiReleaseRegex = "^META-INF/versions/\\d+/".toRegex()

    @Deprecated(
      message =
        "Use `ShadowJar.CONSTANT_TIME_FOR_ZIP_ENTRIES` constant instead. This will be removed in Shadow 10.",
      replaceWith = ReplaceWith("ShadowJar.CONSTANT_TIME_FOR_ZIP_ENTRIES"),
    )
    public val CONSTANT_TIME_FOR_ZIP_ENTRIES: Long = ShadowJar.CONSTANT_TIME_FOR_ZIP_ENTRIES
  }
}
