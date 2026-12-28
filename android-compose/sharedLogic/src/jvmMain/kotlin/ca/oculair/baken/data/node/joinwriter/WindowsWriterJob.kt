package ca.oculair.baken.data.node.joinwriter

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Win64 only. No inherited handles, no breakaway, and no child instruction before job assignment. */
internal class WindowsWriterJob private constructor(private val job: Pointer, private val process: Pointer) : AutoCloseable {
    private val stopped = CountDownLatch(1)

    private fun watch() = thread(isDaemon = true, name = "joined-writer-watch") {
        kernel.getFunction("WaitForSingleObject").invokeInt(arrayOf(process, -1))
        close()
    }

    @Synchronized
    fun alive() = stopped.count != 0L && kernel.getFunction("WaitForSingleObject").invokeInt(arrayOf(process, 0)) == WAIT_TIMEOUT

    fun awaitStopped() = stopped.await(10, TimeUnit.SECONDS)

    @Synchronized
    override fun close() {
        if (stopped.count == 0L) return
        check(kernel.getFunction("TerminateJobObject").invokeInt(arrayOf(job, 1)) != 0)
        Memory(ACCOUNTING).use { info ->
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            do {
                check(kernel.getFunction("QueryInformationJobObject").invokeInt(arrayOf(job, 1, info, ACCOUNTING.toInt(), null)) != 0)
                check(System.nanoTime() < deadline)
            } while (info.getInt(ACTIVE_PROCESSES) != 0)
        }
        release(process)
        release(job)
        stopped.countDown()
    }

    companion object {
        private val kernel by lazy { NativeLibrary.getInstance("kernel32") }
        private const val WAIT_TIMEOUT = 258
        private const val ACCOUNTING = 48L
        private const val ACTIVE_PROCESSES = 40L
        private const val EXTENDED_LIMITS = 144L
        private const val LIMIT_FLAGS = 16L
        private const val KILL_ON_CLOSE = 0x2000
        private const val EXTENDED_CLASS = 9
        private const val STARTUP_INFO = 104L
        private const val PROCESS_INFO = 24L
        private const val THREAD_HANDLE = 8L
        private const val SUSPENDED_UNICODE_NO_WINDOW = 0x08000404

        fun start(node: Path, args: List<String>, cwd: Path, env: Map<String, String>,
            assigned: (Long) -> Unit = {},
        ): WindowsWriterJob {
            check(System.getProperty("os.name").startsWith("Windows")) { "Managed writer requires Windows Job Object containment" }
            check(Native.POINTER_SIZE == THREAD_HANDLE.toInt() && node.isAbsolute && cwd.isAbsolute)
            val job = checkNotNull(kernel.getFunction("CreateJobObjectW").invokePointer(arrayOf<Pointer?>(null, null)))
            return runCatching {
                configure(job)
                val command = (listOf(node.toString()) + args).joinToString(" ") {
                    require('"' !in it && '\u0000' !in it && !it.endsWith('\\'))
                    "\"$it\""
                }
                create(job, node, command, cwd, env, assigned).also { it.watch() }
            }.onFailure { release(job) }.getOrThrow()
        }

        private fun configure(job: Pointer) = Memory(EXTENDED_LIMITS).use { limits ->
            limits.clear()
            limits.setInt(LIMIT_FLAGS, KILL_ON_CLOSE)
            val args = arrayOf(job, EXTENDED_CLASS, limits, EXTENDED_LIMITS.toInt())
            check(kernel.getFunction("SetInformationJobObject").invokeInt(args) != 0)
        }

        private fun create(job: Pointer, node: Path, command: String, cwd: Path, env: Map<String, String>,
            assigned: (Long) -> Unit,
        ): WindowsWriterJob {
            val block = env.toSortedMap(String.CASE_INSENSITIVE_ORDER).entries.joinToString("\u0000", postfix = "\u0000") {
                require('=' !in it.key && '\u0000' !in it.key && '\u0000' !in it.value)
                "${it.key}=${it.value}"
            }
            val startup = Memory(STARTUP_INFO).apply {
                clear()
                setInt(0, STARTUP_INFO.toInt())
            }
            val info = Memory(PROCESS_INFO)
            val line = Memory((command.length + 1) * 2L).apply { setWideString(0, command) }
            Memory((block.length + 1) * 2L).use { variables ->
                variables.setWideString(0, block)
                val flags = SUSPENDED_UNICODE_NO_WINDOW
                val args = arrayOf(
                    WString(node.toString()), line, null, null, 0, flags, variables, WString(cwd.toString()), startup, info,
                )
                check(kernel.getFunction("CreateProcessW").invokeInt(args) != 0)
            }
            return attach(job, info.getPointer(0), info.getPointer(THREAD_HANDLE)) {
                assigned(kernel.getFunction("GetProcessId").invokeInt(arrayOf(info.getPointer(0))).toUInt().toLong())
            }
        }

        private fun attach(job: Pointer, process: Pointer, primary: Pointer, assigned: () -> Unit): WindowsWriterJob = try {
            check(kernel.getFunction("AssignProcessToJobObject").invokeInt(arrayOf(job, process)) != 0)
            assigned()
            check(kernel.getFunction("ResumeThread").invokeInt(arrayOf(primary)) == 1)
            WindowsWriterJob(job, process)
        } catch (failure: IllegalStateException) {
            kernel.getFunction("TerminateProcess").invokeInt(arrayOf(process, 1))
            release(process)
            throw failure
        } finally {
            release(primary)
        }

        private fun release(handle: Pointer) = kernel.getFunction("CloseHandle").invokeInt(arrayOf(handle))
    }
}
