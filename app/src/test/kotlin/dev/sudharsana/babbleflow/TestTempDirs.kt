package dev.sudharsana.babbleflow

import java.io.File
import java.nio.file.Files
import java.util.Collections

/**
 * Temporary directories for tests that have no @After to clean up in.
 * File.deleteOnExit() removes only an empty directory, so a directory a test wrote into stayed in /tmp forever.
 * Every directory made here is deleted recursively by one shutdown hook.
 */
internal object TestTempDirs {
    private val made: MutableSet<File> = Collections.synchronizedSet(LinkedHashSet())

    init { Runtime.getRuntime().addShutdownHook(Thread { cleanup() }) }

    fun create(prefix: String): File = Files.createTempDirectory(prefix).toFile().also { made += it }

    /** Delete every directory made so far, contents included. Safe to call more than once. */
    fun cleanup() {
        val snapshot = synchronized(made) { made.toList().also { made.clear() } }
        snapshot.forEach { it.deleteRecursively() }
    }
}
