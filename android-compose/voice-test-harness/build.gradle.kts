// On-device voice-call test harness. The app consumes this module only through debugImplementation,
// so none of its code, receiver, or scripted audio is present in a release app.
plugins {
    id("ca.oculair.baken.android.library")
    id("ca.oculair.baken.robolectric-deps")
    id("io.gitlab.arturbosch.detekt")
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom("$rootDir/detekt.yml")
    parallel = true
}

android {
    namespace = "ca.oculair.baken.voicetestharness"

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            all {
                it.useJUnitPlatform()
                it.maxHeapSize = "1024m"
                it.jvmArgs("-XX:+UseG1GC", "-XX:MaxMetaspaceSize=256m")
            }
        }
    }

    sourceSets {
        getByName("test") {
            kotlin.directories += "src/test/java"
        }
    }
}

dependencies {
    implementation(project(":sharedLogic"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit4)
    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core.ktx)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.junit.vintage.engine)
}
