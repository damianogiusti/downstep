package com.damianogiusti.slowdowner.data.stems

import com.damianogiusti.slowdowner.logging.ConsoleLogger
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.sound.sampled.AudioSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Time and memory of a whole track, printed and not asserted. Skipped unless
 * `-Dslowdowner.stemModelBin=<.bin>` and `-Dslowdowner.stemFullTrack=<a WAV or any file the engine decodes>` are set.
 * The stem benchmark workflow runs it on the CI machines and collects the `PERF` lines.
 *
 * The memory is that of the test process (JVM heap and OpenVINO together). On macOS and Linux the resident
 * set size is sampled with `ps`; on Windows the peak working set is read once per run, because starting
 * PowerShell every 250 ms would take CPU from the separation it measures.
 */
class DemucsPipelinePerformanceTest {

    private val folder: File = Files.createTempDirectory("demucs-performance-test").toFile()
    private val windows = System.getProperty("os.name").startsWith("Windows")

    @AfterTest
    fun tearDown() {
        folder.deleteRecursively()
    }

    private fun command(vararg arguments: String): String {
        val process = ProcessBuilder(*arguments).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        process.waitFor()
        return output
    }

    private fun residentMegabytes(): Double =
        command("ps", "-o", "rss=", "-p", ProcessHandle.current().pid().toString()).toDouble() / 1024

    /** Since the process started, so after the first run it is the highest of all runs so far. */
    private fun peakWorkingSetMegabytes(): Double = command(
        "powershell", "-NoProfile", "-Command", "(Get-Process -Id ${ProcessHandle.current().pid()}).PeakWorkingSet64",
    ).toDouble() / (1024 * 1024)

    private fun settledResidentMegabytes(): Double {
        repeat(3) { System.gc(); Thread.sleep(500) }
        return residentMegabytes()
    }

    /** Seconds of audio in [track], or null when Java cannot read its header (not a WAV). */
    private fun trackSeconds(track: File): Double? = runCatching {
        val format = AudioSystem.getAudioFileFormat(track)
        format.frameLength / format.format.frameRate.toDouble()
    }.getOrNull()?.takeIf { it > 0 }

    @Test
    fun `time and memory of a full track are printed`() {
        val bin = System.getProperty("slowdowner.stemModelBin")?.takeIf { it.isNotBlank() }
        val track = System.getProperty("slowdowner.stemFullTrack")?.takeIf { it.isNotBlank() }
        Assume.assumeTrue("slowdowner.stemModelBin and slowdowner.stemFullTrack are not both set", bin != null && track != null)
        val xml = File(requireNotNull(System.getProperty("slowdowner.stemModelXml")))
        val libraries = Path.of(requireNotNull(System.getProperty(OpenVinoRuntime.LIBRARY_DIR_PROPERTY)))
        val source = DemucsStemSeparatorDataSource(ConsoleLogger(), libraries)
        val audioSeconds = trackSeconds(File(requireNotNull(track)))

        println(
            "PERF system: %s %s, %d processors available to the JVM, track %s".format(
                System.getProperty("os.name"), System.getProperty("os.arch"), Runtime.getRuntime().availableProcessors(),
                audioSeconds?.let { "%.0f s".format(it) } ?: "of unknown length",
            ),
        )
        if (!windows) println("PERF rss before: %.0f MB".format(settledResidentMegabytes()))
        for (run in 1..2) {
            val stems = File(folder, "run$run").apply { mkdirs() }
            var peak = if (windows) 0.0 else residentMegabytes()
            val sampler = if (windows) null else Thread {
                while (!Thread.currentThread().isInterrupted) {
                    peak = maxOf(peak, residentMegabytes())
                    try { Thread.sleep(250) } catch (_: InterruptedException) { return@Thread }
                }
            }.apply { isDaemon = true; start() }
            val started = System.nanoTime()
            var lastProgress = 0f
            val outcome = runBlocking {
                source.separate(SeparationRequest(track, stems, listOf(xml, File(requireNotNull(bin))))) { lastProgress = it }
            }
            val seconds = (System.nanoTime() - started) / 1e9
            sampler?.interrupt()
            sampler?.join()
            assertIs<SeparationOutcome.Separated>(outcome)
            assertEquals(1f, lastProgress)
            val megabytes = stems.listFiles()!!.sumOf { it.length() } / 1e6
            val speed = audioSeconds?.let { ", %.2f× the track's length".format(seconds / it) }.orEmpty()
            val memory = if (windows) {
                "peak working set so far %.0f MB".format(peakWorkingSetMegabytes())
            } else {
                "peak rss %.0f MB, rss after close %.0f MB".format(peak, settledResidentMegabytes())
            }
            println("PERF run $run: %.1f s%s, %s, stems on disk %.1f MB".format(seconds, speed, memory, megabytes))
        }
    }
}
