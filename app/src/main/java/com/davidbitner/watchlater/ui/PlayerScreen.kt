package com.davidbitner.watchlater.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.ui.PlayerView
import com.davidbitner.watchlater.R
import com.davidbitner.watchlater.data.Repo
import com.davidbitner.watchlater.playback.Playback
import kotlinx.coroutines.delay

private const val SEEK_BACK_MS = 5_000L
private const val SEEK_FORWARD_MS = 15_000L

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun PlayerScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val exo = remember { Playback.player(context) }
    val currentId by Playback.currentId.collectAsStateWithLifecycle()
    val error by Playback.error.collectAsStateWithLifecycle()
    var speed by remember { mutableFloatStateOf(exo.playbackParameters.speed) }
    var controlsVisible by remember { mutableStateOf(true) }
    var speedMenu by remember { mutableStateOf(false) }
    var seekAccum by remember { mutableIntStateOf(0) }
    var seekTick by remember { mutableIntStateOf(0) }
    var lastSeekAt by remember { mutableLongStateOf(0L) }
    var lastSeekDir by remember { mutableIntStateOf(0) }

    LaunchedEffect(currentId) {
        if (currentId == null) onClose()
    }

    LaunchedEffect(seekTick) {
        if (seekTick > 0) {
            delay(800)
            seekAccum = 0
        }
    }

    LaunchedEffect(speed) { exo.setPlaybackSpeed(speed) }

    val activity = remember(context) { context.findActivity() }
    DisposableEffect(Unit) {
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { controller?.show(WindowInsetsCompat.Type.systemBars()) }
    }

    BackHandler(onBack = onClose)

    val title = currentId?.let { Repo.video(it)?.title }.orEmpty()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            update = { view -> if (view.player !== exo) view.player = exo },
            onRelease = { view -> view.player = null },
            factory = { ctx ->
                (LayoutInflater.from(ctx).inflate(R.layout.player_view, null, false) as PlayerView).apply {
                    findViewById<View>(androidx.media3.ui.R.id.exo_settings)?.visibility = View.GONE
                    findViewById<View>(androidx.media3.ui.R.id.exo_bottom_bar)?.let { bar ->
                        val safeBottom = (28 * bar.resources.displayMetrics.density).toInt()
                        bar.setPadding(bar.paddingLeft, bar.paddingTop, bar.paddingRight, bar.paddingBottom + safeBottom)
                    }
                    findViewById<View>(androidx.media3.ui.R.id.exo_progress)?.let { progress ->
                        val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
                        var downX = 0f
                        var downY = 0f
                        var canceled = false
                        progress.setOnTouchListener { v, event ->
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    downX = event.rawX
                                    downY = event.rawY
                                    canceled = false
                                    false
                                }
                                MotionEvent.ACTION_MOVE -> {
                                    val dy = downY - event.rawY
                                    val dx = abs(event.rawX - downX)
                                    if (!canceled && dy > touchSlop && dy > dx) {
                                        canceled = true
                                        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                                        v.onTouchEvent(cancel)
                                        cancel.recycle()
                                        true
                                    } else {
                                        canceled
                                    }
                                }
                                MotionEvent.ACTION_UP -> {
                                    if (canceled) true else false
                                }
                                else -> false
                            }
                        }
                    }
                    this.player = exo
                    keepScreenOn = true
                    setShowNextButton(true)
                    setShowPreviousButton(true)
                    controllerShowTimeoutMs = 3000
                    setControllerVisibilityListener(
                        PlayerView.ControllerVisibilityListener { visibility ->
                            controlsVisible = visibility == View.VISIBLE
                        }
                    )
                    var suppressConfirmed = false
                    fun zoneAt(x: Float): Int = when {
                        x < width * 0.38f -> -1
                        x > width * 0.62f -> 1
                        else -> 0
                    }
                    fun performSeek(forward: Boolean) {
                        if (forward) {
                            val target = exo.currentPosition + SEEK_FORWARD_MS
                            val duration = exo.duration
                            exo.seekTo(if (duration > 0) minOf(target, duration) else target)
                            val delta = (SEEK_FORWARD_MS / 1000).toInt()
                            seekAccum = if (seekAccum > 0) seekAccum + delta else delta
                            lastSeekDir = 1
                        } else {
                            exo.seekTo((exo.currentPosition - SEEK_BACK_MS).coerceAtLeast(0L))
                            val delta = (SEEK_BACK_MS / 1000).toInt()
                            seekAccum = if (seekAccum < 0) seekAccum - delta else -delta
                            lastSeekDir = -1
                        }
                        lastSeekAt = System.currentTimeMillis()
                        seekTick++
                    }
                    val gestureDetector = GestureDetector(
                        ctx,
                        object : GestureDetector.SimpleOnGestureListener() {
                            override fun onDown(e: MotionEvent): Boolean = true

                            override fun onSingleTapUp(e: MotionEvent): Boolean {
                                val zone = zoneAt(e.x)
                                val now = System.currentTimeMillis()
                                if (zone != 0 && zone == lastSeekDir && now - lastSeekAt < 700L) {
                                    suppressConfirmed = true
                                    performSeek(zone > 0)
                                    return true
                                }
                                return false
                            }

                            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                                if (suppressConfirmed) {
                                    suppressConfirmed = false
                                    return false
                                }
                                if (isControllerFullyVisible) hideController() else showController()
                                return true
                            }

                            override fun onDoubleTap(e: MotionEvent): Boolean {
                                suppressConfirmed = false
                                val zone = zoneAt(e.x)
                                if (zone != 0) {
                                    performSeek(zone > 0)
                                } else {
                                    if (isControllerFullyVisible) hideController() else showController()
                                }
                                return true
                            }
                        },
                    )
                    setOnTouchListener { _, event ->
                        gestureDetector.onTouchEvent(event)
                        true
                    }
                }
            },
        )

        if (seekAccum != 0) {
            Box(
                modifier = Modifier
                    .align(if (seekAccum < 0) Alignment.CenterStart else Alignment.CenterEnd)
                    .padding(horizontal = 48.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0x99000000))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    text = if (seekAccum < 0) "−${-seekAccum}s" else "+${seekAccum}s",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        error?.let { message ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xCC000000))
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = message,
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
                TextButton(onClick = { currentId?.let { Playback.play(context, it, reload = true) } }) {
                    Text("Retry")
                }
            }
        }

        AnimatedVisibility(
            visible = controlsVisible,
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
                    .statusBarsPadding()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                }
                Text(
                    text = title,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box {
                    TextButton(onClick = { speedMenu = true }) {
                        Text(formatSpeed(speed), color = Color.White, fontWeight = FontWeight.Bold)
                    }
                    DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }) {
                        SPEED_OPTIONS.forEach { s ->
                            DropdownMenuItem(
                                text = { Text(formatSpeed(s)) },
                                onClick = { speed = s; speedMenu = false },
                            )
                        }
                    }
                }
            }
        }
    }
}
