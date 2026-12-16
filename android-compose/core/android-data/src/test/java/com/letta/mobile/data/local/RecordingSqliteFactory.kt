package com.letta.mobile.data.local

import android.database.Cursor
import android.os.CancellationSignal
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteProgram
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

/**
 * Test-only factory that wraps every [SupportSQLiteDatabase] it opens and
 * records SQL plus bind values for each query. Bounded-read tests use it to
 * assert projection shape, slice size, and per-row scoping.
 */
internal class RecordingSqliteFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
    private val hooks: RecordingSqliteHooks = RecordingSqliteHooks(),
) : SupportSQLiteOpenHelper.Factory {
    val recorded: MutableList<RecordedSqlCall> = java.util.Collections.synchronizedList(mutableListOf())

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        RecordingOpenHelper(delegate.create(configuration), recorded, hooks)
}

/**
 * Bounded test-only synchronization points for deterministic concurrent Room tests.
 * Callbacks run immediately before the wrapped SQLite operation reaches Room's driver.
 */
internal class RecordingSqliteHooks(
    val beforeQuery: (String) -> Unit = {},
    val beforeStatement: (String) -> Unit = {},
)

private class RecordingOpenHelper(
    private val delegate: SupportSQLiteOpenHelper,
    private val sink: MutableList<RecordedSqlCall>,
    private val hooks: RecordingSqliteHooks,
) : SupportSQLiteOpenHelper by delegate {
    override val writableDatabase: SupportSQLiteDatabase
        get() = RecordingDatabase(delegate.writableDatabase, sink, hooks)

    override val readableDatabase: SupportSQLiteDatabase
        get() = RecordingDatabase(delegate.readableDatabase, sink, hooks)
}

private class RecordingDatabase(
    private val delegate: SupportSQLiteDatabase,
    private val sink: MutableList<RecordedSqlCall>,
    private val hooks: RecordingSqliteHooks,
) : SupportSQLiteDatabase by delegate {
    override fun execSQL(sql: String) {
        record(sql)
        delegate.execSQL(sql)
    }

    override fun execSQL(sql: String, bindArgs: Array<out Any?>) {
        record(sql, bindArgs.toList())
        delegate.execSQL(sql, bindArgs)
    }

    override fun compileStatement(sql: String): SupportSQLiteStatement {
        hooks.beforeStatement(sql)
        record(sql)
        return delegate.compileStatement(sql)
    }

    override fun query(query: String): Cursor {
        beforeQuery(query)
        record(query)
        return delegate.query(query)
    }

    override fun query(query: String, bindArgs: Array<out Any?>): Cursor {
        beforeQuery(query)
        record(query, bindArgs.toList())
        return delegate.query(query, bindArgs)
    }

    override fun query(query: SupportSQLiteQuery): Cursor {
        beforeQuery(query.sql)
        record(query.sql, query.bindings())
        return delegate.query(query)
    }

    override fun query(query: SupportSQLiteQuery, cancellationSignal: CancellationSignal?): Cursor {
        beforeQuery(query.sql)
        record(query.sql, query.bindings())
        return delegate.query(query, cancellationSignal)
    }

    private fun beforeQuery(sql: String) {
        hooks.beforeQuery(sql)
    }

    private fun record(sql: String, bindings: List<Any?> = emptyList()) {
        sink += RecordedSqlCall(sql, bindings)
    }
}

/** A SQL call and its positional bindings, as Room supplied them. */
internal data class RecordedSqlCall(
    val sql: String,
    val bindings: List<Any?>,
)

private fun SupportSQLiteQuery.bindings(): List<Any?> {
    val program = BindingRecordingProgram()
    bindTo(program)
    return program.bindings()
}

private class BindingRecordingProgram : SupportSQLiteProgram {
    private val values = mutableMapOf<Int, Any?>()

    override fun bindNull(index: Int) {
        values[index] = null
    }

    override fun bindLong(index: Int, value: Long) {
        values[index] = value
    }

    override fun bindDouble(index: Int, value: Double) {
        values[index] = value
    }

    override fun bindString(index: Int, value: String) {
        values[index] = value
    }

    override fun bindBlob(index: Int, value: ByteArray) {
        values[index] = value
    }

    override fun clearBindings() = values.clear()

    override fun close() = Unit

    fun bindings(): List<Any?> = (1..(values.keys.maxOrNull() ?: 0)).map(values::get)
}

/** Snapshot of all queries recorded against a [RecordingSqliteFactory]. */
internal class RecordedQueries(val calls: List<RecordedSqlCall>) {
    val queries: List<String> get() = calls.map(RecordedSqlCall::sql)

    /** All `SELECT` statements (Room emits one per DAO call). */
    val selects: List<String> get() = queries.filter { it.trimStart().startsWith("SELECT", ignoreCase = true) }

    val selectCalls: List<RecordedSqlCall>
        get() = calls.filter { it.sql.trimStart().startsWith("SELECT", ignoreCase = true) }

    /** Counts how many `SELECT` statements project the given column token. */
    fun countProjectionsOfColumn(column: String): Int =
        selects.count { select ->
            val projectionEnd = select.indexOf(" FROM ", ignoreCase = false)
                .takeIf { it > 0 } ?: return@count false
            val projection = select.substring(0, projectionEnd)
            projection.split(',').any { it.trim().equals(column, ignoreCase = false) }
        }
}

/** Snapshot helper used by tests. */
internal fun RecordingSqliteFactory.snapshot(): RecordedQueries = RecordedQueries(recorded.toList())

/** Convenience constructor used by tests. */
internal fun recordingFactory(hooks: RecordingSqliteHooks = RecordingSqliteHooks()): RecordingSqliteFactory =
    RecordingSqliteFactory(hooks = hooks)
