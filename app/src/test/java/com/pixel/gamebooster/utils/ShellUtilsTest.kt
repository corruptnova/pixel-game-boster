package com.pixel.gamebooster.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

class ShellUtilsTest {

    /**
     * Behaves like Shizuku's remote process: it doesn't override waitFor(long, TimeUnit), and
     * the server's "still running" IllegalThreadStateException reaches the app over binder as a
     * plain IllegalArgumentException.
     */
    private class RemoteLikeProcess(private val pollsBeforeExit: Int) : Process() {
        var polls = 0
            private set

        override fun exitValue(): Int {
            if (polls++ < pollsBeforeExit) throw IllegalArgumentException("process hasn't exited")
            return 0
        }

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor(): Int = 0
        override fun destroy() = Unit
    }

    @Test
    fun jdkTimedWaitForThrowsOnARunningRemoteProcess() {
        // Root cause of commands being killed straight away on real devices.
        assertThrows(IllegalArgumentException::class.java) {
            RemoteLikeProcess(pollsBeforeExit = 3).waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun waitsForARunningRemoteProcessToExit() {
        val process = RemoteLikeProcess(pollsBeforeExit = 3)

        assertTrue(ShellUtils.waitForExit(process, timeoutSeconds = 5))
        assertEquals(4, process.polls)
    }

    @Test
    fun reportsTimeoutWhenTheProcessNeverExits() {
        assertFalse(ShellUtils.waitForExit(RemoteLikeProcess(Int.MAX_VALUE), timeoutSeconds = 0))
    }
}
