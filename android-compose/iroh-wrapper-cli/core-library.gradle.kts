import org.gradle.api.distribution.DistributionContainer
import org.gradle.api.tasks.testing.Test

// Only the Linux distribution carries a native host. A normal JVM checkout needs no Rust toolchain.
val coreLibrary = providers.gradleProperty("bakenCoreLibrary")
    .orElse(providers.environmentVariable("BAKEN_CORE_LIBRARY"))
    .orNull?.takeIf { it.isNotBlank() }?.let { file(it) }
if (coreLibrary?.name == "libbaken_core.so") {
    extensions.getByType<DistributionContainer>().named("main") {
        contents { from(coreLibrary) { into("lib") } }
    }
}

tasks.named<Test>("test") {
    // An explicitly blank Gradle property masks any inherited BAKEN_CORE_LIBRARY.
    val selectedCore = coreLibrary?.absolutePath.orEmpty()
    inputs.property("coreNetworkTest", selectedCore)
    systemProperty("bakenCoreLibrary", selectedCore)
    coreLibrary?.let { inputs.file(it).withPropertyName("bakenCoreLibrary") }
}
