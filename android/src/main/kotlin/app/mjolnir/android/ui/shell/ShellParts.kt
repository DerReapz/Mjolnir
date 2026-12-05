package app.mjolnir.android.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.android.ui.Forge
import app.mjolnir.android.ui.SpaceGrotesk
import app.mjolnir.android.ui.strokeIcon
import app.mjolnir.client.Presence
import app.mjolnir.client.presenceDisplay

/** The layout's stroke icons, from the artboards' SVG paths. */
internal object ShellIcons {
    val servers = strokeIcon("servers", "M5 3h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "M16 3h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2h-3a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "M5 14h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2z", "M16 14h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2h-3a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2z")
    val chat = strokeIcon("chat", "M21 12a8 8 0 0 1-11.5 7.2L4 21l1.8-5.5A8 8 0 1 1 21 12z")
    val send = strokeIcon("send", "M22 2L11 13", "M22 2l-7 20-4-9-9-4z")
    val plus = strokeIcon("plus", "M12 5v14M5 12h14")
    val chevronRight = strokeIcon("chevron", "M9 6l6 6-6 6")
    val chevronDown = strokeIcon("chevron-down", "M6 9l6 6 6-6")
    val back = strokeIcon("back", "M15 18l-6-6 6-6")
    val invite = strokeIcon("invite", "M13 8a4 4 0 1 1-8 0a4 4 0 1 1 8 0", "M2 21a7 7 0 0 1 14 0", "M19 8v6M16 11h6")
    val speaker = strokeIcon("speaker", "M11 5L6 9H2v6h4l5 4V5z", "M15.5 8.5a5 5 0 0 1 0 7")
    val lock = strokeIcon("lock", "M7 11h10a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2v-6a2 2 0 0 1 2-2z", "M8 11V7a4 4 0 0 1 8 0v4")
    val mic = strokeIcon("mic", "M12 2a3 3 0 0 1 3 3v6a3 3 0 0 1-6 0V5a3 3 0 0 1 3-3z", "M19 10v1a7 7 0 0 1-14 0v-1", "M12 18v4")
    val micOff = strokeIcon("mic-off", "M2 2l20 20", "M9 9v2a3 3 0 0 0 5.1 2.1", "M15 9.3V5a3 3 0 0 0-5.9-.6", "M19 10v1a7 7 0 0 1-1.1 3.8", "M5 10v1a7 7 0 0 0 11.4 5.4", "M12 18v4")
    val headphones = strokeIcon("headphones", "M3 18v-6a9 9 0 0 1 18 0v6", "M21 19a2 2 0 0 1-2 2h-1v-6h3z", "M3 19a2 2 0 0 0 2 2h1v-6H3z")
    val headphonesOff = strokeIcon("headphones-off", "M2 2l20 20", "M3 18v-6a9 9 0 0 1 14.5-7.1", "M21 12v6", "M3 19a2 2 0 0 0 2 2h1v-6H3z")
    val hangUp = strokeIcon("hang-up", "M3 15c2.5-2.5 5.5-3.5 9-3.5s6.5 1 9 3.5l-2.5 2.5-3-1.5v-2.5c-2.3-.7-4.7-.7-7 0V16l-3 1.5z")
    val userPlus = strokeIcon("user-plus", "M13 8a4 4 0 1 1-8 0a4 4 0 1 1 8 0", "M2 21a7 7 0 0 1 14 0", "M19 8v6M16 11h6")
    val newMessage = strokeIcon("new-message", "M21 12a8 8 0 0 1-11.5 7.2L4 21l1.8-5.5A8 8 0 1 1 21 12z", "M12 9v6M9 12h6")
    val people = strokeIcon("people", "M12 7a3 3 0 1 1-6 0a3 3 0 1 1 6 0", "M3 20a6 6 0 0 1 12 0", "M16 4a3 3 0 0 1 0 6", "M18 20a6 6 0 0 0-3-5")
    val dots = strokeIcon("dots", "M5 12h.01M12 12h.01M19 12h.01")
}

/** The avatar colours of [id]: the same person or server always gets the same pair ([Forge.Avatars]). */
internal fun avatarColors(id: String): Pair<Color, Color> = Forge.Avatars[Math.floorMod(id.hashCode(), Forge.Avatars.size)]

/** The presence dot's colour: green online, yellow away; null offline or unknown (no dot). */
internal fun dotColor(presence: Presence?, nowMs: Long): Color? {
    val shown = presenceDisplay(presence, nowMs) ?: return null
    return when {
        !shown.online -> null
        shown.away -> Forge.Away
        else -> Forge.Online
    }
}

/**
 * A round avatar with [initials] in [id]'s colours; a presence [dot] at the bottom right (ringed with [ring], the background
 * behind it) and, while [speaking], the green ring. [description] (when set) is what a screen reader says.
 */
@Composable
internal fun Avatar(
    id: String, initials: String, size: Dp, modifier: Modifier = Modifier, dot: Color? = null, ring: Color = Forge.Background,
    speaking: Boolean = false, description: String? = null,
) {
    val (fill, ink) = avatarColors(id)
    Box(modifier.size(size).then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)) {
        Box(
            Modifier.size(size).clip(CircleShape).background(fill, CircleShape)
                .then(if (speaking) Modifier.border(2.dp, Forge.Online, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) { Text(initials, color = ink, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.36f).sp, maxLines = 1) }
        if (dot != null) {
            val d = (size.value * 0.27f).coerceAtLeast(9f).dp
            Box(Modifier.align(Alignment.BottomEnd).offset(2.dp, 2.dp).size(d).background(ring, CircleShape).padding(2.dp).background(dot, CircleShape))
        }
    }
}

/** The red unread count (`99+` above 99). */
@Composable
internal fun CountBadge(count: Int, modifier: Modifier = Modifier, ring: Color? = null) {
    val text = if (count > 99) "99+" else count.toString()
    Box(
        modifier.sizeIn(minWidth = 18.dp, minHeight = 18.dp)
            .then(if (ring != null) Modifier.background(ring, RoundedCornerShape(10.dp)).padding(2.dp) else Modifier)
            .background(Forge.Unread, RoundedCornerShape(9.dp)).padding(horizontal = 5.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = Forge.OnUnread, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
}

/** A 44 dp round icon button (the artboards' #262626 circles) with its content description. */
@Composable
internal fun RoundIconButton(
    icon: ImageVector, description: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    tint: Color = Forge.Text, fill: Color = Forge.Selected, size: Dp = 44.dp,
) {
    Box(
        modifier.size(size).clip(CircleShape).background(fill, CircleShape).clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp)) }
}

/** A server's rounded-square icon text (Space Grotesk, bold). */
@Composable
internal fun ServerInitials(text: String, color: Color) {
    Text(text, color = color, fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1)
}
