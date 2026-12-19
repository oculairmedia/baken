plugins {
    `kotlin-dsl`
    `java-gradle-plugin`
}

group = "ca.oculair.baken.buildlogic"

val GRADLE_USER_HOME_PROPERTY = "letta.gradle.user.home"

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.android.gradle.plugin)
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.dokka.gradle.plugin)
    // Reads class headers for the native-binding surface (ca.oculair.baken.nativebinding).
    implementation(libs.asm)

    testImplementation(gradleTestKit())
    testImplementation(kotlin("test"))
    // Real JNA supertypes for the native-binding coverage tests.
    testImplementation(libs.jna)
}

gradlePlugin {
    plugins {
        create("apiDocumentation") {
            id = "ca.oculair.baken.api-documentation"
            implementationClass = "ca.oculair.baken.docs.ApiDocumentationPlugin"
        }
        create("architectureGraph") {
            id = "ca.oculair.baken.architecture-graph"
            implementationClass = "ca.oculair.baken.architecture.ArchitectureGraphPlugin"
        }
        create("embeddedRuntime") {
            id = "ca.oculair.baken.embedded-runtime"
            implementationClass = "ca.oculair.baken.embedded.EmbeddedRuntimePlugin"
        }
        create("kmpLibrary") {
            id = "ca.oculair.baken.kmp.library"
            implementationClass = "ca.oculair.baken.kmp.KmpLibraryPlugin"
        }
        create("brand") {
            id = "ca.oculair.baken.brand"
            implementationClass = "ca.oculair.baken.brand.BrandPlugin"
        }
        create("kotzilla") {
            id = "ca.oculair.baken.kotzilla"
            implementationClass = "ca.oculair.baken.kotzilla.KotzillaPlugin"
        }
        create("robolectricDeps") {
            id = "ca.oculair.baken.robolectric-deps"
            implementationClass = "ca.oculair.baken.robolectric.RobolectricDepsPlugin"
        }
        create("nativeBindings") {
            id = "ca.oculair.baken.native-bindings"
            implementationClass = "ca.oculair.baken.nativebinding.NativeBindingsPlugin"
        }
        create("jni16Kb") {
            id = "ca.oculair.baken.jni-16kb"
            implementationClass = "ca.oculair.baken.jni.Jni16KbPlugin"
        }
    }
}

tasks.test {
    useJUnitPlatform()
    inputs.file("../iroh-wrapper-cli/core-library.gradle.kts").withPropertyName("wrapperCoreLibraryScript")
    // TestKit fixtures start with an empty Gradle user home; they read this one's dependency cache
    // (GRADLE_RO_DEP_CACHE) before going to the network. See FixtureRunner.
    systemProperty(GRADLE_USER_HOME_PROPERTY, gradle.gradleUserHomeDir.absolutePath)
    // A failed fixture build's message carries its whole output; print it, not just the test's line.
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
