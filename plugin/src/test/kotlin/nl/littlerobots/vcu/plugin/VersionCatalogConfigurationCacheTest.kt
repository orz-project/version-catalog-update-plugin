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

import org.gradle.testkit.runner.GradleRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VersionCatalogConfigurationCacheTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun `versionCatalogUpdate works with isolated projects and configuration cache and checks live updates`() {
        val m2 = File(tempDir.root, "m2").apply { mkdirs() }
        publishMavenArtifact(m2, "com.example", "sample", listOf("1.0.0"))
        publishMavenArtifact(m2, "com.example.pinned", "pinned", listOf("1.0.0"))

        File(tempDir.root, "settings.gradle.kts").writeText(
            """
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories {
                    maven { url = uri("${m2.toURI()}") }
                }
            }
            rootProject.name = "cc-test"
            include("child")
            """.trimIndent()
        )
        File(tempDir.root, "child").mkdirs()
        val pluginClasspath = GradleRunner.create().withPluginClasspath().pluginClasspath
            .joinToString(", ") { "\"${it.invariantSeparatorsPath}\"" }
        File(tempDir.root, "build.gradle.kts").writeText(
            """
            import nl.littlerobots.vcu.plugin.versionCatalogUpdate
            import nl.littlerobots.vcu.plugin.versionSelector

            buildscript {
                dependencies { classpath(files($pluginClasspath)) }
            }

            apply(plugin = "nl.littlerobots.version-catalog-update")

            versionCatalogUpdate {
                groupVersionRefs.set(false)
                pin {
                    libraries.add(libs.pinned.sample)
                }
                versionSelector {
                    true
                }
            }

            tasks.register("noop") {
                doLast { println("NOOP_OK") }
            }
            """.trimIndent()
        )
        File(tempDir.root, "gradle").mkdirs()
        val tomlFile = File(tempDir.root, "gradle/libs.versions.toml")
        tomlFile.writeText(
            """
            [libraries]
            pinned-sample = "com.example.pinned:pinned:1.0.0"
            sample = "com.example:sample:1.0.0"

            """.trimIndent()
        )

        // Normal build reuses configuration cache without triggering update resolution
        val normalFirst = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("noop", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--warning-mode=all", "--stacktrace")
            .build()
        assertTrue(normalFirst.output.contains("Configuration cache entry stored."))

        val normalSecond = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("noop", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--warning-mode=all", "--stacktrace")
            .build()
        assertTrue(normalSecond.output.contains("Configuration cache entry reused."))

        GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("versionCatalogUpdate", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--dry-run")
            .build()

        // First versionCatalogUpdate run under configuration cache (TOML stays unchanged)
        val firstUpdate = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("versionCatalogUpdate", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--warning-mode=all", "--stacktrace")
            .build()
        assertFalse(firstUpdate.output.contains("Task.project"))
        assertFalse(firstUpdate.output.contains("Configuration.setVisible"))
        assertFalse(firstUpdate.output.contains("incompatible task was found"))

        // Publish 2.0.0 to local repo without changing the TOML file
        publishMavenArtifact(m2, "com.example", "sample", listOf("1.0.0", "2.0.0"))
        publishMavenArtifact(m2, "com.example.pinned", "pinned", listOf("1.0.0", "2.0.0"))

        // Reuse the configuration cache while resolving the versions published since the previous run.
        val secondUpdate = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("versionCatalogUpdate", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--warning-mode=all", "--stacktrace")
            .build()
        assertFalse(secondUpdate.output.contains("Task.project"))
        assertFalse(secondUpdate.output.contains("Configuration.setVisible"))
        assertFalse(secondUpdate.output.contains("incompatible task was found"))
        assertTrue(secondUpdate.output, secondUpdate.output.contains("Configuration cache entry reused."))
        assertTrue(secondUpdate.output.contains("com.example.pinned:pinned (pinned-sample) 1.0.0 -> 2.0.0"))
        assertEquals(
            """
            [libraries]
            pinned-sample = "com.example.pinned:pinned:1.0.0"
            sample = "com.example:sample:2.0.0"

            """.trimIndent(),
            tomlFile.readText(),
        )
    }

    @Test
    fun `updates local ivy catalog libraries and plugins configured in settings`() {
        val ivyLibRepo = File(tempDir.root, "ivy-libs").apply { mkdirs() }
        File(ivyLibRepo, "1.0.0").mkdirs()
        File(ivyLibRepo, "1.0.0/sample-1.0.0-linux-x64.zip").apply {
            writeText("v1")
            setLastModified(1_000_000L)
        }
        File(ivyLibRepo, "1.1.0-r1").mkdirs()
        File(ivyLibRepo, "1.1.0-r1/sample-1.1.0-r1-linux-x64.zip").apply {
            writeText("v2")
            setLastModified(2_000_000L)
        }
        File(ivyLibRepo, "9.0.0").mkdir()
        File(ivyLibRepo, "9.0.0/sample-9.0.0-linux-x64.zip").writeText("excluded version")
        val ignoredRepo = File(tempDir.root, "ignored-ivy/8.0.0").apply { mkdirs() }
        File(ignoredRepo, "sample-8.0.0-linux-x64.zip").writeText("excluded repository")

        val ivyPluginRepo = File(tempDir.root, "ivy-plugins").apply { mkdirs() }
        for ((version, timestamp) in listOf("2.0.0" to 1_000_000L, "2.1.0-r1" to 2_000_000L)) {
            val dir = File(ivyPluginRepo, version).apply { mkdirs() }
            File(dir, "com.example.plug.gradle.plugin-$version-ivy.xml").apply {
                writeText(
                    """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <ivy-module version="2.0">
                      <info organisation="com.example.plug" module="com.example.plug.gradle.plugin" revision="$version" status="release"/>
                      <configurations>
                        <conf name="default" visibility="public"/>
                      </configurations>
                      <publications/>
                    </ivy-module>
                    """.trimIndent()
                )
                setLastModified(timestamp)
            }
        }

        File(tempDir.root, "settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories {
                    exclusiveContent {
                        forRepository {
                            ivy {
                                url = uri("${ivyPluginRepo.toURI()}")
                                patternLayout {
                                    ivy("[revision]/[module]-[revision]-ivy.xml")
                                }
                                metadataSources { ivyDescriptor() }
                            }
                        }
                        filter { includeGroup("com.example.plug") }
                    }
                }
            }
            dependencyResolutionManagement {
                repositories {
                    ivy {
                        url = uri("${ignoredRepo.parentFile.toURI()}")
                        patternLayout {
                            artifact("[revision]/[artifact]-[revision]-[classifier].[ext]")
                        }
                        metadataSources { artifact() }
                    }
                    exclusiveContent {
                        forRepository {
                            ivy {
                                url = uri("${ivyLibRepo.toURI()}")
                                patternLayout {
                                    artifact("[revision]/[artifact]-[revision]-[classifier].[ext]")
                                }
                                metadataSources { artifact() }
                                content { excludeVersion("org.example", "sample", "9.0.0") }
                            }
                        }
                        filter { includeGroup("org.example") }
                    }
                }
                versionCatalogs {
                    create("ivy") {
                        from(files("gradle/ivy.toml"))
                    }
                }
            }
            rootProject.name = "ivy-test"
            """.trimIndent()
        )
        File(tempDir.root, "build.gradle.kts").writeText(
            """
            plugins {
                id("nl.littlerobots.version-catalog-update")
            }

            versionCatalogUpdate {
                versionCatalogs {
                    create("ivy") {
                        catalogFile.set(layout.projectDirectory.file("gradle/ivy.toml"))
                    }
                }
            }
            """.trimIndent()
        )
        File(tempDir.root, "gradle").mkdirs()
        val ivyToml = File(tempDir.root, "gradle/ivy.toml")
        ivyToml.writeText(
            """
            [versions]
            plug = "2.0.0"
            sample = "1.0.0"

            [libraries]
            sample = { module = "org.example:sample", version.ref = "sample" }

            [plugins]
            plug = { id = "com.example.plug", version.ref = "plug" }
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("versionCatalogUpdateIvy", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--warning-mode=all", "--stacktrace")
            .withPluginClasspath()
            .build()

        assertFalse("Unexpected invalid versions in:\n${result.output}", result.output.contains("invalid versions"))
        assertFalse("Unexpected unresolved in:\n${result.output}", result.output.contains("could not be resolved"))
        assertEquals(
            """
            [versions]
            plug = "2.1.0-r1"
            sample = "1.1.0-r1"

            [libraries]
            sample = { module = "org.example:sample", version.ref = "sample" }

            [plugins]
            plug = { id = "com.example.plug", version.ref = "plug" }

            """.trimIndent(),
            ivyToml.readText(),
        )

        File(ivyPluginRepo, "2.2.0-r1").mkdir()
        File(ivyPluginRepo, "2.1.0-r1/com.example.plug.gradle.plugin-2.1.0-r1-ivy.xml")
            .copyTo(File(ivyPluginRepo, "2.2.0-r1/com.example.plug.gradle.plugin-2.2.0-r1-ivy.xml"))
            .apply { writeText(readText().replace("2.1.0-r1", "2.2.0-r1")) }
        File(tempDir.root, "build.gradle.kts").appendText(
            "\n" + """
            versionCatalogUpdate {
                versionCatalogs.named("ivy") {
                    pins.versions.add("plug")
                }
            }
            """.trimIndent() + "\n",
        )
        val previousCatalog = ivyToml.readText()
        val pinnedResult = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("versionCatalogUpdateIvy", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--warning-mode=all", "--stacktrace")
            .withPluginClasspath()
            .build()

        assertTrue(pinnedResult.output.contains("com.example.plug (plug) 2.1.0-r1 -> 2.2.0-r1"))
        assertEquals(previousCatalog, ivyToml.readText())

        File(ivyLibRepo, "1.2.0-r1").mkdir()
        File(ivyLibRepo, "1.2.0-r1/sample-1.2.0-r1-linux-x64.zip").writeText("v3")
        File(ivyPluginRepo, "2.3.0-r1").mkdir()
        File(ivyPluginRepo, "2.2.0-r1/com.example.plug.gradle.plugin-2.2.0-r1-ivy.xml")
            .copyTo(File(ivyPluginRepo, "2.3.0-r1/com.example.plug.gradle.plugin-2.3.0-r1-ivy.xml"))
            .apply { writeText(readText().replace("2.2.0-r1", "2.3.0-r1")) }

        val cachedResult = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("versionCatalogUpdateIvy", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--warning-mode=all", "--stacktrace")
            .withPluginClasspath()
            .build()

        assertTrue(cachedResult.output, cachedResult.output.contains("Configuration cache entry reused."))
        assertTrue(cachedResult.output.contains("com.example.plug (plug) 2.1.0-r1 -> 2.3.0-r1"))
        assertEquals(previousCatalog.replace("sample = \"1.1.0-r1\"", "sample = \"1.2.0-r1\""), ivyToml.readText())
    }

    private fun publishMavenArtifact(
        repoDir: File,
        group: String,
        artifact: String,
        versions: List<String>,
    ) {
        val groupPath = group.replace('.', '/')
        val baseDir = File(repoDir, "$groupPath/$artifact").apply { mkdirs() }
        for (version in versions) {
            val versionDir = File(baseDir, version).apply { mkdirs() }
            File(versionDir, "$artifact-$version.jar").writeText(version)
            File(versionDir, "$artifact-$version.pom").writeText(
                """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>$group</groupId>
                  <artifactId>$artifact</artifactId>
                  <version>$version</version>
                </project>
                """.trimIndent()
            )
        }
        val latest = versions.last()
        File(baseDir, "maven-metadata.xml").writeText(
            """
            <metadata>
              <groupId>$group</groupId>
              <artifactId>$artifact</artifactId>
              <versioning>
                <latest>$latest</latest>
                <release>$latest</release>
                <versions>
                  ${versions.joinToString("\n") { "<version>$it</version>" }}
                </versions>
              </versioning>
            </metadata>
            """.trimIndent()
        )
    }
}
