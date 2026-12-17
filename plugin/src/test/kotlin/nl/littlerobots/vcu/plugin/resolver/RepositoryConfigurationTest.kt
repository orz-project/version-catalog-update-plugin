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
import org.gradle.api.artifacts.ComponentMetadataListerDetails
import org.gradle.api.artifacts.ComponentMetadataSupplier
import org.gradle.api.artifacts.ComponentMetadataSupplierDetails
import org.gradle.api.artifacts.ComponentMetadataVersionLister
import org.gradle.api.artifacts.ModuleIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.repositories.ArtifactRepository
import org.gradle.api.artifacts.repositories.FlatDirectoryArtifactRepository
import org.gradle.api.artifacts.repositories.IvyArtifactRepository
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.artifacts.repositories.PasswordCredentials
import org.gradle.api.attributes.Attribute
import org.gradle.api.credentials.AwsCredentials
import org.gradle.api.credentials.HttpHeaderCredentials
import org.gradle.api.internal.DefaultActionConfiguration
import org.gradle.api.internal.artifacts.repositories.ArtifactResolutionDetails
import org.gradle.api.internal.artifacts.repositories.ContentFilteringRepository
import org.gradle.api.internal.artifacts.repositories.DefaultIvyArtifactRepository
import org.gradle.api.internal.artifacts.repositories.DefaultMavenLocalArtifactRepository
import org.gradle.api.internal.artifacts.repositories.resolver.ResourcePattern
import org.gradle.authentication.http.BasicAuthentication
import org.gradle.authentication.http.HttpHeaderAuthentication
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.net.URI
import javax.inject.Inject

class RepositoryConfigurationTest {
    @Test
    fun `preserves Maven metadata credentials authentication and content`() {
        val source = ProjectBuilder.builder().build().repositories.maven { repository ->
            repository.name = "privateMaven"
            repository.url = URI("http://example.test/maven")
            repository.isAllowInsecureProtocol = true
            repository.artifactUrls(URI("http://example.test/artifacts"))
            repository.metadataSources { sources ->
                sources.mavenPom()
                sources.artifact()
                sources.ignoreGradleMetadataRedirection()
            }
            repository.credentials(PasswordCredentials::class.java) { credentials ->
                credentials.username = "user"
                credentials.password = "password"
            }
            repository.authentication.create("basic", BasicAuthentication::class.java)
            repository.content { content ->
                content.includeGroupAndSubgroups("example")
                content.excludeModuleByRegex("example.*", "ignored.*")
                content.excludeVersion("example", "sample", "2.0.0")
            }
        }
        val target = replay(source) as MavenArtifactRepository

        assertEquals(source.name, target.name)
        assertEquals(source.url, target.url)
        assertEquals(source.artifactUrls, target.artifactUrls)
        assertTrue(target.isAllowInsecureProtocol)
        assertTrue(target.metadataSources.isMavenPomEnabled)
        assertTrue(target.metadataSources.isArtifactEnabled)
        assertFalse(target.metadataSources.isGradleMetadataEnabled)
        assertTrue(target.metadataSources.isIgnoreGradleMetadataRedirectionEnabled)
        assertEquals("user", target.getCredentials(PasswordCredentials::class.java).username)
        assertEquals("password", target.getCredentials(PasswordCredentials::class.java).password)
        assertTrue(target.authentication.single() is BasicAuthentication)
        assertTrue(includes(target, "example.child", "sample", "1.0.0"))
        assertFalse(includes(target, "other", "sample", "1.0.0"))
        assertFalse(includes(target, "example", "ignored-module", "1.0.0"))
        assertFalse(includes(target, "example", "sample", "2.0.0"))
    }

    @Test
    fun `preserves unrestricted releases snapshots and Maven local repository type`() {
        val repositories = ProjectBuilder.builder().build().repositories
        val unrestricted = replay(repositories.maven { it.url = URI("file:/tmp/maven") })
        val releases = replay(
            repositories.maven {
                it.url = URI("file:/tmp/releases")
                it.mavenContent { content -> content.releasesOnly() }
            }
        )
        val snapshots = replay(
            repositories.maven {
                it.url = URI("file:/tmp/snapshots")
                it.mavenContent { content -> content.snapshotsOnly() }
            }
        )

        assertTrue(includes(unrestricted, "example", "sample", "1.0.0"))
        assertTrue(includes(unrestricted, "example", "sample", "1.0.0-SNAPSHOT"))
        assertTrue(includes(releases, "example", "sample", "1.0.0"))
        assertFalse(includes(releases, "example", "sample", "1.0.0-SNAPSHOT"))
        assertFalse(includes(snapshots, "example", "sample", "1.0.0"))
        assertTrue(includes(snapshots, "example", "sample", "1.0.0-SNAPSHOT"))
        assertTrue(replay(repositories.mavenLocal()) is DefaultMavenLocalArtifactRepository)
    }

