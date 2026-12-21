package kerneldroid.nightzuku.api

import android.os.ParcelFileDescriptor
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Out-of-band pipe/FD codec for transmitting multi-megabyte command vectors (`cmd`, `env`, `dir`)
 * across Binder IPC without hitting Android's 1 MiB Binder transaction buffer limit
 * (`TransactionTooLargeException`).
 */
object LargeExecCodec {

    private const val MAGIC = 0x4E5A4558 // "NZEX"
    private const val VERSION = 1
    private const val MAX_ARRAY_ITEMS = 65_536

    // Magic, version and two one-byte presence flags. Each array and string
    // additionally carries its own four-byte count or length.
    private const val FIXED_BYTES = 2 * Int.SIZE_BYTES + 2

    // A reader can stall indefinitely. Never queue another large buffer behind
    // blocked writers or run a pipe write on the caller's Binder thread.
    private val pipeWriterExecutor = ThreadPoolExecutor(
        0, 8, 30L, TimeUnit.SECONDS, SynchronousQueue<Runnable>(),
        java.util.concurrent.ThreadFactory { r ->
            Thread(r, "night-fd-cmd-writer").apply { isDaemon = true }
        }
    )

    data class DecodedExecRequest(
        val cmd: Array<String>,
        val env: Array<String>?,
        val dir: String?
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedExecRequest) return false
            return cmd.contentEquals(other.cmd) &&
                (env == null && other.env == null || (env != null && other.env != null && env.contentEquals(other.env))) &&
                dir == other.dir
        }

        override fun hashCode(): Int {
            var result = cmd.contentHashCode()
            result = 31 * result + (env?.contentHashCode() ?: 0)
            result = 31 * result + (dir?.hashCode() ?: 0)
            return result
        }
    }

    @JvmStatic
    fun estimateCommandBytes(cmd: Array<String>, env: Array<String>?, dir: String?): Int {
        var total = FIXED_BYTES.toLong() + Int.SIZE_BYTES
        for (value in cmd) total += Int.SIZE_BYTES + utf8Length(value)
        if (env != null) {
            total += Int.SIZE_BYTES
            for (value in env) total += Int.SIZE_BYTES + utf8Length(value)
        }
        if (dir != null) total += Int.SIZE_BYTES + utf8Length(dir)
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    // Avoid allocating encoded copies just to choose the transport. A lone
    // surrogate becomes the UTF-8 encoder's single-byte replacement ('?').
    private fun utf8Length(value: String?): Long {
        if (value == null) return 0
        var size = 0L
        var i = 0
        while (i < value.length) {
            val ch = value[i++]
            size += when {
                ch.code < 0x80 -> 1
                ch.code < 0x800 -> 2
                !ch.isSurrogate() -> 3
                ch.isHighSurrogate() && i < value.length && value[i].isLowSurrogate() -> {
                    i++
                    4
                }
                else -> 1
            }
        }
        return size
    }

    @JvmStatic
    @Throws(IOException::class)
    fun encodeToBytes(cmd: Array<String>, env: Array<String>?, dir: String?): ByteArray {
        if (cmd.isEmpty()) {
            throw IOException("Command array must not be empty")
        }
        if (cmd.size > MAX_ARRAY_ITEMS || (env != null && env.size > MAX_ARRAY_ITEMS)) {
            throw IOException("Command/env array exceeds maximum item count ($MAX_ARRAY_ITEMS)")
        }
        for (item in cmd) {
            if ((item as String?) == null) {
                throw IOException("Command array must not contain null entries")
            }
        }
        if (env != null) {
            for (item in env) {
                if ((item as String?) == null) {
                    throw IOException("Environment array must not contain null entries")
                }
            }
        }
        val estimated = estimateCommandBytes(cmd, env, dir)
        if (estimated > NightProtocol.EXEC_MAX_CMDLINE_BYTES) {
            throw IOException(
                "Command payload ($estimated bytes) exceeds maximum (${NightProtocol.EXEC_MAX_CMDLINE_BYTES} bytes)"
            )
        }

        val baos = ByteArrayOutputStream(estimated.coerceAtLeast(256))
        DataOutputStream(baos).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            writeStringArray(out, cmd)
            if (env != null) {
                out.writeByte(1)
                writeStringArray(out, env)
            } else {
                out.writeByte(0)
            }
            if (dir != null) {
                out.writeByte(1)
                val dirBytes = dir.toByteArray(StandardCharsets.UTF_8)
                out.writeInt(dirBytes.size)
                out.write(dirBytes)
            } else {
                out.writeByte(0)
            }
            out.flush()
        }
        val bytes = baos.toByteArray()
        if (bytes.size > NightProtocol.EXEC_MAX_CMDLINE_BYTES) {
            throw IOException(
                "Encoded command payload (${bytes.size} bytes) exceeds maximum (${NightProtocol.EXEC_MAX_CMDLINE_BYTES} bytes)"
            )
        }
        return bytes
    }

    @JvmStatic
    @Throws(IOException::class)
    fun decodeFromBytes(bytes: ByteArray): DecodedExecRequest {
        if (bytes.size > NightProtocol.EXEC_MAX_CMDLINE_BYTES) {
            throw IOException("Command payload exceeds maximum (${NightProtocol.EXEC_MAX_CMDLINE_BYTES} bytes)")
        }
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val request = decodeFrame(input)
        if (input.available() != 0) throw IOException("Trailing data in command payload")
        return request
    }

    @JvmStatic
    @Throws(IOException::class)
    fun decodeFromStream(stream: InputStream): DecodedExecRequest {
        // Do not wait for EOF on a live pipe once a complete frame has arrived.
        return decodeFrame(DataInputStream(BufferedInputStream(stream)))
    }

    private fun decodeFrame(input: DataInputStream): DecodedExecRequest {
        val magic = input.readInt()
        if (magic != MAGIC) {
            throw IOException("Invalid command payload magic: 0x${Integer.toHexString(magic)}")
        }
        val version = input.readInt()
        if (version != VERSION) {
            throw IOException("Unsupported command payload version: $version")
        }
        val budget = intArrayOf(NightProtocol.EXEC_MAX_CMDLINE_BYTES - FIXED_BYTES)
        val cmd = readStringArray(input, budget)
        if (cmd.isEmpty()) {
            throw IOException("Command array must not be empty")
        }
        val hasEnv = readPresence(input)
        val env = if (hasEnv) readStringArray(input, budget) else null
        val hasDir = readPresence(input)
        val dir = if (hasDir) readUtf8String(input, budget) else null
        return DecodedExecRequest(cmd, env, dir)
    }

    /**
     * Streams the encoded command payload over an OS pipe (`ParcelFileDescriptor.createPipe()`)
     * using a background writer thread so callers never deadlock on payloads exceeding the 64 KiB
     * kernel pipe buffer, including over `IBinder.FLAG_ONEWAY` calls.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun writeToPipe(cmd: Array<String>, env: Array<String>?, dir: String?): ParcelFileDescriptor {
        val encoded = encodeToBytes(cmd, env, dir)
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        try {
            pipeWriterExecutor.execute {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { it.write(encoded) }
                } catch (_: IOException) {
                    // The caller may have cancelled and closed the read end.
                    runCatching { writeEnd.close() }
                }
            }
        } catch (failure: Throwable) {
            runCatching { readEnd.close() }
            runCatching { writeEnd.close() }
            if (failure is RejectedExecutionException) {
                throw IOException("Too many concurrent command pipe writers", failure)
            }
            throw failure
        }
        return readEnd
    }

    @JvmStatic
    @Throws(IOException::class)
    fun decodeFromParcelFileDescriptor(pfd: ParcelFileDescriptor): DecodedExecRequest {
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            return decodeFromStream(input)
        }
    }

    @Throws(IOException::class)
    private fun writeStringArray(out: DataOutputStream, values: Array<String>) {
        out.writeInt(values.size)
        for (value in values) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            out.writeInt(bytes.size)
            out.write(bytes)
        }
    }

    private fun readPresence(input: DataInputStream): Boolean = when (input.readUnsignedByte()) {
        0 -> false
        1 -> true
        else -> throw IOException("Invalid command presence flag")
    }

    private fun readStringArray(input: DataInputStream, budget: IntArray): Array<String> {
        budget[0] -= Int.SIZE_BYTES
        val count = input.readInt()
        if (count !in 0..MAX_ARRAY_ITEMS || budget[0] < 0 || count > budget[0] / Int.SIZE_BYTES) {
            throw IOException("Invalid string array count: $count")
        }
        return Array(count) { readUtf8String(input, budget) }
    }

    private fun readUtf8String(input: DataInputStream, budget: IntArray): String {
        budget[0] -= Int.SIZE_BYTES
        val len = input.readInt()
        if (len < 0 || len > budget[0]) {
            throw IOException("Invalid string length $len (remaining budget=${budget[0]})")
        }
        budget[0] -= len
        if (len == 0) return ""
        val bytes = ByteArray(len)
        input.readFully(bytes)
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }
}
