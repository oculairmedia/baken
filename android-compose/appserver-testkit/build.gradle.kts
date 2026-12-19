plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("ca.oculair.baken.kmp.library")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    android { namespace = "ca.oculair.baken.appserver.testkit" }
    jvm()
    sourceSets {
        commonMain.dependencies {
            api(project(":sharedLogic"))
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(libs.kotlinx.coroutines.core)
        }
    }
}
