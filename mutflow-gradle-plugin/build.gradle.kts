plugins {
    kotlin("jvm")
    `java-gradle-plugin`
    id("com.vanniktech.maven.publish")
}

dependencies {
    // compileOnly, including the gradle-plugin-api it brings along: the consumer's
    // own Kotlin plugin provides these classes. Published as a dependency, the API's
    // BOM would raise the consumer's Kotlin plugin to the version mutflow is built
    // with, silently upgrading their Kotlin and defeating KotlinVersionCheck.
    compileOnly("org.jetbrains.kotlin:kotlin-gradle-plugin:${property("kotlinVersion")}")

    // Discovery/result file parsing for the native orchestration task. The
    // serializers live in core so writer (native runtime) and reader (this
    // plugin) stay in the same module; this resolves to core's JVM variant.
    implementation(project(":mutflow-core"))

    testImplementation(kotlin("test"))
    // AccumulateTasksTest applies the Kotlin plugins to a ProjectBuilder project.
    testImplementation("org.jetbrains.kotlin:kotlin-gradle-plugin:${property("kotlinVersion")}")
}

// Generate version constant at build time
val generatedSrcDir = layout.buildDirectory.dir("generated/src/main/kotlin")

sourceSets {
    main {
        kotlin.srcDir(generatedSrcDir)
    }
}

val generateVersionFile by tasks.registering {
    val outputDir = generatedSrcDir
    val projectVersion = project.version.toString()
    // The Kotlin line (major.minor) mutflow is built against; the compiler
    // plugin only works with consumers on that same line.
    val kotlinLine = project.property("kotlinVersion").toString().split(".").take(2).joinToString(".")

    val previousKotlinLine = project.property("previousKotlinLine").toString()
    val previousKotlinLineLastMutflow = project.property("previousKotlinLineLastMutflow").toString()

    inputs.property("projectVersion", projectVersion)
    inputs.property("kotlinLine", kotlinLine)
    inputs.property("previousKotlinLine", previousKotlinLine)
    inputs.property("previousKotlinLineLastMutflow", previousKotlinLineLastMutflow)
    outputs.dir(outputDir)

    doLast {
        val file = outputDir.get().file("io/github/anschnapp/mutflow/gradle/Version.kt").asFile
        file.parentFile.mkdirs()
        file.writeText("""
            package io.github.anschnapp.mutflow.gradle

            internal const val MUTFLOW_VERSION = "$projectVersion"
            internal const val REQUIRED_KOTLIN_LINE = "$kotlinLine"
            internal const val PREVIOUS_KOTLIN_LINE = "$previousKotlinLine"
            internal const val PREVIOUS_KOTLIN_LINE_LAST_MUTFLOW = "$previousKotlinLineLastMutflow"
        """.trimIndent())
    }
}

tasks.named("compileKotlin") {
    dependsOn(generateVersionFile)
}

tasks.withType<Jar>().configureEach {
    if (name == "sourcesJar") {
        dependsOn(generateVersionFile)
    }
}

gradlePlugin {
    plugins {
        create("mutflow") {
            id = "io.github.anschnapp.mutflow"
            implementationClass = "io.github.anschnapp.mutflow.gradle.MutflowGradlePlugin"
            displayName = "Mutflow Mutation Testing Plugin"
            description = "Lightweight mutation testing for Kotlin"
        }
    }
}

mavenPublishing {
    publishToMavenCentral()

    // Only sign when credentials are available (CI environment)
    if (project.hasProperty("signingInMemoryKey") || System.getenv("ORG_GRADLE_PROJECT_signingInMemoryKey") != null) {
        signAllPublications()
    }

    pom {
        name.set("mutflow-gradle-plugin")
        description.set("Gradle plugin for Mutflow - Lightweight mutation testing for Kotlin")
        url.set("https://github.com/anschnapp/mutflow")

        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }

        developers {
            developer {
                id.set("anschnapp")
                name.set("Andreas Schnapp")
                url.set("https://github.com/anschnapp")
            }
        }

        scm {
            url.set("https://github.com/anschnapp/mutflow")
            connection.set("scm:git:git://github.com/anschnapp/mutflow.git")
            developerConnection.set("scm:git:ssh://git@github.com/anschnapp/mutflow.git")
        }
    }
}
