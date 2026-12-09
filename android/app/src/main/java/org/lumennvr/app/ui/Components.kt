package org.lumennvr.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Accent = Color(0xFF3FB68B)
val Surface1 = Color(0xFF161B22)
val Surface2 = Color(0xFF1F2630)
val Background = Color(0xFF0E1116)
val Muted = Color(0xFF8B96A3)
val Danger = Color(0xFFE5484D)

/** True on Android TV; the UI uses larger targets and stronger focus rings there. */
val LocalIsTv = compositionLocalOf { false }

private val colors: ColorScheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF04150E),
    secondary = Accent,
    background = Background,
    surface = Surface1,
    surfaceVariant = Surface2,
    onSurface = Color(0xFFE8EDF2),
    onBackground = Color(0xFFE8EDF2),
    onSurfaceVariant = Muted,
    error = Danger,
    outline = Color(0xFF39424E),
)

@Composable
fun LumenTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = colors, content = content)

/**
 * A button that shows a clear focus ring and scales slightly when focused,
 * so it reads from across the room with a D-pad.
 */
@Composable
fun FocusButton(
    text: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    active: Boolean = false,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    val tv = LocalIsTv.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(8.dp)
    val background = when {
        focused -> Color(0xFFE8EDF2)
        active -> Accent.copy(alpha = 0.22f)
        else -> Surface2
    }
    val content = when {
        !enabled -> Muted.copy(alpha = 0.5f)
        focused -> Color(0xFF0E1116)
        else -> tint ?: if (active) Accent else Color(0xFFE8EDF2)
    }
    Row(
        modifier = modifier
            .scale(if (focused && tv) 1.06f else 1f)
            .clip(shape)
            .background(background)
            .border(BorderStroke(if (active && !focused) 1.dp else 0.dp, if (active) Accent else Color.Transparent), shape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .sizeIn(minHeight = if (tv) 44.dp else 40.dp, minWidth = if (tv) 44.dp else 40.dp)
            .padding(horizontal = if (text == null) 10.dp else 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Icon(icon, contentDescription = text, tint = content, modifier = Modifier.size(20.dp))
        if (text != null) Text(text, color = content, fontSize = if (tv) 15.sp else 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier = modifier, color = Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp)
}

/** Small round icon button for controls that float over video. */
@Composable
fun OverlayButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    tint: Color = Color.White,
) {
    val tv = LocalIsTv.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    androidx.compose.foundation.layout.Box(
        modifier
            .scale(if (focused && tv) 1.12f else 1f)
            .size(if (tv) 40.dp else 38.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(
                when {
                    focused -> Color.White
                    active -> Accent.copy(alpha = 0.35f)
                    else -> Color(0x66000000)
                },
            )
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon, contentDescription = description,
            tint = when {
                focused -> Color.Black
                !enabled -> Color.White.copy(alpha = 0.35f)
                active && tint == Color.White -> Accent
                else -> tint
            },
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Small pill with text, for layout counts, HD/SD and speed over video. */
@Composable
fun OverlayChip(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, active: Boolean = false) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    androidx.compose.foundation.layout.Box(
        modifier
            .sizeIn(minWidth = 34.dp, minHeight = 30.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(
                when {
                    focused -> Color.White
                    active -> Accent
                    else -> Color(0x66000000)
                },
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            color = if (focused || active) Color.Black else Color.White,
        )
    }
}

/** Controls that fade out after a few seconds and come back on any touch or key. */
class Chrome {
    var visible by androidx.compose.runtime.mutableStateOf(true)
    var tick by androidx.compose.runtime.mutableIntStateOf(0)
    fun poke() {
        visible = true
        tick++
    }
}

@Composable
fun rememberChrome(autoHide: Boolean, onHide: () -> Unit = {}): Chrome {
    val chrome = remember { Chrome() }
    androidx.compose.runtime.LaunchedEffect(chrome.tick, autoHide) {
        if (autoHide) {
            kotlinx.coroutines.delay(4_500)
            chrome.visible = false
            onHide()
        } else {
            chrome.visible = true
        }
    }
    return chrome
}

val TopScrim = androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent))
val BottomScrim = androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD000000)))
