package kerneldroid.nightzuku.api

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LargeExecCodecTest {

    @Test
    fun `encodeToBytes and decodeFromBytes round-trip multi-megabyte app_process command`() {
        val hugeArg = "X".repeat(2 * 1024 * 1024) // 2 MiB (> 1 MiB Binder transaction limit)
        val cmd = arrayOf(
            "/system/bin/app_process64",
            "-Djava.class.path=/data/app/client.apk",
            "/system/bin",
            "--nice-name=client:large",
            "com.example.Main",
            "--data=$hugeArg"
        )
        val env = arrayOf("FOO=bar", "CLASSPATH=/data/app/client.apk")
        val dir = "/data/local/tmp"

        assertTrue(LargeExecCodec.estimateCommandBytes(cmd, env, dir) > NightProtocol.EXEC_INLINE_PARCEL_THRESHOLD_BYTES)
        val bytes = LargeExecCodec.encodeToBytes(cmd, env, dir)
        val decoded = LargeExecCodec.decodeFromBytes(bytes)

        assertArrayEquals(cmd, decoded.cmd)
        assertArrayEquals(env, decoded.env)
        assertEquals(dir, decoded.dir)
    }

    @Test
    fun `encodeToBytes handles null env and null dir`() {
        val cmd = arrayOf("/system/bin/sh", "-c", "echo ok")
        val decoded = LargeExecCodec.decodeFromBytes(LargeExecCodec.encodeToBytes(cmd, null, null))
        assertArrayEquals(cmd, decoded.cmd)
        assertNull(decoded.env)
        assertNull(decoded.dir)
    }

    @Test(expected = IOException::class)
    fun `encodeToBytes rejects payloads exceeding EXEC_MAX_CMDLINE_BYTES`() {
        val oversized = "A".repeat(NightProtocol.EXEC_MAX_CMDLINE_BYTES + 1024)
        LargeExecCodec.encodeToBytes(arrayOf("/system/bin/sh", "-c", oversized), null, null)
    }

    @Test(expected = IOException::class)
    fun `decodeFromStream accounts for per-element length headers against budget`() {
        val baos = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(baos).use { out ->
            out.writeInt(0x4E5A4558) // MAGIC
            out.writeInt(1)          // VERSION
            out.writeInt(1)          // cmd count
            out.writeInt(2)          // "sh"
            out.writeBytes("sh")
            out.writeByte(1)         // hasEnv = true
            // 65_536 empty strings consume 262_144 bytes of header overhead, and
            // combined with a 4 MiB dir string must exceed EXEC_MAX_CMDLINE_BYTES.
            out.writeInt(65_536)
            repeat(65_536) { out.writeInt(0) }
            out.writeByte(1)         // hasDir = true
            val dirBytes = ByteArray(NightProtocol.EXEC_MAX_CMDLINE_BYTES - 1024) { 'a'.code.toByte() }
            out.writeInt(dirBytes.size)
            out.write(dirBytes)
        }
        LargeExecCodec.decodeFromStream(baos.toByteArray().inputStream())
    }

    @Test
    fun `estimate matches wire bytes for Unicode and optional fields`() {
        val cmd = arrayOf("sh", "", "é", "汉字", "🌙", "\uD800")
        for (env in listOf(null, emptyArray(), arrayOf("LANG=русский"))) {
            for (dir in listOf(null, "", "/data/🌙")) {
                val bytes = LargeExecCodec.encodeToBytes(cmd, env, dir)
                assertEquals(bytes.size, LargeExecCodec.estimateCommandBytes(cmd, env, dir))
            }
        }
    }

    @Test
    fun `exact limit succeeds and stream rejects one extra byte including headers`() {
        val max = NightProtocol.EXEC_MAX_CMDLINE_BYTES
        val arg = "x".repeat(max - 18)
        val bytes = LargeExecCodec.encodeToBytes(arrayOf(arg), null, null)
        assertEquals(max, bytes.size)
        assertEquals(arg, LargeExecCodec.decodeFromStream(bytes.inputStream()).cmd.single())
        val oversized = bytes.copyOf(max + 1)
        java.nio.ByteBuffer.wrap(oversized).putInt(12, arg.length + 1)
        oversized[max - 2] = 120
        assertThrows(IOException::class.java) {
            LargeExecCodec.decodeFromStream(oversized.inputStream())
        }
    }

    @Test
    fun `reject invalid presence flags malformed UTF8 and trailing bytes`() {
        val frame = LargeExecCodec.encodeToBytes(arrayOf("x"), null, null)
        for (index in 16..18) {
            val invalid = frame.clone()
            invalid[index] = -1
            assertThrows(IOException::class.java) { LargeExecCodec.decodeFromBytes(invalid) }
        }
        assertThrows(IOException::class.java) { LargeExecCodec.decodeFromBytes(frame + 0.toByte()) }
    }
}
