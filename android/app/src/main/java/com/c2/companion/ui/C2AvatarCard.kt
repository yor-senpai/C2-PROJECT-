package com.c2.companion.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.widget.VideoView
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.c2.companion.R
import com.c2.companion.avatar.C2AvatarInteraction
import com.c2.companion.avatar.C2TouchZone
import com.c2.companion.model.C2AvatarState
import com.c2.companion.perf.C2EffectiveTier
import com.c2.companion.perf.DevicePerformanceProfile
import com.c2.companion.ui.theme.C2Colors

/**
 * Bounded 2-entry pose bitmap cache so switching IDLE <-> TALKING avoids repeated
 * JPEG decoding while releasing references immediately on ON_STOP / onTrimMemory.
 */
object C2AvatarBitmapCache {
    private val map = LinkedHashMap<Long, android.graphics.Bitmap>(4, 0.75f, true)

    @Synchronized
    fun getOrDecode(context: Context, resId: Int, maxDimPx: Int): Bitmap? {
        val key = (resId.toLong() shl 16) or maxDimPx.toLong()
        map[key]?.let { return it }
        val decoded = decodeDownsampledPose(context, resId, maxDimPx) ?: return null
        if (map.size >= 2) {
            val eldestKey = map.keys.firstOrNull()
            if (eldestKey != null) map.remove(eldestKey)
        }
        map[key] = decoded
        return decoded
    }

    @Synchronized
    fun clear() {
        map.clear()
    }

    private fun decodeDownsampledPose(context: Context, resId: Int, maxDimPx: Int): Bitmap? {
        return runCatching {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeResource(context.resources, resId, boundsOpts)
            var sample = 1
            while (boundsOpts.outWidth / sample > maxDimPx || boundsOpts.outHeight / sample > maxDimPx) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeResource(context.resources, resId, decodeOpts)
        }.getOrNull()
    }
}

@Composable
fun C2AvatarCard(
    avatarState: C2AvatarState,
    caption: String,
    avatarReady: Boolean,
    perfTier: C2EffectiveTier,
    videoModeEnabled: Boolean,
    touchBoundariesEnabled: Boolean,
    onBoundaryTouched: (C2TouchZone) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isVisible by remember { mutableStateOf(true) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> isVisible = true
                Lifecycle.Event.ON_STOP -> {
                    isVisible = false
                    if (perfTier == C2EffectiveTier.LOW) {
                        C2AvatarBitmapCache.clear()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val animatePulse = isVisible && DevicePerformanceProfile.animationsEnabled(perfTier)
    val pulseScale = if (animatePulse) {
        val pulseTransition = rememberInfiniteTransition(label = "c2_pulse")
        val animated by pulseTransition.animateFloat(
            initialValue = 1.0f,
            targetValue = if (avatarState == C2AvatarState.TALKING) 1.04f else 1.012f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = if (avatarState == C2AvatarState.TALKING) 550 else 1600),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "scale",
        )
        animated
    } else {
        1.0f
    }

    val ringColor = when (avatarState) {
        C2AvatarState.TALKING -> C2Colors.StatusSuccess
        C2AvatarState.THINKING -> C2Colors.AccentViolet
        C2AvatarState.UPSET -> C2Colors.StatusWarning
        C2AvatarState.BOUNDARY -> C2Colors.StatusError
        C2AvatarState.IDLE -> C2Colors.GlassBorder
    }

    val stateLabel = when (avatarState) {
        C2AvatarState.IDLE -> "IDLE · READY"
        C2AvatarState.THINKING -> "THINKING"
        C2AvatarState.TALKING -> "SPEAKING"
        C2AvatarState.UPSET -> "UPSET"
        C2AvatarState.BOUNDARY -> "BOUNDARY"
    }

    val maxDim = DevicePerformanceProfile.avatarMaxDimPx(perfTier)
    val useVideo = avatarReady && isVisible && videoModeEnabled && perfTier != C2EffectiveTier.LOW

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = C2Colors.GlassSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, C2Colors.GlassBorder),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(94.dp)
                    .scale(pulseScale)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        Brush.radialGradient(
                            colors = listOf(C2Colors.PrimaryPurple.copy(alpha = 0.35f), C2Colors.VoidBg),
                        ),
                    )
                    .border(2.dp, ringColor, RoundedCornerShape(16.dp))
                    .pointerInput(touchBoundariesEnabled) {
                        if (!touchBoundariesEnabled) return@pointerInput
                        detectTapGestures { offset ->
                            val nx = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                            val ny = (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                            C2AvatarInteraction.hitTestTouchZone(nx, ny)?.let(onBoundaryTouched)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (!avatarReady) {
                    Text("C2", color = C2Colors.AccentViolet, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                } else if (useVideo) {
                    val rawRes = rawVideoResFor(avatarState)
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)
                                setOnPreparedListener { mp ->
                                    mp.setVolume(0f, 0f)
                                    mp.isLooping = true
                                    start()
                                }
                                setOnErrorListener { _, _, _ -> true }
                            }
                        },
                        update = { view ->
                            val targetUri = Uri.parse("android.resource://${context.packageName}/$rawRes")
                            if (view.tag != rawRes) {
                                view.tag = rawRes
                                view.setVideoURI(targetUri)
                            }
                        },
                        onRelease = { view ->
                            runCatching { view.stopPlayback() }
                        },
                    )
                } else {
                    val poseRes = drawablePoseResFor(avatarState)
                    val bitmap = remember(poseRes, maxDim) {
                        C2AvatarBitmapCache.getOrDecode(context, poseRes, maxDim)
                    }
                    if (bitmap != null) {
                        androidx.compose.foundation.Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "C2 avatar $stateLabel",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(ringColor),
                    )
                    Text(
                        text = stateLabel,
                        color = C2Colors.AccentViolet,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "· ${perfTier.name}",
                        color = C2Colors.TextMuted,
                        fontSize = 10.sp,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = caption.ifBlank { "I'm right here whenever you need me." },
                    color = C2Colors.TextPrimary,
                    fontSize = 13.sp,
                    maxLines = 4,
                    lineHeight = 17.sp,
                )
            }
        }
    }
}

private fun drawablePoseResFor(state: C2AvatarState): Int = when (state) {
    C2AvatarState.IDLE -> R.drawable.c2_idle_pose
    C2AvatarState.THINKING -> R.drawable.c2_thinking_pose
    C2AvatarState.TALKING -> R.drawable.c2_talking_pose
    C2AvatarState.UPSET -> R.drawable.c2_upset_pose
    C2AvatarState.BOUNDARY -> R.drawable.c2_boundary_pose
}

private fun rawVideoResFor(state: C2AvatarState): Int = when (state) {
    C2AvatarState.IDLE -> R.raw.c2_idle
    C2AvatarState.THINKING -> R.raw.c2_thinking
    C2AvatarState.TALKING -> R.raw.c2_talking
    C2AvatarState.UPSET -> R.raw.c2_upset
    C2AvatarState.BOUNDARY -> R.raw.c2_boundary
}
