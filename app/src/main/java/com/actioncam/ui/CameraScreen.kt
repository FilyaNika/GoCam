package com.actioncam.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Panorama
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.actioncam.camera.CamSettings
import com.actioncam.camera.CamState
import com.actioncam.camera.CaptureMode
import com.actioncam.util.Analyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

enum class Panel { NONE, FOV, MANUAL, SETTINGS }

private fun applyTransform(v: TextureView, pw: Int, ph: Int) {
    val vw = v.width.toFloat()
    val vh = v.height.toFloat()
    if (vw == 0f || vh == 0f || pw == 0 || ph == 0) return
    val rot = v.display?.rotation ?: Surface.ROTATION_90
    val m = Matrix()
    val viewRect = RectF(0f, 0f, vw, vh)
    val cx = viewRect.centerX()
    val cy = viewRect.centerY()
    if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
        val bufRect = RectF(0f, 0f, ph.toFloat(), pw.toFloat())
        bufRect.offset(cx - bufRect.centerX(), cy - bufRect.centerY())
        m.setRectToRect(viewRect, bufRect, Matrix.ScaleToFit.FILL)
        val scale = max(vh / ph, vw / pw)
        m.postScale(scale, scale, cx, cy)
        m.postRotate(90f * (rot - 2), cx, cy)
    } else if (rot == Surface.ROTATION_180) {
        m.postRotate(180f, cx, cy)
    }
    v.setTransform(m)
}

private fun fmtTime(ms: Long): String {
    val t = ms / 1000
    return "%02d:%02d:%02d".format(t / 3600, (t / 60) % 60, t % 60)
}

