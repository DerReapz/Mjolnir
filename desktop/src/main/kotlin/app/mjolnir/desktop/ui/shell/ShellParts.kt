package app.mjolnir.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.PresenceDisplay
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.desktop.ui.ForgeFonts
import app.mjolnir.desktop.ui.ForgeIcon

/** The layout's stroke icons: the artboards' SVG paths on the 24-unit grid ([ForgeIcon] draws them). */
internal object ShellIcons {
    val chat = listOf("M21 12a8 8 0 0 1-11.5 7.2L4 21l1.8-5.5A8 8 0 1 1 21 12z")
    val plus = listOf("M12 5v14M5 12h14")
    val send = listOf("M22 2L11 13", "M22 2l-7 20-4-9-9-4z")
    val chevronDown = listOf("M6 9l6 6 6-6")
    val chevronRight = listOf("M9 6l6 6-6 6")
    val invite = listOf("M5 8a4 4 0 1 0 8 0a4 4 0 1 0 -8 0", "M2 21a7 7 0 0 1 14 0", "M19 8v6M16 11h6")
    val speaker = listOf("M11 5L6 9H2v6h4l5 4V5z", "M15.5 8.5a5 5 0 0 1 0 7")
    val mic = listOf("M12 2a3 3 0 0 1 3 3v6a3 3 0 0 1-6 0V5a3 3 0 0 1 3-3z", "M5 11a7 7 0 0 0 14 0M12 18v3")
    val micOff = listOf("M9 9v3a3 3 0 0 0 5 2", "M15 9.5V5a3 3 0 0 0-6 0", "M19 11a7 7 0 0 1-1.2 3.9M5 11a7 7 0 0 0 11 5.7M12 18v3M3 3l18 18")
    val headphones = listOf(
        "M3 18v-6a9 9 0 0 1 18 0v6",
        "M4.5 15h1a1.5 1.5 0 0 1 1.5 1.5v3a1.5 1.5 0 0 1-1.5 1.5h-1A1.5 1.5 0 0 1 3 19.5v-3A1.5 1.5 0 0 1 4.5 15z",
        "M18.5 15h1a1.5 1.5 0 0 1 1.5 1.5v3a1.5 1.5 0 0 1-1.5 1.5h-1a1.5 1.5 0 0 1-1.5-1.5v-3a1.5 1.5 0 0 1 1.5-1.5z",
    )
    val headphonesOff = headphones + "M3 3l18 18"
    val gear = listOf("M9 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0", "M12 2v3M12 19v3M2 12h3M19 12h3M4.9 4.9l2.1 2.1M17 17l2.1 2.1M4.9 19.1L7 17M17 7l2.1-2.1")
    val members = listOf("M5 8a4 4 0 1 0 8 0a4 4 0 1 0 -8 0", "M2 21a7 7 0 0 1 14 0", "M17 4a4 4 0 0 1 0 8M22 21a7 7 0 0 0-4-6.3")
    val lock = listOf("M7 11h10a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2v-6a2 2 0 0 1 2-2z", "M8 11V7a4 4 0 0 1 8 0v4")
    val hangUp = listOf("M3 15c5-5 13-5 18 0l-2 3-4-1v-3a10 10 0 0 0-6 0v3l-4 1z")
    val check = listOf("M5 12l5 5 9-10")
    val cross = listOf("M6 6l12 12M18 6L6 18")
    val phone = listOf(
        "M22 16.9v3a2 2 0 0 1-2.2 2 19.8 19.8 0 0 1-8.6-3.1 19.5 19.5 0 0 1-6-6A19.8 19.8 0 0 1 2.1 4.2 2 2 0 0 1 4.1 2h3a2 2 0 0 1 2 1.7c.1 1 .4 1.9.7 2.8a2 2 0 0 1-.5 2.1L8 9.9a16 16 0 0 0 6 6l1.3-1.3a2 2 0 0 1 2.1-.4c.9.3 1.8.6 2.8.7a2 2 0 0 1 1.7 2z",
    )
    val received = listOf("M12 3v12", "M7 10l5 5 5-5", "M4 21h16")
    val devices = listOf("M3 4h12a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H3a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1z", "M18 8h3a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1h-3a1 1 0 0 1-1-1V9a1 1 0 0 1 1-1z", "M6 18h6")
    val guest = listOf("M3 21V8l9-5 9 5v13", "M9 21v-7h6v7")
    val dots = listOf("M5 12h.01M12 12h.01M19 12h.01")
}

internal fun shellText(size: Int, color: Color = Forge.text, family: FontFamily = ForgeFonts.inter400) =
    TextStyle(fontFamily = family, fontSize = size.sp, color = color)

/**
 * "Home Test" → "HT", "Devilz Reapz" → "DR", "Office-PC" → "OP": the first letters of the first two words. A one-word name gives
 * [oneWord] letters: a server's icon "W" (Work), a person's avatar "AN" (Andrea), as on the artboards.
 */
