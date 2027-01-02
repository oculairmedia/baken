plugins {
    id("ca.oculair.baken.api-documentation")
    id("org.jetbrains.kotlin.multiplatform")
    id("ca.oculair.baken.kmp.library")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    android {
        namespace = "ca.oculair.baken.core.ffi"
    }
    jvm()

    sourceSets {
        val jvmAndAndroid by creating {
            dependsOn(commonMain.get())
            kotlin.srcDir("src/jvmAndAndroid/generated/uniffi")
            dependencies {
                // Iroh supplies the runtime JAR on JVM and the native dispatch AAR on Android.
                compileOnly(libs.jna)
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        getByName("androidMain").dependsOn(jvmAndAndroid)
        getByName("jvmMain").dependsOn(jvmAndAndroid)
    }
}
