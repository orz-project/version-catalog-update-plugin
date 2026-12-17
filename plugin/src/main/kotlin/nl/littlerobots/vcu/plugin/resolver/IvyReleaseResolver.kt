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

import com.fasterxml.jackson.databind.ObjectMapper
import nl.littlerobots.vcu.model.Library
import nl.littlerobots.vcu.model.Plugin
import nl.littlerobots.vcu.model.VersionCatalog
import nl.littlerobots.vcu.model.VersionDefinition
import nl.littlerobots.vcu.model.resolveVersions
import org.gradle.api.artifacts.ModuleIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.DefaultVersionComparator
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.VersionParser
import org.gradle.api.logging.Logger
import java.io.File
import java.io.IOException
import java.io.Serializable
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal data class GitHubRepo(
    val owner: String,
    val repo: String,
)

internal data class GitHubRelease(
    val tagName: String,
    val draft: Boolean,
    val prerelease: Boolean,
    val publishedAt: String?,
    val createdAt: String?,
    val assetNames: List<String>,
) : Serializable

internal fun interface GitHubReleasesFetcher {
    fun fetchReleases(owner: String, repo: String): List<GitHubRelease>
}

internal class DefaultGitHubReleasesFetcher(
    private val token: String? = null,
    private val apiBaseUrl: String = "https://api.github.com",
    private val logger: Logger? = null,
) : GitHubReleasesFetcher {
    private val objectMapper = ObjectMapper()
    private val httpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(15))
        .build()

    override fun fetchReleases(owner: String, repo: String): List<GitHubRelease> {
        if (githubRepo(owner, repo) == null) {
            return emptyList()
        }
        val base = URI.create(apiBaseUrl.trimEnd('/'))
        val requestBuilder = HttpRequest.newBuilder()
            .uri(base.resolve("/repos/$owner/$repo/releases?per_page=100"))
            .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "version-catalog-update-plugin")
            .GET()

        if (base == GITHUB_API_ORIGIN && !token.isNullOrBlank()) {
            try {
                requestBuilder.header("Authorization", "Bearer $token")
            } catch (_: IllegalArgumentException) {
                logger?.warn("GitHub API token is not a valid HTTP header value")
                return emptyList()
            }
        }

        val request = httpClient.sendAsync(requestBuilder.build()) { LimitedReleaseBody() }
        val response = try {
            request.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            request.cancel(true)
            Thread.currentThread().interrupt()
            logger?.warn("Interrupted while querying GitHub releases for $owner/$repo")
            return emptyList()
        } catch (_: TimeoutException) {
            request.cancel(true)
            logger?.warn("Timed out while querying GitHub releases for $owner/$repo")
            return emptyList()
        } catch (_: ExecutionException) {
            logger?.warn("Failed to read the GitHub Releases response for $owner/$repo")
            return emptyList()
        }

        if (response.statusCode() !in 200..299) {
            val remaining = response.headers().firstValue("X-RateLimit-Remaining").orElse(null)
            val rateLimitHint = if ((response.statusCode() == 403 || response.statusCode() == 429) && remaining == "0") {
                " (GitHub API rate limit exceeded; set GITHUB_TOKEN or GH_TOKEN to increase the limit)"
            } else {
                ""
            }
            logger?.warn(
                "Failed to query GitHub releases for $owner/$repo: HTTP ${response.statusCode()}$rateLimitHint"
            )
            return emptyList()
        }

        val root = try {
            objectMapper.readTree(response.body())
        } catch (_: IOException) {
            logger?.warn("Invalid JSON response from GitHub releases for $owner/$repo")
            return emptyList()
        }

        if (root?.isArray != true) {
            return emptyList()
        }

        return root.mapNotNull { node ->
            val tagName = node.path("tag_name").textValue()?.takeIf(::isLiteralVersion) ?: return@mapNotNull null
            val draft = node.path("draft").takeIf { it.isBoolean }?.booleanValue() ?: return@mapNotNull null
            val prerelease = node.path("prerelease").takeIf { it.isBoolean }?.booleanValue() ?: return@mapNotNull null
            val assetNames = node.path("assets")
                .takeIf { it.isArray }
                ?.mapNotNull { asset -> asset.path("name").textValue() }
                .orEmpty()
            GitHubRelease(
                tagName = tagName,
                draft = draft,
                prerelease = prerelease,
                publishedAt = node.path("published_at").textValue(),
                createdAt = node.path("created_at").textValue(),
                assetNames = assetNames,
            )
        }
    }
}