internal fun initials(name: String, oneWord: Int = 2): String {
    val words = name.trim().split(Regex("[\\s_-]+")).filter { w -> w.any { it.isLetterOrDigit() } }
    if (words.size == 1) {
        val word = words[0].filter { it.isLetterOrDigit() }
        // "BigPc" → "BP": a capital inside one word starts its second part.
        val inner = word.drop(1).firstOrNull { it.isUpperCase() }
        return (if (inner != null && oneWord > 1) "${word.first()}$inner" else word.take(oneWord)).uppercase().ifEmpty { "?" }
    }
    return words.take(2).mapNotNull { w -> w.firstOrNull { it.isLetterOrDigit() } }.joinToString("").uppercase().ifEmpty { "?" }
}

/** The avatar colours of [id]: the same person or server always gets the same pair ([Forge.avatars]). */
internal fun avatarColors(id: String): Pair<Color, Color> = Forge.avatars[Math.floorMod(id.hashCode(), Forge.avatars.size)]

/** The presence dot's colour: green online, yellow away; null offline or unknown (no dot). */
internal fun dotColor(shown: PresenceDisplay?): Color? = when {
    shown == null || !shown.online -> null
    shown.away -> Forge.away
    else -> Forge.online
}

/**
 * A round avatar with [name]'s initials in [id]'s colours, and a presence dot at the bottom right when [dot] is set
 * (ringed with [ring], the background behind it). [speaking] draws the green ring of someone talking; [offline] greys it.
 */
@Composable
internal fun Avatar(
    id: String, name: String, size: Dp, dot: Color? = null, ring: Color = Forge.panel, speaking: Boolean = false,
    offline: Boolean = false, text: String = initials(name),
) {
    val (fill, ink) = if (offline) Forge.offlineAvatar to Forge.muted else avatarColors(id)
    Box(Modifier.size(size)) {
        Box(
            Modifier.size(size).clip(CircleShape).background(fill, CircleShape)
                .then(if (speaking) Modifier.border(2.dp, Forge.online, CircleShape).semantics { contentDescription = "Speaking" } else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Text(text, style = shellText(if (size < 26.dp) 10 else if (size < 36.dp) 12 else 13, ink, ForgeFonts.inter600), maxLines = 1)
        }
        if (dot != null) {
            val d = if (size < 26.dp) 9.dp else 12.dp
            Box(
                Modifier.size(d).align(Alignment.BottomEnd).offset(2.dp, 2.dp).background(ring, CircleShape).padding(2.dp)
                    .background(dot, CircleShape),
            )
        }
    }
}

/** The red unread pill (rail, Friends, DMs, Pending). */
@Composable
internal fun UnreadBadge(n: Int, modifier: Modifier = Modifier, ring: Color? = null) {
    val text = if (n > 99) "99+" else n.toString()
    Box(
        modifier.then(if (ring != null) Modifier.background(ring, RoundedCornerShape(12.dp)).padding(3.dp) else Modifier)
            .sizeIn(minWidth = 18.dp, minHeight = 18.dp).background(Forge.unread, RoundedCornerShape(9.dp)).padding(horizontal = 5.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = shellText(11, Forge.onUnread, ForgeFonts.inter600), maxLines = 1) }
}

/**
 * An icon button: [paths] drawn at [iconSize] in a [width]×44 hit target (44 by default), described by [label] for
 * screen readers and tests. [fill] gives it a background; disabled ones are dimmed and do nothing.
 */
@Composable
internal fun IconButton(
    paths: List<String>, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = Forge.muted,
    fill: Color = Color.Transparent, width: Dp = 44.dp, height: Dp = 44.dp, iconSize: Dp = 18.dp, enabled: Boolean = true,
    shape: androidx.compose.ui.graphics.Shape = Forge.buttonShape, visual: Dp? = null,
) {
    Box(
        modifier.size(width, height).clip(shape).semantics { contentDescription = label; role = Role.Button }
            .clickable(enabled = enabled, onClick = onClick).alpha(if (enabled) 1f else 0.4f),
        contentAlignment = Alignment.Center,
    ) {
        val inner = visual
        if (inner != null) Box(Modifier.size(inner).background(fill, shape), contentAlignment = Alignment.Center) { ForgeIcon(paths, tint, iconSize) }
        else Box(Modifier.size(width, height).background(fill, shape), contentAlignment = Alignment.Center) { ForgeIcon(paths, tint, iconSize) }
    }
}

/** A column heading: 11 px uppercase muted, letter-spaced, as the artboards' `GENERAL`, `DIRECT MESSAGES`, `ADMIN — 1`. */
@Composable
internal fun ColumnHeading(text: String, modifier: Modifier = Modifier) = Text(
    text.uppercase(), modifier.widthIn(min = 0.dp),
    style = shellText(11, Forge.muted, ForgeFonts.inter600).copy(letterSpacing = 1.sp), maxLines = 1,
)
