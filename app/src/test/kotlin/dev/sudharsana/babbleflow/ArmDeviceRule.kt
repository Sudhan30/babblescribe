package dev.sudharsana.babbleflow

import org.junit.rules.ExternalResource

/**
 * Makes the test phone an arm64 phone for [NativeEngine.abiSupported]. Robolectric's own ABI list is the host's, which would read as an
 * unsupported device (Neon W-019), so every test that walks the phone route says it runs on the hardware the app ships for.
 */
class ArmDeviceRule : ExternalResource() {
    private var old: (() -> List<String>)? = null
    override fun before() { old = NativeEngine.deviceAbis; NativeEngine.deviceAbis = { listOf("arm64-v8a", "armeabi-v7a") } }
    override fun after() { old?.let { NativeEngine.deviceAbis = it } }
}
