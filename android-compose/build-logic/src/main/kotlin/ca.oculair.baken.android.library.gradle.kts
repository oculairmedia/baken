import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension

plugins {
    id("com.android.library")
}

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
fun catalogInt(name: String): Int =
    catalog.findVersion(name).orElseThrow { IllegalStateException("Missing catalog version $name") }
        .requiredVersion
        .toInt()

android {
    // The minor API level matters: AndroidX Compose 1.13 AARs require compileSdk 37.1 and
    // checkAarMetadata rejects a plain 37.
    compileSdk {
        version = release(catalogInt("compileSdk")) { minorApiLevel = catalogInt("compileSdkMinor") }
    }
    defaultConfig {
        minSdk = catalogInt("minSdk")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

fun configureKotlin17() {
    extensions.findByType<KotlinAndroidProjectExtension>()?.compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

pluginManager.withPlugin("org.jetbrains.kotlin.android") { configureKotlin17() }
pluginManager.withPlugin("org.jetbrains.kotlin.plugin.compose") { configureKotlin17() }
afterEvaluate { configureKotlin17() }
