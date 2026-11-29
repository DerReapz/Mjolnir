package app.mjolnir.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.protocol.Limits

/** What a PIN field keeps of [typed]: its digits, at most six. */
internal fun pinDigits(typed: String): String = typed.filter { it in '0'..'9' }.take(Limits.PIN_LENGTH)

/**
 * A PIN: [label] over six boxes, one digit each, shown as dots. Only digits are kept (a paste of "482 913" gives
 * "482913"). Tagged `pin:{label}` for tests.
 */
@Composable
fun PinField(value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier) {
    var focused by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.text))
        BasicTextField(
            value = value,
            onValueChange = { onChange(pinDigits(it)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            cursorBrush = SolidColor(Forge.accent),
            textStyle = TextStyle(color = Forge.text.copy(alpha = 0f), fontSize = 1.sp), // the boxes show the digits
            modifier = Modifier.testTag("pin:$label").trackTextFocus().onFocusChanged { focused = it.isFocused },
            decorationBox = { inner ->
                Box {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (i in 0 until Limits.PIN_LENGTH) {
                            val filled = i < value.length
                            val current = focused && (i == value.length || (i == Limits.PIN_LENGTH - 1 && value.length == Limits.PIN_LENGTH))
                            Box(
                                Modifier.size(40.dp).background(Forge.panel, Forge.inputShape)
                                    .border(1.dp, if (current) Forge.accent else Forge.border, Forge.inputShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (filled) Text("•", style = TextStyle(fontFamily = ForgeFonts.grotesk700, fontSize = 22.sp, color = Forge.text))
                            }
                        }
                    }
                    Box(Modifier.size(1.dp)) { inner() } // keeps the field focusable and typeable, out of sight
                }
            },
        )
    }
}
