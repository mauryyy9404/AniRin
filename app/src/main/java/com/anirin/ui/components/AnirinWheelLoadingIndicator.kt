package com.anirin.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.keyframes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.anirin.R
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val StepDegrees = 45f
private const val ImpactMillis = 175
private const val ReboundDegrees = 5f
private const val StepMillis = 510
private const val PauseMillis = 1_500L

@Composable
fun AnirinWheelLoadingIndicator(
    modifier: Modifier = Modifier,
    size: Dp = 72.dp,
) {
    val rotation = remember { Animatable(0f) }
    val shake = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        var restingAngle = 0f
        while (true) {
            val nextAngle = restingAngle + StepDegrees
            coroutineScope {
                launch {
                    delay(ImpactMillis.toLong())
                    shake.animateTo(0f, keyframes {
                        durationMillis = 115
                        1f at 14
                        -0.65f at 39
                        0.25f at 67
                    })
                }
                rotation.animateTo(nextAngle, keyframes {
                    durationMillis = StepMillis
                    restingAngle at 0 using CubicBezierEasing(0.35f, 0f, 0.65f, 0.95f)
                    (nextAngle + ReboundDegrees) at ImpactMillis
                    (nextAngle + ReboundDegrees) at 207 using CubicBezierEasing(0.25f, 0.55f, 0.45f, 1f)
                    (nextAngle - ReboundDegrees * 0.75f) at 366 using LinearOutSlowInEasing
                    (nextAngle + ReboundDegrees * 0.32f) at 435 using LinearOutSlowInEasing
                })
            }
            restingAngle = nextAngle % 360f
            if (restingAngle == 0f) rotation.snapTo(0f)
            delay(PauseMillis)
        }
    }

    Image(
        painter = painterResource(R.drawable.anirin_launch_wheel),
        contentDescription = null,
        modifier = modifier
            .size(size)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate }
            .graphicsLayer {
                rotationZ = rotation.value
                translationX = size.toPx() * 0.008f * shake.value
                translationY = -translationX * 0.5f
            },
    )
}
