package io.github.anschnapp.mutflow.gradle

import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The multiplatform path adds mutflow to the common source sets unless
 * `commonDependencies = false`, and can tell which targets cannot resolve it.
 */
class KmpCommonDependenciesTest {

    private fun kmpProject(configure: Project.() -> Unit = {}): Project {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply("org.jetbrains.kotlin.multiplatform")
        project.pluginManager.apply(MutflowGradlePlugin::class.java)
        project.kotlin.jvm()
        project.configure()
        (project as ProjectInternal).evaluate()
        return project
    }

    private val Project.kotlin get() = extensions.getByType(KotlinMultiplatformExtension::class.java)

    private fun Project.mutflowArtifacts(configuration: String): List<String> =
        configurations.getByName(configuration).dependencies
            .filter { it.group == MutflowGradlePlugin.GROUP_ID }
            .map { it.name }

    @Test
    fun `common source sets get the annotations and the runtime by default`() {
        val project = kmpProject()

        assertEquals(listOf("mutflow-annotations"), project.mutflowArtifacts("commonMainImplementation"))
        assertEquals(listOf("mutflow-runtime"), project.mutflowArtifacts("commonTestImplementation"))
    }

    @Test
    fun `common dependencies on wire every target, published or not`() {
        val project = kmpProject {
            kotlin.iosArm64()
        }

        assertEquals(listOf("mutflow-core"), project.mutflowArtifacts("iosArm64MutatedMainImplementation"))
        assertEquals(emptyList(), project.mutflowArtifacts("jvmTestImplementation"))
    }

    @Test
    fun `commonDependencies false set after applying the plugin wires only published targets`() {
        val project = kmpProject {
            kotlin.linuxX64()
            kotlin.iosArm64()
            extensions.getByType(MutflowExtension::class.java).commonDependencies.set(false)
        }

        assertEquals(emptyList(), project.mutflowArtifacts("commonMainImplementation"))
        assertEquals(emptyList(), project.mutflowArtifacts("commonTestImplementation"))
        assertEquals(listOf("mutflow-runtime"), project.mutflowArtifacts("jvmTestImplementation"))
        assertEquals(listOf("mutflow-runtime"), project.mutflowArtifacts("linuxX64TestImplementation"))
        assertEquals(listOf("mutflow-core"), project.mutflowArtifacts("linuxX64MutatedMainImplementation"))
        assertEquals(emptyList(), project.mutflowArtifacts("iosArm64TestImplementation"))
        assertEquals(emptyList(), project.mutflowArtifacts("iosArm64MutatedMainImplementation"))
    }

    @Test
    fun `targets without published mutflow artifacts are reported`() {
        val project = kmpProject {
            kotlin.linuxX64()
            kotlin.mingwX64()
            kotlin.iosArm64()
            kotlin.js { nodejs() }
        }

        assertEquals(listOf("iosArm64", "js"), MutflowKmpSupport.unpublishedTargets(project.kotlin).sorted())
    }
}
