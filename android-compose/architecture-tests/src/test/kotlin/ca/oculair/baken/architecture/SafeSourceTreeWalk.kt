package ca.oculair.baken.architecture

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Build output and tool caches: never production source, and rewritten while parallel Gradle
 * tasks run alongside architecture tests.
 */
internal val PRUNED_SOURCE_WALK_DIRS: Set<String> =
    setOf("build", "generated", "ksp", ".gradle", ".kotlin", "node_modules")

/**
 * Walks regular files under [root], pruning [PRUNED_SOURCE_WALK_DIRS] (build outputs and tool
 * caches) and tolerating files or subdirectories that vanish mid-walk ([visitFileFailed] ->
 * [FileVisitResult.CONTINUE]) when parallel Gradle tasks mutate sibling trees.
 */
internal fun walkSourceFilesSafely(
    root: Path,
    onVisitFile: (Path) -> Unit = {},
    accept: (Path) -> Boolean = { true },
): List<Path> {
    if (!Files.exists(root)) return emptyList()
    val found = mutableListOf<Path>()
    Files.walkFileTree(
        root,
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (dir != root && dir.fileName?.toString() in PRUNED_SOURCE_WALK_DIRS) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                onVisitFile(file)
                if (attrs.isRegularFile && accept(file)) found.add(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                FileVisitResult.CONTINUE

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult =
                FileVisitResult.CONTINUE
        },
    )
    return found
}
