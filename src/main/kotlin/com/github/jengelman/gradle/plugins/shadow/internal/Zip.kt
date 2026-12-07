package com.github.jengelman.gradle.plugins.shadow.internal

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar.Companion.CONSTANT_TIME_FOR_ZIP_ENTRIES
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.zip.ZipFile
import org.apache.tools.zip.UnixStat
import org.apache.tools.zip.Zip64Mode
import org.apache.tools.zip.ZipEntry
import org.apache.tools.zip.ZipOutputStream
import org.gradle.api.InvalidUserDataException
import org.gradle.api.file.FileCopyDetails
import org.gradle.api.tasks.bundling.ZipEntryCompression

@JvmInline
internal value class UnixMode private constructor(internal val value: Int) {
  companion object {
    fun directory(permissions: Int = UnixStat.DEFAULT_DIR_PERM): UnixMode =
      UnixMode(UnixStat.DIR_FLAG or permissions)

    fun file(permissions: Int = UnixStat.DEFAULT_FILE_PERM): UnixMode =
      UnixMode(UnixStat.FILE_FLAG or permissions)
  }
}

/**
 * A [ZipOutputStream] that records written entries (exposing them via [entries]) and, when
 * [fixedTimestamp] is non-null, overrides each entry's timestamp so entries written by
 * [com.github.jengelman.gradle.plugins.shadow.transformers.ResourceTransformer]s also use the
 * configured reproducible timestamp.
 */
internal class TrackingZipOutputStream : ZipOutputStream {
  private val fixedTimestamp: Long?

  constructor(out: OutputStream, fixedTimestamp: Long? = null) : super(out) {
    this.fixedTimestamp = fixedTimestamp
  }

  constructor(file: File, fixedTimestamp: Long? = null) : super(file) {
    this.fixedTimestamp = fixedTimestamp
  }

  private val _entries = mutableListOf<ZipEntry>()
  val entries: List<ZipEntry> = _entries

  override fun putNextEntry(archiveEntry: ZipEntry) {
    if (fixedTimestamp != null) {
      archiveEntry.time = fixedTimestamp
    }
    super.putNextEntry(archiveEntry)
    _entries.add(archiveEntry)
  }
}

// TODO: remove this glue after ShadowCopyAction has been moved into internal.
internal val ZipOutputStream.entries: List<ZipEntry>
  @Suppress("UNCHECKED_CAST")
  get() =
    (this as? TrackingZipOutputStream)?.entries
      ?: this::class.java.getDeclaredField("entries").apply { isAccessible = true }.get(this)
        as List<ZipEntry>

internal inline fun <R> File.useZip(block: ZipFile.() -> R): R = ZipFile(this).use(block)

internal fun File.createZipOutputStream(
  entryCompression: ZipEntryCompression,
  isZip64: Boolean,
  encoding: String?,
  fixedTimestamp: Long? = null,
): TrackingZipOutputStream {
  val destination = this
  val method =
    when (entryCompression) {
      ZipEntryCompression.DEFLATED -> ZipOutputStream.DEFLATED
      ZipEntryCompression.STORED -> ZipOutputStream.STORED
    }
  val stream =
    if (method == ZipOutputStream.STORED) {
      TrackingZipOutputStream(destination, fixedTimestamp)
    } else {
      // Improve performance by avoiding lots of small writes to the file system.
      // STORED entries require a RandomAccessFile so their CRC can be updated after writing.
      TrackingZipOutputStream(destination.outputStream().buffered(), fixedTimestamp)
    }
  return stream.apply {
    setUseZip64(if (isZip64) Zip64Mode.AsNeeded else Zip64Mode.Never)
    setMethod(method)
    encoding?.let(::setEncoding)
  }
}

internal inline fun ZipOutputStream.writeEntry(
  name: String,
  isPreserveFileTimestamps: Boolean = true,
  fixedTimestamp: Long? = null,
  lastModified: Long = -1,
  unixMode: UnixMode? = null,
  write: ZipOutputStream.() -> Unit = {},
) {
  if (name.split('/', '\\').any { it == ".." }) {
    gradleError("Malicious ZIP entry containing path traversal sequence: $name")
  }

  val entry =
    ZipEntry(name).apply {
      time =
        when {
          fixedTimestamp != null -> fixedTimestamp
          isPreserveFileTimestamps && lastModified >= 0L -> lastModified
          else -> CONSTANT_TIME_FOR_ZIP_ENTRIES
        }
      if (unixMode != null) {
        this.unixMode = unixMode.value
      }
    }
  putNextEntry(entry)
  try {
    write()
  } finally {
    closeEntry()
  }
}

/**
 * Writes the missing parent directory entries of all written entries, taking the timestamp and
 * permissions from [visitedDirs] when available.
 */