private val GITHUB_API_ORIGIN = URI.create("https://api.github.com")
private const val REQUEST_TIMEOUT_SECONDS = 30L
private const val MAX_RELEASE_BODY_BYTES = 16L * 1024 * 1024

private class LimitedReleaseBody : HttpResponse.BodySubscriber<ByteArray> {
    private val delegate = HttpResponse.BodySubscribers.ofByteArray()
    private lateinit var subscription: Flow.Subscription
    private var remainingBytes = MAX_RELEASE_BODY_BYTES

    override fun getBody(): CompletionStage<ByteArray> = delegate.body

    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        delegate.onSubscribe(subscription)
    }

    override fun onNext(buffers: List<ByteBuffer>) {
        remainingBytes -= buffers.sumOf { it.remaining().toLong() }
        if (remainingBytes < 0) {
            delegate.onError(IOException("GitHub Releases response exceeded its size limit"))
            subscription.cancel()
        } else {
            delegate.onNext(buffers)
        }
    }

    override fun onError(throwable: Throwable) = delegate.onError(throwable)

    override fun onComplete() = delegate.onComplete()
}

internal class IvyReleaseResolver(
    private val githubFetcher: GitHubReleasesFetcher,
    private val logger: Logger? = null,
) {
    private val releaseCache = mutableMapOf<GitHubRepo, List<GitHubRelease>>()

    fun resolveUnresolved(
        currentCatalog: VersionCatalog,
        result: DependencyResolverResult,
        libraryRepositories: List<IvyRepositorySource>,
        pluginRepositories: List<IvyRepositorySource>,
        moduleVersionSelector: ModuleVersionSelector,
        explicitGithubRepos: Map<String, String> = emptyMap(),
    ): DependencyResolverResult {
        val resolvedCatalog = currentCatalog.resolveVersions()
        val libraryCandidates = resolveLibraryCandidates(resolvedCatalog, result, explicitGithubRepos)
        val pluginCandidates = resolvePluginCandidates(resolvedCatalog, result, explicitGithubRepos)
        if (libraryCandidates.isEmpty() &&
            pluginCandidates.isEmpty() &&
            result.exceeded.libraries.isEmpty() &&
            result.exceeded.plugins.isEmpty()
        ) {
            return result
        }

        val updatedLibraries = result.versionCatalog.libraries.toMutableMap()
        val updatedPlugins = result.versionCatalog.plugins.toMutableMap()
        val remainingUnresolvedLibraries = result.unresolved.libraries.toMutableList()
        val remainingUnresolvedPlugins = result.unresolved.plugins.toMutableList()
        val remainingExceededLibraries = result.exceeded.libraries.toMutableList()
        val remainingExceededPlugins = result.exceeded.plugins.toMutableList()
        val richLibraries = result.richVersions.libraries.toMutableList()
        val richPlugins = result.richVersions.plugins.toMutableList()

        for (library in libraryCandidates) {
            val catalogLibrary = resolvedCatalog.libraries.values.firstOrNull { it.module == library.module } ?: continue
            val currentVersion = when (val version = catalogLibrary.version) {
                is VersionDefinition.Simple -> version.version
                is VersionDefinition.Condition -> ""
                else -> continue
            }

            val newVersion = resolveArtifactVersion(
                group = catalogLibrary.group,
                artifactName = catalogLibrary.name,
                currentVersion = currentVersion,
                repositories = libraryRepositories,
                explicitRepoSpec = explicitGithubRepos[catalogLibrary.module],
                moduleVersionSelector = moduleVersionSelector,
            ) ?: continue

            remainingUnresolvedLibraries.removeAll { it.module == catalogLibrary.module }
            remainingExceededLibraries.removeAll { it.module == catalogLibrary.module }
            if (catalogLibrary.version.isRichVersion()) {
                val existingVersion = (catalogLibrary.version as? VersionDefinition.Simple)?.version
                if (newVersion != existingVersion && richLibraries.none { it.module == catalogLibrary.module }) {
                    richLibraries.add(Library(catalogLibrary.module, VersionDefinition.Simple(newVersion)))
                }
            } else {
                val tomlKey = catalogLibrary.module.replace(".", "-")
                updatedLibraries.entries.removeAll { it.value.module == catalogLibrary.module }
                updatedLibraries[tomlKey] = Library(catalogLibrary.module, VersionDefinition.Simple(newVersion))
            }
        }

        for (exceededLibrary in result.exceeded.libraries) {
            val catalogLibrary = resolvedCatalog.libraries.values.firstOrNull { it.module == exceededLibrary.module } ?: continue
            val currentVersion = (catalogLibrary.version as? VersionDefinition.Simple)?.version ?: continue
            val explicitRepoSpec = explicitGithubRepos[catalogLibrary.module]
            if (!hasArtifactVersion(catalogLibrary.group, catalogLibrary.name, currentVersion, libraryRepositories, explicitRepoSpec)) {
                continue
            }
            remainingExceededLibraries.removeAll { it.module == catalogLibrary.module }
            val newVersion = resolveArtifactVersion(
                group = catalogLibrary.group,
                artifactName = catalogLibrary.name,
                currentVersion = currentVersion,
                repositories = libraryRepositories,
                explicitRepoSpec = explicitRepoSpec,
                moduleVersionSelector = moduleVersionSelector,
            ) ?: continue
            if (catalogLibrary.version.isRichVersion()) {
                if (newVersion != currentVersion && richLibraries.none { it.module == catalogLibrary.module }) {
                    richLibraries.add(Library(catalogLibrary.module, VersionDefinition.Simple(newVersion)))
                }
            } else {
                val tomlKey = catalogLibrary.module.replace(".", "-")
                updatedLibraries.entries.removeAll { it.value.module == catalogLibrary.module }
                updatedLibraries[tomlKey] = Library(catalogLibrary.module, VersionDefinition.Simple(newVersion))
            }
        }

        for (plugin in pluginCandidates) {
            val catalogPlugin = resolvedCatalog.plugins.values.firstOrNull { it.id == plugin.id } ?: continue
            val currentVersion = when (val version = catalogPlugin.version) {
                is VersionDefinition.Simple -> version.version
                is VersionDefinition.Condition -> ""
                else -> continue
            }

            val newVersion = resolveArtifactVersion(
                group = catalogPlugin.id,
                artifactName = "${catalogPlugin.id}.gradle.plugin",
                currentVersion = currentVersion,
                repositories = pluginRepositories,
                explicitRepoSpec = explicitGithubRepos[catalogPlugin.id],
                moduleVersionSelector = moduleVersionSelector,
            ) ?: continue

            remainingUnresolvedPlugins.removeAll { it.id == catalogPlugin.id }
            remainingExceededPlugins.removeAll { it.id == catalogPlugin.id }
            if (catalogPlugin.version.isRichVersion()) {
                val existingVersion = (catalogPlugin.version as? VersionDefinition.Simple)?.version
                if (newVersion != existingVersion && richPlugins.none { it.id == catalogPlugin.id }) {
                    richPlugins.add(Plugin(catalogPlugin.id, VersionDefinition.Simple(newVersion)))
                }
            } else {
                updatedPlugins.entries.removeAll { it.value.id == catalogPlugin.id }
                updatedPlugins[catalogPlugin.id] = Plugin(catalogPlugin.id, VersionDefinition.Simple(newVersion))
            }
        }

        for (exceededPlugin in result.exceeded.plugins) {
            val catalogPlugin = resolvedCatalog.plugins.values.firstOrNull { it.id == exceededPlugin.id } ?: continue
            val currentVersion = (catalogPlugin.version as? VersionDefinition.Simple)?.version ?: continue
            val explicitRepoSpec = explicitGithubRepos[catalogPlugin.id]
            val artifactName = "${catalogPlugin.id}.gradle.plugin"
            if (!hasArtifactVersion(catalogPlugin.id, artifactName, currentVersion, pluginRepositories, explicitRepoSpec)) {
                continue
            }
            remainingExceededPlugins.removeAll { it.id == catalogPlugin.id }
            val newVersion = resolveArtifactVersion(
                group = catalogPlugin.id,
                artifactName = artifactName,
                currentVersion = currentVersion,
                repositories = pluginRepositories,
                explicitRepoSpec = explicitRepoSpec,
                moduleVersionSelector = moduleVersionSelector,
            ) ?: continue
            if (catalogPlugin.version.isRichVersion()) {
                if (newVersion != currentVersion && richPlugins.none { it.id == catalogPlugin.id }) {
                    richPlugins.add(Plugin(catalogPlugin.id, VersionDefinition.Simple(newVersion)))
                }
            } else {
                updatedPlugins.entries.removeAll { it.value.id == catalogPlugin.id }
                updatedPlugins[catalogPlugin.id] = Plugin(catalogPlugin.id, VersionDefinition.Simple(newVersion))
            }
        }

        return DependencyResolverResult(
            versionCatalog = result.versionCatalog.copy(
                libraries = updatedLibraries,
                plugins = updatedPlugins,
            ),
            unresolved = DependencyResolverResult.DependencyCollection(
                libraries = remainingUnresolvedLibraries,
                plugins = remainingUnresolvedPlugins,
            ),
            exceeded = DependencyResolverResult.DependencyCollection(
                libraries = remainingExceededLibraries,
                plugins = remainingExceededPlugins,
            ),
            richVersions = DependencyResolverResult.DependencyCollection(
                libraries = richLibraries,
                plugins = richPlugins,
            ),
        )
    }

    private fun resolveLibraryCandidates(
        resolvedCatalog: VersionCatalog,
        result: DependencyResolverResult,
        explicitGithubRepos: Map<String, String>,
    ): List<Library> {
        val byModule = linkedMapOf<String, Library>()
        result.unresolved.libraries.forEach { byModule[it.module] = it }
        for (library in resolvedCatalog.libraries.values) {
            val resolved = result.versionCatalog.libraries.values.firstOrNull { it.module == library.module }
            if (resolved?.version == library.version) {
                byModule[library.module] = library
            }
        }
        for (key in explicitGithubRepos.keys) {
            if (':' in key && byModule[key] == null) {
                resolvedCatalog.libraries.values.firstOrNull { it.module == key }?.let { lib ->
                    if (result.versionCatalog.libraries.values.none { it.module == key }) {
                        byModule[key] = lib
                    }
                }
            }
        }
        return byModule.values.toList()
    }

    private fun resolvePluginCandidates(
        resolvedCatalog: VersionCatalog,
        result: DependencyResolverResult,
        explicitGithubRepos: Map<String, String>,
    ): List<Plugin> {
        val byId = linkedMapOf<String, Plugin>()
        result.unresolved.plugins.forEach { byId[it.id] = it }
        for (plugin in resolvedCatalog.plugins.values) {
            val resolved = result.versionCatalog.plugins.values.firstOrNull { it.id == plugin.id }
            if (resolved?.version == plugin.version) {
                byId[plugin.id] = plugin
            }
        }
        for (key in explicitGithubRepos.keys) {
            if (':' !in key && byId[key] == null) {
                resolvedCatalog.plugins.values.firstOrNull { it.id == key }?.let { plugin ->
                    if (result.versionCatalog.plugins.values.none { it.id == key }) {
                        byId[key] = plugin
                    }
                }
            }
        }
        return byId.values.toList()
    }

    private fun hasArtifactVersion(
        group: String,
        artifactName: String,
        version: String,
        repositories: List<IvyRepositorySource>,
        explicitRepoSpec: String?,
    ): Boolean {
        if (!isLiteralVersion(version)) {
            return false
        }
        return eligibleRepositories(repositories, group, artifactName, explicitRepoSpec).any { repository ->
            if (!repository.includes(group, artifactName, version)) {
                return@any false
            }
            val githubRepo = parseGitHubReleaseDownloadUri(repository.uri)
            if (githubRepo != null) {
                releasesFor(githubRepo).any {
                    !it.draft && findMatchingReleaseVersion(it, repository, group, artifactName) == version
                }
            } else {
                repository.uri.localDirectory()?.let {
                    localDirHasVersion(it, repository, group, artifactName, version)
                } == true
            }
        }
    }

    private fun localDirHasVersion(
        dir: File,
        repository: IvyRepositorySource,
        group: String,
        artifactName: String,
        version: String,
    ): Boolean {
        if (!dir.isDirectory) {
            return false
        }
        val nestedDir = File(dir, version)
        if (Files.isDirectory(nestedDir.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            nestedDir.listFiles().orEmpty().any { file -> file.matchesArtifact(repository, group, artifactName, version) }
        ) {
            return true
        }
        return dir.listFiles().orEmpty().any { file -> file.matchesArtifact(repository, group, artifactName, version) }
    }

    private fun resolveArtifactVersion(
        group: String,
        artifactName: String,
        currentVersion: String,
        repositories: List<IvyRepositorySource>,
        explicitRepoSpec: String?,
        moduleVersionSelector: ModuleVersionSelector,
    ): String? {
        for (repository in eligibleRepositories(repositories, group, artifactName, explicitRepoSpec)) {
            val githubRepo = parseGitHubReleaseDownloadUri(repository.uri)
            val resolved = if (githubRepo != null) {
                resolveFromGitHubRepo(
                    repo = githubRepo,
                    repository = repository,
                    group = group,
                    artifactName = artifactName,
                    currentVersion = currentVersion,
                    moduleVersionSelector = moduleVersionSelector,
                )
            } else {
                val dir = repository.uri.localDirectory() ?: continue
                resolveFromLocalDirectory(
                    dir = dir,
                    repository = repository,
                    group = group,
                    artifactName = artifactName,
                    currentVersion = currentVersion,
                    moduleVersionSelector = moduleVersionSelector,
                )
            }
            if (resolved != null) {
                return resolved
            }
        }
        return null
    }

    private fun eligibleRepositories(
        repositories: List<IvyRepositorySource>,
        group: String,
        artifactName: String,
        explicitRepoSpec: String?,
    ): List<IvyRepositorySource> {
        val explicitRepo = explicitRepoSpec?.let(::parseExplicitGitHubRepo)
        if (explicitRepoSpec != null && explicitRepo == null) {
            logger?.warn("Invalid GitHub repository mapping for $group:$artifactName (expected 'owner/repo')")
            return emptyList()
        }
        val eligible = repositories.filter { repository ->
            repository.includes(group, artifactName, null) &&
                (explicitRepo == null || parseGitHubReleaseDownloadUri(repository.uri) == explicitRepo)
        }
        if (explicitRepo != null && eligible.isEmpty()) {
            logger?.warn("GitHub repository mapping for $group:$artifactName is outside the configured Ivy repositories for this module")
        }
        return eligible
    }

    private fun releasesFor(repo: GitHubRepo): List<GitHubRelease> = releaseCache.getOrPut(repo) {
        githubFetcher.fetchReleases(repo.owner, repo.repo)
    }

    private fun resolveFromGitHubRepo(
        repo: GitHubRepo,
        repository: IvyRepositorySource,
        group: String,
        artifactName: String,
        currentVersion: String,
        moduleVersionSelector: ModuleVersionSelector,
    ): String? {
        val orderedReleases = releasesFor(repo)
            .withIndex()
            .filter { !it.value.draft }
            .sortedWith(
                compareByDescending<IndexedValue<GitHubRelease>> {
                    it.value.publishedAt ?: it.value.createdAt ?: ""
                }.thenBy { it.index }
            )
            .map { it.value }

        for (release in orderedReleases) {
            val candidateVersion = findMatchingReleaseVersion(release, repository, group, artifactName) ?: continue
            if (repository.includes(group, artifactName, candidateVersion) &&
                isVersionAccepted(
                        group = group,
                        artifactName = artifactName,
                        candidateVersion = candidateVersion,
                        currentVersion = currentVersion,
                        isPrerelease = release.prerelease,
                        moduleVersionSelector = moduleVersionSelector,
                    )
            ) {
                return candidateVersion
            }
        }
        return null
    }

    private fun findMatchingReleaseVersion(
        release: GitHubRelease,
        repository: IvyRepositorySource,
        group: String,
        artifactName: String,
    ): String? {
        val tag = release.tagName
        val candidates = if (tag.startsWith("v") && tag.length > 1) {
            listOf(tag, tag.removePrefix("v"))
        } else {
            listOf(tag)
        }
        return candidates.firstOrNull { version ->
            isLiteralVersion(version) && release.assetNames.any { asset ->
                val location = URI(
                    repository.uri.scheme,
                    repository.uri.authority,
                    "${repository.uri.path.trimEnd('/')}/${release.tagName}/$asset",
                    null,
                    null,
                )
                extractFlatRevision(asset, artifactName) == version &&
                    repository.matchesArtifact(group, artifactName, version, asset, location)
            }
        }
    }

    private fun resolveFromLocalDirectory(
        dir: File,
        repository: IvyRepositorySource,
        group: String,
        artifactName: String,
        currentVersion: String,
        moduleVersionSelector: ModuleVersionSelector,
    ): String? {
        if (!dir.isDirectory) {
            return null
        }

        val candidatesByVersion = mutableMapOf<String, Long>()
        val children = dir.listFiles().orEmpty()

        for (child in children) {
            if (Files.isDirectory(child.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                val revision = child.name
                if (!isLiteralVersion(revision)) {
                    continue
                }
                val matchingFiles = child.listFiles().orEmpty().filter { file ->
                    file.matchesArtifact(repository, group, artifactName, revision)
                }
                if (matchingFiles.isNotEmpty()) {
                    val newest = matchingFiles.maxOf { it.lastModified() }
                    candidatesByVersion[revision] = maxOf(candidatesByVersion[revision] ?: Long.MIN_VALUE, newest)
                }
            } else if (Files.isRegularFile(child.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                extractFlatRevision(child.name, artifactName)?.takeIf { revision ->
                    child.matchesArtifact(repository, group, artifactName, revision)
                }?.let { revision ->
                    candidatesByVersion[revision] = maxOf(
                        candidatesByVersion[revision] ?: Long.MIN_VALUE,
                        child.lastModified(),
                    )
                }
            }
        }

        val sortedCandidates = candidatesByVersion.entries
            .sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenByDescending { it.key })

        for (candidate in sortedCandidates) {
            val version = candidate.key
            if (repository.includes(group, artifactName, version) &&
                isVersionAccepted(
                        group = group,
                        artifactName = artifactName,
                        candidateVersion = version,
                        currentVersion = currentVersion,
                        isPrerelease = false,
                        moduleVersionSelector = moduleVersionSelector,
                    )
            ) {
                return version
            }
        }
        return null
    }

    private fun File.matchesArtifact(
        repository: IvyRepositorySource,
        group: String,
        artifactName: String,
        version: String,
    ): Boolean =
        Files.isRegularFile(toPath(), LinkOption.NOFOLLOW_LINKS) &&
            extractFlatRevision(name, artifactName) == version &&
            repository.matchesArtifact(group, artifactName, version, name, toURI())

    private fun URI.localDirectory(): File? {
        if (!scheme.equals("file", ignoreCase = true) || isOpaque || rawAuthority != null ||
            rawQuery != null || rawFragment != null
        ) {
            return null
        }
        return runCatching { File(this) }.getOrNull()
    }

    private fun isVersionAccepted(
        group: String,
        artifactName: String,
        candidateVersion: String,
        currentVersion: String,
        isPrerelease: Boolean,
        moduleVersionSelector: ModuleVersionSelector,
    ): Boolean {
        if (isNumberedDowngrade(currentVersion, candidateVersion)) {
            return false
        }
        // Configuration-cache deserialization reconstructs the built-in selector instances.
        return when {
            moduleVersionSelector.javaClass == VersionSelectors.LATEST.javaClass -> true
            moduleVersionSelector.javaClass == VersionSelectors.STABLE.javaClass -> {
                !isPrerelease && !hasUnstableKeyword(candidateVersion)
            }
            moduleVersionSelector.javaClass == VersionSelectors.PREFER_STABLE.javaClass -> {
                val candidateStable = !isPrerelease && !hasUnstableKeyword(candidateVersion)
                candidateStable || hasUnstableKeyword(currentVersion)
            }
            else -> {
                val componentId = IvyModuleComponentIdentifier(
                    groupName = group,
                    moduleName = artifactName,
                    versionName = candidateVersion,
                )
                moduleVersionSelector.select(ModuleVersionCandidate(componentId, currentVersion))
            }
        }
    }

    companion object {
        private val UNSTABLE_KEYWORD_REGEX = Regex(
            "(^|[._-])(alpha|beta|rc|snapshot|dev|preview|nightly|canary|m\\d+)([._-]|\\d|\$)",
            RegexOption.IGNORE_CASE,
        )
        private val CLASSIFIER_ARCHIVE_REGEX = Regex(
            "-(android|linux|windows|macos|darwin|osx)-[A-Za-z0-9_-]+\\.(zip|tar\\.gz|tgz|jar|aar)$",
            RegexOption.IGNORE_CASE,
        )
        private val ARTIFACT_SUFFIXES = listOf("-ivy.xml", ".jar", ".aar", ".pom", ".module", ".zip", ".tar.gz", ".tgz")
        private val GITHUB_REPO_PATH = Regex("/([^/]+)/([^/]+)/?")
        private val GITHUB_DOWNLOAD_PATH = Regex("/([^/]+)/([^/]+)/releases/download/?")

        internal fun parseGitHubReleaseDownloadUri(uri: URI): GitHubRepo? =
            uri.githubPath()?.let { parseGitHubRepoPath(it, GITHUB_DOWNLOAD_PATH) }

        internal fun parseExplicitGitHubRepo(spec: String): GitHubRepo? {
            val trimmed = spec.trim()
            val path = if (trimmed.startsWith("https://", ignoreCase = true)) {
                runCatching { URI.create(trimmed).githubPath() }.getOrNull() ?: return null
            } else {
                "/$trimmed"
            }
            return parseGitHubRepoPath(path, GITHUB_REPO_PATH)
        }

        private fun URI.githubPath(): String? = rawPath?.takeIf {
            scheme.equals("https", ignoreCase = true) &&
                (
                    rawAuthority.equals("github.com", ignoreCase = true) ||
                        rawAuthority.equals("github.com:443", ignoreCase = true)
                    ) &&
                rawQuery == null && rawFragment == null
        }

        private fun parseGitHubRepoPath(path: String, pattern: Regex): GitHubRepo? {
            val match = pattern.matchEntire(path) ?: return null
            return githubRepo(match.groupValues[1], match.groupValues[2])
        }

        internal fun extractFlatRevision(fileName: String, artifactName: String): String? {
            val prefix = "$artifactName-"
            if (!fileName.startsWith(prefix)) {
                return null
            }
            val rest = fileName.removePrefix(prefix)
            if (rest.endsWith("-sources.jar") || rest.endsWith("-javadoc.jar")) {
                return null
            }
            val classifier = CLASSIFIER_ARCHIVE_REGEX.find(rest)
            val version = if (classifier != null) {
                rest.substring(0, classifier.range.first)
            } else {
                val suffix = ARTIFACT_SUFFIXES.firstOrNull { rest.endsWith(it) } ?: return null
                rest.removeSuffix(suffix)
            }
            return version.takeIf(::isLiteralVersion)
        }

        private fun hasUnstableKeyword(version: String): Boolean = UNSTABLE_KEYWORD_REGEX.containsMatchIn(version)
    }
}

private val GITHUB_OWNER = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?")
private val GITHUB_REPOSITORY = Regex("[A-Za-z0-9_.-]{1,100}")
private val LITERAL_VERSION = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,254}")
private val NUMBERED_VERSION = Regex("v?(\\d+(?:\\.\\d+)+)(?:-r(\\d+))?(?:[A-Za-z._+-].*)?", RegexOption.IGNORE_CASE)
private val REBUILD_VERSION = Regex("([a-f0-9]{7,40})-r(\\d+)", RegexOption.IGNORE_CASE)

private fun githubRepo(owner: String, repository: String): GitHubRepo? {
    if (!GITHUB_OWNER.matches(owner) || !GITHUB_REPOSITORY.matches(repository) ||
        repository == "." || repository == ".."
    ) {
        return null
    }
    return GitHubRepo(owner.lowercase(Locale.ROOT), repository.lowercase(Locale.ROOT))
}

private fun isLiteralVersion(version: String): Boolean =
    LITERAL_VERSION.matches(version) && !version.endsWith("+") && !version.startsWith("latest.", ignoreCase = true)

private fun isNumberedDowngrade(current: String, candidate: String): Boolean {
    if (!isLiteralVersion(current)) {
        return false
    }
    val currentRebuild = REBUILD_VERSION.matchEntire(current)
    val candidateRebuild = REBUILD_VERSION.matchEntire(candidate)
    if (currentRebuild != null && candidateRebuild != null &&
        currentRebuild.groupValues[1].equals(candidateRebuild.groupValues[1], ignoreCase = true)
    ) {
        return candidateRebuild.groupValues[2].toBigInteger() < currentRebuild.groupValues[2].toBigInteger()
    }
    val currentNumbered = NUMBERED_VERSION.matchEntire(current) ?: return false
    val candidateNumbered = NUMBERED_VERSION.matchEntire(candidate) ?: return false
    val currentParts = currentNumbered.groupValues[1].split('.')
    val candidateParts = candidateNumbered.groupValues[1].split('.')
    for (index in 0 until maxOf(currentParts.size, candidateParts.size)) {
        val currentPart = currentParts.getOrElse(index) { "0" }.toBigInteger()
        val candidatePart = candidateParts.getOrElse(index) { "0" }.toBigInteger()
        if (candidatePart != currentPart) {
            return candidatePart < currentPart
        }
    }
    val currentRevision = currentNumbered.groupValues[2].ifEmpty { "0" }.toBigInteger()
    val candidateRevision = candidateNumbered.groupValues[2].ifEmpty { "0" }.toBigInteger()
    if (candidateRevision != currentRevision) {
        return candidateRevision < currentRevision
    }
    val parser = VersionParser()
    return DefaultVersionComparator().asVersionComparator().compare(
        parser.transform(candidate.removePrefix("v")),
        parser.transform(current.removePrefix("v")),
    ) < 0
}

internal class IvyModuleComponentIdentifier(
    private val groupName: String,
    private val moduleName: String,
    private val versionName: String,
) : ModuleComponentIdentifier {
    override fun getDisplayName(): String = "$groupName:$moduleName:$versionName"

    override fun getGroup(): String = groupName

    override fun getModule(): String = moduleName

    override fun getVersion(): String = versionName

    override fun getModuleIdentifier(): ModuleIdentifier = object : ModuleIdentifier {
        override fun getGroup(): String = groupName

        override fun getName(): String = moduleName
    }
}

private fun VersionDefinition.isRichVersion(): Boolean =
    when (this) {
        is VersionDefinition.Simple -> version.contains("[")
        is VersionDefinition.Condition -> true
        else -> false
    }
