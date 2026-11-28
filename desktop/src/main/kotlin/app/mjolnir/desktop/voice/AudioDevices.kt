package app.mjolnir.desktop.voice

import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine

/** Names of the microphones that can capture 48 kHz mono 16-bit. */
fun listMicrophones(): List<String> = deviceNames(TargetDataLine::class.java)

/** Names of the speakers that can play 48 kHz mono 16-bit. */
fun listSpeakers(): List<String> = deviceNames(SourceDataLine::class.java)

/** "Primary Sound ..." is Windows' own default device: the picker's *Windows default* stands for it. */
private fun deviceNames(line: Class<*>): List<String> {
    val info = DataLine.Info(line, VOICE_FORMAT)
    return try {
        AudioSystem.getMixerInfo()
            .filter { AudioSystem.getMixer(it).isLineSupported(info) && !it.name.startsWith("Primary Sound") }
            .map { it.name }.distinct()
    } catch (e: Exception) {
        emptyList()
    }
}
