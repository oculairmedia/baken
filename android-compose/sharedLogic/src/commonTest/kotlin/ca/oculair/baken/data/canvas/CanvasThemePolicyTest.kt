package ca.oculair.baken.data.canvas

import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.ConversationId
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanvasThemePolicyTest {
    private fun stroke(id: String) = CanvasOp.AddElementOp(id, CanvasSession.LOCAL_USER_ACTOR_ID, 1L, id, """{"id":"$id"}""")

    @Test
    fun replayOnlyFollowsARecordedPolicy() {
        val policy = Json.decodeFromString<CanvasOp>(CanvasThemeFixture.POLICY)
        val marked = CanvasOpProjector.project("", listOf(policy))
        assertTrue("_followTheme" in marked)
        val legacy = CanvasOpProjector.stripMetadataForDrawBox(Json.parseToJsonElement(marked).jsonObject)
        assertEquals(Json.parseToJsonElement(CanvasThemeFixture.LEGACY).jsonObject, legacy)
        val white = CanvasOp.SetBackgroundOp("white", "a", 2L, "#ffffffff")
        assertFalse("_followTheme" in CanvasOpProjector.project(marked, listOf(white)))
        for (saved in listOf("", CanvasThemeFixture.LEGACY, CanvasThemeFixture.OMITTED)) {
            assertFalse("_followTheme" in CanvasOpProjector.project(saved, listOf(stroke("old"))))
        }
    }

    @Test
    fun replacementDistinguishesOmissionFromWhite() {
        val current = CanvasThemeFixture.MARKED
        val white = CanvasThemeFixture.LEGACY
        assertTrue("_followTheme" in replacementPolicy(current, CanvasThemeFixture.OMITTED, white))
        assertFalse("_followTheme" in replacementPolicy(current, white, white))
        assertFalse("_followTheme" in replacementPolicy(white, CanvasThemeFixture.OMITTED, white))
    }

    @Test
    fun offlineFirstStrokeSurvivesReopen() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val board = CanvasSession.create(store)
        val op = CanvasThemeFixture.first
        board.applyLocal(op)
        val doc = checkNotNull(store.get(board.canvasId))
        assertEquals(op.opId, doc.themeCreation)
        assertEquals(op, board.opLog.getOps(board.canvasId, 0).single())
        assertTrue("_followTheme" in checkNotNull(CanvasSession.open(store, board.canvasId)).sceneJsonOrEmpty())
    }

    @Test
    fun oldHostIgnoresEarlyStrokeIntent() = runTest {
        val store = InMemoryCanvasRelayStore()
        val topic = CanvasThemeFixture.TOPIC
        store.append(topic, stroke("history"), "legacy")
        val writer = CanvasRelayHost(store, { "host" }).connect("pending") { }
        writer.receive(CanvasRelayMessage.Join(topic, "new"))
        writer.receive(CanvasRelayMessage.Publish(topic, CanvasThemeFixture.first, true))
        assertFalse(store.readAfter(topic, 0).any { it.followTheme })
    }

    @Test
    fun pendingClientCannotChangeAnOldHostBeforeCaughtUp() = runTest {
        val store = InMemoryCanvasRelayStore()
        val topic = "conversation:old"
        store.append(topic, stroke("old"), "legacy")
        val app = TestApp("new", backgroundScope, documents = blank("old"), closedBoard = true).open("old")
        val link = app.connect(CanvasRelayHost(store, { "host" }))
        link.hold = true
        runCurrent()
        app.edit(stroke("early"))
        runCurrent()
        assertFalse("_followTheme" in app.scene())
        link.release()
        runCurrent()
        val entries = store.readAfter(topic, 0)
        assertEquals(2, entries.size)
        assertFalse(entries.any { it.followTheme })
        assertEquals(entries.projectRelayScene(), app.scene())
        assertEquals(null, app.session.document.value?.themeCreation)
    }

    @Test
    fun offlineIntentConfirmedAndCompactedSnapshotKeepsTheme() = runTest {
        val store = InMemoryCanvasRelayStore()
        val app = TestApp("writer", backgroundScope, closedBoard = true).open("created")
        runCurrent()
        app.edit(stroke("offline"))
        assertFalse("_followTheme" in app.scene())
        app.connect(CanvasRelayHost(store, { "host" }))
        runCurrent()
        val entry = store.readAfter("conversation:created", 0).single()
        assertTrue(entry.followTheme)
        assertTrue("_followTheme" in app.scene())
        val seed = CanvasSnapshotOps.of(app.scene(), SnapshotStamp(1L))
        assertTrue("_followTheme" in CanvasOpProjector.project("", seed))
        val legacy = CanvasSnapshotOps.of(CanvasThemeFixture.LEGACY, SnapshotStamp(1L))
        assertFalse("_followTheme" in CanvasOpProjector.project("", legacy))
    }

    @Test
    fun legacyPublisherGetsConcreteWhite() = runTest {
        val store = InMemoryCanvasRelayStore()
        val client = CanvasRelayHost(store, { "host" }).connect("legacy") { }
        client.receive(CanvasRelayMessage.Join(CanvasThemeFixture.TOPIC, "board"))
        client.receive(CanvasRelayMessage.Publish(CanvasThemeFixture.TOPIC, stroke("old")))
        val first = store.readAfter(CanvasThemeFixture.TOPIC, 0).single()
        assertFalse(first.followTheme)
        assertTrue("#ffffffff" in listOf(first).projectRelayScene())
    }

    private suspend fun blank(name: String): CanvasDocumentStore = InMemoryCanvasDocumentStore().also {
        val id = CanvasId.forConversation(ConversationId(name))
        it.upsert(CanvasDocument(id, conversationId = name, title = name))
    }

    @Test
    fun legacyBlankDocumentIsEligibleWithoutRelay() = runTest {
        val docs = blank("local")
        val session = checkNotNull(CanvasSession.open(docs, CanvasId.forConversation(ConversationId("local"))))
        session.applyLocal(stroke("ink"))
        assertTrue("_followTheme" in session.sceneJsonOrEmpty())
    }

    @Test
    fun legacyBlankDocumentAndNoClosedApplier() = runTest {
        val store = InMemoryCanvasRelayStore()
        val app = TestApp("client", backgroundScope, documents = blank("new")).open("new")
        app.connect(CanvasRelayHost(store, { "host" }))
        runCurrent()
        app.edit(stroke("ink"))
        runCurrent()
        assertTrue(store.readAfter("conversation:new", 0).single().followTheme)
        assertEquals(null, app.session.document.value?.themeCreation)
        assertTrue("_followTheme" in app.scene())
    }

    @Test
    fun droppedAckReplaysFirstDecisionOnRestart() = runTest {
        val store = InMemoryCanvasRelayStore()
        val host = CanvasRelayHost(store, { "host" })
        val app = TestApp("first", backgroundScope).open("restart")
        val link = app.connect(host)
        runCurrent()
        link.hold = true
        app.edit(stroke("first"))
        runCurrent()
        assertEquals("first", app.session.document.value?.themeCreation)
        app.disconnect()
        app.close()
        val next = TestApp("again", backgroundScope, app.opLog, app.delivery, app.documents).open("restart")
        next.connect(host)
        runCurrent()
        assertEquals(null, next.session.document.value?.themeCreation)
        assertTrue("_followTheme" in next.scene())
        assertEquals(1L, store.head("conversation:restart"))
    }

    @Test
    fun policyLearnedBeforeOrAfterAnEditWritesTheSameScene() {
        val before = CanvasOpProjector.project("".withCreationPolicy(true), listOf(stroke("a")))
        val after = CanvasOpProjector.project("", listOf(stroke("a"))).withCreationPolicy(true)
        assertEquals(before, after)
        assertEquals(CanvasOpProjector.project("", listOf(stroke("a"))), after.withCreationPolicy(false))
    }

    @Test
    fun noteTextIsNotBackgroundProvenance() = runTest {
        val app = TestApp("writer", backgroundScope).open("words")
        app.edit(stroke("first"))
        app.edit(stroke("words").copy(elementJson = """{"id":"words","text":"_bgLamport"}"""))
        assertEquals("first", app.session.document.value?.themeCreation)
    }

    @Test fun rejectedCreationSettles() = settle(CanvasRelayMessage.Rejected("conversation:reply", "edit", "rejected"))
    @Test fun oldHostAckSettles() = settle(CanvasRelayMessage.Ack("conversation:reply", "edit", 1))
    @Test fun laterAckSettles() = settle(CanvasRelayMessage.Ack("conversation:reply", "edit", 2))

    private fun settle(reply: CanvasRelayMessage) = runTest {
        val app = TestApp("writer", backgroundScope).open("reply")
        val connection = app.connect(CanvasRelayHost(InMemoryCanvasRelayStore(), { "host" }))
        runCurrent()
        connection.hold = true
        app.edit(stroke("edit"))
        runCurrent()
        assertEquals("edit", app.session.document.value?.themeCreation)
        connection.reply(reply)
        runCurrent()
        assertEquals(null, app.session.document.value?.themeCreation)
        assertFalse("_followTheme" in app.scene())
    }

    @Test
    fun anotherWritersDecisionWinsOverLaterAck() = runTest {
        val topic = "conversation:race"
        val app = TestApp("writer", backgroundScope).open("race")
        val connection = app.connect(CanvasRelayHost(InMemoryCanvasRelayStore(), { "host" }))
        runCurrent()
        connection.hold = true
        app.edit(stroke("edit"))
        connection.reply(CanvasRelayMessage.Op(topic, 1, "other", stroke("other"), true))
        connection.reply(CanvasRelayMessage.Ack(topic, "edit", 2))
        runCurrent()
        assertEquals(null, app.session.document.value?.themeCreation)
        assertTrue("_followTheme" in app.scene())
    }

    @Test
    fun simultaneousFirstStrokesConvergeOnReplay() = runTest {
        val store = InMemoryCanvasRelayStore()
        val host = CanvasRelayHost(store, { "host" })
        val topic = CanvasThemeFixture.TOPIC
        val writers = listOf("a", "b").map { host.connect(it) { } }
        writers.forEach { it.receive(CanvasRelayMessage.Join(topic, "new")) }
        writers.forEachIndexed { index, writer -> writer.receive(CanvasRelayMessage.Publish(topic, stroke("s$index"), true)) }
        val entries = store.readAfter(topic, 0)
        assertEquals(listOf(true, false), entries.map { it.followTheme })
        val white = CanvasOp.SetBackgroundOp("manual", "a", 1L, "#ffffffff")
        val marked = entries.projectRelayScene()
        assertTrue("_followTheme" in marked)
        assertFalse("_followTheme" in CanvasOpProjector.project(marked, listOf(white)))
        assertFalse("_followTheme" in (entries + CanvasRelayEntry(3, white, "a")).projectRelayScene())
    }
}
