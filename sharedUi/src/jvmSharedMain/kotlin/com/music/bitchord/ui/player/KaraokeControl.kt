package com.music.bitchord.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.karaoke
import com.music.bitchord.sharedui.resources.karaoke_off
import com.music.bitchord.sharedui.resources.karaoke_unavailable
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * The karaoke strip that sits over the foot of the lyrics.
 *
 * A mic disc to switch separation on, and — once it is on — the one control
 * that matters while singing: how much of the lead vocal to put back. Without
 * a model installed the disc is present but inert, because hiding it would
 * leave no way to discover the feature.
 */
@Composable
internal fun KaraokeControl(
    available: Boolean,
    enabled: Boolean,
    vocalGain: Float,
    onToggle: () -> Unit,
    onVocalGain: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val chrome = LocalPlayerChrome.current
    val active = available && enabled
    val tint = when {
        !available -> chromeWhite(0.42f)
        active -> Color.White.copy(alpha = if (chrome) CHROME_FULL_ALPHA else 1f)
        else -> chromeWhite(0.78f)
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .additiveChrome(chrome)
            .background(Color.White.copy(alpha = if (active) 0.26f else 0.18f))
            .padding(start = 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .clickable(
                    enabled = available,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onToggle,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Mic,
                contentDescription = stringResource(
                    when {
                        !available -> Res.string.karaoke_unavailable
                        enabled -> Res.string.karaoke
                        else -> Res.string.karaoke_off
                    },
                ),
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
        }
        AnimatedVisibility(visible = active) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Slider(
                    value = vocalGain,
                    onValueChange = onVocalGain,
                    modifier = Modifier
                        .width(104.dp)
                        .height(24.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = tint,
                        activeTrackColor = tint,
                        inactiveTrackColor = chromeWhite(0.3f),
                    ),
                )
                Text(
                    text = "${(vocalGain * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = tint,
                    modifier = Modifier.padding(start = 2.dp, end = 8.dp),
                )
            }
        }
    }
}
