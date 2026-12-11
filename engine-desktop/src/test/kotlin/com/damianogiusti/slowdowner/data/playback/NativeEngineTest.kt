package com.damianogiusti.slowdowner.data.playback

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Every native call, once. They are `invokeExact` calls: a cast or an argument type that does not
 * match the function's descriptor only fails at run time (WrongMethodTypeException), so each one
 * has to run somewhere.
 */
class NativeEngineTest {

    private val file = toneFile()

    @AfterTest
    fun tearDown() {
        file.delete()
    }

    @Test
    fun `every getter and setter goes through`() {
        val native = NativeEngine.manual(RATE)
        assertEquals(RATE, native.sampleRate)
        assertFalse(native.isOpen)
        native.setMemoryBudget(0)
        assertEquals(NativeEngine.OPEN_OK, native.openError)
        assertEquals(0, native.peaks(0.0, 1.0, 16).size)
        assertTrue(native.open(file.path))
        assertEquals("", native.openErrorText())
        assertTrue(native.isOpen)
        assertEquals(2.0, native.durationSeconds, 0.01)
        val peaks = native.peaks(0.0, 1.0, 16)
        assertEquals(16, peaks.size)
        // The tone peaks at 16000 of 32768.
        assertTrue(peaks.all { abs(it - 0.488f) < 0.01f }, peaks.joinToString())

        native.setSpeed(1.0)
        native.setPitch(0.0)
        native.setMix(0.5)
        native.setEqEnabled(true)
        repeat(NativeEngine.EQ_BANDS) { native.setEqBand(it, 0.0) }
        native.setPreamp(0.0)
        native.setOutputGain(1.0)
        native.setNormalization(true)
        native.loudnessLufs
        native.normalizationGainDb
        native.setLoop(0.0, 1.0, enabled = false)
        native.seek(0.25)
        assertEquals(0.25, native.position, 0.001)
        native.setLoopAndSeek(0.5, 0.75, enabled = true, position = 0.5)
        assertEquals(0.5, native.position, 0.001)

        native.setPlaying(true)
        assertTrue(native.isPlaying)
        val audio = native.render(RATE / 10)
        assertEquals(RATE / 10 * 2, audio.size)
        assertTrue(audio.any { abs(it) > 0.01f }, "plays silence")
        assertTrue(native.position in 0.5..0.75)
        assertEquals(0, native.takeEvents())

        native.setPlaying(false)
        assertFalse(native.isPlaying)
        native.closeFile()
        assertFalse(native.isOpen)
        native.close()
    }

    @Test
    fun `the stem calls go through, and a single file takes the engine back`() {
        val stem = File.createTempFile("native-stem", ".mp3")
        try {
            val writer = (NativeStemWriter.open(stem.path, StemFormat(RATE, channels = 2)) as StemWriterOpenResult.Opened).writer
            assertTrue(writer.write(FloatArray(RATE * 2) { 0.1f }))
            writer.close()
            assertTrue(writer.isComplete)

            NativeEngine.manual(RATE).use { native ->
                assertEquals(0, native.stemCount)
                assertTrue(native.openStems(listOf(stem.path, stem.path)))
                assertEquals(2, native.stemCount)
                assertEquals(1.0, native.durationSeconds, 0.01)
                native.setStemGain(1, 0.5)
                native.setStemGain(NativeEngine.MAX_STEMS, 0.0) // out of range: ignored, not an error

                assertFalse(native.openStems(emptyList()))
                assertEquals(NativeEngine.OPEN_FAILED, native.openError)
                assertEquals(2, native.stemCount)

                assertTrue(native.open(file.path))
                assertEquals(0, native.stemCount)
            }
        } finally {
            stem.delete()
        }
    }

    @Test
    fun `a bounded close frees the engine and refuses later calls`() {
        val native = NativeEngine.manual(RATE)
        assertTrue(native.open(file.path))
        assertTrue(native.closeWithin(5.seconds))
        assertFailsWith<IllegalStateException> { native.isOpen }
        // Already closed: nothing left to free.
        assertTrue(native.closeWithin(Duration.ZERO))
        native.close()
    }

    @Test
    fun `when the budget is smaller than the decoded track then open fails as too long`() {
        NativeEngine.manual(RATE).use { native ->
            native.setMemoryBudget(1_000) // the 2 s tone needs about 700 KB

            assertFalse(native.open(file.path))

            assertEquals(NativeEngine.OPEN_TOO_LONG, native.openError)
            assertFalse(native.isOpen)
        }
    }