    @Test
    fun `preserves plugin repository wrapper content separately from its delegate`() {
        val delegate = ProjectBuilder.builder().build().repositories.maven { repository ->
            repository.url = URI("file:/tmp/plugins")
            repository.content { it.includeGroup("example") }
        }
        val constructor = Class.forName("org.gradle.plugin.use.internal.PluginArtifactRepository")
            .getDeclaredConstructor(ArtifactRepository::class.java)
        constructor.isAccessible = true
        val wrapper = constructor.newInstance(delegate) as ArtifactRepository
        wrapper.content { it.excludeVersion("example", "sample", "2.0.0") }
        val target = replay(wrapper) as MavenArtifactRepository

        assertEquals(wrapper.name, target.name)
        assertEquals(delegate.url, target.url)
        assertTrue(includes(delegate, "example", "sample", "2.0.0"))
        assertFalse(includes(target, "example", "sample", "2.0.0"))
        assertFalse(includes(target, "other", "sample", "1.0.0"))
        assertTrue(includes(target, "example", "sample", "1.0.0"))
    }

    @Test
    fun `preserves Ivy absolute patterns optional URL and metadata policy`() {
        for (url in listOf(URI("file:/tmp/ivy/"), null)) {
            val source = ProjectBuilder.builder().build().repositories.ivy { repository ->
                url?.let(repository::setUrl)
                repository.patternLayout { it.setM2compatible(true) }
                repository.artifactPattern("file:/tmp/ivy/[organisation]/[module]/[revision]/[artifact]-[revision].[ext]")
                repository.ivyPattern("file:/tmp/ivy/[organisation]/[module]/[revision]/[module]-[revision]-ivy.xml")
                repository.metadataSources { sources ->
                    sources.ivyDescriptor()
                    sources.artifact()
                    sources.ignoreGradleMetadataRedirection()
                }
            }
            val target = replay(source) as IvyArtifactRepository
            assertEquals(source.url, target.url)
            assertTrue(target.metadataSources.isIvyDescriptorEnabled)
            assertTrue(target.metadataSources.isArtifactEnabled)
            assertTrue(target.metadataSources.isIgnoreGradleMetadataRedirectionEnabled)
            val descriptor = (target as DefaultIvyArtifactRepository).descriptor
            assertTrue(descriptor.isM2Compatible)
            val resources = descriptor.javaClass.getMethod("getArtifactResources").invoke(descriptor) as Iterable<*>
            val pattern = resources.single() as ResourcePattern
            assertEquals("file:/tmp/ivy/[organisation]/[module]/[revision]/[artifact]-[revision].[ext]", pattern.pattern)
        }
    }

    @Test
    fun `preserves flat directories exclusive filters and configuration restrictions`() {
        val repositories = ProjectBuilder.builder().build().repositories
        val fallback = repositories.flatDir { repository ->
            repository.name = "fallback"
            repository.dirs(File("/tmp/flat-one"), File("/tmp/flat-two"))
            repository.content { content ->
                content.onlyForConfigurations("compile")
                content.notForConfigurations("test")
                content.onlyForAttribute(Attribute.of("platform", String::class.java), "desktop")
            }
        }
        repositories.exclusiveContent { exclusive ->
            exclusive.forRepository {
                repositories.maven { it.url = URI("file:/tmp/exclusive") }
            }
            exclusive.filter { it.includeGroup("example") }
        }
        val target = replay(fallback) as FlatDirectoryArtifactRepository
        val filtering = target as ContentFilteringRepository
        assertEquals(fallback.dirs, target.dirs)
        assertEquals(setOf("compile"), filtering.includedConfigurations)
        assertEquals(setOf("test"), filtering.excludedConfigurations)
        val attribute = checkNotNull(filtering.requiredAttributes).entries.single()
        assertEquals("platform", attribute.key.name)
        assertEquals(String::class.java, attribute.key.type)
        assertEquals(setOf("desktop"), attribute.value)
        assertFalse(includes(target, "example", "sample", "1.0.0"))
        assertTrue(includes(target, "other", "sample", "1.0.0"))
    }

    @Test
    fun `preserves automatic credentials without querying missing private repository properties`() {
        for (
            (type, requiredProperty) in listOf(
                PasswordCredentials::class.java to "Username",
                HttpHeaderCredentials::class.java to "AuthHeaderName",
                AwsCredentials::class.java to "AccessKey",
            )
        ) {
            val source = ProjectBuilder.builder().build().repositories.maven { repository ->
                repository.name = "unusedPrivate"
                repository.url = URI("https://example.test/private")
                repository.credentials(type)
                repository.content { it.includeGroup("private.unused") }
            }
            val target = replay(source) as MavenArtifactRepository

            assertEquals("unusedPrivate", target.name)
            assertFalse(includes(target, "public.example", "sample", "1.0.0"))
            val failure = assertThrows(RuntimeException::class.java) { target.getCredentials(type) }
            val causes = generateSequence(failure as Throwable?) { it.cause }.joinToString { it.message.orEmpty() }
            assertTrue(causes, causes.contains("unusedPrivate$requiredProperty"))
        }
    }