internal fun ZipOutputStream.writeParentDirectoryEntries(
  isPreserveFileTimestamps: Boolean = false,
  fixedTimestamp: Long? = null,
  visitedDirs: Map<String, FileCopyDetails> = emptyMap(),
) {
  val entries = entries.map { it.name }
  val added = entries.toMutableSet()
  val currentTimeMillis = System.currentTimeMillis()

  entries.forEach { name ->
    name.parentDirectoryEntries().forEach { entryName ->
      if (!added.add(entryName)) return@forEach
      val details = visitedDirs[entryName.removeSuffix("/")]
      val (lastModified, unixMode) =
        if (details == null) {
          currentTimeMillis to UnixMode.directory()
        } else {
          details.lastModified to UnixMode.directory(details.permissions.toUnixNumeric())
        }
      writeEntry(
        name = entryName,
        isPreserveFileTimestamps = isPreserveFileTimestamps,
        fixedTimestamp = fixedTimestamp,
        lastModified = lastModified,
        unixMode = unixMode,
      )
    }
  }
}

internal fun String.parentDirectoryEntries(): List<String> {
  val parents = mutableListOf<String>()
  var parent = substringBeforeLast('/', "")
  while (parent.isNotEmpty()) {
    parents += "$parent/"
    parent = parent.substringBeforeLast('/', "")
  }
  return parents.asReversed()
}

/**
 * The minimum timestamp that can be stored in a zip entry, as a UTC instant.
 *
 * MS-DOS date/time cannot represent dates before 1980, so smaller values are raised to this
 * minimum. This is the UTC-instant form of [CONSTANT_TIME_FOR_ZIP_ENTRIES]: once adjusted to the
 * default time zone for storage it produces the same 1980-02-01 entry date, independent of the
 * build time zone.
 *
 * A copy of
 * [org.gradle.api.internal.file.archive.ZipEntryConstants.MINIMUM_TIME_FOR_ZIP_ENTRIES_UTC].
 */
internal val MINIMUM_TIME_FOR_ZIP_ENTRIES_UTC: Long =
  Instant.parse("1980-02-01T00:00:00Z").toEpochMilli()

/**
 * The maximum timestamp that can be stored in a zip entry, as a UTC instant.
 *
 * Commons-compress can store timestamps only up to 128 * 365 days from the Unix epoch
 * (2097-11-30T00:00:00Z) as MS-DOS date/time, and silently adds an NTFS extra field for anything
 * larger. The NTFS field stores an absolute instant, so the archive bytes would then depend on the
 * build time zone; larger values fail instead. The margin to that limit ensures the timestamp stays
 * storable as MS-DOS date/time once adjusted to the default time zone for storage.
 *
 * A copy of
 * [org.gradle.api.internal.file.archive.ZipEntryConstants.MAXIMUM_TIME_FOR_ZIP_ENTRIES_UTC].
 */
internal val MAXIMUM_TIME_FOR_ZIP_ENTRIES_UTC: Long =
  Instant.parse("2097-11-01T00:00:00Z").toEpochMilli()

/**
 * Computes the fixed timestamp for every zip entry, or `null` to preserve each file's own
 * timestamp.
 *
 * Mirrors [org.gradle.api.internal.file.copy.CopyActionUtil.computeReproducibleTimestamp] and
 * [org.gradle.api.internal.file.archive.ZipCopyAction.normalizeTimezone].
 */
internal fun computeReproducibleTimestamp(
  isPreserveFileTimestamps: Boolean,
  reproducibleFileTimestamp: Long?,
): Long? {
  /**
   * Zip stores entry times as MS-DOS date/time rendered in the default time zone, so shift the
   * timestamp to make the stored fields equal its UTC wall clock, independent of the zone.
   */
  fun normalizeZipTimezone(timestampMillis: Long): Long {
    val utcTime = Instant.ofEpochMilli(timestampMillis)
    return LocalDateTime.ofInstant(utcTime, ZoneOffset.UTC)
      .atZone(ZoneId.systemDefault())
      .toInstant()
      .toEpochMilli()
  }

  return when {
    reproducibleFileTimestamp == null ->
      if (isPreserveFileTimestamps) null else normalizeZipTimezone(MINIMUM_TIME_FOR_ZIP_ENTRIES_UTC)
    isPreserveFileTimestamps ->
      throw InvalidUserDataException(
        "The reproducible file timestamp property cannot be used when the preserve file timestamps property is set to true",
      )
    reproducibleFileTimestamp > MAXIMUM_TIME_FOR_ZIP_ENTRIES_UTC ->
      throw InvalidUserDataException(
        "The reproducible file timestamp ${Instant.ofEpochMilli(reproducibleFileTimestamp)} is greater than the maximum supported timestamp ${Instant.ofEpochMilli(MAXIMUM_TIME_FOR_ZIP_ENTRIES_UTC)}.",
      )
    else -> normalizeZipTimezone(maxOf(reproducibleFileTimestamp, MINIMUM_TIME_FOR_ZIP_ENTRIES_UTC))
  }
}
