/*
* Copyright 2021 Hugo Visser
*
* Licensed under the Apache License, Version 2.0 (the "License");
* you may not use this file except in compliance with the License.
* You may obtain a copy of the License at
*
* http://www.apache.org/licenses/LICENSE-2.0
*
* Unless required by applicable law or agreed to in writing, software
* distributed under the License is distributed on an "AS IS" BASIS,
* WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
* See the License for the specific language governing permissions and
* limitations under the License.
*/
package nl.littlerobots.vcu.plugin

import nl.littlerobots.vcu.plugin.resolver.RepositoryConfiguration
import nl.littlerobots.vcu.plugin.resolver.VersionSelectors
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.initialization.Settings
import org.gradle.api.initialization.resolve.RepositoriesMode
import org.gradle.util.GradleVersion

internal const val UPDATE_TASK_NAME = "versionCatalogUpdate"
internal const val FORMAT_TASK_NAME = "versionCatalogFormat"
internal const val EXTENSION_NAME = "versionCatalogUpdate"

class VersionCatalogUpdatePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        if (GradleVersion.current() < GradleVersion.version("8.14.2")) {
            throw GradleException("Gradle 8.14.2 or greater is required for this plugin")
        }

        if (project != project.rootProject) {
            throw IllegalStateException("Should be applied to the root project only")
        }

        val extension = project.extensions.create(EXTENSION_NAME, VersionCatalogUpdateExtension::class.java)

        val defaultVersionCatalog = project.objects.newInstance(VersionCatalogConfig::class.java, "")
            .applyDefaultSettings(extension)

        defaultVersionCatalog.catalogFile.set(
            extension.catalogFile.convention(project.layout.projectDirectory.file("gradle/libs.versions.toml"))
        )

        configureTasks(project, defaultVersionCatalog)

        extension.versionCatalogs.all {
            configureTasks(project, it.applyDefaultSettings(extension))
        }
    }

    private fun configureTasks(
        project: Project,
        versionCatalogConfig: VersionCatalogConfig,
    ) {
        configureExperimentalUpdateTask(project, versionCatalogConfig)
        configureFormatTask(project, versionCatalogConfig)
        configureApplyTask(project, versionCatalogConfig)
    }

    private fun configureApplyTask(project: Project, versionCatalogConfig: VersionCatalogConfig) {
        val objects = project.objects
        project.tasks.register(
            "${VersionCatalogApplyUpdatesTask.TASK_NAME}${versionCatalogConfig.name.capitalize()}",
            VersionCatalogApplyUpdatesTask::class.java
        ) { task ->
            task.sortByKey.set(versionCatalogConfig.sortByKey)
            task.groupVersionRefs.set(versionCatalogConfig.groupVersionRefs)
            task.keep.set(objects.newInstance(KeepConfigurationInput::class.java, versionCatalogConfig.keep))
            task.catalogFile.set(versionCatalogConfig.catalogFile)
        }
    }

    private fun configureFormatTask(project: Project, versionCatalogConfig: VersionCatalogConfig) {
        val objects = project.objects
        project.tasks.register(
            "$FORMAT_TASK_NAME${versionCatalogConfig.name.capitalize()}",
            VersionCatalogFormatTask::class.java
        ) { task ->
            task.sortByKey.set(versionCatalogConfig.sortByKey)
            task.groupVersionRefs.set(versionCatalogConfig.groupVersionRefs)
            task.keep.set(objects.newInstance(KeepConfigurationInput::class.java, versionCatalogConfig.keep))
            task.catalogFile.set(versionCatalogConfig.catalogFile)
            task.outputs.file(versionCatalogConfig.catalogFile.asFile)
        }
    }

    private fun configureExperimentalUpdateTask(project: Project, versionCatalogConfig: VersionCatalogConfig) {
        val extension = project.extensions.getByType(VersionCatalogUpdateExtension::class.java)
        val objects = project.objects
        val updateTask = project.tasks.register(
            "$UPDATE_TASK_NAME${versionCatalogConfig.name.capitalize()}",
            VersionCatalogUpdateTask::class.java,
        ) { task ->
            task.pins.set(objects.newInstance(PinsConfigurationInput::class.java, versionCatalogConfig.pins))
            task.keep.set(objects.newInstance(KeepConfigurationInput::class.java, versionCatalogConfig.keep))
            task.sortByKey.set(versionCatalogConfig.sortByKey)
            task.groupVersionRefs.set(versionCatalogConfig.groupVersionRefs)
            task.catalogFile.set(versionCatalogConfig.catalogFile.asFile)
            task.versionSelector.convention(
                versionCatalogConfig.versionSelector.orElse(extension.versionSelector).orElse(VersionSelectors.PREFER_STABLE)
            )
            task.explicitGitHubRepositories.set(
                extension.ivyRepositories.githubReleases.zip(versionCatalogConfig.ivyRepositories.githubReleases) { defaults, overrides ->
                    defaults + overrides
                }
            )
            task.outputs.upToDateWhen { false }
        }

        project.gradle.taskGraph.whenReady { graph ->
            if (graph.hasTask(":${updateTask.name}")) {
                val task = updateTask.get()
                val settings = findSettings(project)
                val dependencyManagement = settings?.dependencyResolutionManagement
                val libraries = when (dependencyManagement?.repositoriesMode?.orNull) {
                    RepositoriesMode.PREFER_SETTINGS, RepositoriesMode.FAIL_ON_PROJECT_REPOS -> dependencyManagement.repositories
                    RepositoriesMode.PREFER_PROJECT, null ->
                        project.repositories.takeIf { it.isNotEmpty() } ?: dependencyManagement?.repositories
                }
                task.libraryRepositories.set(libraries?.map(RepositoryConfiguration::from).orEmpty())
                task.pluginRepositories.set(project.buildscript.repositories.map(RepositoryConfiguration::from))
                val plugins = settings?.pluginManagement?.repositories?.takeIf { it.isNotEmpty() }
                task.pluginManagementRepositories.set(plugins?.map(RepositoryConfiguration::from).orEmpty())
            }
        }
    }

    private fun findSettings(project: Project): Settings? =
        runCatching {
            project.gradle.javaClass.getMethod("getSettings").invoke(project.gradle) as? Settings
        }.getOrNull()
}

private fun VersionCatalogConfig.applyDefaultSettings(extension: VersionCatalogUpdateExtension): VersionCatalogConfig {
    sortByKey.convention(extension.sortByKey)
    groupVersionRefs.convention(extension.groupVersionRefs)
    pins.applyDefaultSettings(extension.pins)
    keep.applyDefaultSettings(extension.keep)
    keep.keepUnusedVersions.convention(extension.keep.keepUnusedVersions)
    ivyRepositories.applyDefaultSettings(extension.ivyRepositories)
    return this
}

private fun PinConfiguration.applyDefaultSettings(source: PinConfiguration) {
    libraries.convention(source.libraries)
    versions.convention(source.versions)
    plugins.convention(source.plugins)
    groups.convention(source.groups)
}

private fun KeepConfiguration.applyDefaultSettings(source: KeepConfiguration) {
    versions.convention(source.versions)
}

private fun IvyRepositoriesConfiguration.applyDefaultSettings(source: IvyRepositoriesConfiguration) {
    githubReleases.convention(source.githubReleases)
}
