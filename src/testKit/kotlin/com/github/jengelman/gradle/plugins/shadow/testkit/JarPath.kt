package com.github.jengelman.gradle.plugins.shadow.testkit

import assertk.Assert
import assertk.all
import assertk.assertions.containsAtLeast
import assertk.assertions.containsExactly
import assertk.assertions.containsNone
import assertk.assertions.containsOnly
import assertk.assertions.isTrue
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PrintStream
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.zip.ZipFile

@Suppress("JavaDefaultMethodsNotOverriddenByDelegation")
class JarPath(val path: Path) : JarFile(path.toFile()), Path by path {

  val mainAttrSize: Int
    get() = manifest.mainAttributes.size

  fun getMainAttr(name: String): String? {
    return manifest.mainAttributes.getValue(name)
  }

  override fun toString(): String = path.toString()
}

fun ZipFile.getBytes(entryName: String): ByteArray {
  return getStream(entryName).use { it.readBytes() }
}

fun ZipFile.getContent(entryName: String): String {
  return getStream(entryName).bufferedReader().use { it.readText() }
}

fun ZipFile.getStream(entryName: String): InputStream {
  val entry =
    checkNotNull(getEntry(entryName)) {
      "Entry $entryName not found in all entries: ${entries().toList()}"
    }
  return getInputStream(entry)
}

fun Assert<JarPath>.getBytes(entryName: String) = transform { it.getBytes(entryName) }

fun Assert<JarPath>.getContent(entryName: String) = transform { it.getContent(entryName) }

fun Assert<JarPath>.getMainAttr(name: String) = transform { it.getMainAttr(name) }

/**
 * Ensures the JAR contains at least the specified entries. Commonly used with [containsNone] to
 * verify additional constraints.
 */
fun Assert<JarPath>.containsAtLeast(vararg entries: String) =
  toEntryNames().containsAtLeast(*entries)

/**
 * Ensures the JAR does not contain any of the specified entries. Commonly used with
 * [containsAtLeast] for stricter checks.
 */
fun Assert<JarPath>.containsNone(vararg entries: String) = toEntryNames().containsNone(*entries)

/**
 * Ensures the JAR contains only the specified entries. Used alone, without [containsAtLeast] or
 * [containsNone].
 */
fun Assert<JarPath>.containsOnly(vararg entries: String) = toEntryNames().containsOnly(*entries)

/** Ensures the JAR contains exactly the specified entries in the exact order. */
fun Assert<JarPath>.containsExactly(vararg entries: String) =
  toEntryNames().containsExactly(*entries)

fun Assert<JarPath>.classLoader(
  parent: ClassLoader? = null,
  block: Assert<URLClassLoader>.() -> Unit,
) = given { actual ->
  URLClassLoader(arrayOf(actual.toUri().toURL()), parent).use {
    assertThat(it).block()
  }
}

fun Assert<URLClassLoader>.loadClass(name: String): Assert<Class<*>> = transform {
  it.loadClass(name)
}

fun Assert<Class<*>>.isAssignableFrom(other: Assert<Class<*>>) = given { actual ->
  other.given { otherActual ->
    assertThat(actual.isAssignableFrom(otherActual)).isTrue()
  }
}

fun Assert<URLClassLoader>.loadService(service: Assert<Class<*>>): Assert<List<Any>> =
  transform { loader ->
    lateinit var result: List<Any>
    service.given { serviceClass ->
      @Suppress("UNCHECKED_CAST")
      result = ServiceLoader.load(serviceClass as Class<Any>, loader).toList()
    }
    result
  }

private val systemOutLock = Any()

fun Assert<URLClassLoader>.runMain(
  className: String,
  vararg args: String,
): Assert<String> = transform { loader ->
  val mainClass = loader.loadClass(className)
  val mainMethod = mainClass.getMethod("main", Array<String>::class.java)

  val os = ByteArrayOutputStream()
  synchronized(systemOutLock) {
    val originalOut = System.out
    try {
      System.setOut(PrintStream(os))
      mainMethod(null, args)
    } finally {
      System.setOut(originalOut)
    }
  }
  os.toString().invariantEolString
}

fun <T : AutoCloseable> Assert<T>.useAll(body: Assert<T>.() -> Unit) = all {
  body()
  // Close the resource after all assertions are done.
  given { it.use(block = {}) }
}

fun Assert<JarPath>.toEntries(): Assert<List<JarEntry>> = transform { it.entries().toList() }

private fun Assert<JarPath>.toEntryNames(): Assert<List<String>> =
  toEntries().transform { entries -> entries.map { it.name } }
