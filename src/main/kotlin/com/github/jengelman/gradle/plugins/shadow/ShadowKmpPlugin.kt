package com.github.jengelman.gradle.plugins.shadow

import com.github.jengelman.gradle.plugins.shadow.internal.isAtLeastKgp
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar.Companion.SHADOW_JAR_TASK_NAME
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar.Companion.registerShadowJarCommon
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.bundling.Jar
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

public abstract class ShadowKmpPlugin : Plugin<Project> {

  override fun apply(project: Project): Unit =
    with(project) {
      extensions.getByType(KotlinMultiplatformExtension::class.java).targets.configureEach { target
        ->
        if (target !is KotlinJvmTarget) return@configureEach
        if (tasks.names.contains(SHADOW_JAR_TASK_NAME)) {
          // Declaring multiple Kotlin Targets of the same type is not supported. See
          // https://kotl.in/declaring-multiple-targets for more details.
          logger.info(
            "{} task already exists, skipping configuration for target: {}",
            SHADOW_JAR_TASK_NAME,
            target.name,
          )
          return@configureEach
        }

        configureShadowJar(target)
      }
    }

  private fun Project.configureShadowJar(target: KotlinJvmTarget) {
    val kotlinJvmMain = target.compilations.named("main")
    registerShadowJarCommon(tasks.named(target.artifactsTaskName, Jar::class.java)) { task ->
      task.from(kotlinJvmMain.map { it.output.allOutputs })
      task.generateSourcesJar.convention(provider { target.isSourcesPublishable })
      task.sourceSetsSourceDirs.convention(
        // Avoid snapshotting source inputs when sources JAR generation is disabled.
        task.generateSourcesJar.flatMap { generate ->
          if (generate) {
            kotlinJvmMain.map {
              it.allKotlinSourceSets.flatMap { ss -> listOf(ss.kotlin, ss.resources) }
            }
          } else {
            provider { emptySet() }
          }
        },
      )
      task.configurations.convention(
        kotlinJvmMain
          .flatMap { configurations.named(it.runtimeDependencyConfigurationName) }
          .map { listOf(it) },
      )

      if (!isAtLeastKgp("1.9.0")) return@registerShadowJarCommon

      @OptIn(ExperimentalKotlinGradlePluginApi::class)
      target.mainRun { task.mainClass.convention(mainClass) }
    }
  }
}
