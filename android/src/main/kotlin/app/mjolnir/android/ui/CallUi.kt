package app.mjolnir.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mjolnir.client.Messages

/** A DM call ringing while the app is open: `{name} is calling` with Accept and Decline (the notification rings too). */
@Composable
fun RingingCard(name: String, onAccept: () -> Unit, onDecline: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().background(Forge.Surface, shape).border(1.dp, Forge.Accent, shape).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(Messages.isCalling(name), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onAccept, shape = ButtonShape, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(Messages.ACCEPT, fontWeight = FontWeight.SemiBold) }
            OutlinedButton(onClick = onDecline, shape = ButtonShape, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(Messages.DECLINE) }
        }
    }
}

/** This person's DM call while it rings the other person: `Calling {name}…` with Hang up. */
@Composable
fun CallingBar(name: String, onHangUp: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Forge.Surface).padding(start = 20.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(Messages.calling(name), Modifier.weight(1f), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        OutlinedButton(onClick = onHangUp, shape = ButtonShape, modifier = Modifier.heightIn(min = 44.dp)) { Text(Messages.HANG_UP) }
    }
}
