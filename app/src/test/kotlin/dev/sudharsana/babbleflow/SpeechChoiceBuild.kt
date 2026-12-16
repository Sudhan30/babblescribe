package dev.sudharsana.babbleflow

import android.content.Context

/**
 * Builds a row of [SpeechChoiceRows] in a real app (a stored flow, connections, a phone model, the two privacy switches): the same state the user's
 * phone would hold. [SpeechChoiceAgreementTest] and the tests of the screens that read the Speech choice share it, so one build serves every row.
 */
internal object SpeechChoiceBuild {
    /** An app with nothing set, as [SpeechChoiceAgreementTest] starts each row. */
    fun reset(c: Context) {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        ModelFixtures.clear(c)
        RoutingMigration.ensure(c)
    }

    fun connection(kind: Kind, runs: Boolean) = when (kind) {
        Kind.C -> Connection("svc-c", "Service", ConnectionKind.OPENAI_COMPATIBLE, "https://api.example.com/v1", allowNoKey = runs)
        Kind.A -> Connection("svc-a", "A", ConnectionKind.OPENAI_COMPATIBLE, "https://a.example.com/v1", allowNoKey = runs)
        Kind.B -> Connection("svc-b", "B", ConnectionKind.OPENAI_COMPATIBLE, "https://b.example.com/v1", allowNoKey = runs)
        Kind.S -> Connection(PAIRED_SERVER_ID, "Server", ConnectionKind.PAIRED, "https://server.example.com", allowNoKey = runs)
        Kind.O -> Connection("svc-o", "Own", ConnectionKind.OPENAI_COMPATIBLE, "https://192.168.1.20:8000/v1", allowNoKey = runs)
        else -> error("no connection for $kind")
    }

    /** Builds the row in the app: the same state the user's phone would hold. */
    fun build(c: android.content.Context, row: ChoiceRow) {
        val prefs = c.appPrefs()
        NativeEngine.deviceAbis = { if (row.phoneSupported) listOf("arm64-v8a", "armeabi-v7a") else listOf("x86_64") }
        SpeechFlows.nativeAvailable = { NativeEngine.abiSupported() }
        when (row.phoneModel) {
            PhoneModel.NONE -> Unit
            PhoneModel.MISSING -> prefs.edit().putString("model_name", ModelFixtures.WHISPER_BASE).commit()
            PhoneModel.INSTALLED -> { ModelFixtures.install(c, ModelFixtures.WHISPER_BASE); prefs.edit().putString("model_name", ModelFixtures.WHISPER_BASE).commit() }
        }
        val connections = row.stored.filter { it.kind != Kind.P && it.kind != Kind.M }.associate { it.kind to connection(it.kind, it.runs) }
        val steps = row.stored.mapIndexed { i, spec ->
            val target = when (spec.kind) {
                Kind.P -> PHONE_TARGET
                Kind.M -> "c-gone"
                else -> connections.getValue(spec.kind).id
            }
            FlowStep(target, enabled = !spec.off, skipInPrivate = spec.skipInPrivate, addedAt = if (spec.kind == Kind.P) 0 else 1, held = spec.held, id = "s$i", model = if (spec.kind == Kind.P) "" else "m$i")
        }
        val flow = SpeechFlow(2, steps, cloudAllowed = row.cloudAllowed)
        prefs.edit().putString(Connections.KEY, Connection.encode(connections.values.toList())).putString(SpeechFlows.KEY, row.raw ?: flow.json(2).toString()).apply {
            row.savedChoice?.let { putString(FirstRun.KEY, it) }
        }.commit()
        PhoneOnly.set(c, row.phoneOnly)
    }
}
