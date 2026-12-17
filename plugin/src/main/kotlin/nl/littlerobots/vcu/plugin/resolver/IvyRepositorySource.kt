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

import org.gradle.api.Action
import org.gradle.api.artifacts.ModuleIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.repositories.IvyArtifactRepository
import org.gradle.api.internal.artifacts.repositories.ArtifactResolutionDetails
import org.gradle.api.internal.artifacts.repositories.ContentFilteringRepository
import org.gradle.api.internal.artifacts.repositories.DefaultIvyArtifactRepository
import org.gradle.api.internal.artifacts.repositories.descriptor.IvyRepositoryDescriptor
import org.gradle.api.internal.artifacts.repositories.resolver.IvyResourcePattern
import org.gradle.api.internal.artifacts.repositories.resolver.M2ResourcePattern
import org.gradle.api.internal.artifacts.repositories.resolver.ResourcePattern
import org.gradle.internal.component.external.model.DefaultModuleComponentArtifactMetadata
import org.gradle.internal.component.model.DefaultIvyArtifactName
import java.net.URI

internal class IvyRepositorySource private constructor(
    val uri: URI,
    private val filter: Action<in ArtifactResolutionDetails>?,
    private val metadataPatterns: List<String>,
    private val artifactPatterns: List<String>,
    private val m2Compatible: Boolean,
    private val ivyDescriptorEnabled: Boolean,
    private val gradleMetadataEnabled: Boolean,
    private val artifactEnabled: Boolean,
) {
    fun includes(group: String, module: String, version: String?): Boolean {
        if (filter == null) {
            return true
        }
        val details = IvyArtifactResolutionDetails(group, module, version)
        filter.execute(details)
        return details.included
    }

    fun matchesArtifact(group: String, module: String, version: String, fileName: String, location: URI): Boolean {
        val descriptor = fileName == "$module-$version-ivy.xml"
        val patterns = if (descriptor) metadataPatterns else artifactPatterns
        val artifact = if (descriptor) {
            if (!ivyDescriptorEnabled) {
                return false
            }
            DefaultIvyArtifactName("ivy", "ivy", "xml")
        } else {
            val prefix = "$module-$version"
            if (!fileName.startsWith(prefix)) {
                return false
            }
            val suffix = fileName.removePrefix(prefix)
            val extension = suffix.substringAfter('.', "")
            if (extension.isEmpty() ||
                !(artifactEnabled || (gradleMetadataEnabled && suffix == ".module"))
            ) {
                return false
            }
            val classifier = suffix.substringBefore('.').removePrefix("-").ifEmpty { null }
            DefaultIvyArtifactName(module, extension, extension, classifier)
        }
        val metadata = DefaultModuleComponentArtifactMetadata(
            IvyModuleComponentIdentifier(group, module, version),
            artifact,
        )
        return patterns.any { pattern ->
            val absolute = URI.create(pattern.replace("[", "%5B").replace("]", "%5D"))
            val origin = URI(absolute.scheme, absolute.authority, "/", null, null)
            val path = absolute.path.removePrefix("/")
            val resource: ResourcePattern = if (m2Compatible) M2ResourcePattern(origin, path) else IvyResourcePattern(origin, path)
            resource.isComplete(metadata) && resource.getLocation(metadata).uri.normalize() == location.normalize()
        }
    }

    companion object {
        fun from(repository: IvyArtifactRepository): IvyRepositorySource? {
            val uri = repository.url ?: return null
            // Gradle exposes the aggregate content predicate, including exclusive content, through this interface.
            val filtering = repository as? ContentFilteringRepository ?: return null
            // Configuration and attribute restrictions cannot be evaluated for a catalog-wide lookup.
            if (!filtering.includedConfigurations.isNullOrEmpty() ||
                !filtering.excludedConfigurations.isNullOrEmpty() ||
                !filtering.requiredAttributes.isNullOrEmpty()
            ) {
                return null
            }
            val descriptor = (repository as? DefaultIvyArtifactRepository)?.descriptor ?: return null
            val sources = repository.metadataSources
            return IvyRepositorySource(
                uri = uri,
                filter = filtering.contentFilter,
                metadataPatterns = descriptor.patterns("getMetadataResources"),
                artifactPatterns = descriptor.patterns("getArtifactResources"),
                m2Compatible = descriptor.isM2Compatible,
                ivyDescriptorEnabled = sources.isIvyDescriptorEnabled,
                gradleMetadataEnabled = sources.isGradleMetadataEnabled,
                artifactEnabled = sources.isArtifactEnabled,
            )
        }
    }
}

private fun IvyRepositoryDescriptor.patterns(getter: String): List<String> {
    // Gradle's compile-time API relocates the Guava return type of these getters.
    val resources = javaClass.getMethod(getter).invoke(this) as Iterable<*>
    return resources.map { (it as ResourcePattern).pattern }
}

private class IvyArtifactResolutionDetails(
    group: String,
    module: String,
    private val version: String?,
) : ArtifactResolutionDetails {
    private val candidate = IvyModuleComponentIdentifier(group, module, version.orEmpty())
    var included = true
        private set

    override fun getModuleId(): ModuleIdentifier = candidate.moduleIdentifier

    override fun getComponentId(): ModuleComponentIdentifier? = candidate.takeIf { version != null }

    override fun isVersionListing(): Boolean = version == null

    override fun notFound() {
        included = false
    }
}
