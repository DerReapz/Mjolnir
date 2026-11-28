package app.mjolnir.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One bundled open-source component: its [name], the [licence]'s name, and the licence [text] (empty when it can't be read). */
data class Licence(val name: String, val licence: String, val text: String)

/** The components Mjolnir bundles for voice, with the resource (in relay-client's jar) that holds each licence text. */
private val BUNDLED = listOf(
    Triple("Concentus", "BSD-3-Clause", "/voice/LICENSE-concentus.txt"),
    Triple("RNNoise", "BSD-3-Clause", "/voice/LICENSE-rnnoise.txt"),
)

/** The licences, each text read by [read] from its resource path (null: not found). */
internal fun loadLicences(read: (String) -> String?): List<Licence> =
    BUNDLED.map { (name, licence, path) -> Licence(name, licence, read(path).orEmpty().trim()) }

internal fun bundledLicences(): List<Licence> = loadLicences { path ->
    Licence::class.java.getResourceAsStream(path)?.use { it.readBytes().toString(Charsets.UTF_8) }
}

/** Settings → About → *Open-source licences*: each component, its licence, and the full text. */
@Composable
fun LicencesScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onBack)
    val licences = remember { bundledLicences() }
    Column(modifier.padding(horizontal = 20.dp, vertical = 16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("‹ Back", color = Forge.Accent) }
        Text(OPEN_SOURCE_LICENCES, style = MaterialTheme.typography.titleLarge)
        for (l in licences) {
            Text(l.name, fontWeight = FontWeight.SemiBold)
            Text(l.licence, color = Forge.Muted, fontSize = 13.sp)
            Text(l.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Forge.Muted)
        }
    }
}

internal const val OPEN_SOURCE_LICENCES = "Open-source licences"
