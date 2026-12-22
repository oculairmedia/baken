package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.data.node.managed.enrollManagedDesktop
import ca.oculair.baken.data.node.managed.enrollManagedHost
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.UsageError
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.runBlocking

internal class ManagedFirstCommand(private val role: String) : CliktCommand(
    name = "managed-pair-$role-v1",
) {
    override fun run() {
        val console = ca.oculair.baken.util.Telemetry.logcatEnabled
        val previous = console.get()
        try {
            // This process reserves stdout for the installer protocol.
            console.set(false)
            requireInstallerPipe(0)
            requireInstallerPipe(1)
            val parent = Path.of(input())
            require(parent.isAbsolute && parent.toRealPath() == parent && Files.isDirectory(parent, NOFOLLOW_LINKS))
            require(Files.getPosixFilePermissions(parent) == PosixFilePermissions.fromString("rwx------"))
            require(Files.getOwner(parent) == Files.getOwner(Path.of("/proc/self"), NOFOLLOW_LINKS))
            publish("Desktop membership: ui catalog catalog.write approve store node.replicate node.execute node.takeover")
            require(input() == "approve-desktop-membership")
            publish("Separate transport grant: unrestricted admin.full")
            require(input() == "approve-unrestricted-transport")
            if (role == "install") {
                publish(installManagedPair(parent))
                return
            }
            val libDir = File(javaClass.protectionDomain.codeSource.location.toURI()).parentFile
            val library = libDir.resolve("libbaken_core.so")
            require(library.isFile && library.canonicalFile == library)
            System.setProperty("uniffi.component.baken_core.libraryOverride", library.path)
            runBlocking {
                if (role == "host") enrollManagedHost(parent.toFile(), input(), ::publish)
                else enrollManagedDesktop(parent.toFile()) { id -> publish(id); input() }
            }
        } catch (_: Exception) {
            throw UsageError("Managed first enrollment unavailable")
        } finally {
            console.set(previous)
        }
    }

    private fun input() = readTrialLine(System.`in`)
    private fun publish(value: String) {
        System.out.println(value)
        System.out.flush()
        check(!System.out.checkError())
    }
}