@Composable
fun CameraScreen(vm: CameraViewModel, onGallery: () -> Unit) {
    val cam by vm.cam.collectAsState()
    val s by vm.settings.collectAsState()
    val dev by vm.device.collectAsState()
    val roll by vm.roll.collectAsState()
    var panel by remember { mutableStateOf(Panel.NONE) }
    var tv by remember { mutableStateOf<TextureView?>(null) }
    var analysis by remember { mutableStateOf<Analyzer.Result?>(null) }
    var locked by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(0L) }
    var shownMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(cam.recording) {
        locked = cam.recording && s.lockScreen
        while (cam.recording) { now = SystemClock.elapsedRealtime(); delay(500) }
    }
    LaunchedEffect(cam.msgId) {
        if (cam.message != null) { shownMsg = cam.message; delay(3000); shownMsg = null }
    }
    LaunchedEffect(tv, s.zebra, s.peaking, s.histogram) {
        val v = tv ?: return@LaunchedEffect
        if (!(s.zebra || s.peaking || s.histogram)) { analysis = null; return@LaunchedEffect }
        val bmp = Bitmap.createBitmap(Analyzer.W, Analyzer.H, Bitmap.Config.ARGB_8888)
        while (isActive) {
            if (v.isAvailable) {
                v.getBitmap(bmp)
                val z = s.zebra
                val p = s.peaking
                analysis = withContext(Dispatchers.Default) { Analyzer.analyze(bmp, z, p) }
            }
            delay(250)
        }
    }

    val ar = if (cam.previewW > 0 && cam.previewH > 0) cam.previewW.toFloat() / cam.previewH else 16f / 9f

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // ------------------------------------------------ preview + overlays
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.fillMaxHeight().aspectRatio(ar)) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                    vm.controller.setTexture(st)
                                }
                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    vm.controller.setTexture(null)
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                                val sz = v.tag as? Pair<*, *>
                                if (sz != null) applyTransform(v as TextureView, sz.first as Int, sz.second as Int)
                            }
                            tv = this
                        }
                    },
                    update = { v ->
                        v.tag = Pair(cam.previewW, cam.previewH)
                        applyTransform(v, cam.previewW, cam.previewH)
                    }
                )
                if (s.grid) Canvas(Modifier.fillMaxSize()) {
                    val c = Color(0x88FFFFFF)
                    for (i in 1..2) {
                        drawLine(c, Offset(size.width * i / 3, 0f), Offset(size.width * i / 3, size.height), 1.5f)
                        drawLine(c, Offset(0f, size.height * i / 3), Offset(size.width, size.height * i / 3), 1.5f)
                    }
                }
                analysis?.zebra?.let {
                    Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.None)
                }
                analysis?.peaking?.let {
                    Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.None)
                }
                if (s.level) Canvas(Modifier.fillMaxSize()) {
                    val cx = size.width / 2
                    val cy = size.height / 2
                    val level = kotlin.math.abs(roll) < 1.5f
                    val col = if (level) Color(0xFF30FF70) else Color(0xCCFFFFFF)
                    val half = size.width * 0.09f
                    val r = Math.toRadians(roll.toDouble())
                    val dx = (half * kotlin.math.cos(r)).toFloat()
                    val dy = (half * kotlin.math.sin(r)).toFloat()
                    drawLine(col, Offset(cx - dx, cy + dy), Offset(cx + dx, cy - dy), 3f)
                    drawLine(col.copy(alpha = 0.5f), Offset(cx - half * 1.6f, cy), Offset(cx - half * 1.2f, cy), 3f)
                    drawLine(col.copy(alpha = 0.5f), Offset(cx + half * 1.2f, cy), Offset(cx + half * 1.6f, cy), 3f)
                }
                if (s.histogram && analysis != null) {
                    val h = analysis!!.hist
                    val mx = (h.maxOrNull() ?: 1).coerceAtLeast(1)
                    Canvas(
                        Modifier.align(Alignment.TopEnd).padding(top = 40.dp, end = 8.dp).size(110.dp, 44.dp)
                            .background(Color(0x66000000))
                    ) {
                        val bw = size.width / h.size
                        h.forEachIndexed { i, v ->
                            val bh = size.height * v / mx
                            drawRect(Color.White.copy(alpha = 0.85f), Offset(i * bw, size.height - bh), androidx.compose.ui.geometry.Size(bw, bh))
                        }
                    }
                }
                if (cam.countdown > 0) Text(
                    "${cam.countdown}", Modifier.align(Alignment.Center),
                    color = Color.White, fontSize = 96.sp, fontWeight = FontWeight.Bold
                )
                var flash by remember { mutableStateOf(false) }
                LaunchedEffect(cam.shutter) { if (cam.shutter > 0) { flash = true; delay(90); flash = false } }
                if (flash) Box(Modifier.fillMaxSize().background(Color(0xAAFFFFFF)))
            }
        }

        // ------------------------------------------------ hidden-UI mode
        if (s.uiHidden) {
            Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { vm.update { it.copy(uiHidden = false) } } })
            if (cam.recording) Text(
                "● ${fmtTime(max(0, now - cam.recStartMs))}", Modifier.align(Alignment.TopCenter).padding(8.dp),
                color = Orange, fontWeight = FontWeight.Bold
            )
        } else {
            Controls(vm, s, cam, dev.battery, "%.1f".format(dev.freeGb), dev.hot, now, panel, { panel = it }, onGallery)
        }

        shownMsg?.let {
            Text(
                it, Modifier.align(Alignment.TopCenter).padding(top = 52.dp).clip(RoundedCornerShape(14.dp))
                    .background(PanelBg).padding(horizontal = 12.dp, vertical = 6.dp),
                color = Color.White, fontSize = 12.sp
            )
        }

        // ------------------------------------------------ screen lock while recording
        if (locked) Box(
            Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onLongPress = { locked = false }) },
            contentAlignment = Alignment.BottomCenter
        ) {
            Text(
                "🔒 Экран заблокирован — удерживайте для разблокировки",
                Modifier.padding(bottom = 6.dp).background(Color(0x99000000)).padding(6.dp), color = Color.White, fontSize = 11.sp
            )
        }
    }
}

@Composable
private fun StatusPill(text: String, color: Color = Color.White, onClick: (() -> Unit)? = null) {
    Text(
        text,
        Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0x88000000))
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium
    )
}

