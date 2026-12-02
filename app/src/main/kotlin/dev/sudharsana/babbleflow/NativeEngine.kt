package dev.sudharsana.babbleflow

import android.os.Build
import android.util.Log
import java.util.concurrent.FutureTask

/**
 * Runs [work] once, on a worker thread, and hands its answer to every caller. A caller on any thread (the main thread included) only waits for
 * the answer: the work itself never runs on the caller's thread. A failure reads as [fallback]. An interrupt never ends the wait: it is restored once the answer is in.
 */
internal class OffThreadOnce<T>(private val fallback: T, private val work: () -> T) {
    private val task by lazy {
        FutureTask { try { work() } catch (e: Throwable) { fallback } }.also { Thread(it, "babblescribe-native-load").apply { isDaemon = true }.start() }
    }
    /** Starts the work if it has not started, without waiting. */
    fun warm() { task }
    /** Waits for the answer. An interrupt does not end the wait with a wrong answer: it is remembered and restored once the answer is in. */
    fun get(): T {
        var interrupted = false
        try {
            while (true) {
                try { return task.get() } catch (e: InterruptedException) { interrupted = true } catch (e: Exception) { return fallback }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
}

/**
 * Whether the on-phone speech engine (`libsherpa-onnx-jni.so`, which pulls in `libonnxruntime.so`) loads in this build. The library is loaded on a
 * worker thread, never on the main thread: loading it there stalls the screen and crashes the x86_64 emulator's ARM64 bridge. This object names no
 * Sherpa class, so asking the question loads none of them either.
 */
internal object NativeEngine {
    private const val TAG = "NativeEngine"
    /** A seam for tests: the call that loads the library. */
    @Volatile internal var loader: () -> Unit = { System.loadLibrary("sherpa-onnx-jni") }
    /** The ABIs the APK ships native libraries for (app/build.gradle.kts abiFilters). */
    internal val shippedAbis: Set<String> = setOf("arm64-v8a")
    /** A seam for tests: the device's ABIs, best first. */
    @Volatile internal var deviceAbis: () -> List<String> = { Build.SUPPORTED_ABIS.toList() }
    /**
     * Whether the device runs the ABI the APK ships libraries for. An x86_64 emulator or Chromebook reaches the ARM64 libraries only through a
     * native bridge, and loading libonnxruntime.so there kills the process with SIGSEGV, which no catch can stop. So such a device reads as
     * unavailable and the library is never loaded: the phone route shows its normal "not available on this device" path.
     */
    internal fun abiSupported(): Boolean = deviceAbis().firstOrNull() in shippedAbis
    private fun newOnce() = OffThreadOnce(false) {
        try { if (!abiSupported()) { Log.w(TAG, "no native speech engine for this device's primary ABI"); false } else { loader(); true } } catch (e: Throwable) { Log.e(TAG, "sherpa-onnx native library not available", e); false }
    }
    @Volatile private var once = newOnce()
    /** Forgets the cached answer so a test can load again with its own [loader]. */
    internal fun resetForTest() { once = newOnce() }
    /** Starts loading in the background so the first screen that asks does not wait. */
    fun warm() = once.warm()
    val available: Boolean get() = once.get()
}
