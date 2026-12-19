package com.lorem.strawberry.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/**
 * Live 5-bar audio waveform that reacts smoothly to real mic RMS [audioLevel] (0f..1f)
 * when listening, or runs a gentle harmonic wave while Strawberry is speaking.
 */
@Composable
fun VoiceWaveform(
    isListening: Boolean,
    isSpeaking: Boolean,
    audioLevel: Float,
    modifier: Modifier = Modifier,
    barColor: Color = MaterialTheme.colorScheme.primary,
    maxHeight: Dp = 28.dp,
    barWidth: Dp = 4.dp
) {
    val infinite = rememberInfiniteTransition(label = "voice_wave")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wave_phase"
    )

    val animatedLevel by animateFloatAsState(
        targetValue = audioLevel.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 90, easing = FastOutSlowInEasing),
        label = "rms_level"
    )

    val barWeights = listOf(0.55f, 0.85f, 1.0f, 0.85f, 0.55f)

    Row(
        modifier = modifier.height(maxHeight),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        barWeights.forEachIndexed { idx, weight ->
            val wave = ((sin(phase + idx * 0.9f) + 1f) * 0.5f)
            val fraction = when {
                isListening -> {
                    val boosted = (0.22f + animatedLevel * 0.78f * weight + wave * 0.14f)
                    boosted.coerceIn(0.2f, 1f)
                }
                isSpeaking -> {
                    (0.28f + wave * 0.72f * weight).coerceIn(0.24f, 1f)
                }
                else -> 0.25f * weight
            }

            Box(
                modifier = Modifier
                    .width(barWidth)
                    .height(maxHeight * fraction)
                    .clip(RoundedCornerShape(percent = 50))
                    .background(barColor)
            )
        }
    }
}

/**
 * Compact static/animated waveform glyph for the ChatGPT/Claude-style Voice button inside the composer.
 */
@Composable
fun VoiceButtonBars(
    isActive: Boolean,
    audioLevel: Float,
    color: Color,
    modifier: Modifier = Modifier
) {
    if (isActive) {
        VoiceWaveform(
            isListening = true,
            isSpeaking = false,
            audioLevel = audioLevel,
            barColor = color,
            maxHeight = 18.dp,
            barWidth = 2.5.dp,
            modifier = modifier
        )
    } else {
        Row(
            modifier = modifier.height(18.dp),
            horizontalArrangement = Arrangement.spacedBy(2.5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(7.dp, 14.dp, 18.dp, 12.dp, 7.dp).forEach { h ->
                Box(
                    modifier = Modifier
                        .width(2.5.dp)
                        .height(h)
                        .clip(CircleShape)
                        .background(color)
                )
            }
        }
    }
}
