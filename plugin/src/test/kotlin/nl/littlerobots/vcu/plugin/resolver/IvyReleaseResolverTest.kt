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
package nl.littlerobots.vcu.plugin.resolver

import com.sun.net.httpserver.HttpServer
import nl.littlerobots.vcu.VersionCatalogParser
import nl.littlerobots.vcu.model.Library
import nl.littlerobots.vcu.model.Plugin
import nl.littlerobots.vcu.model.VersionCatalog
import nl.littlerobots.vcu.model.VersionDefinition
import org.gradle.api.artifacts.repositories.IvyArtifactRepository
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class IvyReleaseResolverTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun `only recognizes canonical GitHub release URLs and repository mappings`() {
        val expected = GitHubRepo("example-org", "example.repo")
        assertEquals(
            expected,
            IvyReleaseResolver.parseGitHubReleaseDownloadUri(
                URI("https://github.com/Example-Org/Example.Repo/releases/download/")
            )
        )
        assertEquals(expected, IvyReleaseResolver.parseExplicitGitHubRepo("https://github.com/Example-Org/Example.Repo"))
        assertEquals(expected, IvyReleaseResolver.parseExplicitGitHubRepo("example-org/example.repo"))

        for (
            url in listOf(
                "http://github.com/example-org/example.repo/releases/download",
                "https://github.com:8443/example-org/example.repo/releases/download",
                "https://github.com/example-org/example.repo/releases/download?format=zip",
                "https://forge.example/example-org/example.repo/releases/download",
            )
        ) {
            assertNull(url, IvyReleaseResolver.parseGitHubReleaseDownloadUri(URI(url)))
        }
        assertNull(IvyReleaseResolver.parseExplicitGitHubRepo("example-org//example.repo"))
        assertNull(IvyReleaseResolver.parseExplicitGitHubRepo("https://forge.example/example-org/example.repo"))
    }

    @Test
    fun `resolves GitHub releases for semver, classifier zip, commit hash, and plugin marker`() {
        val catalog = VersionCatalogParser().parse(
            """
            [versions]
            jcifs-ng = "2.1.11-r1"
            libmpv = "1234567-r1"
            libsdl3 = "3.4.22-r1"
            skiko = "0.157.0-r1"
            vcu = "1.1.2-r1"

            [libraries]
            jcifs-ng = { module = "eu.agno3.jcifs:jcifs-ng", version.ref = "jcifs-ng" }
            libmpv = { module = "org.nullplayer.libmpv:libmpv", version.ref = "libmpv" }
            libsdl3 = { module = "org.nullplayer.libsdl3:libsdl3", version.ref = "libsdl3" }
            skiko-awt = { module = "org.jetbrains.skiko:skiko-awt", version.ref = "skiko" }

            [plugins]
            version-catalog-update = { id = "nl.littlerobots.version-catalog-update", version.ref = "vcu" }
            """.trimIndent().asStream()
        )

        val initialResult = DependencyResolverResult(
            versionCatalog = VersionCatalog(emptyMap(), emptyMap(), emptyMap(), emptyMap()),
            unresolved = DependencyResolverResult.DependencyCollection(
                libraries = listOf(
                    Library("eu.agno3.jcifs:jcifs-ng", VersionDefinition.Simple("2.1.11-r1")),
                    Library("org.nullplayer.libmpv:libmpv", VersionDefinition.Simple("1234567-r1")),
                    Library("org.nullplayer.libsdl3:libsdl3", VersionDefinition.Simple("3.4.22-r1")),
                    Library("org.jetbrains.skiko:skiko-awt", VersionDefinition.Simple("0.157.0-r1")),
                ),
                plugins = listOf(
                    Plugin("nl.littlerobots.version-catalog-update", VersionDefinition.Simple("1.1.2-r1")),
                ),
            ),
            exceeded = DependencyResolverResult.DependencyCollection(emptyList(), emptyList()),
            richVersions = DependencyResolverResult.DependencyCollection(emptyList(), emptyList()),
        )

        val releasesByRepo = mapOf(
            "orz-project/jcifs-ng" to listOf(
                GitHubRelease(
                    tagName = "2.1.12-r1",
                    draft = true,
                    prerelease = false,
                    publishedAt = "2026-12-08T12:00:00Z",
                    createdAt = "2026-12-08T12:00:00Z",
                    assetNames = listOf("jcifs-ng-2.1.12-r1.jar"),
                ),
                GitHubRelease(
                    tagName = "2.1.11-r2",
                    draft = false,
                    prerelease = false,
                    publishedAt = "2026-12-07T12:00:00Z",
                    createdAt = "2026-12-07T12:00:00Z",
                    assetNames = listOf("jcifs-ng-2.1.11-r2.jar", "jcifs-ng-2.1.11-r2-ivy.xml"),
                ),
            ),
            "orz-project/libmpv-build" to listOf(
                // Newer commit hash published later (even though lexicographically smaller than zzzzzzz)
                GitHubRelease(
                    tagName = "000abcd-r1",
                    draft = false,
                    prerelease = false,
                    publishedAt = "2026-12-08T10:00:00Z",
                    createdAt = "2026-12-08T10:00:00Z",
                    assetNames = listOf("libmpv-000abcd-r1-linux-x64.zip", "SHA256SUMS"),
                ),
                GitHubRelease(
                    tagName = "afd3864-r1",
                    draft = false,
                    prerelease = false,
                    publishedAt = "2026-12-06T10:00:00Z",
                    createdAt = "2026-12-06T10:00:00Z",
                    assetNames = listOf("libmpv-afd3864-r1-linux-x64.zip", "SHA256SUMS"),
                ),
            ),
            "orz-project/libsdl3-build" to listOf(
                GitHubRelease(
                    tagName = "3.4.23-r1",
                    draft = false,
                    prerelease = false,
                    publishedAt = "2026-12-08T09:00:00Z",
                    createdAt = "2026-12-08T09:00:00Z",
                    // Checksum only - should be ignored
                    assetNames = listOf("libsdl3-3.4.23-r1-linux-x64.zip.sha256"),
                ),
                GitHubRelease(
                    tagName = "3.4.22-r2",
                    draft = false,
                    prerelease = false,
                    publishedAt = "2026-12-07T09:00:00Z",
                    createdAt = "2026-12-07T09:00:00Z",
                    assetNames = listOf("libsdl3-3.4.22-r2-linux-x64.zip", "SHA256SUMS"),
                ),
            ),
            "orz-project/skiko" to listOf(
                GitHubRelease(
                    tagName = "0.158.0-rc1",
                    draft = false,
                    prerelease = true,
                    publishedAt = "2026-12-08T08:00:00Z",
                    createdAt = "2026-12-08T08:00:00Z",
                    assetNames = listOf("skiko-awt-0.158.0-rc1.jar"),
                ),
                GitHubRelease(
                    tagName = "0.157.0-r2",
                    draft = false,
                    prerelease = false,
                    publishedAt = "2026-12-07T08:00:00Z",
                    createdAt = "2026-12-07T08:00:00Z",
                    assetNames = listOf("skiko-awt-0.157.0-r2.jar", "skiko-awt-0.157.0-r2-ivy.xml"),
                ),
            ),
            "orz-project/version-catalog-update-plugin" to listOf(
                GitHubRelease(
                    tagName = "1.1.2-r2",
                    draft = false,
                    prerelease = false,
                    publishedAt = "2026-12-08T07:00:00Z",
                    createdAt = "2026-12-08T07:00:00Z",
                    assetNames = listOf(
                        "plugin-1.1.2-r2.jar",
                        "plugin-1.1.2-r2-ivy.xml",
                        "nl.littlerobots.version-catalog-update.gradle.plugin-1.1.2-r2-ivy.xml",
                    ),
                ),
            ),
        )

        val resolver = IvyReleaseResolver(
            githubFetcher = { owner, repo -> releasesByRepo["$owner/$repo"].orEmpty() },
        )

        val merged = resolver.resolveUnresolved(
            currentCatalog = catalog,
            result = initialResult,
            libraryRepositories = ivyRepositories(
                URI("https://github.com/orz-project/skiko/releases/download"),
                URI("https://github.com/orz-project/libmpv-build/releases/download"),
                URI("https://github.com/orz-project/libsdl3-build/releases/download"),
                URI("https://github.com/orz-project/jcifs-ng/releases/download"),
            ),
            pluginRepositories = ivyRepositories(
                URI("https://github.com/orz-project/version-catalog-update-plugin/releases/download"),
            ),
            moduleVersionSelector = VersionSelectors.PREFER_STABLE,
        )

        assertTrue(merged.unresolved.libraries.isEmpty())
        assertTrue(merged.unresolved.plugins.isEmpty())

        val versionsByModule = merged.versionCatalog.libraries.values.associate {
            it.module to (it.version as VersionDefinition.Simple).version
        }
        assertEquals("2.1.11-r2", versionsByModule["eu.agno3.jcifs:jcifs-ng"])
        assertEquals("000abcd-r1", versionsByModule["org.nullplayer.libmpv:libmpv"])
        assertEquals("3.4.22-r2", versionsByModule["org.nullplayer.libsdl3:libsdl3"])
        assertEquals("0.157.0-r2", versionsByModule["org.jetbrains.skiko:skiko-awt"])
        assertEquals(
            "1.1.2-r2",
            (merged.versionCatalog.plugins.values.single().version as VersionDefinition.Simple).version,
        )
    }

    @Test
    fun `release fetcher parses responses without sending the GitHub token to other origins`() {
        val authorizationSeen = AtomicReference<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/repos/orz-project/skiko/releases") { exchange ->
            authorizationSeen.set(exchange.requestHeaders.getFirst("Authorization"))
            val body = """
                [
                  {
                    "tag_name": "0.158.0-r1",
                    "draft": false,
                    "prerelease": false,
                    "published_at": "2026-12-08T00:00:00Z",
                    "created_at": "2026-12-08T00:00:00Z",
                    "assets": [
                      { "name": "skiko-awt-0.158.0-r1.jar" },
                      { "name": "skiko-awt-0.158.0-r1-ivy.xml" }
                    ]
                  }
                ]
            """.trimIndent().toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()

        try {
            val fetcher = DefaultGitHubReleasesFetcher(
                token = "secret-token",
                apiBaseUrl = "http://127.0.0.1:${server.address.port}",
            )
            val releases = fetcher.fetchReleases("orz-project", "skiko")
            assertNull(authorizationSeen.get())
            assertEquals(1, releases.size)
            assertEquals("0.158.0-r1", releases[0].tagName)
            assertEquals(listOf("skiko-awt-0.158.0-r1.jar", "skiko-awt-0.158.0-r1-ivy.xml"), releases[0].assetNames)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `release fetcher stops at a redirect response`() {
        val reachedDestination = AtomicBoolean()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/repos/example-org/library/releases") { exchange ->
            exchange.responseHeaders.add("Location", "/other-releases")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/other-releases") { exchange ->
            reachedDestination.set(true)
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.start()
        try {
            val fetcher = DefaultGitHubReleasesFetcher(apiBaseUrl = "http://127.0.0.1:${server.address.port}")
            assertTrue(fetcher.fetchReleases("example-org", "library").isEmpty())
            assertFalse(reachedDestination.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `release fetcher declines a response above its byte limit`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/repos/example-org/library/releases") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            try {
                exchange.responseBody.use { response ->
                    response.write(
                        """[{"tag_name":"1.0.0","draft":false,"prerelease":false}]""".toByteArray()
                    )
                    val padding = ByteArray(1024 * 1024) { ' '.code.toByte() }
                    repeat(17) { response.write(padding) }
                }
            } catch (_: IOException) {
                // The fetcher closes the response upon reaching its size limit.
            }
        }
        server.start()
        try {
            // A JSON release followed by legal JSON whitespace must still be subject to the transport limit.
            val fetcher = DefaultGitHubReleasesFetcher(apiBaseUrl = "http://127.0.0.1:${server.address.port}")
            assertTrue(fetcher.fetchReleases("example-org", "library").isEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `applies Gradle exclusive repository and version filters before suggesting Ivy updates`() {
        val project = ProjectBuilder.builder().build()
        project.repositories.ivy { it.url = URI("https://github.com/example-org/other/releases/download") }
        project.repositories.exclusiveContent { exclusive ->
            exclusive.forRepository {
                project.repositories.ivy { repository ->
                    repository.url = URI("https://github.com/example-org/library/releases/download")
                    repository.patternLayout { layout ->
                        layout.artifact("[revision]/[artifact]-[revision](-[classifier]).[ext]")
                    }
                    repository.metadataSources { it.artifact() }
                    repository.content { it.excludeVersion("example.group", "sample", "3.0.0") }
                }
            }
            exclusive.filter { it.includeModule("example.group", "sample") }
        }
        val repositories = project.repositories.withType(IvyArtifactRepository::class.java)
            .mapNotNull(IvyRepositorySource::from)
        val queriedRepos = mutableListOf<String>()
        val fetcher = GitHubReleasesFetcher { _, repo ->
            queriedRepos += repo
            listOf(
                release("3.0.0", "sample-3.0.0.jar", "2026-12-08T00:00:00Z"),
                release("2.0.0", "sample-2.0.0.jar", "2026-12-07T00:00:00Z"),
            )
        }

        val result = resolveSample(repositories, fetcher)
        assertEquals("2.0.0", (result.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version)
        assertEquals(listOf("library"), queriedRepos)

        queriedRepos.clear()
        val override = resolveSample(repositories, fetcher, explicitGithubRepo = "example-org/other")
        assertTrue(override.unresolved.libraries.isNotEmpty())
        assertTrue(queriedRepos.isEmpty())
    }

    @Test
    fun `chooses an exact literal revision and ignores older numeric releases published later`() {
        val repositories = ivyRepositories(URI("https://github.com/example-org/library/releases/download"))
        val fetcher = GitHubReleasesFetcher { _, _ ->
            listOf(
                release("latest.release", "sample-latest.release.jar", "2026-12-08T12:00:00Z"),
                release("2.9.+", "sample-2.9.+.jar", "2026-12-08T11:00:00Z"),
                release("2.8.0", "sample-2.8.0-r1.jar", "2026-12-08T10:00:00Z"),
                release("1.9.0", "sample-1.9.0.jar", "2026-12-08T09:00:00Z"),
                release("2.0.0-r1", "sample-2.0.0-r1.jar", "2026-12-08T08:00:00Z"),
                release("2.1.0", "sample-2.1.0.jar", "2026-12-07T00:00:00Z"),
            )
        }
        val result = resolveSample(repositories, fetcher, currentVersion = "2.0.0-r2")
        assertEquals("2.1.0", (result.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version)
    }

    @Test
    fun `preserves prerelease and rebuild ordering when older releases are published later`() {
        val repositories = ivyRepositories(URI("https://github.com/example-org/library/releases/download"))
        val cases = listOf(
            Triple("2.0.0-rc2", "2.0.0-rc1", "2.0.0-rc2"),
            Triple("2.0.0-rc2", "2.0.0-beta10", "2.0.0-rc2"),
            Triple("2.0.0-rc2", "2.0.0-rc10", "2.0.0-rc10"),
            Triple("2.0.0-rc2", "2.0.0", "2.0.0"),
            Triple("2.0.0_rc2", "2.0.0_rc1", "2.0.0_rc2"),
            Triple("2.0.0_rc2", "2.0.0_rc10", "2.0.0_rc10"),
            Triple("2.0.0RC2", "2.0.0RC1", "2.0.0RC2"),
            Triple("2.0.0RC2", "2.0.0RC10", "2.0.0RC10"),
            Triple("2.0.0-r2", "2.0.0-r1", "2.0.0-r2"),
            Triple("2.0.0-r2", "2.0.0-r10", "2.0.0-r10"),
            Triple("afd3864-r2", "afd3864-r1", "afd3864-r2"),
            Triple("afd3864-r2", "afd3864-r10", "afd3864-r10"),
        )
        for ((current, candidate, expected) in cases) {
            val result = resolveSample(
                repositories,
                githubFetcher = { _, _ ->
                    listOf(
                        release(candidate, "sample-$candidate.jar", "2026-12-08T00:00:00Z"),
                        release(current, "sample-$current.jar", "2026-12-07T00:00:00Z"),
                    )
                },
                currentVersion = current,
            )
            assertEquals(
                "$current -> $candidate",
                expected,
                (result.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version,
            )
        }
    }

    @Test
    fun `applies builtin Ivy version selection after selector reconstruction`() {
        val repositories = ivyRepositories(URI("https://github.com/example-org/library/releases/download"))
        val rebuild = release("2.0.0-r1", "sample-2.0.0-r1.jar", "2026-12-08T00:00:00Z")
        val prerelease = release("2.0.0", "sample-2.0.0.jar", "2026-12-08T00:00:00Z").copy(prerelease = true)
        for (
            (builtin, prereleaseVersion) in listOf(
                VersionSelectors.PREFER_STABLE to "1.0.0",
                VersionSelectors.STABLE to "1.0.0",
                VersionSelectors.LATEST to "2.0.0",
            )
        ) {
            val reconstructed = builtin.javaClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            for ((candidate, expectedVersion) in listOf(rebuild to "2.0.0-r1", prerelease to prereleaseVersion)) {
                for (selector in listOf(builtin, reconstructed)) {
                    val result = resolveSample(
                        repositories,
                        githubFetcher = { _, _ ->
                            listOf(candidate, release("1.0.0", "sample-1.0.0.jar", "2026-12-07T00:00:00Z"))
                        },
                        moduleVersionSelector = selector,
                    )
                    assertEquals(
                        builtin.javaClass.name,
                        expectedVersion,
                        (result.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version,
                    )
                }
            }
        }
    }

    @Test
    fun `ignores local artifacts outside the declared Ivy layout`() {
        val repo = tempDir.newFolder("classifier-repo")
        val currentDir = File(repo, "1.0.0").apply { mkdirs() }
        File(currentDir, "sample-1.0.0-linux-x64.zip").apply {
            writeText("current artifact")
            setLastModified(1_000_000L)
        }
        File(repo, "sample-2.0.0.jar").apply {
            writeText("outside the declared pattern")
            setLastModified(2_000_000L)
        }
        val repository = ProjectBuilder.builder().build().repositories.ivy {
            it.url = repo.toURI()
            it.patternLayout { layout ->
                layout.artifact("[revision]/[artifact]-[revision]-[classifier].[ext]")
            }
            it.metadataSources { sources -> sources.artifact() }
        }

        val result = resolveSample(listOf(checkNotNull(IvyRepositorySource.from(repository))), { _, _ ->
            error("A local Ivy repository must not query GitHub")
        })

        assertEquals("1.0.0", (result.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version)
    }

    @Test
    fun `requires the enabled Ivy metadata source when discovering releases`() {
        val repository = ProjectBuilder.builder().build().repositories.ivy {
            it.url = URI("https://github.com/example-org/library/releases/download")
            it.patternLayout { layout ->
                layout.ivy("[revision]/[module]-[revision]-ivy.xml")
                layout.artifact("[revision]/[artifact]-[revision].[ext]")
            }
            it.metadataSources { sources -> sources.ivyDescriptor() }
        }
        val repositories = listOf(checkNotNull(IvyRepositorySource.from(repository)))

        val missingDescriptor = resolveSample(repositories, { _, _ ->
            listOf(release("2.0.0", "sample-2.0.0.jar", "2026-12-08T00:00:00Z"))
        })
        assertTrue(missingDescriptor.unresolved.libraries.isNotEmpty())

        val withDescriptor = resolveSample(repositories, { _, _ ->
            listOf(release("2.0.0", "sample-2.0.0-ivy.xml", "2026-12-08T00:00:00Z"))
        })
        assertEquals("2.0.0", (withDescriptor.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version)
    }

    @Test
    fun `matches GitHub release tag directories against the declared Ivy layout`() {
        for (
            (pattern, resolves) in listOf(
                "[revision]/[artifact]-[revision].[ext]" to false,
                "v[revision]/[artifact]-[revision].[ext]" to true,
                "[revision]/nested/[artifact]-[revision].[ext]" to false,
            )
        ) {
            val repository = ProjectBuilder.builder().build().repositories.ivy {
                it.url = URI("https://github.com/example-org/library/releases/download")
                it.patternLayout { layout -> layout.artifact(pattern) }
                it.metadataSources { sources -> sources.artifact() }
            }
            val result = resolveSample(listOf(checkNotNull(IvyRepositorySource.from(repository))), { _, _ ->
                listOf(release("v2.0.0", "sample-2.0.0.jar", "2026-12-08T00:00:00Z"))
            })

            assertEquals(pattern, resolves, result.unresolved.libraries.isEmpty())
            if (resolves) {
                assertEquals("2.0.0", (result.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version)
            }
        }
    }

    @Test
    fun `local Ivy scanning skips linked revision directories and files`() {
        val repo = tempDir.newFolder("local")
        val other = tempDir.newFolder("other")
        val regular = File(repo, "sample-2.0.0.jar").apply {
            writeText("regular")
            setLastModified(1_000_000L)
        }
        val linkedFile = File(other, "sample-3.0.0.jar").apply {
            writeText("linked file")
            setLastModified(2_000_000L)
        }
        File(other, "sample-4.0.0.jar").apply {
            writeText("linked revision")
            setLastModified(3_000_000L)
        }
        try {
            Files.createSymbolicLink(repo.toPath().resolve(linkedFile.name), linkedFile.toPath())
            Files.createSymbolicLink(repo.toPath().resolve("4.0.0"), other.toPath())
        } catch (ex: IOException) {
            assumeNoException(ex)
        } catch (ex: UnsupportedOperationException) {
            assumeNoException(ex)
        }

        val result = resolveSample(ivyRepositories(repo.toURI()), githubFetcher = { _, _ ->
            error("A local Ivy repository must not query GitHub")
        })
        assertTrue(regular.isFile)
        assertEquals("2.0.0", (result.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version)
    }

    @Test
    fun `resolves local file ivy directories in both nested and flat layouts`() {
        val nestedRepo = tempDir.newFolder("skiko-repo")
        val oldDir = File(nestedRepo, "0.157.0-r1").apply { mkdirs() }
        val oldJar = File(oldDir, "skiko-awt-0.157.0-r1.jar").apply {
            writeText("old")
            setLastModified(1_000_000L)
        }
        assertTrue(oldJar.exists())
        val newDir = File(nestedRepo, "0.158.0-r1").apply { mkdirs() }
        File(newDir, "skiko-awt-0.158.0-r1.jar").apply {
            writeText("new")
            setLastModified(2_000_000L)
        }

        val flatRepo = tempDir.newFolder("libmpv-flat")
        File(flatRepo, "libmpv-afd3864-r1-linux-x64.zip").apply {
            writeText("old")
            setLastModified(1_000_000L)
        }
        File(flatRepo, "libmpv-b2c4e10-r1-linux-x64.zip").apply {
            writeText("new")
            setLastModified(2_000_000L)
        }

        val catalog = VersionCatalogParser().parse(
            """
            [libraries]
            libmpv = "org.nullplayer.libmpv:libmpv:afd3864-r1"
            skiko-awt = "org.jetbrains.skiko:skiko-awt:0.157.0-r1"
            """.trimIndent().asStream()
        )
        val initialResult = DependencyResolverResult(
            versionCatalog = VersionCatalog(emptyMap(), emptyMap(), emptyMap(), emptyMap()),
            unresolved = DependencyResolverResult.DependencyCollection(
                libraries = listOf(
                    Library("org.nullplayer.libmpv:libmpv", VersionDefinition.Simple("afd3864-r1")),
                    Library("org.jetbrains.skiko:skiko-awt", VersionDefinition.Simple("0.157.0-r1")),
                ),
                plugins = emptyList(),
            ),
            exceeded = DependencyResolverResult.DependencyCollection(emptyList(), emptyList()),
            richVersions = DependencyResolverResult.DependencyCollection(emptyList(), emptyList()),
        )

        val resolver = IvyReleaseResolver(githubFetcher = { _, _ -> emptyList() })
        val merged = resolver.resolveUnresolved(
            currentCatalog = catalog,
            result = initialResult,
            libraryRepositories = ivyRepositories(nestedRepo.toURI(), flatRepo.toURI()),
            pluginRepositories = emptyList(),
            moduleVersionSelector = VersionSelectors.PREFER_STABLE,
        )

        val versionsByModule = merged.versionCatalog.libraries.values.associate {
            it.module to (it.version as VersionDefinition.Simple).version
        }
        assertEquals("0.158.0-r1", versionsByModule["org.jetbrains.skiko:skiko-awt"])
        assertEquals("b2c4e10-r1", versionsByModule["org.nullplayer.libmpv:libmpv"])
    }

    @Test
    fun `discovers Ivy rebuilds when Gradle only resolves the current version`() {
        val repositories = ivyRepositories(URI("https://github.com/example-org/library/releases/download"))
        val catalog = VersionCatalogParser().parse(
            """
            [libraries]
            sample = "example.group:sample:1.0.0"

            [plugins]
            sample = { id = "example.plugin", version = "1.0.0" }
            """.trimIndent().asStream()
        )
        val empty = DependencyResolverResult.DependencyCollection(emptyList(), emptyList())
        for ((resolvedVersion, expectedVersion) in listOf("1.0.0" to "2.0.0-r1", "1.5.0" to "1.5.0")) {
            val resolved = catalog.copy(
                libraries = mapOf("sample" to Library("example.group:sample", VersionDefinition.Simple(resolvedVersion))),
                plugins = mapOf("sample" to Plugin("example.plugin", VersionDefinition.Simple(resolvedVersion))),
            )
            val fetcher = GitHubReleasesFetcher { _, _ ->
                listOf(
                    release("2.0.0-r1", "sample-2.0.0-r1.jar", "2026-12-08T00:00:00Z").copy(
                        assetNames = listOf("sample-2.0.0-r1.jar", "example.plugin.gradle.plugin-2.0.0-r1-ivy.xml"),
                    )
                )
            }
            val result = IvyReleaseResolver(fetcher).resolveUnresolved(
                currentCatalog = catalog,
                result = DependencyResolverResult(resolved, empty, empty, empty),
                libraryRepositories = repositories,
                pluginRepositories = repositories,
                moduleVersionSelector = VersionSelectors.PREFER_STABLE,
            )

            assertEquals(expectedVersion, (result.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version)
            assertEquals(expectedVersion, (result.versionCatalog.plugins.values.single().version as VersionDefinition.Simple).version)
        }
    }

    @Test
    fun `clears exceeded state for valid classifier-only local ivy versions`() {
        val repo = tempDir.newFolder("libmpv-repo")
        File(repo, "afd3864-r1").mkdirs()
        File(repo, "afd3864-r1/libmpv-afd3864-r1-linux-x64.zip").apply {
            writeText("old")
            setLastModified(1_000_000L)
        }
        File(repo, "b2c4e10-r1").mkdirs()
        File(repo, "b2c4e10-r1/libmpv-b2c4e10-r1-linux-x64.zip").apply {
            writeText("new")
            setLastModified(2_000_000L)
        }

        val catalog = VersionCatalogParser().parse(
            """
            [libraries]
            libmpv = "org.nullplayer.libmpv:libmpv:afd3864-r1"
            """.trimIndent().asStream()
        )
        val initialResult = DependencyResolverResult(
            versionCatalog = VersionCatalog(emptyMap(), emptyMap(), emptyMap(), emptyMap()),
            unresolved = DependencyResolverResult.DependencyCollection(emptyList(), emptyList()),
            exceeded = DependencyResolverResult.DependencyCollection(
                libraries = listOf(Library("org.nullplayer.libmpv:libmpv", VersionDefinition.Simple("b2c4e10-r1"))),
                plugins = emptyList(),
            ),
            richVersions = DependencyResolverResult.DependencyCollection(emptyList(), emptyList()),
        )

        val resolver = IvyReleaseResolver(githubFetcher = { _, _ -> emptyList() })
        val merged = resolver.resolveUnresolved(
            currentCatalog = catalog,
            result = initialResult,
            libraryRepositories = ivyRepositories(repo.toURI()),
            pluginRepositories = emptyList(),
            moduleVersionSelector = VersionSelectors.PREFER_STABLE,
        )

        assertTrue(merged.exceeded.libraries.isEmpty())
        assertEquals(
            "b2c4e10-r1",
            (merged.versionCatalog.libraries.values.single().version as VersionDefinition.Simple).version,
        )
    }

    private fun ivyRepositories(vararg urls: URI): List<IvyRepositorySource> {
        val repositories = ProjectBuilder.builder().build().repositories
        return urls.map { url ->
            checkNotNull(
                IvyRepositorySource.from(
                    repositories.ivy { repository ->
                        repository.url = url
                        repository.patternLayout { layout ->
                            layout.ivy("[revision]/[module]-[revision]-ivy.xml")
                            layout.artifact("[revision]/[artifact]-[revision](-[classifier]).[ext]")
                            layout.artifact("[artifact]-[revision](-[classifier]).[ext]")
                        }
                        repository.metadataSources {
                            it.ivyDescriptor()
                            it.artifact()
                        }
                    }
                )
            )
        }
    }

    private fun resolveSample(
        repositories: List<IvyRepositorySource>,
        githubFetcher: GitHubReleasesFetcher,
        currentVersion: String = "1.0.0",
        explicitGithubRepo: String? = null,
        moduleVersionSelector: ModuleVersionSelector = VersionSelectors.PREFER_STABLE,
    ): DependencyResolverResult {
        val catalog = VersionCatalogParser().parse(
            """
            [libraries]
            sample = "example.group:sample:$currentVersion"
            """.trimIndent().asStream()
        )
        val empty = DependencyResolverResult.DependencyCollection(emptyList(), emptyList())
        return IvyReleaseResolver(githubFetcher).resolveUnresolved(
            currentCatalog = catalog,
            result = DependencyResolverResult(
                versionCatalog = VersionCatalog(emptyMap(), emptyMap(), emptyMap(), emptyMap()),
                unresolved = DependencyResolverResult.DependencyCollection(catalog.libraries.values, emptyList()),
                exceeded = empty,
                richVersions = empty,
            ),
            libraryRepositories = repositories,
            pluginRepositories = emptyList(),
            moduleVersionSelector = moduleVersionSelector,
            explicitGithubRepos = explicitGithubRepo?.let { mapOf("example.group:sample" to it) }.orEmpty(),
        )
    }

    private fun release(tag: String, asset: String, timestamp: String): GitHubRelease = GitHubRelease(
        tagName = tag,
        draft = false,
        prerelease = false,
        publishedAt = timestamp,
        createdAt = timestamp,
        assetNames = listOf(asset),
    )

    private fun String.asStream(): ByteArrayInputStream = ByteArrayInputStream(toByteArray())
}
