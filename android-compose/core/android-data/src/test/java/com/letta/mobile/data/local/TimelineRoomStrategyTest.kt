package com.letta.mobile.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TimelineRoomStrategyTest {
    private suspend fun measureStrategies(dao: StrategyMetadataDao, count: Int, expected: List<StrategyMetadata>) {
        val offsetNanos = ArrayList<Long>()
        val seekNanos = ArrayList<Long>()
        repeat(30) {
            val source = dao.generatedOffsetPages("scope")
            val offsetStart = System.nanoTime()
            val loaded = source.load(androidx.paging.PagingSource.LoadParams.Refresh(count - 128, 64, false))
            offsetNanos.add(System.nanoTime() - offsetStart)
            try {
                assertTrue("Benchmark requires a successful generated page: $loaded", loaded is androidx.paging.PagingSource.LoadResult.Page)
                assertEquals(expected, (loaded as androidx.paging.PagingSource.LoadResult.Page).data)
            } finally {
                source.invalidate()
            }
            val seekStart = System.nanoTime()
            val sought = dao.seekPage("scope", 128, "00000128", 64)
            seekNanos.add(System.nanoTime() - seekStart)
            assertEquals(expected, sought)
        }
        println("Room strategy rows=$count refresh-offset-p95-ns=${offsetNanos.sorted()[28]} seek-p95-ns=${seekNanos.sorted()[28]}")
    }

    @Test
    fun `tied order keys traverse exactly once across page boundaries`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, TimelineStrategyDatabase::class.java).build()
        try {
            val dao = db.metadata()
            val rows = (0 until 257).map {
                StrategyMetadata("scope", it.toString().padStart(8, '0'), 42L, "body-$it")
            }
            dao.insert(rows)
            dao.insert(listOf(StrategyMetadata("other", "foreign", 42L, "foreign-body")))
            val visited = mutableListOf<StrategyMetadata>()
            var boundary = StrategyMetadata("scope", "", Long.MAX_VALUE, "")
            repeat(6) {
                val page = dao.seekPage("scope", boundary.orderKey, boundary.eventId, 64)
                assertTrue(page.size <= 64)
                visited.addAll(page)
                page.lastOrNull()?.let { boundary = it }
                if (it == 0) {
                    dao.insert(listOf(StrategyMetadata("scope", "newer-tie", 42L, "new-body")))
                }
            }
            assertEquals(rows.reversed(), visited)
            assertEquals(257, visited.map { it.eventId }.toSet().size)
            assertTrue(dao.seekPage("scope", boundary.orderKey, boundary.eventId, 64).isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `typed source caps refresh and round trips adjacent pages`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, TimelineStrategyDatabase::class.java).build()
        try {
            val dao = db.metadata()
            val expected = (0 until 129).map {
                StrategyMetadata("scope", it.toString().padStart(8, '0'), Long.MAX_VALUE, "body")
            }.reversed()
            dao.insert(expected)
            val source = StrategyKeysetSource(dao, "scope")
            val first = source.load(androidx.paging.PagingSource.LoadParams.Refresh(null, 192, false))
                as androidx.paging.PagingSource.LoadResult.Page
            assertEquals(expected.take(64), first.data)
            assertEquals(androidx.paging.PagingSource.LoadResult.Page.COUNT_UNDEFINED, first.itemsAfter)
            val second = source.load(androidx.paging.PagingSource.LoadParams.Append(requireNotNull(first.nextKey), 64, false))
                as androidx.paging.PagingSource.LoadResult.Page
            assertEquals(expected.drop(64).take(64), second.data)
            val previous = source.load(androidx.paging.PagingSource.LoadParams.Prepend(requireNotNull(second.prevKey), 64, false))
                as androidx.paging.PagingSource.LoadResult.Page
            assertEquals(first.data, previous.data)
            source.invalidate()
            assertTrue(source.load(androidx.paging.PagingSource.LoadParams.Refresh(null, 64, false)) is androidx.paging.PagingSource.LoadResult.Invalid)
            assertEquals(expected, dao.newestPage("scope", 256))
        } finally {
            db.close()
        }
    }

    private fun assertSeekPlan(db: TimelineStrategyDatabase) {
        db.openHelper.readableDatabase.query(
            "EXPLAIN QUERY PLAN SELECT scope,eventId,orderKey,bodyKey FROM strategy_metadata " +
                "WHERE scope='scope' AND (orderKey,eventId)<(128,'00000128') " +
                "ORDER BY orderKey DESC,eventId DESC LIMIT 64",
        ).use { plan ->
            assertTrue(plan.moveToFirst())
            val detail = plan.getString(3)
            assertTrue(detail, detail.contains("USING INDEX index_strategy_metadata_scope_orderKey_eventId"))
            assertTrue(detail, detail.contains("orderKey"))
        }
    }

    @Test
    fun `generated suspend keyset query preserves cursor across insert`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (count in listOf(2_106, 28_000)) {
            val queries = CopyOnWriteArrayList<String>()
            val db = Room.inMemoryDatabaseBuilder(context, TimelineStrategyDatabase::class.java)
                .setQueryCallback({ sql, _ -> queries.add(sql) }, java.util.concurrent.Executor { it.run() })
                .build()
            try {
                val dao = db.metadata()
                (0 until count).chunked(128).forEach { batch ->
                    dao.insert(batch.map { StrategyMetadata("scope", it.toString().padStart(8, '0'), it.toLong(), "body") })
                }
                assertEquals(
                    listOf("00000128"),
                    dao.seekPage("scope", 128, "00000129", 1).map { it.eventId },
                )
                assertEquals(
                    listOf("00000127"),
                    dao.seekPage("scope", 128, "00000128", 1).map { it.eventId },
                )
                val before = dao.seekPage("scope", 128, "00000128", 64)
                assertEquals(64, before.size)
                assertEquals(before, dao.offsetPage("scope", 64, count - 128))
                val generated = dao.generatedOffsetPages("scope")
                assertTrue(generated is androidx.room.paging.LimitOffsetPagingSource<*>)
                val generatedPage = generated.load(
                    androidx.paging.PagingSource.LoadParams.Refresh(count - 128, 64, false),
                ) as androidx.paging.PagingSource.LoadResult.Page
                assertEquals(before, generatedPage.data)
                assertTrue(queries.any { it.contains("LIMIT") && it.contains("OFFSET") })
                measureStrategies(dao, count, before)
                dao.insert(listOf(StrategyMetadata("scope", "live", count.toLong(), "new-body")))
                assertEquals(before, dao.seekPage("scope", 128, "00000128", 64))
                assertNotEquals(before, dao.offsetPage("scope", 64, count - 128))
                assertEquals(emptyList<StrategyMetadata>(), dao.seekPage("other", 128, "00000128", 64))
                queries.clear()
                val writer = async(Dispatchers.IO) {
                    repeat(64) { index ->
                        dao.insert(listOf(StrategyMetadata("scope", "concurrent-$index", count + 1L + index, "body")))
                    }
                }
                repeat(64) { assertEquals(before, dao.seekPage("scope", 128, "00000128", 64)) }
                writer.await()
                db.invalidationTracker.refreshVersionsSync()
                assertTrue("Generated offset source must invalidate after insertion", generated.invalid)
                assertSeekPlan(db)
                val reads = queries.filter { it.startsWith("SELECT") && it.contains("FROM strategy_metadata") }
                assertEquals(64, reads.size)
                assertTrue(reads.all { it.contains("LIMIT") && it.contains("(orderKey,eventId)<") && !it.contains("OFFSET") })
            } finally {
                db.close()
            }
        }
    }
}
