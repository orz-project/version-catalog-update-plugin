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
import org.gradle.api.ActionConfiguration
import org.gradle.api.GradleException
import org.gradle.api.artifacts.dsl.RepositoryHandler
import org.gradle.api.artifacts.repositories.ArtifactRepository
import org.gradle.api.artifacts.repositories.AuthenticationSupported
import org.gradle.api.artifacts.repositories.FlatDirectoryArtifactRepository
import org.gradle.api.artifacts.repositories.IvyArtifactRepository
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.artifacts.repositories.MetadataSupplierAware
import org.gradle.api.artifacts.repositories.PasswordCredentials
import org.gradle.api.artifacts.repositories.RepositoryContentDescriptor
import org.gradle.api.attributes.Attribute
import org.gradle.api.credentials.AwsCredentials
import org.gradle.api.credentials.Credentials
import org.gradle.api.credentials.HttpHeaderCredentials
import org.gradle.api.internal.DefaultActionConfiguration
import org.gradle.api.internal.artifacts.repositories.ArtifactRepositoryInternal
import org.gradle.api.internal.artifacts.repositories.ContentFilteringRepository
import org.gradle.api.internal.artifacts.repositories.DefaultIvyArtifactRepository
import org.gradle.api.internal.artifacts.repositories.DefaultMavenArtifactRepository
import org.gradle.api.internal.artifacts.repositories.DefaultMavenLocalArtifactRepository
import org.gradle.api.internal.artifacts.repositories.resolver.ResourcePattern
import org.gradle.api.internal.provider.MappingProvider
import org.gradle.api.provider.ProviderFactory
import org.gradle.authentication.Authentication
import org.gradle.internal.artifacts.repositories.AuthenticationSupportedInternal
import org.gradle.internal.authentication.AuthenticationInternal
import java.io.File
import java.io.Serializable
import java.net.URI

/** Repository declarations needed to create a fresh resolver after restoring the configuration cache. */
internal class RepositoryConfiguration private constructor(
    private val name: String,
    private val kind: RepositoryKind,
    private val url: URI?,
    private val allowInsecureProtocol: Boolean,
    private val artifactUrls: List<URI>,
    private val directories: List<File>,
    private val metadataSources: List<String>,
    private val artifactPatterns: List<String>,
    private val ivyPatterns: List<String>,
    private val m2Compatible: Boolean,
    private val credentials: RepositoryCredentials?,
    private val authentication: List<RepositoryAuthentication>,
    private val content: RepositoryContent,
    private val metadataRules: List<RepositoryMetadataRule>,
) : Serializable {
    fun addTo(handler: RepositoryHandler): ArtifactRepository {
        val repository = when (kind) {
            RepositoryKind.MAVEN, RepositoryKind.MAVEN_LOCAL -> {
                val configure = Action<MavenArtifactRepository> { maven ->
                    maven.name = name
                    maven.url = checkNotNull(url)
                    maven.isAllowInsecureProtocol = allowInsecureProtocol
                    if (artifactUrls.isNotEmpty()) maven.setArtifactUrls(artifactUrls)
                    maven.metadataSources { sources ->
                        metadataSources.forEach { method ->
                            MavenArtifactRepository.MetadataSources::class.java.getMethod(method).invoke(sources)
                        }
                    }
                }
                if (kind == RepositoryKind.MAVEN_LOCAL) handler.mavenLocal(configure) else handler.maven(configure)
            }
            RepositoryKind.IVY -> handler.ivy { ivy ->
                ivy.name = name
                url?.let(ivy::setUrl)
                ivy.isAllowInsecureProtocol = allowInsecureProtocol
                ivy.patternLayout { layout ->
                    layout.setM2compatible(m2Compatible)
                }
                artifactPatterns.forEach(ivy::artifactPattern)
                ivyPatterns.forEach(ivy::ivyPattern)
                ivy.metadataSources { sources ->
                    metadataSources.forEach { method ->
                        IvyArtifactRepository.MetadataSources::class.java.getMethod(method).invoke(sources)
                    }
                }
            }
            RepositoryKind.FLAT_DIR -> handler.flatDir { flat ->
                flat.name = name
                flat.setDirs(directories)
            }
        }
        if (repository is AuthenticationSupported) {
            credentials?.applyTo(repository)
            authentication.forEach { scheme -> repository.authentication.create(scheme.name, scheme.type) }
        }
        content.applyTo(repository)
        metadataRules.forEach { it.applyTo(repository as MetadataSupplierAware) }
        return repository
    }

    companion object {
        fun from(repository: ArtifactRepository): RepositoryConfiguration {
            // Plugin resolution wraps repositories and maintains a separate effective content descriptor.
            val definition = if (repository.javaClass.name == "org.gradle.plugin.use.internal.PluginArtifactRepository") {
                repository.readField("delegate") as ArtifactRepository
            } else {
                repository
            }
            val kind = when (definition) {
                is DefaultMavenLocalArtifactRepository -> RepositoryKind.MAVEN_LOCAL
                is MavenArtifactRepository -> RepositoryKind.MAVEN
                is IvyArtifactRepository -> RepositoryKind.IVY
                is FlatDirectoryArtifactRepository -> RepositoryKind.FLAT_DIR
                else -> throw GradleException("Unsupported repository type for ${repository.name}: ${repository.javaClass.name}")
            }
            val maven = definition as? MavenArtifactRepository
            val ivy = definition as? IvyArtifactRepository
            val descriptor = (ivy as? DefaultIvyArtifactRepository)?.descriptor
            val artifactUrls = (maven as? DefaultMavenArtifactRepository)?.readField("additionalUrls") as? Iterable<*>
            val authenticated = definition as? AuthenticationSupportedInternal
            return RepositoryConfiguration(
                name = repository.name,
                kind = kind,
                url = maven?.url ?: ivy?.url,
                allowInsecureProtocol = maven?.isAllowInsecureProtocol ?: ivy?.isAllowInsecureProtocol ?: false,
                artifactUrls = artifactUrls?.map { it as URI }.orEmpty(),
                directories = (definition as? FlatDirectoryArtifactRepository)?.dirs?.toList().orEmpty(),
                metadataSources = when {
                    maven != null -> enabledMetadataSources(maven.metadataSources, MavenArtifactRepository.MetadataSources::class.java)
                    ivy != null -> enabledMetadataSources(ivy.metadataSources, IvyArtifactRepository.MetadataSources::class.java)
                    else -> emptyList()
                },
                artifactPatterns = descriptor?.resourcePatterns("getArtifactResources").orEmpty(),
                ivyPatterns = descriptor?.resourcePatterns("getMetadataResources").orEmpty(),
                m2Compatible = descriptor?.isM2Compatible ?: false,
                credentials = authenticated?.let { RepositoryCredentials.from(it, definition.name) },
                authentication = (definition as? AuthenticationSupported)?.authentication?.map { scheme ->
                    RepositoryAuthentication(scheme.name, (scheme as AuthenticationInternal).type)
                }.orEmpty(),
                content = RepositoryContent.from(repository, maven != null),
                metadataRules = if (definition is MetadataSupplierAware) RepositoryMetadataRule.from(definition) else emptyList(),
            )
        }
    }
}

