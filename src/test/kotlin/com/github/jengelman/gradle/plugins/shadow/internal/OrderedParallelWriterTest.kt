package com.github.jengelman.gradle.plugins.shadow.internal

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class OrderedParallelWriterTest {
  @Test
  fun submitDirectRunsImmediatelyWhenQueueIsEmpty() = runBlocking {
    val writer = OrderedParallelWriter(this)
    var executed = false

    writer.submitDirect { executed = true }

    assertThat(executed).isTrue()
  }

  @Test
  fun submitAndSubmitDirectPreserveSubmissionOrder() = runBlocking {
    val writer = OrderedParallelWriter(this)
    val written = mutableListOf<String>()

    writer.submitDirect { written += "direct-0" }
    for (i in 1..200) {
      writer.submit(
        compute = { "async-$i".toByteArray() },
        write = { written += it.decodeToString() },
      )
      if (i % 10 == 0) {
        writer.submitDirect { written += "direct-$i" }
      }
    }
    writer.flush()

    val expected = buildList {
      add("direct-0")
      for (i in 1..200) {
        add("async-$i")
        if (i % 10 == 0) {
          add("direct-$i")
        }
      }
    }
    assertThat(written).containsExactly(*expected.toTypedArray())
  }
}