@Composable
private fun Controls(
    vm: CameraViewModel, s: CamSettings, cam: CamState, battery: Int, freeGb: String, hot: Boolean,
    now: Long, panel: Panel, setPanel: (Panel) -> Unit, onGallery: () -> Unit
) {
    val caps = cam.caps
    Box(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp)) {
        // ---- status bar
        Row(
            Modifier.align(Alignment.TopCenter).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            StatusPill("🔋 $battery%", if (battery < 15) Color(0xFFFF3B30) else Color.White)
            StatusPill("💾 $freeGb GB", if (freeGb.replace(',', '.').toDoubleOrNull() ?: 9.0 < 0.5) Color(0xFFFF3B30) else Color.White)
            val resLabel = if (s.mode.video) {
                val r = com.actioncam.camera.ALL_RES.firstOrNull { it.w == s.resW && it.h == s.resH }?.label ?: "${s.resH}p"
                val fps = if (s.mode == CaptureMode.SLOW_MO) s.slowFps else s.fps
                if (s.mode == CaptureMode.TIME_LAPSE) "$r · TL ${s.tlIntervalSec}s" else "$r · ${fps}fps"
            } else s.aspect.label
            StatusPill(resLabel, Orange)
            StatusPill("STAB: ${s.stab.label}", if (s.stab == com.actioncam.camera.StabMode.OFF) Color(0xFFA0A0A8) else Color.White) { vm.cycleStab() }
            StatusPill("${s.fovMode.label} ≈${cam.effFov.roundToInt()}°" + if (cam.digital) " (CROP)" else "")
            if (hot) StatusPill("🌡 HOT", Color(0xFFFF3B30))
            if (cam.recording) {
                val extra = when {
                    s.mode == CaptureMode.TIME_LAPSE -> " · ${cam.tlFrames} fr"
                    cam.segments > 1 -> " · #${cam.segments}"
                    else -> ""
                }
                StatusPill("● ${fmtTime(max(0, now - cam.recStartMs))}$extra", Color(0xFFFF3B30))
            }
        }

        // ---- left toolbar
        Column(
            Modifier.align(Alignment.CenterStart).padding(top = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconBtn(Icons.Default.PhotoLibrary, "Gallery", onClick = onGallery)
            IconBtn(Icons.Default.FlipCameraAndroid, "Flip", onClick = { if (!cam.recording) vm.flipCamera() })
            IconBtn(Icons.Default.Panorama, "FOV", tint = if (panel == Panel.FOV) Orange else Color.White,
                onClick = { setPanel(if (panel == Panel.FOV) Panel.NONE else Panel.FOV) })
            IconBtn(Icons.Default.Tune, "Manual", tint = if (panel == Panel.MANUAL) Orange else Color.White,
                onClick = { setPanel(if (panel == Panel.MANUAL) Panel.NONE else Panel.MANUAL) })
            IconBtn(Icons.Default.Settings, "Settings", tint = if (panel == Panel.SETTINGS) Orange else Color.White,
                onClick = { setPanel(if (panel == Panel.SETTINGS) Panel.NONE else Panel.SETTINGS) })
            IconBtn(Icons.Default.VisibilityOff, "Hide UI", onClick = { setPanel(Panel.NONE); vm.update { it.copy(uiHidden = true) } })
        }

        // ---- right: shutter
        Column(
            Modifier.align(Alignment.CenterEnd), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            IconBtn(
                if (s.mode.video) Icons.Default.PhotoCamera else Icons.Default.Videocam,
                if (s.mode.video) "To photo" else "To video", size = 44,
                onClick = { if (!cam.recording) vm.toggleVideoPhoto() }
            )
            val busy = cam.busy
            Box(
                Modifier.size(76.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape)
                    .clickable(enabled = caps != null && !busy) { vm.onShutter() },
                contentAlignment = Alignment.Center
            ) {
                val inner = if (s.mode.video) Orange else Color.White
                if (cam.recording) Box(Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(Orange))
                else Box(Modifier.size(58.dp).clip(CircleShape).background(if (busy) Color.Gray else inner))
            }
            Text(s.mode.label, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        }

        // ---- bottom: mode selector
        Row(
            Modifier.align(Alignment.BottomCenter).widthIn(max = 560.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val available = CaptureMode.values().filter {
                when (it) {
                    CaptureMode.SLOW_MO -> caps?.highSpeedOk == true
                    CaptureMode.HDR_PHOTO -> caps?.hdrPhotoOk == true
                    else -> true
                }
            }
            available.forEach { m ->
                Chip(m.label, s.mode == m, enabled = !cam.recording && !cam.busy) { vm.setMode(m) }
            }
        }

        // ---- panels
        if (panel != Panel.NONE) {
            PanelCard(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp).widthIn(max = 520.dp).heightIn(max = 240.dp)
            ) {
                when (panel) {
                    Panel.FOV -> FovPanel(vm, s, cam)
                    Panel.MANUAL -> ManualPanel(vm, s, cam)
                    Panel.SETTINGS -> SettingsPanel(vm, s, cam)
                    Panel.NONE -> {}
                }
            }
        }
    }
}
