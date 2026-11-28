package app.mjolnir.desktop

import java.io.File

private val LICENCE_FILES = listOf("OFL-Inter.txt", "OFL-SpaceGrotesk.txt")

/** Bundled voice licences, under `voice/`: the RNNoise model and the Concentus Opus codec (both BSD-3-Clause). */
private val VOICE_LICENCE_FILES = listOf("LICENSE-rnnoise.txt", "LICENSE-concentus.txt")

/** Copies the bundled licences (the fonts' SIL OFL, RNNoise's and Concentus's BSD-3-Clause) out of the jar into [into] and returns that folder. */
fun extractLicences(into: File): File {
    into.mkdirs()
    for (name in LICENCE_FILES) {
        val bytes = AppController::class.java.getResourceAsStream("/fonts/$name")?.use { it.readBytes() } ?: continue
        File(into, name).writeBytes(bytes)
    }
    for (name in VOICE_LICENCE_FILES) {
        val bytes = AppController::class.java.getResourceAsStream("/voice/$name")?.use { it.readBytes() } ?: continue
        File(into, name).writeBytes(bytes)
    }
    return into
}
