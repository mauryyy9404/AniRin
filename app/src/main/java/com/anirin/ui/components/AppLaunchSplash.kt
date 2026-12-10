package com.anirin.ui.components

import android.os.SystemClock
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.anirin.R
import com.anirin.ui.FirstContent
import com.anirin.ui.adaptive.UnscaledUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

const val LaunchSplashFadeMillis = 250

private const val LaunchSplashVisibleMillis = 2_000L - LaunchSplashFadeMillis
private const val LaunchSplashCeilingMillis = 2_200L
private const val WheelDurationMillis = 850f
private const val NameDelayMillis = 175f
private const val NameDurationMillis = 520f

@Composable
fun AppLaunchSplash(
    onAnimationComplete: () -> Unit,
    onFinished: () -> Unit,
) {
    val latestOnAnimationComplete by rememberUpdatedState(onAnimationComplete)
    val latestOnFinished by rememberUpdatedState(onFinished)
    val elapsed = remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        val shownAt = SystemClock.elapsedRealtime()
        withTimeoutOrNull(LaunchSplashCeilingMillis) {
            var lastFrame = withFrameNanos { it }
            while (elapsed.floatValue < WheelDurationMillis) {
                val frame = withFrameNanos { it }
                // Keep a stalled frame from consuming the motion the user has yet to see.
                val step = ((frame - lastFrame) / 1_000_000f).coerceIn(0f, 32f)
                elapsed.floatValue = (elapsed.floatValue + step).coerceAtMost(WheelDurationMillis)
                lastFrame = frame
            }
            // Draw the finished mark before composing Home behind it.
            withFrameNanos {}
            latestOnAnimationComplete()
            FirstContent.settled.first { it }
            delay((LaunchSplashVisibleMillis - (SystemClock.elapsedRealtime() - shownAt)).coerceAtLeast(0L))
        }
        latestOnFinished()
    }

    Box(
        modifier = Modifier.fillMaxSize().drawBehind { drawRect(Color(0xFF0B0B0F)) },
        contentAlignment = Alignment.Center,
    ) {
        UnscaledUi {
            Box(contentAlignment = Alignment.Center) {
                Image(
                    painter = painterResource(R.drawable.anirin_launch_wheel),
                    contentDescription = null,
                    modifier = Modifier.size(148.dp).graphicsLayer {
                        rotationZ = 55f * LinearOutSlowInEasing.transform(elapsed.floatValue / WheelDurationMillis)
                    },
                )
                AniRinWordmark(
                    modifier = Modifier.offset(y = 96.dp).width(132.dp).graphicsLayer {
                        val progress = ((elapsed.floatValue - NameDelayMillis) / NameDurationMillis)
                            .coerceIn(0f, 1f)
                        val reveal = LinearOutSlowInEasing.transform(progress)
                        alpha = reveal
                        translationY = 9.dp.toPx() * (1f - reveal)
                    },
                )
            }
        }
    }
}
