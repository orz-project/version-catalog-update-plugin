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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VersionCatalogTaskLifecycleTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun `resolves after dependency tasks publish repository metadata`() {
        val repository = File(tempDir.root, "repository").apply { mkdirs() }
        publishMavenArtifact(repository, listOf("1.0.0", "2.0.0"))

        File(tempDir.root, "settings.gradle").writeText("rootProject.name = 'task-lifecycle-test'")
        File(tempDir.root, "build.gradle").writeText(
            """
            plugins {
                id 'nl.littlerobots.version-catalog-update'
            }

            repositories {
                maven { url = uri('${repository.toURI()}') }
            }

            def metadata = file('${repository.relativeTo(tempDir.root).path}/com/example/sample/maven-metadata.xml')
            tasks.register('publishLatest') {
                doLast {
                    metadata.text = '''
                        <metadata>
                          <groupId>com.example</groupId>
                          <artifactId>sample</artifactId>
                          <versioning>
                            <latest>2.0.0</latest>
                            <release>2.0.0</release>
                            <versions><version>1.0.0</version><version>2.0.0</version></versions>
                          </versioning>
                        </metadata>
                    '''
                }
            }
            tasks.named('versionCatalogUpdate') {
                dependsOn('publishLatest')
            }
            versionCatalogUpdate {
                catalogFile.set(layout.projectDirectory.file('catalog.toml'))
            }
            """.trimIndent(),
        )
        val catalog = File(tempDir.root, "catalog.toml")
        catalog.writeText("[libraries]\nsample = \"com.example:sample:1.0.0\"\n")

        val result = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("versionCatalogUpdate", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--offline", "--console=plain")
            .withPluginClasspath()
            .build()

        assertTrue(result.output, result.output.contains("publishLatest"))
        assertTrue(result.output, result.output.contains("Configuration cache entry stored."))
        assertEquals("[libraries]\nsample = \"com.example:sample:2.0.0\"\n", catalog.readText())

        catalog.writeText("[libraries]\nsample = \"com.example:sample:1.0.0\"\n")
        publishMavenArtifact(repository, listOf("1.0.0", "2.0.0"))
        val cachedResult = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("versionCatalogUpdate", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--offline", "--console=plain")
            .withPluginClasspath()
            .build()

        assertTrue(cachedResult.output, cachedResult.output.contains("Configuration cache entry reused."))
        assertEquals("[libraries]\nsample = \"com.example:sample:2.0.0\"\n", catalog.readText())
    }

    @Test
    fun `onlyIf skips without reading the configured catalog`() {
        File(tempDir.root, "settings.gradle").writeText("rootProject.name = 'skipped-update-test'")
        File(tempDir.root, "build.gradle").writeText(
            """
            plugins {
                id 'nl.littlerobots.version-catalog-update'
            }

            versionCatalogUpdate {
                catalogFile.set(layout.projectDirectory.file('optional.toml'))
            }

            tasks.named('versionCatalogUpdate') {
                onlyIf { false }
            }
            """.trimIndent(),
        )
        File(tempDir.root, "optional.toml").writeText("[libraries\nbroken =")

        val result = GradleRunner.create()
            .withProjectDir(tempDir.root)
            .withArguments("versionCatalogUpdate", "--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true", "--offline", "--console=plain")
            .withPluginClasspath()
            .build()

        assertTrue(result.output, result.output.contains("versionCatalogUpdate SKIPPED"))
    }

    private fun publishMavenArtifact(repository: File, versions: List<String>) {
        val moduleDirectory = File(repository, "com/example/sample").apply { mkdirs() }
        for (version in versions) {
            val versionDirectory = File(moduleDirectory, version).apply { mkdirs() }
            File(versionDirectory, "sample-$version.jar").writeText(version)
            File(versionDirectory, "sample-$version.pom").writeText(
                """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>sample</artifactId>
                  <version>$version</version>
                </project>
                """.trimIndent(),
            )
        }
        File(moduleDirectory, "maven-metadata.xml").writeText(
            """
            <metadata>
              <groupId>com.example</groupId>
              <artifactId>sample</artifactId>
              <versioning>
                <latest>1.0.0</latest>
                <release>1.0.0</release>
                <versions><version>1.0.0</version></versions>
              </versioning>
            </metadata>
            """.trimIndent(),
        )
    }
}