private enum class RepositoryKind { MAVEN, MAVEN_LOCAL, IVY, FLAT_DIR }

private fun enabledMetadataSources(sources: Any, type: Class<*>): List<String> =
    type.methods.filter { it.name.startsWith("is") && it.invoke(sources) == true }.map { getter ->
        getter.name.removePrefix("is").removeSuffix("Enabled").replaceFirstChar(Char::lowercaseChar)
    }

private fun Any.resourcePatterns(getter: String): List<String> {
    // Gradle's compile-time API relocates the Guava return type of these getters.
    val patterns = javaClass.getMethod(getter).invoke(this) as Iterable<*>
    return patterns.map { (it as ResourcePattern).pattern }
}

private data class RepositoryAuthentication(
    val name: String,
    val type: Class<out Authentication>,
) : Serializable

private data class RepositoryCredentials(
    val type: Class<out Credentials>,
    val values: Map<String, String?>,
    val identity: String? = null,
) : Serializable {
    @Suppress("UNCHECKED_CAST")
    fun applyTo(repository: AuthenticationSupported) {
        if (identity != null) {
            repository.credentials(type)
            val providers = repository.readField("providerFactory") as ProviderFactory
            (repository as AuthenticationSupportedInternal).configuredCredentials.set(
                providers.credentials(type, providers.provider { identity })
            )
            return
        }
        repository.credentials(type as Class<Credentials>) { credentials ->
            values.forEach { (property, value) ->
                type.getMethod("set$property", String::class.java).invoke(credentials, value)
            }
        }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(repository: AuthenticationSupportedInternal, identity: String): RepositoryCredentials? {
            val configured = repository.configuredCredentials
            val supplier = configured.readField("value")
            val provider = (supplier as? MappingProvider<*, *>)?.readField("provider")
            // Preserve Gradle's automatic credential declaration without querying missing private-repository properties.
            if (provider?.javaClass?.name == "org.gradle.api.internal.provider.CredentialsProviderFactory\$InterceptingProvider") {
                val callable = checkNotNull(provider.readField("value"))
                val typeField = callable.javaClass.declaredFields.single { it.type == Class::class.java }
                typeField.isAccessible = true
                val type = typeField.get(callable) as Class<out Credentials>
                return RepositoryCredentials(type, emptyMap(), identity)
            }
            return configured.orNull?.let(::from)
        }

        fun from(credentials: Credentials): RepositoryCredentials = when (credentials) {
            is PasswordCredentials -> RepositoryCredentials(
                PasswordCredentials::class.java,
                mapOf("Username" to credentials.username, "Password" to credentials.password),
            )
            is HttpHeaderCredentials -> RepositoryCredentials(
                HttpHeaderCredentials::class.java,
                mapOf("Name" to credentials.name, "Value" to credentials.value),
            )
            is AwsCredentials -> RepositoryCredentials(
                AwsCredentials::class.java,
                mapOf("AccessKey" to credentials.accessKey, "SecretKey" to credentials.secretKey, "SessionToken" to credentials.sessionToken),
            )
            else -> throw GradleException("Unsupported repository credentials type: ${credentials.javaClass.name}")
        }
    }
}

