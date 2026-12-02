package dev.sudharsana.babbleflow

import android.content.Context
import java.io.File

/**
 * The files the phone needs to tell speakers apart (ADR-011 section 3, path B): the pyannote segmentation model (MIT, CNRS 2022) and the 3D-Speaker
 * CAM++ embedding model (Apache 2.0). It downloads through the same engine as the speech models ([ModelDownloader]) as three separate files, each
 * pinned by SHA-256 and verified before anything is installed, so a changed file is refused and nothing is extracted or run from an unverified file.
 *
 * The segmentation file is the same bytes as the `model.int8.onnx` inside the sherpa-onnx release archive (checked: SHA-256 `d582f4b4...7b5d`), taken from
 * the Hugging Face repository at a pinned commit so the pack needs no archive and no extraction. CAM++ also comes from Hugging Face at a pinned commit
 * (it was a GitHub release asset before; the file is the same bytes, SHA-256 `aa3cfc16...ceba2`). Never point these URLs at a branch.
 */
internal object SpeakerPack {
    const val ARCHIVE = "speaker-pack-v1"
    const val SEGMENTATION = "model.int8.onnx"
    const val EMBEDDING = "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
    const val LICENCE = "LICENSE"

    private const val SEGMENTATION_COMMIT = "9403a6902bb58e3d5ae8c7e77c3422de279db2e0"
    private const val SEGMENTATION_BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/$SEGMENTATION_COMMIT"
    private const val EMBEDDING_COMMIT = "8be2a75c9ed7a590538b268e46fbb65e1aa9d208"
    private const val EMBEDDING_BASE = "https://huggingface.co/csukuangfj/speaker-embedding-models/resolve/$EMBEDDING_COMMIT"

    val FILES = listOf(
        ModelFile(SEGMENTATION, "$SEGMENTATION_BASE/$SEGMENTATION", "d582f4b4c6b48205de7e0643c57df0df5615a3c176189be3fc461e9d18827b5d", 1_540_506L),
        ModelFile(LICENCE, "$SEGMENTATION_BASE/$LICENCE", "14d7016ad68e7394d6e6b78d96cc2ae431c905287b89674cfdf021e79e62b8ba", 1_061L),
        ModelFile(EMBEDDING, "$EMBEDDING_BASE/$EMBEDDING", "aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2", 28_281_164L),
    )

    /** Described as a [Model] so the one download engine, its notification, resume and cancel work unchanged. It is not in [MODEL_CATALOG]. */
    val MODEL = Model(
        name = "Speaker labels", archive = ARCHIVE, sizeMb = 30, qualityResId = R.string.model_quality_best_value,
        architecture = ModelArchitecture.SPEAKER_PACK, sha256 = "", files = FILES, languages = emptySet(),
    )

    fun dir(ctx: Context): File = ModelDownloader.modelDir(ctx, MODEL)
    fun isInstalled(ctx: Context): Boolean = ModelDownloader.isInstalled(ctx, MODEL)

    /** Every file is there with exactly the pinned size. (The engine verified the hashes before it moved the folder into place.) */
    fun complete(dir: File, files: List<ModelFile> = FILES): Boolean = files.isNotEmpty() && files.all { f -> File(dir, f.name).let { it.isFile && it.length() == f.bytes } }

    /**
     * Hashes every file and compares it with its pin. The `:speaker` process does this before it loads anything, so what native code reads is what was
     * pinned even if something other than the download engine ever writes the folder (a restore, an importer). About 30 MB, a fraction of a second.
     * A choice over a "verified" marker file: nothing to go stale or to forge, and nothing extra to write. (A same user process could still swap a file
     * between this check and the load; the process is not isolated, see [SpeakerService].)
     */
    fun verify(dir: File, files: List<ModelFile> = FILES, cancelled: () -> Boolean = { false }): Boolean {
        if (!complete(dir, files)) return false
        val buffer = ByteArray(64 * 1024)
        for (f in files) {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            try {
                File(dir, f.name).inputStream().use { input ->
                    while (true) { val n = input.read(buffer); if (n < 0) break; md.update(buffer, 0, n); if (cancelled()) return false }
                }
            } catch (_: java.io.IOException) { return false }
            if (!md.digest().joinToString("") { "%02x".format(it) }.equals(f.sha256, ignoreCase = true)) return false
        }
        return true
    }
}
