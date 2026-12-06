package com.letta.mobile.architecture

import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import org.junit.jupiter.api.Test

/** Keeps JVM CIO clients and engines on the shared OS trust and proxy policy. */
class JvmCioFactoryIsolationTest {
    @Test
    fun `production code acquires CIO through the platform factory`() {
        val root = Path.of(requireNotNull(System.getProperty("architecture.projectRoot"))).toAbsolutePath().normalize()
        val files = KotlinSourcePolicy.productionScope(root).files
        val paths = files.associateWith {
            root.relativize(Path.of(it.path).toAbsolutePath().normalize()).invariantSeparatorsPathString
        }
        check(paths.values.any { "/src/jvmMain/" in it && it != FACTORY })
        check(paths.values.any { "/src/jvmAndAndroid/" in it })
        check(paths.values.any { it.startsWith("android-compose/appserver-cli/src/main/") })

        val violations = paths.filter { (file, path) ->
            path != FACTORY && "/src/androidMain/" !in path &&
                (file.imports.any { it.name == CIO || it.name.startsWith("$CIO.") || it.name == "$CIO_PACKAGE.*" } ||
                    QUALIFIED_CIO.containsMatchIn(file.text))
        }.values.sorted()

        check(violations.isEmpty()) {
            "Use JvmHttpClients or the platform CIO factory instead of raw CIO:\n" + violations.joinToString("\n")
        }
    }

    private companion object {
        const val FACTORY = "android-compose/sharedLogic/src/jvmMain/kotlin/com/letta/mobile/data/transport/http/JvmHttpClients.kt"
        const val CIO_PACKAGE = "io.ktor.client.engine.cio"
        const val CIO = "$CIO_PACKAGE.CIO"
        val QUALIFIED_CIO = Regex(CIO.split('.').joinToString("""\s*\.\s*""") { "`?$it`?" } + """(?![\w])""")
    }
}