private data class RepositoryContent(
    val rules: List<RepositoryContentRule>,
    val includedConfigurations: List<String>,
    val excludedConfigurations: List<String>,
    val attributes: List<RepositoryAttribute>,
    val releasesOnly: Boolean,
    val snapshotsOnly: Boolean,
) : Serializable {
    fun applyTo(repository: ArtifactRepository) {
        repository.content { descriptor ->
            rules.forEach { it.applyTo(descriptor) }
            if (includedConfigurations.isNotEmpty()) descriptor.onlyForConfigurations(*includedConfigurations.toTypedArray())
            if (excludedConfigurations.isNotEmpty()) descriptor.notForConfigurations(*excludedConfigurations.toTypedArray())
            attributes.forEach { it.applyTo(descriptor) }
        }
        if (repository is MavenArtifactRepository) {
            repository.mavenContent { descriptor ->
                if (releasesOnly) descriptor.releasesOnly()
                if (snapshotsOnly) descriptor.snapshotsOnly()
            }
        }
    }

    companion object {
        fun from(repository: ArtifactRepository, maven: Boolean): RepositoryContent {
            val descriptor: Any = if (maven) {
                checkNotNull(repository.readField("repositoryContentDescriptor"))
            } else {
                (repository as ArtifactRepositoryInternal).repositoryDescriptorCopy
            }
            val filtering = repository as ContentFilteringRepository
            val rules = listOf("include" to "includeSpecs", "exclude" to "excludeSpecs").flatMap { (prefix, field) ->
                (descriptor.readField(field) as? Iterable<*>)?.map { RepositoryContentRule.from(prefix, checkNotNull(it)) }.orEmpty()
            }
            return RepositoryContent(
                rules,
                filtering.includedConfigurations?.toList().orEmpty(),
                filtering.excludedConfigurations?.toList().orEmpty(),
                filtering.requiredAttributes?.map { (attribute, values) -> RepositoryAttribute(attribute.name, attribute.type, values.toList()) }.orEmpty(),
                releasesOnly = maven && descriptor.readField("snapshots") == false,
                snapshotsOnly = maven && descriptor.readField("releases") == false,
            )
        }
    }
}

private data class RepositoryContentRule(
    val method: String,
    val arguments: List<String>,
) : Serializable {
    fun applyTo(descriptor: RepositoryContentDescriptor) {
        RepositoryContentDescriptor::class.java.getMethod(method, *Array(arguments.size) { String::class.java })
            .invoke(descriptor, *arguments.toTypedArray())
    }

    companion object {
        fun from(prefix: String, spec: Any): RepositoryContentRule {
            val group = spec.readField("group") as String
            val module = spec.readField("module") as String?
            val version = spec.readField("version") as String?
            val subject = when {
                version != null -> "Version"
                module != null -> "Module"
                else -> "Group"
            }
            val suffix = when ((spec.readField("matcherKind") as Enum<*>).name) {
                "SIMPLE" -> ""
                "REGEX" -> "ByRegex"
                "SUB_GROUP" -> "AndSubgroups"
                else -> throw GradleException("Unsupported repository content matcher")
            }
            return RepositoryContentRule("$prefix$subject$suffix", listOfNotNull(group, module, version))
        }
    }
}

private data class RepositoryAttribute(
    val name: String,
    val type: Class<Any>,
    val values: List<Any>,
) : Serializable {
    fun applyTo(descriptor: RepositoryContentDescriptor) {
        descriptor.onlyForAttribute(Attribute.of(name, type), *values.toTypedArray())
    }
}

private data class RepositoryMetadataRule(
    val setter: String,
    val type: Class<*>,
    val parameters: List<Any>,
) : Serializable {
    fun applyTo(repository: MetadataSupplierAware) {
        val configure = Action<ActionConfiguration> { it.params(*parameters.toTypedArray()) }
        MetadataSupplierAware::class.java.getMethod(setter, Class::class.java, Action::class.java)
            .invoke(repository, type, configure)
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(repository: ArtifactRepository): List<RepositoryMetadataRule> = listOf(
            "setMetadataSupplier" to "componentMetadataSupplierRule",
            "setComponentVersionsLister" to "componentMetadataListerRule",
        ).mapNotNull { (setter, field) ->
            val type = repository.readField("${field}Class") as Class<*>? ?: return@mapNotNull null
            val configuration = repository.readField("${field}Configuration") as Action<ActionConfiguration>?
            val parameters = DefaultActionConfiguration().apply { configuration?.execute(this) }.params.toList()
            RepositoryMetadataRule(setter, type, parameters)
        }
    }
}

private fun Any.readField(name: String): Any? {
    val field = generateSequence(javaClass as Class<*>?) { it.superclass }
        .flatMap { it.declaredFields.asSequence() }
        .first { it.name == name }
    field.isAccessible = true
    return field.get(this)
}