    @Test
    fun `when the budget is automatic then the same track opens and the error is cleared`() {
        NativeEngine.manual(RATE).use { native ->
            native.setMemoryBudget(1_000)
            assertFalse(native.open(file.path))

            native.setMemoryBudget(0)

            assertTrue(native.open(file.path))
            assertEquals(NativeEngine.OPEN_OK, native.openError)
            assertEquals("", native.openErrorText())
        }
    }

    @Test
    fun `when the file is not audio then open fails with a detail that has no path`() {
        val notAudio = File.createTempFile("not-audio", ".m4a").apply { writeText("not audio") }
        try {
            NativeEngine.manual(RATE).use { native ->
                assertFalse(native.open(notAudio.path))

                assertEquals(NativeEngine.OPEN_FAILED, native.openError)
                val detail = native.openErrorText()
                assertTrue(detail.isNotEmpty())
                assertFalse(notAudio.path in detail || notAudio.name in detail, detail)
            }
        } finally {
            notAudio.delete()
        }
    }

    @Test
    fun `the end of the file is an event`() {
        NativeEngine.manual(RATE).use { native ->
            assertTrue(native.open(file.path))
            native.seek(0.9)
            native.setPlaying(true)
            native.render(RATE)
            assertEquals(NativeEngine.EVENT_REACHED_END, native.takeEvents() and NativeEngine.EVENT_REACHED_END)
        }
    }

    @Test
    fun `an export runs to the end`() {
        NativeEngine.manual(RATE).use { native ->
            assertTrue(native.open(file.path))
            val output = File.createTempFile("native-export", ".mp3")
            val export = assertNotNull(native.beginExport(output.path))
            var chunks = 0
            while (export.next() != null) chunks++
            assertTrue(chunks > 0)
            assertTrue(export.finish())
            assertTrue(output.length() > 10_000, "size ${output.length()}")
            output.delete()
        }
    }

    @Test
    fun `an export of a part runs to the end and is shorter`() {
        NativeEngine.manual(RATE).use { native ->
            assertTrue(native.open(file.path))
            val whole = File.createTempFile("native-export-whole", ".mp3")
            val part = File.createTempFile("native-export-part", ".mp3")
            exportAll(assertNotNull(native.beginExport(whole.path)))
            val partExport = native.beginExportPart(
                part.path,
                NativeEngine.ExportPart(0.25, 0.5, NativeEngine.EXPORT_SOUND_ORIGINAL),
            )
            exportAll(assertNotNull(partExport))
            val ratio = part.length().toDouble() / whole.length()
            assertTrue(ratio in 0.2..0.3, "part/whole $ratio")
            whole.delete()
            part.delete()
        }
    }

    @Test
    fun `an invalid part exports nothing`() {
        NativeEngine.manual(RATE).use { native ->
            assertTrue(native.open(file.path))
            val output = File.createTempFile("native-export", ".mp3").apply { deleteOnExit() }
            val reversed = NativeEngine.ExportPart(0.5, 0.25, NativeEngine.EXPORT_SOUND_CURRENT)
            assertNull(native.beginExportPart(output.path, reversed))
        }
    }

    private fun exportAll(export: NativeEngine.NativeExport) {
        while (export.next() != null) Unit
        assertTrue(export.finish())
    }

    @Test
    fun `nothing open exports nothing`() {
        NativeEngine.manual(RATE).use { native ->
            assertNull(native.beginExport(File.createTempFile("native-export", ".mp3").apply { deleteOnExit() }.path))
        }
    }

    @Test
    fun `a library that cannot be loaded says why`() {
        val notALibrary = File.createTempFile("sdengine", ".bin").apply {
            writeText("not a library")
            deleteOnExit()
        }

        val error = assertFailsWith<IllegalArgumentException> { NativeEngine.manual(RATE, notALibrary.toPath()) }

        assertIs<UnsatisfiedLinkError>(error.cause)
    }

    private companion object {
        const val RATE = 44_100

        /** 2 s, 16-bit stereo, 441 Hz. */
        fun toneFile(): File {
            val frames = 2 * RATE
            val data = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames) { i ->
                val sample = (sin(2 * PI * 441 * i / RATE) * 16_000).toInt().toShort()
                data.putShort(sample).putShort(sample)
            }
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + frames * 4); put("WAVEfmt ".toByteArray())
                putInt(16); putShort(1); putShort(2); putInt(RATE); putInt(RATE * 4); putShort(4); putShort(16)
                put("data".toByteArray()); putInt(frames * 4)
            }
            return File.createTempFile("native-engine", ".wav").apply { writeBytes(header.array() + data.array()) }
        }
    }
}
