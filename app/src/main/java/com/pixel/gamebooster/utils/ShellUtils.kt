package com.pixel.gamebooster.utils

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.pixel.gamebooster.shizuku.ShizukuProcessHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Exit code and output of a privileged shell command that ran to completion. */
data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
) {
    val isSuccess: Boolean get() = exitCode == 0
}

/** Runs commands with shell (ADB-level) privileges. */
fun interface PrivilegedShell {
    /**
     * Runs [command] through `sh -c` and blocks until it exits.
     *
     * Returns null when the command could not be started or did not finish within
     * [timeoutSeconds]; a non-zero exit code is still returned as a [ShellResult].
     */
    fun exec(command: String, timeoutSeconds: Long): ShellResult?
}

object ShellUtils : PrivilegedShell {
    private const val TAG = "PixelGameBooster:Shell"
    const val COMMAND_TIMEOUT_SECONDS = 10L
    private const val STREAM_DRAIN_GRACE_SECONDS = 2L
    private const val EXIT_POLL_INTERVAL_MS = 25L

    private val commandExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "gamebooster-shell") }

    // stdout and stderr are drained on their own threads so a full pipe can never block the
    // process, and so the timeout in exec() is enforced even when a command never closes its output.
    private val streamDrainExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "gamebooster-shell-io").apply { isDaemon = true }
    }

    fun isShizukuAvailable(): Boolean =
        try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

    fun hasShizukuPermission(): Boolean {
        if (!isShizukuAvailable()) return false
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    // Root support removed: no su binary on test devices, and root is not a
    // supported privilege path for this app. Shizuku is the only privileged backend.

    fun hasPermission(context: Context): Boolean =
        hasShizukuPermission()

    override fun exec(command: String, timeoutSeconds: Long): ShellResult? {
        Log.d(TAG, "Executing: $command")
        // Shizuku is the only supported privileged backend. If the user has not
        // granted Pixel Game Booster permission in Shizuku settings, commands
        // cannot run — callers treat a null result as "nothing happened".
        if (!hasShizukuPermission()) {
            Log.w(TAG, "Shizuku permission not granted. Cannot execute privileged command: $command")
            return null
        }

        val process = try {
            ShizukuProcessHelper.newProcess(arrayOf("sh", "-c", command), null, "/")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Shizuku process", e)
            null
        } ?: return null

        return try {
            val stdout = drain(process.inputStream)
            val stderr = drain(process.errorStream)
            if (!waitForExit(process, timeoutSeconds)) {
                Log.e(TAG, "Shizuku command timed out after ${timeoutSeconds}s: $command")
                return null
            }
            val result = ShellResult(process.exitValue(), stdout.awaitText(), stderr.awaitText())
            if (!result.isSuccess) {
                Log.e(TAG, "Shizuku error (${result.exitCode}): ${result.stderr}")
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "Shizuku execution failed", e)
            null
        } finally {
            // Also closes the streams, which unblocks drain threads after a timeout.
            process.destroy()
        }
    }

    /**
     * Waits up to [timeoutSeconds] for [process] to exit; returns false on timeout.
     *
     * Never use Process.waitFor(long, TimeUnit) for a Shizuku process: ShizukuRemoteProcess
     * doesn't override it, and the JDK default polls exitValue() expecting an
     * IllegalThreadStateException while the process runs. Over binder that exception arrives as
     * a plain IllegalArgumentException, so the default throws instead of waiting.
     */
    @VisibleForTesting
    internal fun waitForExit(process: Process, timeoutSeconds: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        if (process is ShizukuRemoteProcess) {
            try {
                if (process.waitForTimeout(timeoutSeconds, TimeUnit.SECONDS)) return true
            } catch (e: RuntimeException) {
                Log.w(TAG, "waitForTimeout failed; polling for exit instead", e)
            }
        }
        // Fallback, and a final check if the server reported a timeout early.
        while (true) {
            try {
                process.exitValue()
                return true
            } catch (_: IllegalArgumentException) {
                // Still running. Covers IllegalThreadStateException (a subclass) and its binder form.
            }
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(EXIT_POLL_INTERVAL_MS)
        }
    }

    private fun drain(stream: InputStream): Future<String> =
        streamDrainExecutor.submit<String> { stream.bufferedReader().use { it.readText() } }

    private fun Future<String>.awaitText(): String =
        runCatching { get(STREAM_DRAIN_GRACE_SECONDS, TimeUnit.SECONDS) }.getOrDefault("")

    fun runCommandWithOutput(
        context: Context,
        command: String,
        notifyOnError: Boolean = false,
    ): String? = exec(command, COMMAND_TIMEOUT_SECONDS)?.stdout?.trim()

    fun runCommand(
        context: Context,
        command: String,
        onComplete: ((Boolean) -> Unit)? = null,
    ) {
        commandExecutor.execute {
            val success = runCommandBlocking(command)
            onComplete?.invoke(success)
        }
    }

    suspend fun execute(command: String): Boolean = withContext(Dispatchers.IO) {
        runCommandBlocking(command)
    }

    fun runCommandBlocking(command: String): Boolean =
        exec(command, COMMAND_TIMEOUT_SECONDS)?.isSuccess == true
}
