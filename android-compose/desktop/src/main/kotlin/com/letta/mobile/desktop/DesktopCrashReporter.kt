package com.letta.mobile.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.WindowExceptionHandler
import dev.nucleusframework.window.tao.WindowExceptionHandlerFactory

import com.letta.mobile.desktop.data.defaultDesktopStateDirectory
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * Centralized crash reporting for the desktop app.
 *
 * The previous behavior surfaced uncaught throwables through Compose Desktop's
 * default error dialog, whose only text was the throwable's message. For a
 * [NoClassDefFoundError] that message is a raw internal class name (e.g.
 * `com/letta/.../DesktopMemorySurfaceKt$DesktopMemorySurface$2$1$7$1$1`), which
 * is meaningless to a user and discards the stack trace needed to diagnose it.
 *
 * This reporter writes the full stack trace (with a timestamp) to a crash log
 * under the app data dir so the failure is always recoverable after the fact,
 * and exposes a readable, actionable summary for the UI to show instead of the
 * internal class name.
 */
object DesktopCrashReporter {
    private val timestampFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    /** Location of the rolling crash log. */
    fun crashLogPath(): Path = defaultDesktopStateDirectory().resolve("crash.log")

    /**
     * Append [throwable] (full stack trace) to the crash log. Best-effort: any
     * failure while logging is swallowed so the reporter can never itself crash
     * the handler that invoked it.
     */
    fun logCrash(throwable: Throwable, context: String? = null) {
        val rendered = render(throwable, context)
        logDiagnostic(rendered)
    }

    internal fun logDiagnostic(text: String) {
        val rendered = if (text.endsWith("\n")) text else "${OffsetDateTime.now().format(timestampFormat)} $text\n"
        System.err.print(rendered)
        runCatching {
            val path = crashLogPath()
            path.parent?.let(Files::createDirectories)
            Files.writeString(
                path,
                rendered,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )
        }
    }

    /**
     * A user-facing one-liner for [throwable]. When the message is a raw
     * internal class name (the [NoClassDefFoundError] case), it's replaced with
     * an actionable hint instead of leaking the synthetic class path.
     */
    fun userMessage(throwable: Throwable): String {
        val message = throwable.message?.trim().orEmpty()
        val looksLikeInternalClassName = message.isNotEmpty() &&
            !message.contains(' ') &&
            (message.contains('/') || message.contains('$'))
        return if (throwable is LinkageError || looksLikeInternalClassName) {
            "$DESKTOP_APP_NAME hit a code-loading error. This usually means the app " +
                "needs to be restarted or reinstalled after an update."
        } else {
            message.ifEmpty { throwable::class.simpleName ?: "Unexpected error" }
        }
    }

    /**
     * Install a process-wide handler so uncaught exceptions on background and
     * coroutine threads are logged with their full stack trace instead of being
     * lost to stderr. Window/composition exceptions are handled separately via
     * Compose's `LocalWindowExceptionHandlerFactory`.
     */
    fun installGlobalHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            logCrash(throwable, context = "uncaught on thread '${thread.name}'")
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun render(throwable: Throwable, context: String?): String {
        val stackTrace = StringWriter().also { writer ->
            PrintWriter(writer).use(throwable::printStackTrace)
        }
        val header = buildString {
            append("===== ")
            append(OffsetDateTime.now().format(timestampFormat))
            if (context != null) {
                append(" — ")
                append(context)
            }
            append(" =====")
        }
        return "$header\n$stackTrace\n"
    }
}

/**
 * Replaces the default window exception handler with one that writes the full stack trace to the
 * crash log and survives the render races Compose can recover from. Anything else is rethrown with
 * a readable message and the crash log's path, and Nucleus's fatal path shows it in a native error
 * dialog before the app exits.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal val CrashReportingExceptionHandlerFactory = WindowExceptionHandlerFactory { _ ->
    WindowExceptionHandler { throwable ->
        if (isRecoverableRenderError(throwable)) {
            // Not fatal, and not ours to die over: the frame was drawn against a scene layer - a
            // menu, a tooltip, a dialog - that was disposed between the frame being scheduled and
            // being drawn. Compose draws the next frame against a live scene.
            //
            // Counted, not just noticed. Logging once per session answers "did it happen" and
            // nothing else - not how often, not whether a flash is one dropped frame or twenty in
            // a row. The count and the gap since the previous drop are what say how bad it is.
            val dropped = recoverableRenderFrames.incrementAndGet()
            val now = System.nanoTime()
            val previous = lastRecoverableRenderFrame.getAndSet(now)
            val sincePrevious = if (previous == 0L) -1L else (now - previous) / NANOS_PER_MILLI
            println("RENDER: dropped frame #$dropped" + if (sincePrevious < 0) " (first)" else " (+${sincePrevious}ms)")
            if (dropped == 1L) {
                DesktopCrashReporter.logCrash(throwable, context = "recoverable render frame")
            }
            return@WindowExceptionHandler
        }
        DesktopCrashReporter.logCrash(throwable, context = "window composition")
        val message = buildString {
            append(DesktopCrashReporter.userMessage(throwable))
            append("\n\nA crash log was written to:\n")
            append(DesktopCrashReporter.crashLogPath())
        }
        // Nucleus's fatal-error dialog shows this message.
        throw IllegalStateException(message, throwable)
    }
}

/** How many frames this session has lost to the disposed-layer race. */
private val recoverableRenderFrames = java.util.concurrent.atomic.AtomicLong(0)
/** When the last one was, so the gap between drops says whether they cascade. */
private val lastRecoverableRenderFrame = java.util.concurrent.atomic.AtomicLong(0)
private const val NANOS_PER_MILLI = 1_000_000L
/**
 * True for the render errors the app should survive rather than exit on.
 *
 * Compose throws when it measures a scene layer whose root node was disposed after the frame was
 * scheduled - closing a menu while the screen behind it is replaced is enough. The frame is lost
 * either way; the only question is whether the app goes with it.
 *
 * Deliberately narrow: the owner Compose names, on the one exception type. "is already disposed"
 * on its own was too broad - a session, a transport or any other object reporting the same phrase
 * would have been swallowed with it, and an app that hides the faults that matter is worse than
 * one that exits on a frame it could have survived.
 */
internal fun isRecoverableRenderError(throwable: Throwable): Boolean =
    throwable is IllegalArgumentException &&
        throwable.message?.contains(DISPOSED_SCENE_OWNER, ignoreCase = true) == true
/** What Compose throws when it measures a scene layer whose root node has gone. */
private const val DISPOSED_SCENE_OWNER = "RootNodeOwner is already disposed"
