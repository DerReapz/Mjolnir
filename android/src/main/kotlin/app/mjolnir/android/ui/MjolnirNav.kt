package app.mjolnir.android.ui

import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import app.mjolnir.android.update.UpdateBannerUi
import app.mjolnir.client.Messages
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** A 24-unit stroke icon from SVG path data (the Forge nav icons). */
internal fun strokeIcon(name: String, vararg paths: String): ImageVector =
    ImageVector.Builder(name, 22.dp, 22.dp, 24f, 24f).apply {
        for (d in paths) {
            addPath(
                addPathNodes(d), stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Butt, strokeLineJoin = StrokeJoin.Miter,
            )
        }
    }.build()

/**
 * The strip above the screens: an app update (with *Install*) or a relay too old for this app. Nothing when [banner] is
 * null; it pads for the status bar itself (it is the Scaffold's top bar).
 */
@Composable
fun UpdateBanner(banner: UpdateBannerUi?, onInstall: () -> Unit) {
    banner ?: return
    Row(
        Modifier.fillMaxWidth().background(Forge.Surface)
            .drawBehind { drawLine(Forge.Border, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(banner.text, style = MaterialTheme.typography.bodyMedium, color = Forge.Text, modifier = Modifier.weight(1f))
        if (banner.install) Button(onClick = onInstall, shape = ButtonShape) { Text(Messages.INSTALL) }
    }
}
