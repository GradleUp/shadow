package com.github.jengelman.gradle.plugins.shadow.internal

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import com.github.jengelman.gradle.plugins.shadow.util.zipOutputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.time.Instant
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Properties
import java.util.TimeZone
import java.util.zip.ZipInputStream
import kotlin.io.path.readBytes
import org.apache.tools.zip.UnixStat
import org.apache.tools.zip.ZipFile
import org.apache.tools.zip.ZipOutputStream
import org.gradle.api.GradleException
import org.gradle.api.InvalidUserDataException
import org.gradle.api.tasks.bundling.ZipEntryCompression
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ZipEntryValidationTest {

  @Test
  fun parentDirectoryEntriesAreOrderedFromRootToLeaf() {
    assertThat("foo/bar/baz.txt".parentDirectoryEntries()).isEqualTo(listOf("foo/", "foo/bar/"))
    assertThat("file.txt".parentDirectoryEntries()).isEqualTo(emptyList())
  }

  @Test
  fun writeEntryUsesRequestedOrReproducibleTimestampAndAppliesUnixMode(@TempDir tempDir: Path) {
    val requestedTimestamp = 1_700_000_000_000
    val archive = tempDir.resolve("output.jar").toFile()
    ZipOutputStream(archive).use { output ->
      output.writeEntry(
        "preserved",
        lastModified = requestedTimestamp,
        unixMode = UnixMode.file(),
      )
      output.writeEntry("directory/", unixMode = UnixMode.directory(448))
      output.writeEntry(
        "reproducible",
        isPreserveFileTimestamps = false,
        lastModified = requestedTimestamp,
      )
      output.writeEntry("missing-timestamp", lastModified = -1)
    }

    ZipFile(archive).use { zip ->
      val preserved = zip.getEntry("preserved")
      val directory = zip.getEntry("directory/")
      val reproducible = zip.getEntry("reproducible")
      val missingTimestamp = zip.getEntry("missing-timestamp")
      assertThat(preserved.time).isEqualTo(requestedTimestamp)
      assertThat(preserved.unixMode).isEqualTo(UnixStat.FILE_FLAG or UnixStat.DEFAULT_FILE_PERM)
      assertThat(directory.unixMode).isEqualTo(UnixStat.DIR_FLAG or 448)
      assertThat(reproducible.time).isEqualTo(missingTimestamp.time)
    }
  }

  @Test
  fun propertiesInputStreamUsesRequestedCharsetAndComments() {
    val properties = Properties().apply { setProperty("greeting", "你好") }

    val charset = Charsets.UTF_16
    val bytes = properties.inputStream(charset, "header").readBytes()
    val content = String(bytes, charset)

    assertThat(content.startsWith("#header")).isTrue()
    val loaded = Properties().apply { load(bytes.inputStream().reader(charset)) }
    assertThat(loaded.getProperty("greeting")).isEqualTo("你好")
  }

  @Test
  fun validZipEntryNamesDoNotThrow() {
    val validNames =
      listOf(
        "com/example/MyClass.class",
        "META-INF/MANIFEST.MF",
        "assets/icon..png",
        "foo/bar/baz.txt",
        "relative/path/to/resource",
      )

    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
      for (name in validNames) {
        zip.writeEntry(name)
      }
    }

    val names =
      ZipInputStream(output.toByteArray().inputStream()).use { zis ->
        val names = mutableSetOf<String>()
        while (true) {
          val entry = zis.nextEntry ?: break
          names += entry.name
        }
        names
      }

    assertThat(names).isEqualTo(validNames.toSet())
  }

  @Test
  fun maliciousZipEntryNamesWithPathTraversalThrowException() {
    val maliciousNames =
      listOf(
        "../../../../tmp/pwned.txt",
        "foo/../../bar",
        "foo\\..\\..\\bar",
        "..",
        "../file.txt",
        "..\\file.txt",
        "foo/bar/..",
        "foo/bar/../baz",
      )

    for (name in maliciousNames) {
      assertFailure {
          ByteArrayOutputStream().zipOutputStream().use { it.writeEntry(name) }
        }
        .isInstanceOf<GradleException>()
        .hasMessage("Malicious ZIP entry containing path traversal sequence: $name")
    }
  }

  @Test
  fun computeReproducibleTimestampValidatesInputs() {
    assertThat(
        computeReproducibleTimestamp(
          isPreserveFileTimestamps = true,
          reproducibleFileTimestamp = null,
        ),
      )
      .isNull()

    assertFailure {
        computeReproducibleTimestamp(
          isPreserveFileTimestamps = true,
          reproducibleFileTimestamp = 1_248_072_216_000L,
        )
      }
      .isInstanceOf<InvalidUserDataException>()
      .hasMessage(
        "The reproducible file timestamp property cannot be used when the preserve file timestamps property is set to true",
      )

    // -1L is a valid epoch millisecond (1969-12-31T23:59:59.999Z), not an absent sentinel.
    assertFailure {
        computeReproducibleTimestamp(
          isPreserveFileTimestamps = true,
          reproducibleFileTimestamp = -1L,
        )
      }
      .isInstanceOf<InvalidUserDataException>()
      .hasMessage(
        "The reproducible file timestamp property cannot be used when the preserve file timestamps property is set to true",
      )

    // Exact maximum is allowed.
    computeReproducibleTimestamp(
      isPreserveFileTimestamps = false,
      reproducibleFileTimestamp = MAXIMUM_TIME_FOR_ZIP_ENTRIES_UTC,
    )

    val aboveMax = Instant.parse("2100-01-01T00:00:00Z").toEpochMilli()
    assertFailure {
        computeReproducibleTimestamp(
          isPreserveFileTimestamps = false,
          reproducibleFileTimestamp = aboveMax,
        )
      }
      .isInstanceOf<InvalidUserDataException>()
      .hasMessage(
        "The reproducible file timestamp 2100-01-01T00:00:00Z is greater than the maximum supported timestamp 2097-11-01T00:00:00Z.",
      )
  }

  @Test
  fun reproducibleFileTimestampJustAfterDstTransitionIsTimezoneIndependent(@TempDir tempDir: Path) {
    // 2009-03-29T01:30:00Z is 30 minutes after the Europe/Paris DST transition at
    // 2009-03-29T01:00:00Z.
    val timestamp = Instant.ofEpochSecond(1_238_290_200).toEpochMilli()
    val utcZip = tempDir.resolve("utc.zip")
    val parisZip = tempDir.resolve("paris.zip")

    writeSingleEntryZipInTimeZone(utcZip, timestamp, "UTC")
    writeSingleEntryZipInTimeZone(parisZip, timestamp, "Europe/Paris")

    assertThat(utcZip.readBytes()).isEqualTo(parisZip.readBytes())
  }

  @Test
  fun reproducibleFileTimestampBelowZipMinimumIsClampedAndTimezoneIndependent(
    @TempDir tempDir: Path,
  ) {
    for (timestamp in listOf(Instant.parse("1979-06-01T00:00:00Z").toEpochMilli(), -1L)) {
      val utcZip = tempDir.resolve("utc-$timestamp.zip")
      val parisZip = tempDir.resolve("paris-$timestamp.zip")

      writeSingleEntryZipInTimeZone(utcZip, timestamp, "UTC")
      writeSingleEntryZipInTimeZone(parisZip, timestamp, "Europe/Paris")

      assertThat(utcZip.readBytes()).isEqualTo(parisZip.readBytes())
      ZipFile(utcZip.toFile()).use { zip ->
        assertThat(zip.getEntry("file.txt").time)
          .isEqualTo(GregorianCalendar(1980, Calendar.FEBRUARY, 1, 0, 0, 0).timeInMillis)
      }
    }
  }

  private fun writeSingleEntryZipInTimeZone(zipPath: Path, timestamp: Long, timeZoneId: String) {
    val originalTimeZone = TimeZone.getDefault()
    try {
      TimeZone.setDefault(TimeZone.getTimeZone(timeZoneId))
      val fixedTimestamp =
        computeReproducibleTimestamp(
          isPreserveFileTimestamps = false,
          reproducibleFileTimestamp = timestamp,
        )
      zipPath
        .toFile()
        .createZipOutputStream(
          entryCompression = ZipEntryCompression.STORED,
          isZip64 = false,
          encoding = "UTF-8",
          fixedTimestamp = fixedTimestamp,
        )
        .use { zos ->
          zos.writeEntry(
            name = "file.txt",
            isPreserveFileTimestamps = false,
            fixedTimestamp = fixedTimestamp,
            unixMode = UnixMode.file(),
          ) {
            write("contents".toByteArray())
          }
        }
    } finally {
      TimeZone.setDefault(originalTimeZone)
    }
  }
}
