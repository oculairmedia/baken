package ca.oculair.baken.data.bakenhome

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BakenHomeMigrationTest {
    private val home: Path = Files.createTempDirectory("baken-home")
    private val baken = home.resolve(".baken")
    private val legacy = home.resolve(".letta-mobile")
    private val letta = home.resolve(".letta")

    /** Forces the copy, verify and delete path a move across filesystems takes. */
    private val crossDevice = BakenTreeMover(rename = { from, to -> throw crossDeviceMove(from, to) })

    private fun crossDeviceMove(from: Path, to: Path) = AtomicMoveNotSupportedException(from.toString(), to.toString(), "test")

    @AfterTest
    fun cleanUp() {
        BakenTreeMover.deleteTree(home)
    }

    private fun write(path: Path, text: String) {
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
    }

    private fun migration(mover: BakenTreeMover = BakenTreeMover()) = BakenHomeMigration(home.toFile(), mover)

    @Test
    fun aFreshMachineGetsAnEmptyBakenHomeAndAMarker() {
        val report = migration().run()

        assertEquals(emptyList(), report.moved)
        assertTrue(Files.exists(baken.resolve(BakenHomeMigration.MARKER)))
        assertFalse(Files.exists(legacy))
        assertFalse(Files.exists(letta), "a machine without letta-code gets no ~/.letta")
    }

    @Test
    fun anOldDesktopInstallMovesWholeAndLeavesALinkBehind() {
        write(legacy.resolve("desktop-settings.properties"), "server=x")
        write(legacy.resolve("logs/local-runtime.log"), "log")

        val report = migration().run()

        assertEquals("server=x", Files.readString(baken.resolve("desktop-settings.properties")))
        assertEquals("log", Files.readString(baken.resolve("logs/local-runtime.log")))
        assertTrue(Files.isSymbolicLink(legacy), "the old path points at the new home for one release")
        assertEquals("server=x", Files.readString(legacy.resolve("desktop-settings.properties")))
        assertEquals(listOf(".letta-mobile"), report.moved)
    }

    @Test
    fun onlyBakensOwnFoldersLeaveLettaCodesHome() {
        write(letta.resolve("canvas/delivery.json"), "queue")
        write(letta.resolve("iroh/agent-addresses.kv"), "book")
        write(letta.resolve("settings.json"), "{}")
        write(letta.resolve("lc-local-backend/agents/a.json"), "agent")
        write(letta.resolve("skills/s/SKILL.md"), "skill")

        val report = migration().run()

        assertEquals("queue", Files.readString(baken.resolve("canvas/delivery.json")))
        assertEquals("book", Files.readString(baken.resolve("iroh/agent-addresses.kv")))
        assertTrue(Files.isSymbolicLink(letta.resolve("iroh")), "host config naming ~/.letta/iroh keeps resolving")
        assertEquals("{}", Files.readString(letta.resolve("settings.json")))
        assertEquals("agent", Files.readString(letta.resolve("lc-local-backend/agents/a.json")))
        assertEquals("skill", Files.readString(letta.resolve("skills/s/SKILL.md")))
        assertFalse(Files.exists(baken.resolve("lc-local-backend")))
        assertFalse(Files.exists(baken.resolve("settings.json")))
        assertEquals(listOf("canvas", "iroh"), report.moved)
    }

    @Test
    fun whenBothExistTheNewCopyWinsAndTheOldIsLeftUntouched() {
        write(baken.resolve("canvas/delivery.json"), "new")
        write(letta.resolve("canvas/delivery.json"), "old")
        write(legacy.resolve("crash.log"), "old crash")
        write(baken.resolve("crash.log"), "new crash")

        val report = migration().run()

        assertEquals("new", Files.readString(baken.resolve("canvas/delivery.json")))
        assertEquals("old", Files.readString(letta.resolve("canvas/delivery.json")))
        assertFalse(Files.isSymbolicLink(letta.resolve("canvas")))
        assertEquals("new crash", Files.readString(baken.resolve("crash.log")))
        assertEquals("old crash", Files.readString(legacy.resolve("crash.log")))
        assertEquals(listOf("crash.log", "canvas"), report.conflicts)
    }

    @Test
    fun anExistingBakenHomeStillReceivesTheOldEntriesItLacks() {
        write(baken.resolve("crash.log"), "new crash")
        write(legacy.resolve("runtime/lcp-patches.status"), "applied=40")

        val report = migration().run()

        assertEquals("applied=40", Files.readString(baken.resolve("runtime/lcp-patches.status")))
        assertTrue(Files.isSymbolicLink(legacy), "the emptied old folder becomes a link")
        assertEquals(listOf("runtime"), report.moved)
    }

    @Test
    fun aMoveAcrossFilesystemsCopiesVerifiesAndThenDeletes() {
        write(letta.resolve("canvas-relay/topics/c1/ops.jsonl"), "op")
        write(letta.resolve("canvas-relay/host-canvases.json"), "{}")

        migration(crossDevice).run()

        assertEquals("op", Files.readString(baken.resolve("canvas-relay/topics/c1/ops.jsonl")))
        assertEquals("{}", Files.readString(baken.resolve("canvas-relay/host-canvases.json")))
        assertTrue(Files.isSymbolicLink(letta.resolve("canvas-relay")))
        assertFalse(Files.exists(letta.resolve("canvas-relay" + BakenTreeMover.DELETING_SUFFIX)))
        assertFalse(Files.exists(baken.resolve("canvas-relay" + BakenTreeMover.PARTIAL_SUFFIX)))
    }

    @Test
    fun aCrashMidCopyIsRedoneFromTheUntouchedSource() {
        write(letta.resolve("plugins/registry/plugins.json"), "full")
        // What a crash mid-copy leaves: the source intact beside a half-written staging tree.
        write(baken.resolve("plugins" + BakenTreeMover.PARTIAL_SUFFIX + "/registry/plugins.json"), "fu")

        migration(crossDevice).run()

        assertEquals("full", Files.readString(baken.resolve("plugins/registry/plugins.json")))
        assertFalse(Files.exists(baken.resolve("plugins" + BakenTreeMover.PARTIAL_SUFFIX)))
    }

    @Test
    fun aCrashAfterTheVerifiedCopyFinishesTheMoveWithoutASecondCopy() {
        // The copy was verified, the source stepped aside, then the process died before the final rename.
        write(baken.resolve("mascot-stills" + BakenTreeMover.PARTIAL_SUFFIX + "/idle.png"), "png")
        write(letta.resolve("mascot-stills" + BakenTreeMover.DELETING_SUFFIX + "/idle.png"), "png")

        val report = migration(crossDevice).run()

        assertEquals("png", Files.readString(baken.resolve("mascot-stills/idle.png")))
        assertFalse(Files.exists(letta.resolve("mascot-stills" + BakenTreeMover.DELETING_SUFFIX)))
        assertEquals(listOf("mascot-stills"), report.moved)
    }

    @Test
    fun aCrashDuringTheSourceDeletionFinishesTheDeletion() {
        write(baken.resolve("meridian/tools.endpoint"), "port")
        write(letta.resolve("meridian" + BakenTreeMover.DELETING_SUFFIX + "/tools.endpoint"), "port")

        migration(crossDevice).run()

        assertEquals("port", Files.readString(baken.resolve("meridian/tools.endpoint")))
        assertFalse(Files.exists(letta.resolve("meridian" + BakenTreeMover.DELETING_SUFFIX)))
    }

    @Test
    fun aCopyThatDoesNotVerifyLeavesTheSourceAndFails() {
        write(letta.resolve("iroh/identities/agent-1"), "key")
        val corrupting = BakenTreeMover(
            rename = { from, to -> throw crossDeviceMove(from, to) },
            copy = { from, to ->
                BakenTreeMover.copyTree(from, to)
                Files.writeString(to.resolve("identities/agent-1"), "kez")
            },
        )

        assertFailsWith<IOException> { migration(corrupting).run() }

        assertEquals("key", Files.readString(letta.resolve("iroh/identities/agent-1")))
        assertFalse(Files.exists(baken.resolve("iroh")))
        assertFalse(Files.exists(baken.resolve("iroh" + BakenTreeMover.PARTIAL_SUFFIX)))
        assertFalse(Files.exists(baken.resolve(BakenHomeMigration.MARKER)), "an unfinished migration runs again next start")
    }

    @Test
    fun aFinishedMigrationNeverRunsTwice() {
        migration().run()
        write(letta.resolve("canvas/delivery.json"), "written by an old build after the move")

        val second = migration().run()

        assertTrue(second.alreadyDone)
        assertTrue(Files.exists(letta.resolve("canvas/delivery.json")))
        assertFalse(Files.exists(baken.resolve("canvas")))
    }

    @Test
    fun runAtStartupReportsAFailureInsteadOfThrowing() {
        Files.writeString(baken, "a file where the directory should be")

        val report = BakenHomeMigration.runAtStartup(BakenHomeMigration(home.toFile()))

        assertEquals(BakenHomeMigration.Report(), report)
    }

    @Test
    fun aStoredPathInsideAMovedFolderIsRelocated() {
        val h = home.toString()

        assertEquals(File(h, ".baken/local-backend").path, BakenHomeMigration.relocate(File(h, ".letta-mobile/local-backend").path, h))
        assertEquals(File(h, ".baken/canvas/ops").path, BakenHomeMigration.relocate(File(h, ".letta/canvas/ops").path, h))
        assertEquals(File(h, ".letta/lc-local-backend").path, BakenHomeMigration.relocate(File(h, ".letta/lc-local-backend").path, h))
        assertEquals("/srv/backend", BakenHomeMigration.relocate("/srv/backend", h))
    }
}
