package com.damianogiusti.slowdowner.data.playback

import com.damianogiusti.slowdowner.data.source.DesktopAudioSourceRepository
import com.damianogiusti.slowdowner.domain.playback.LoopRegion
import com.damianogiusti.slowdowner.domain.playback.PlaybackEvent
import com.damianogiusti.slowdowner.domain.source.AudioSource
import com.damianogiusti.slowdowner.domain.source.OpenResult
import com.damianogiusti.slowdowner.logging.ConsoleLogger
import com.damianogiusti.slowdowner.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Through the real C++ engine in manual mode: the test pulls the audio, nothing plays. */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopPlaybackEngineTest {

    private val native = NativeEngine.manual(RATE)
    private val file = toneFile()

    @AfterTest
    fun tearDown() {
        native.close()
        file.delete()
    }

    @Test
    fun `when closed while polling then the freed engine is never read`() {
        // Without the lock, close() could free the engine during a poll: SIGSEGV in take_events, seen in CI.
        val scope = CoroutineScope(Dispatchers.Default)
        repeat(300) { round ->
            val engine = DesktopPlaybackEngine(NativeEngine.manual(RATE), scope, pollInterval = 1.milliseconds)
            Thread.sleep((round % 4).toLong())
            engine.close()
        }
        scope.cancel()
    }

    @Test
    fun `when closed while a track decodes then close waits for the decode`() {
        // The decode runs on the IO dispatcher: quitting during it used to free the engine under sd_engine_open.
        val long = toneFile(seconds = 120)
        try {
            repeat(12) { round ->
                val scope = CoroutineScope(Dispatchers.Default)
                val engine = DesktopPlaybackEngine(NativeEngine.manual(RATE), scope)
                var opened: FileOpenResult? = null
                val decode = thread { opened = engine.openFile(long.path) }
                Thread.sleep((round * 7 % 40).toLong())
                engine.close()
                decode.join(30_000)
                assertFalse(decode.isAlive, "the decode never returned")
                assertTrue(opened != null)
                // Closed: a later open is refused, not a call into freed memory.
                assertTrue(engine.openFile(long.path) is FileOpenResult.Failed)
                scope.cancel()
            }
        } finally {
            long.delete()
        }
    }

    @Test
    fun `when closed during a decode then close returns within its bound`() {
        // Quitting during a long open waited for the whole decode on the Swing thread. Whether the decode
        // is still running when close starts depends on the machine: the bound must hold either way.
        val long = toneFile(seconds = 120)
        try {
            repeat(6) { round ->
                val scope = CoroutineScope(Dispatchers.Default)
                val native = NativeEngine.manual(RATE)
                val engine = DesktopPlaybackEngine(native, scope)
                val decode = thread { engine.openFile(long.path) }
                Thread.sleep((round * 3).toLong())
                val started = TimeSource.Monotonic.markNow()
                val result = engine.closeWithin(callsTimeout = 1.milliseconds, freeTimeout = 5.seconds)
                val waited = started.elapsedNow()
                decode.join(30_000)
                assertFalse(decode.isAlive, "the decode never returned")
                assertTrue(waited < 2.seconds, "close waited $waited")
                assertTrue(result != EngineCloseResult.FREE_STILL_RUNNING, "result $result")
                assertTrue(engine.openFile(long.path) is FileOpenResult.Failed)
                assertEquals(result, engine.closeWithin())
                // Left allocated if the decode outlasted the wait: free it now that the decode is over.
                native.close()
                scope.cancel()
            }
        } finally {
            long.delete()
        }
    }

    @Test
    fun `half speed from the slider plays half as fast`() = runTest {
        val engine = openEngine()
        engine.setSpeedFromSlider(2_450)
        assertEquals(50f, engine.speedPercent, 0.01f)
        engine.togglePlayStop()
        playFor(4.0)
        assertEquals(0.2f, engine.position, 0.01f)
    }

    @Test
    fun `A and B buttons make a loop that playback stays in`() = runTest {
        val engine = openEngine()
        engine.togglePlayStop()
        playFor(3.0)
        engine.markLoopStart()
        playFor(1.0)
        engine.markLoopEnd()
        assertTrue(engine.isLoopOn)
        assertEquals(0.295f, engine.loopStart, 0.005f)
        assertEquals(0.395f, engine.loopEnd, 0.005f)
        assertEquals(engine.loopStart, engine.position, 0.001f)
        repeat(30) {
            playFor(0.1)
            assertTrue(engine.position in engine.loopStart - 0.001f..engine.loopEnd + 0.001f, "at ${engine.position}")
        }
    }

    @Test
    fun `a loop turned on with the playhead past B moves to A`() = runTest {
        val engine = openEngine()
        engine.setLoop(LoopRegion(0.2f, 0.3f, isOn = false))
        engine.seekTo(0.6f)

        engine.setLoopOn(true)

        assertEquals(0.2f, engine.position, 0.001f)
    }

    @Test
    fun `a loop turned on past B while stopped loops when played`() = runTest {
        val engine = openEngine()
        engine.setLoop(LoopRegion(0.2f, 0.3f, isOn = false))
        engine.seekTo(0.6f)
        engine.setLoopOn(true)

        engine.togglePlayStop()
        repeat(40) {
            playFor(0.1)
            assertTrue(engine.position in 0.199f..0.301f, "at ${engine.position}")
        }
    }

    @Test
    fun `doubling a loop that leaves the playhead past B moves to A`() = runTest {
        val engine = openEngine()
        engine.setLoop(LoopRegion(0.2f, 0.3f, isOn = true))
        engine.seekTo(0.6f)

        engine.doubleLoop()

        assertEquals(0.4f, engine.loopEnd, 0.001f)
        assertEquals(0.2f, engine.position, 0.001f)
    }

    @Test
    fun `a loop turned on with the playhead inside it does not move`() = runTest {
        val engine = openEngine()
        engine.setLoop(LoopRegion(0.2f, 0.4f, isOn = false))
        engine.seekTo(0.3f)

        engine.setLoopOn(true)

        assertEquals(0.3f, engine.position, 0.001f)
    }

    @Test
    fun `turning the loop off keeps its points for later`() = runTest {
        val engine = openEngine()
        engine.setLoop(LoopRegion(0.2f, 0.4f, isOn = true))
        engine.setLoopOn(false)
        assertFalse(engine.isLoopOn)
        assertEquals(0.2f, engine.loopStart)
        engine.setLoopOn(true)
        assertEquals(LoopRegion(0.2f, 0.4f, isOn = true), LoopRegion(engine.loopStart, engine.loopEnd, engine.isLoopOn))
    }

    @Test
    fun `the end of the file stops playback and is reported`() = runTest {
        val engine = openEngine()
        val events = mutableListOf<PlaybackEvent>()
        backgroundScope.launch { engine.events.toList(events) }
        engine.seekTo(0.95f)
        engine.togglePlayStop()
        playFor(1.0)
        advanceTimeBy(100)
        runCurrent()
        assertTrue(PlaybackEvent.ReachedEnd in events, "events: $events")
        assertFalse(engine.isPlaying)
    }

    @Test
    fun `the poll publishes the position as a state, not as events`() = runTest {
        val engine = openEngine()
        val events = mutableListOf<PlaybackEvent>()
        backgroundScope.launch { engine.events.toList(events) }
        runCurrent()
        engine.togglePlayStop()
        runCurrent()
        events.clear()

        playFor(2.0)
        advanceTimeBy(60)
        runCurrent()

        assertEquals(0.2f, engine.positionFlow.value, 0.01f)
        assertTrue(events.isEmpty(), "events: $events")
    }

    @Test
    fun `a seek moves the position state at once`() = runTest {
        val engine = openEngine()

        engine.seekTo(0.6f)

        assertEquals(0.6f, engine.positionFlow.value, 0.001f)
    }

    @Test
    fun `a pitch step that snaps to the same semitone changes nothing`() = runTest {
        val engine = openEngine()
        val events = mutableListOf<PlaybackEvent>()
        backgroundScope.launch { engine.events.toList(events) }
        runCurrent()
        engine.setPitchSemitones(2f)
        engine.setSpeedPercent(80f)
        runCurrent()
        events.clear()

        engine.setPitchSemitones(2f)
        engine.setSpeedPercent(80f)
        // A drag inside the same semitone: the slider snaps to where it already is.
        engine.setPitchFromSlider(engine.pitchSliderPosition + 1)
        runCurrent()

        assertTrue(events.isEmpty(), "events: $events")
        assertEquals(2f, engine.pitchSemitones)
    }

    @Test
    fun `a closed engine stops polling and refuses calls`() = runTest {
        val engine = openEngine()
        engine.close()
        advanceTimeBy(200)
        runCurrent()
        assertFailsWith<IllegalStateException> { engine.position }
    }

    @Test
    fun `export writes an MP3 with the current speed`() = runTest {
        val engine = openEngine()
        engine.setSpeedPercent(200f)
        val output = File.createTempFile("desktop-export", ".mp3")
        val export = requireNotNull(native.beginExport(output.path))
        var progress = 0f
        while (true) progress = export.next() ?: break
        assertTrue(export.finish())
        assertTrue(progress > 0.9f, "last progress $progress")
        // 10 s at double speed = 5 s at 192 kbps ≈ 120 kB.
        assertTrue(output.length() in 100_000..140_000, "size ${output.length()}")
        output.delete()
    }

    @Test
    fun `when volume is normalized then the tone plays at the target loudness`() = runTest {
        val engine = openEngine()
        // 441 Hz at -6.2 dBFS on both channels: about -6.9 LUFS, so 9.1 dB down to -16.
        assertEquals(-6.9, native.loudnessLufs, 0.1)
        assertEquals(-16 - native.loudnessLufs, native.normalizationGainDb, 1e-9)
        engine.togglePlayStop()
        val original = rms(native.render(RATE))

        engine.setVolumeNormalized(true)
        playFor(0.1) // past the switch, which fades out and back in
        val normalized = rms(native.render(RATE))

        assertEquals(native.normalizationGainDb, 20 * log10(normalized / original), 0.2)
    }

    @Test
    fun `when volume normalization is off then the level is the original`() = runTest {
        val engine = openEngine()
        engine.togglePlayStop()
        playFor(0.1) // past the fade in
        val original = rms(native.render(RATE))

        engine.setVolumeNormalized(true)
        playFor(0.5)
        engine.setVolumeNormalized(false)
        playFor(0.1)

        assertEquals(original, rms(native.render(RATE)), 1e-3)
    }

    @Test
    fun `a missing file does not open and is a warning`() = runTest {
        val engine = DesktopPlaybackEngine(native, backgroundScope)
        val logged = mutableListOf<String>()
        val repository = DesktopAudioSourceRepository(engine, LineLogger(logged))

        assertEquals(OpenResult.Failed, repository.open(AudioSource.LocalFile("/nope/missing.m4a")))
        assertFalse(engine.isOpen)
        assertEquals(listOf("W Cannot open track {extension=m4a, source=other, size=<10MB, reason=unreadable}"), logged)
    }

    @Test
    fun `a file the decoder rejects is an error`() = runTest {
        val engine = DesktopPlaybackEngine(native, backgroundScope)
        val logged = mutableListOf<String>()
        val notAudio = File.createTempFile("not-audio", ".mp3").apply {
            writeText("not audio")
            deleteOnExit()
        }

        val result = DesktopAudioSourceRepository(engine, LineLogger(logged)).open(AudioSource.LocalFile(notAudio.path))

        assertEquals(OpenResult.Failed, result)
        val line = logged.single()
        assertTrue(line.startsWith("E Cannot open track {extension=mp3, source=other, size=<10MB, reason=decoder, detail="), line)
        assertFalse(notAudio.name in line || notAudio.parent in line, line)
    }

    @Test
    fun `a YouTube import the decoder rejects logs the link of its video and no other name`() = runTest {
        val engine = DesktopPlaybackEngine(native, backgroundScope)
        val folder = createTempDirectory("links").toFile()
        try {
            val links = listOf(
                "yt_abcDEF_-123.m4a" to "https://youtu.be/abcDEF_-123",
                // Not a video id: a file of the user's that only looks like an import.
                "yt_My own song.m4a" to null,
                "local_abcDEF_-123.m4a" to null,
            )
            for ((name, expected) in links) {
                val notAudio = File(folder, name).apply { writeText("not audio") }
                val logged = mutableListOf<String>()

                DesktopAudioSourceRepository(engine, LineLogger(logged)).open(AudioSource.LocalFile(notAudio.path))

                val line = logged.single()
                assertTrue("reason=decoder" in line, line)
                if (expected != null) assertTrue(line.endsWith(", url=$expected}"), line) else assertFalse("url=" in line, line)
                assertFalse(folder.name in line || "My own song" in line, line)
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun `a track too long for memory is TooLong and a warning without a native detail`() = runTest {
        val engine = DesktopPlaybackEngine(native, backgroundScope)
        native.setMemoryBudget(1_000)
        val logged = mutableListOf<String>()

        val result = DesktopAudioSourceRepository(engine, LineLogger(logged)).open(AudioSource.LocalFile(file.path))

        assertEquals(OpenResult.TooLong, result)
        assertFalse(engine.isOpen)
        assertEquals(listOf("W Cannot open track {extension=wav, source=other, size=<10MB, reason=tooLong}"), logged)
    }

    @Test
    fun `the source is derived from the file name prefix and the name is never logged`() = runTest {
        val engine = DesktopPlaybackEngine(native, backgroundScope)
        native.setMemoryBudget(1_000)
        val folder = createTempDirectory("sources").toFile()
        try {
            val sources = listOf("yt_abc.wav" to "youtube", "local_abc.wav" to "file", "abc.wav" to "other")
            for ((name, expected) in sources) {
                val copy = File(folder, name).apply { writeBytes(file.readBytes()) }
                val logged = mutableListOf<String>()

                DesktopAudioSourceRepository(engine, LineLogger(logged)).open(AudioSource.LocalFile(copy.path))

                assertTrue("source=$expected," in logged.single(), logged.single())
                assertFalse("abc" in logged.single(), logged.single())
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun `the decode runs on the decode dispatcher, not on the caller's thread`() = runTest {
        val engine = DesktopPlaybackEngine(native, backgroundScope)
        val decodeThreads = mutableListOf<Thread>()
        val decode = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                Thread { decodeThreads += Thread.currentThread(); block.run() }.start()
            }
        }

        val opened = DesktopAudioSourceRepository(engine, ConsoleLogger(), decode).open(AudioSource.LocalFile(file.path))

        assertEquals(OpenResult.Opened, opened)
        assertEquals(1, decodeThreads.size)
        assertTrue(decodeThreads.single() !== Thread.currentThread())
    }

    /** One string per line: level, message and properties. */
    private class LineLogger(private val lines: MutableList<String>) : Logger {
        override fun d(message: String, properties: Map<String, String>) { lines += "D $message $properties" }
        override fun i(message: String, properties: Map<String, String>) { lines += "I $message $properties" }
        override fun w(message: String, throwable: Throwable?, properties: Map<String, String>) { lines += "W $message $properties" }
        override fun e(message: String, throwable: Throwable?, properties: Map<String, String>) { lines += "E $message $properties" }
    }

    private suspend fun TestScope.openEngine(): DesktopPlaybackEngine {
        val engine = DesktopPlaybackEngine(native, backgroundScope)
        assertEquals(OpenResult.Opened, DesktopAudioSourceRepository(engine, ConsoleLogger()).open(AudioSource.LocalFile(file.path)))
        assertEquals(10f, engine.durationSeconds, 0.01f)
        return engine
    }

    private fun playFor(seconds: Double) {
        native.render((seconds * RATE).toInt())
    }

    private companion object {
        const val RATE = 44_100

        /** 16-bit stereo, 441 Hz; 10 s by default. */
        fun toneFile(seconds: Int = 10): File {
            val frames = seconds * RATE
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
            return File.createTempFile("desktop-engine", ".wav").apply { writeBytes(header.array() + data.array()) }
        }
    }
}

private fun assertEquals(expected: Float, actual: Float, tolerance: Float) =
    assertTrue(abs(expected - actual) <= tolerance, "expected $expected ± $tolerance, was $actual")

private fun assertEquals(expected: Double, actual: Double, tolerance: Double) =
    assertTrue(abs(expected - actual) <= tolerance, "expected $expected ± $tolerance, was $actual")

private fun rms(samples: FloatArray): Double = sqrt(samples.sumOf { it.toDouble() * it } / samples.size)
