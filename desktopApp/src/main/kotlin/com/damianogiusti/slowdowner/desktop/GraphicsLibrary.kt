package com.damianogiusti.slowdowner.desktop

import com.damianogiusti.slowdowner.data.playback.WindowsLibraryLoad
import org.jetbrains.skiko.Library
import java.awt.GraphicsEnvironment
import java.io.File
import java.util.Locale
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/**
 * Skia's native library (skiko), which draws every Compose window and the splash texts.
 *
 * Skiko loads it the first time something needs it, and reports a failure only to that first caller:
 * later loads return as if it had worked, and the first native call then fails with an
 * UnsatisfiedLinkError that names a method, not the cause (DOWNSTEP-N). So main() loads it itself,
 * first, and keeps the error for the log and for a plain Swing message.
 */
internal object GraphicsLibrary {

    /** Null when the library loaded. */
    fun load(): Throwable? = try {
        Library.load()
        null
    } catch (e: Throwable) {
        // An Error too: a DLL that Windows refuses is an UnsatisfiedLinkError.
        e
    }

    /**
     * Few values on purpose, a log property: blocked_by_policy (Smart App Control or a policy of the
     * PC), missing (no DLL next to the app) or load_failed.
     */
    fun reason(libraryFolder: String? = System.getProperty(LIBRARY_PATH)): String {
        // A dev run: skiko unpacks its library from the jar, there is no folder to look in.
        if (libraryFolder == null) return LOAD_FAILED
        val file = libraryFile(File(libraryFolder)) ?: return MISSING
        val code = runCatching { WindowsLibraryLoad.errorCode(file.toPath()) }.getOrNull()
        return if (WindowsLibraryLoad.isBlockedByPolicy(code)) BLOCKED_BY_POLICY else LOAD_FAILED
    }

    /** The library the packaged app ships, in the folder the launcher names (skiko.library.path). */
    private fun libraryFile(folder: File): File? =
        folder.listFiles { file -> "skiko-" in file.name && file.extension in LIBRARY_EXTENSIONS }?.firstOrNull()

    /** Says why the app cannot open, then returns when the user closes the message. */
    fun showCannotStart(reason: String) {
        if (GraphicsEnvironment.isHeadless()) return
        val italian = Locale.getDefault(Locale.Category.DISPLAY).language == "it"
        val message = when {
            reason == BLOCKED_BY_POLICY && italian ->
                "Windows ha bloccato un file di Downstep: Smart App Control o un criterio di sicurezza di questo PC non lo lascia caricare. " +
                    "Chiudi Downstep e riaprilo tra qualche minuto. Se il PC è gestito da un'organizzazione, chiedi al suo reparto IT di consentire Downstep."
            reason == BLOCKED_BY_POLICY ->
                "Windows blocked a file of Downstep: Smart App Control or a security policy of this PC does not let it load. " +
                    "Close Downstep and open it again in a few minutes. If an organization manages this PC, ask its IT to allow Downstep."
            italian ->
                "Downstep non riesce ad aprire la finestra: un suo file manca o non si carica. Scarica di nuovo Downstep da downstep.app e sostituisci la cartella dell'app."
            else ->
                "Downstep cannot open its window: one of its files is missing or does not load. Download Downstep again from downstep.app and replace the app's folder."
        }
        // Plain Swing: it does not need skiko.
        runCatching { SwingUtilities.invokeAndWait { JOptionPane.showMessageDialog(null, message, "Downstep", JOptionPane.ERROR_MESSAGE) } }
    }

    const val BLOCKED_BY_POLICY = "blocked_by_policy"
    const val MISSING = "missing"
    const val LOAD_FAILED = "load_failed"
    private const val LIBRARY_PATH = "skiko.library.path"
    private val LIBRARY_EXTENSIONS = setOf("dll", "dylib", "so")
}
