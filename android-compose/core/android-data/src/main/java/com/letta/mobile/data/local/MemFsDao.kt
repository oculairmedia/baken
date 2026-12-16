package com.letta.mobile.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * MemFS DAO with the bounded read path (letta-mobile-e0m5a).
 *
 * The commit replay (`commits(afterRevision)`) used to scan every commit row
 * on every `observeMaxRevision` tick — O(n²) as the backlog grows. The new
 * path projects only the metadata columns, hard-LIMITs each page, and
 * never joins `memfs_files.content` (which lives in a separate table).
 *
 * **Load-bearing invariant:** the list/scan cursor projection for commits
 * MUST NOT include `memfs_files.content` and MUST NOT include
 * `metadataJson`. Both columns can grow arbitrarily large and would trip
 * the 2 MiB CursorWindow cap. The file content is reachable only via
 * [file], one row at a time, after the consumer has decided to read a
 * specific path.
 */
@Dao
interface MemFsDao {
    /**
     * Single-row file read. Returns the file metadata + content for
     * [path] or null. Callers must invoke this after deciding which path
     * they need — never from a list/scan cursor.
     */
    @Query("SELECT * FROM memfs_files WHERE path = :path LIMIT 1")
    suspend fun file(path: String): MemFsFileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFile(file: MemFsFileEntity)

    @Query("DELETE FROM memfs_files WHERE path = :path")
    suspend fun deleteFile(path: String)

    @Query("SELECT COALESCE(MAX(revision), 0) FROM memfs_commits")
    suspend fun maxRevision(): Long

    @Query("SELECT MAX(revision) FROM memfs_commits")
    fun observeMaxRevision(): Flow<Long?>

    /**
     * Paged, metadata-only commit projection. Hard-LIMITs the cursor
     * window so the `commits()` flow advances through revisions without
     * re-issuing the same `SELECT *` for every appended commit. Callers
     * should pass [DEFAULT_PAGE_LIMIT] (256) by default.
     */
    @Query(
        """
        SELECT revision, commitId, path, operation, createdAtEpochMs
        FROM memfs_commits
        WHERE revision > :afterRevision
        ORDER BY revision ASC
        LIMIT :limit
        """,
    )
    suspend fun pageCommitsAfter(afterRevision: Long, limit: Int): List<MemFsCommitMeta>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCommit(commit: MemFsCommitEntity)

    @Query("DELETE FROM memfs_files")
    suspend fun deleteAllFiles()

    @Query("DELETE FROM memfs_commits")
    suspend fun deleteAllCommits()

    companion object {
        /** Default paged read limit; matches [RuntimeEventDao.DEFAULT_PAGE_LIMIT]. */
        const val DEFAULT_PAGE_LIMIT: Int = 256
    }
}

/**
 * Metadata projection for a single memfs commit row. Intentionally excludes
 * `memfs_files.content`; that column is reachable only via [MemFsDao.file].
 */
data class MemFsCommitMeta(
    @ColumnInfo(name = "revision") val revision: Long,
    @ColumnInfo(name = "commitId") val commitId: String,
    @ColumnInfo(name = "path") val path: String,
    @ColumnInfo(name = "operation") val operation: String,
    @ColumnInfo(name = "createdAtEpochMs") val createdAtEpochMs: Long,
)
