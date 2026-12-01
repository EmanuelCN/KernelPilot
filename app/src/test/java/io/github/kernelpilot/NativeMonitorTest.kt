package io.github.kernelpilot

import io.github.kernelpilot.core.io.NativeMonitor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class NativeMonitorTest {
    @Test fun reusesPlansAndDecodesMultilineValues() = runBlocking {
        var registered = 0
        val process = Worker { input, output ->
            assertEquals(1, input.readInt())
            assertEquals(0, input.readInt())
            registered++
            assertEquals(1, input.readInt())
            assertEquals("/proc/stat", input.path())
            repeat(2) { tick ->
                input.expectRead()
                record(input, output, 0, "  line $tick\nsecond line  ")
                output.writeInt(-1)
                output.flush()
            }
        }
        val monitor = NativeMonitor(File("unused"), { true }) { process }
        repeat(2) { tick ->
            val output = monitor.read(listOf("/proc/stat"), 2000, { true }) { _, _ -> error("interrupted") }
            assertEquals(mapOf("/proc/stat" to "line $tick\nsecond line"), output?.values)
            assertEquals(emptySet<String>(), output?.fallback)
        }
        process.check()
        assertEquals(1, registered)
    }

    @Test fun preservesPrefixAndRecoversSuffixWithoutReadmittingBlockedPath() = runBlocking {
        val released = CountDownLatch(1)
        val paths = listOf("/proc/stat", "/sys/blocked", "/proc/meminfo")
        val interrupted = mutableSetOf<String>()
        val process = Worker { input, output ->
            assertEquals(1, input.readInt())
            assertEquals(0, input.readInt())
            assertEquals(paths.size, input.readInt())
            assertEquals(paths, List(paths.size) { input.path() })
            input.expectRead()
            record(input, output, 0, "cpu")
            output.writeInt(1)
            output.flush()
            assertEquals(1, input.readUnsignedByte())
            check(released.await(5, TimeUnit.SECONDS))
        }
        try {
            val monitor = NativeMonitor(File("unused"), { true }) { process }
            val result = monitor.read(paths, 300, { it !in interrupted }) { path, _ -> interrupted += path }
            assertEquals(mapOf("/proc/stat" to "cpu"), result?.values)
            assertEquals(setOf("/proc/meminfo"), result?.fallback)
            assertEquals(setOf("/sys/blocked"), interrupted)
        } finally {
            released.countDown()
            process.check()
        }
    }

    @Test fun skipsNodesWhoseAuthorizationChangesAfterRegistration() = runBlocking {
        var allowed = true
        val process = Worker { input, output ->
            assertEquals(1, input.readInt())
            assertEquals(0, input.readInt())
            assertEquals(1, input.readInt())
            assertEquals("/sys/node", input.path())
            input.expectRead()
            allowed = false
            output.writeInt(0)
            output.flush()
            assertEquals(2, input.readUnsignedByte())
            output.writeInt(-1)
            output.flush()
        }
        val monitor = NativeMonitor(File("unused"), { true }) { process }
        val result = monitor.read(listOf("/sys/node"), 2000, { allowed }) { _, _ -> error("interrupted") }
        assertNull(result?.values?.get("/sys/node"))
        assertEquals(emptySet<String>(), result?.fallback)
        process.check()
    }

    private class Worker(run: (DataInputStream, DataOutputStream) -> Unit) : Process() {
        private val fromWorker = PipedInputStream()
        private val toWorker = PipedOutputStream()
        private val workerInput = PipedInputStream(toWorker)
        private val workerOutput = PipedOutputStream(fromWorker)
        private var error: Throwable? = null
        private val job = thread(isDaemon = true) {
            try {
                DataOutputStream(workerOutput).use { output ->
                    output.writeInt(0x4b504d01)
                    output.flush()
                    DataInputStream(workerInput).use { input -> run(input, output) }
                }
            } catch (e: Throwable) {
                error = e
                fromWorker.close()
            }
        }

        fun check() {
            job.join(3000)
            error?.let { throw AssertionError(it) }
            check(!job.isAlive)
        }

        override fun getOutputStream() = toWorker
        override fun getInputStream() = fromWorker
        override fun getErrorStream() = "".byteInputStream()
        override fun waitFor(): Int { job.join(); return exitValue() }
        override fun exitValue(): Int = if (job.isAlive) throw IllegalThreadStateException() else 0
        override fun destroy() { toWorker.close() }
    }

    private companion object {
        fun DataInputStream.path(): String = ByteArray(readInt()).also(::readFully).decodeToString()
        fun DataInputStream.expectRead() {
            assertEquals(2, readInt())
            assertEquals(0, readInt())
            if (readLong() <= 0L) throw IOException("Missing deadline")
        }

        fun record(input: DataInputStream, output: DataOutputStream, index: Int, value: String) {
            output.writeInt(index)
            output.flush()
            assertEquals(1, input.readUnsignedByte())
            val bytes = value.encodeToByteArray()
            output.writeInt(bytes.size)
            output.write(bytes)
            output.writeInt(0)
            output.flush()
        }
    }
}
