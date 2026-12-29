package dev.sudharsana.babbleflow

import android.app.Application
import androidx.annotation.VisibleForTesting
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

open class BabbleFlowApplication:Application() {
    /** The name of this process. Open so a test can stand in for another process. */
    internal open fun processNameOf():String=getProcessName()

    /** The startup scan that stamps the newest recording time. Kept so a test can wait for it instead of racing it. */
    @Volatile internal var newestStampThread: Thread? = null

    private fun startDaemon(thread: Thread): Thread {
        thread.isDaemon = true
        // Forget threads that already ended, so the list never holds more than the live ones plus this one.
        startupThreads.removeAll { it.state == Thread.State.TERMINATED }
        startupThreads.add(thread)
        thread.start()
        return thread
    }

    /** Whether any phone speech model is installed. Reads disk, so call it off the main thread. Open so a test can stand in. */
    internal open fun phoneModelInstalled(): Boolean = LocalTranscriber.availableModels(this).isNotEmpty()

    /** The check that warms the native engine when a phone model is installed. Kept so a test can wait for it instead of racing it. */
    @Volatile internal var nativeWarmThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        val startedAt = System.currentTimeMillis()
        // First, so every request of this process already sees the On this phone only switch.
        PhoneOnly.install(this)
        LanguagePair.install(this)
        // The polishing engine process holds a native model and must not open the app's databases or sweep its files.
        if(processNameOf().endsWith(LocalPolishProcess.SUFFIX))return
        // The speaker process ([SpeakerService]) likewise does nothing here.
        if (processNameOf().endsWith(":speaker")) return
        // The import process ([ImportDecodeService]) parses untrusted files and must not sweep staging folders, private takes or caches, or open the app's databases.
        if (processNameOf().endsWith(":import")) return
        // A crash or kill must not leave "Use as connection key" in the text menu: no setup survives a restart, so the item goes off at every start.
        runCatching { BrowserPanel.endSession(this) }
        // Window background and system bars follow the in app Appearance choice from the first frame. Nothing is open yet, so nothing recreates. (The system draws the splash screen before Application.onCreate, so it follows the phone, not this choice.)
        runCatching { AppearanceMode.apply(AppearanceMode.read(this)) }
        // The on-phone speech engine loads on a worker thread, never on the main thread, and only when a phone model is installed: a cloud only
        // user maps no native code at start, and a device the build has no native libraries for never calls dlopen (see NativeEngine.supportedAbi).
        nativeWarmThread = startDaemon(Thread { runCatching { if (phoneModelInstalled()) NativeEngine.warm() } })
        // Disk work, so off the main thread, in this order: the cutoff (the leftover audio list offers only recordings older than this first start, see
        // NoteDeletion.leftovers; until it is stored nothing is offered, so a screen that reads it first fails closed), then the stale sweeps, then the
        // scan that reads every recording manifest and stamps the newest recording time (until it is stored nothing is offered).
        newestStampThread = startDaemon(Thread {
            runCatching { NoteDeletion.stampCutoff(this, startedAt) }
            // Private-session keys exist only in the old process; stale ciphertext is unrecoverable. Folders made by this process are skipped.
            runCatching { PrivateTakeRoots.sweepStale(cacheDir) }
            // A take history no longer allows that could not be deleted when it ended.
            runCatching { DiscardedTakes.sweep(this) }
            // A copy of a key that no connection owns any more.
            runCatching { Connections.dropUnownedMirrorKey(this) }
            // Server deletes left by a server that was forgotten keep no token.
            runCatching { VoiceDeletionQueue.forgetIfUnpaired(this) }
            runCatching { listOf("voice-exports",RECAP_PICTURE_DIR).flatMap {File(cacheDir,it).listFiles().orEmpty().asList()}.filter {System.currentTimeMillis()-it.lastModified()>3_600_000}.forEach {it.delete()} }
            runCatching { NoteDeletion.stampNewest(this) }
        })
        // Creating the usage sink starts the once a day retention run, off the main thread (ADR-006 section 4).
        startDaemon(Thread { runCatching { UsageSinks.sink(this) } })
        // Files of a retired polishing model id are 2 GiB or more each; nothing else deletes them.
        startDaemon(Thread { runCatching { LocalModelDownloader(filesDir,File(cacheDir,"litertlm")).deleteRetired(LocalPolishModels.ALL) } })
        // The home screen widget shows the latest note's title, so it redraws when the notes change. Nothing runs without a widget on screen.
        QuickWidget.watch(this)
        // A shared file job that a runner held when Android ended the last process waits for a tap now. Only the main process: the `:import` process starts
        // for every decode, and a job that is decoding right then must not be paused by its own decoder starting.
        // The same thread then deletes staged shared files that no open job refers to (a copy cut short by a kill). Main process only: the `:import` process never sweeps.
        if(processNameOf()==packageName)startDaemon(Thread {
            runCatching { ShareImportRuntime.recoverAfterKill(this, startedAt) }
            runCatching { ShareStaging.sweep(ImportStaging.android(this), ShareJobs.get(this)) }
        })
    }

    companion object {
        /**
         * Every background thread [onCreate] has started in this process, in start order, so a test can join them all instead of racing the files and
         * preferences they write. Process wide on purpose: a Robolectric test builds a new application each time, and an earlier test's threads can still be
         * running during the next test. Production has one application per process, so there it holds the five threads of that one start. Filled before each
         * thread starts; nothing in the app reads it. (The home screen widget watcher is not here: it writes nothing and, when a widget exists, lives for the
         * whole process.)
         */
        @VisibleForTesting internal val startupThreads: MutableList<Thread> = CopyOnWriteArrayList()
    }
}

/** The engine of on phone polishing runs in its own process (design onphone-polishing section 6), so a native crash or low memory kill costs one step. */
object LocalPolishProcess {
    const val SUFFIX=":polish"
}
