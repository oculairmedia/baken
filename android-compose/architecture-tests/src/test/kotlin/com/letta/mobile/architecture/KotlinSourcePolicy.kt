package com.letta.mobile.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.container.KoScope
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import java.io.File
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

internal object KotlinSourcePolicy {
    private val forbiddenCommonMainImports = listOf(
        "android.",
        "java.",
        "javax.",
    )

    // Third-party source kept under its upstream package so fixes can be contributed back
    // (see android-compose/drawbox/VENDORED.md); Letta's conventions do not apply to it.
    private val vendoredModules = listOf("drawbox")

    private val generatedPathSegments = listOf(
        "/build/",
        "/generated/",
        "/ksp/",
    )

    /** Directories no production source set lives under; dot-directories are skipped too. */
    private val prunedDirectories = setOf("build", "generated", "ksp", "node_modules")

    /**
     * Every non-test source set directly under a module's `src/`: KMP `*Main` sets, intermediate
     * sets that do not end in `Main` (sharedLogic's `jvmAndAndroid`), Android/JVM `main`, Android
     * build-type and flavor sets (`debug`, `release`, `root`, `play`, `sideload`, ...) and
     * desktop's `phonePlayground` (letta-mobile-by4vm.27). Matching only `*Main` used to skip all
     * of those.
     */
    fun productionScope(projectRoot: Path): KoScope =
        Konsist.scopeFromExternalDirectories(productionSourceRoots(projectRoot).map { it.absolutePath })
            .slice { !isGenerated(Path.of(it.path)) }

    /**
     * The source-set directories [productionScope] reads; generated files inside them are still the caller's to skip.
     * The walk never enters build output, Gradle/Kotlin state or node_modules, none of which holds a production source
     * set, so it reads source trees rather than every intermediate file.
     */
    fun productionSourceRoots(projectRoot: Path): List<File> = projectRoot.resolve("android-compose")
        .toFile()
        .walkTopDown()
        .onEnter { dir -> dir.name !in prunedDirectories && !dir.name.startsWith(".") }
        .filter(::isProductionSourceSet)
        .toList()

    fun violations(scope: KoScope): List<String> = buildList {
        scope.files.forEach { file ->
            if (file.packagee?.name?.startsWith("com.letta.mobile") != true) {
                add("${file.path}: production Kotlin package must start with com.letta.mobile")
            }
            if (isCommonMain(file)) {
                file.imports
                    .filter { import -> forbiddenCommonMainImports.any(import.name::startsWith) }
                    .forEach { import -> add("${file.path}: commonMain imports ${import.name}") }
                ImplicitJvmApiScan.hits(file.text)
                    .forEach { hit -> add("${file.path}: commonMain uses JVM-only $hit") }
            }
        }
    }

    private fun isProductionSourceSet(dir: File): Boolean =
        dir.isDirectory &&
            dir.parentFile?.name == "src" &&
            !isTestSourceSet(dir.name) &&
            dir.parentFile?.parentFile?.name !in vendoredModules &&
            !isGenerated(dir.toPath())

    private fun isTestSourceSet(name: String): Boolean =
        name.endsWith("test", ignoreCase = true) || name.contains("testFixtures", ignoreCase = true)

    private fun isCommonMain(file: KoFileDeclaration): Boolean {
        val path = file.path.replace('\\', '/')
        return path.contains("/commonMain/") || file.sourceSetName == "commonMain"
    }

    /** Whether [path] is generated output (build, generated or KSP directories), which no source policy covers. */
    fun isGenerated(path: Path): Boolean {
        val normalized = "/${path.toAbsolutePath().normalize().invariantSeparatorsPathString}/"
        return generatedPathSegments.any(normalized::contains)
    }
}