    @Test
    fun `preserves automatic credential identity through plugin repository wrappers`() {
        val sourceProject = ProjectBuilder.builder().build()
        val delegate = sourceProject.repositories.maven { repository ->
            repository.name = "privatePlugins"
            repository.url = URI("https://example.test/plugins")
            repository.credentials(PasswordCredentials::class.java)
        }
        val constructor = Class.forName("org.gradle.plugin.use.internal.PluginArtifactRepository")
            .getDeclaredConstructor(ArtifactRepository::class.java)
        constructor.isAccessible = true
        val wrapper = constructor.newInstance(delegate) as ArtifactRepository
        val target = replay(wrapper) as MavenArtifactRepository

        assertEquals(wrapper.name, target.name)
        val failure = assertThrows(RuntimeException::class.java) { target.getCredentials(PasswordCredentials::class.java) }
        val causes = generateSequence(failure as Throwable?) { it.cause }.joinToString { it.message.orEmpty() }
        assertTrue(causes, causes.contains("privatePluginsUsername"))
        assertTrue(causes, causes.contains("privatePluginsPassword"))
    }

    @Test
    fun `preserves header and AWS credentials and custom metadata rules`() {
        val repositories = ProjectBuilder.builder().build().repositories
        val headerSource = repositories.maven { repository ->
            repository.url = URI("http://example.test/header")
            repository.credentials(HttpHeaderCredentials::class.java) { credentials ->
                credentials.name = "Authorization"
                credentials.value = "Bearer test"
            }
            repository.authentication.create("header", HttpHeaderAuthentication::class.java)
            repository.setMetadataSupplier(TestMetadataSupplier::class.java) { it.params("supplier") }
            repository.setComponentVersionsLister(TestVersionLister::class.java) { it.params("lister") }
        }
        val headerTarget = replay(headerSource) as MavenArtifactRepository
        assertEquals("Authorization", headerTarget.getCredentials(HttpHeaderCredentials::class.java).name)
        assertEquals("Bearer test", headerTarget.getCredentials(HttpHeaderCredentials::class.java).value)
        assertTrue(headerTarget.authentication.single() is HttpHeaderAuthentication)
        assertEquals(TestMetadataSupplier::class.java, readField(headerTarget, "componentMetadataSupplierRuleClass"))
        assertEquals(TestVersionLister::class.java, readField(headerTarget, "componentMetadataListerRuleClass"))
        assertEquals(listOf("supplier"), metadataParameters(headerTarget, "componentMetadataSupplierRuleConfiguration"))
        assertEquals(listOf("lister"), metadataParameters(headerTarget, "componentMetadataListerRuleConfiguration"))

        val awsSource = repositories.maven { repository ->
            repository.url = URI("s3://example.test/maven")
            repository.credentials(AwsCredentials::class.java) { credentials ->
                credentials.accessKey = "access"
                credentials.secretKey = "secret"
                credentials.sessionToken = "session"
            }
        }
        val aws = (replay(awsSource) as MavenArtifactRepository).getCredentials(AwsCredentials::class.java)
        assertEquals("access", aws.accessKey)
        assertEquals("secret", aws.secretKey)
        assertEquals("session", aws.sessionToken)
    }

    class TestMetadataSupplier @Inject constructor(private val marker: String) : ComponentMetadataSupplier {
        override fun execute(details: ComponentMetadataSupplierDetails) {}
    }

    class TestVersionLister @Inject constructor(private val marker: String) : ComponentMetadataVersionLister {
        override fun execute(details: ComponentMetadataListerDetails) {}
    }

    private fun replay(repository: ArtifactRepository): ArtifactRepository {
        val bytes = ByteArrayOutputStream().apply {
            ObjectOutputStream(this).use { it.writeObject(RepositoryConfiguration.from(repository)) }
        }.toByteArray()
        val restored = ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() as RepositoryConfiguration }
        return restored.addTo(ProjectBuilder.builder().build().repositories)
    }

    private fun includes(repository: ArtifactRepository, group: String, module: String, version: String): Boolean {
        val component = IvyModuleComponentIdentifier(group, module, version)
        var included = true
        (repository as ContentFilteringRepository).contentFilter?.execute(object : ArtifactResolutionDetails {
            override fun getModuleId(): ModuleIdentifier = component.moduleIdentifier
            override fun getComponentId(): ModuleComponentIdentifier = component
            override fun isVersionListing(): Boolean = false
            override fun notFound() { included = false }
        })
        return included
    }

    private fun readField(instance: Any, name: String): Any? {
        val field = generateSequence(instance.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .first { it.name == name }
        field.isAccessible = true
        return field.get(instance)
    }

    @Suppress("UNCHECKED_CAST")
    private fun metadataParameters(repository: ArtifactRepository, field: String): List<Any> {
        val configure = readField(repository, field) as Action<ActionConfiguration>
        val configuration = DefaultActionConfiguration().apply { configure.execute(this) }
        return configuration.params.toList()
    }
}
