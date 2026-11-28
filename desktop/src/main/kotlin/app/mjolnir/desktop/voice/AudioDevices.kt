package app.mjolnir.desktop.voice

import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Mixer
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine

/** Names of the microphones that can capture 48 kHz mono 16-bit. */
fun listMicrophones(): List<String> = deviceNames(TargetDataLine::class.java)

/** Names of the speakers that can play 48 kHz mono 16-bit. */
fun listSpeakers(): List<String> = deviceNames(SourceDataLine::class.java)

private fun deviceNames(line: Class<*>): List<String> {
    val info = DataLine.Info(line, VOICE_FORMAT)
    val infos = try { AudioSystem.getMixerInfo().toList() } catch (e: Exception) { return emptyList() }
    return deviceNames(infos) { AudioSystem.getMixer(it).isLineSupported(info) }
}

/**
 * The names of the mixers in [infos] that [supports] the format. A mixer that throws is skipped alone. "Primary Sound ..."
 * is Windows' own default device: the picker's *Windows default* stands for it.
 */
internal fun deviceNames(infos: List<Mixer.Info>, supports: (Mixer.Info) -> Boolean): List<String> =
    infos.filter { !it.name.startsWith("Primary Sound") && try { supports(it) } catch (e: Exception) { false } }.map { it.name }.distinct()
