package com.actioncam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.actioncam.camera.Aspect
import com.actioncam.camera.CamSettings
import com.actioncam.camera.CamState
import com.actioncam.camera.CaptureMode
import com.actioncam.camera.Codec
import com.actioncam.camera.FovMode
import com.actioncam.camera.MicSource
import com.actioncam.camera.StabMode
import com.actioncam.camera.WbMode
import com.actioncam.data.Preset
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

@Composable
fun PanelCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(16.dp)).background(PanelBg).padding(10.dp)
    ) { content() }
}

// ---------------------------------------------------------------- FOV

@Composable
fun FovPanel(vm: CameraViewModel, s: CamSettings, cam: CamState) {
    val fov = cam.fov
    Column(Modifier.verticalScroll(rememberScrollState())) {
        ChipRow("FIELD OF VIEW", FovMode.values().toList(), s.fovMode, { it.label }) { vm.setFovMode(it) }
        if (fov != null && fov.max - fov.min > 1f && !s.front) {
            val cur = if (s.fovDeg > 0f) s.fovDeg else fov.wide
            LabeledSlider("FOV SLIDER (NARROW ← → WIDE)", "≈ ${cam.effFov.roundToInt()}°", cur, fov.min..fov.max) { vm.setFovDeg(it) }
        } else {
            Text("Эта камера не поддерживает изменение угла обзора", color = DimText, fontSize = 11.sp)
        }
        val c = cam.caps
        if (c != null) {
            Text(
                "Объектив #${c.id} · f=${"%.1f".format(c.focal)} мм · базовый угол ≈ ${c.hfov.roundToInt()}°" +
                    if (cam.digital) " · ЦИФРОВОЕ кадрирование ×${"%.1f".format(cam.zoom)}" else " · без цифрового кадрирования",
                color = DimText, fontSize = 10.sp
            )
        }
    }
}

// ---------------------------------------------------------------- MANUAL

private fun shutterText(ns: Long): String =
    if (ns >= 1_000_000_000L) "${ns / 1_000_000_000L}s"
    else "1/${(1e9 / ns.coerceAtLeast(1L)).roundToInt().coerceAtLeast(1)}"

@Composable
fun ManualPanel(vm: CameraViewModel, s: CamSettings, cam: CamState) {
    val c = cam.caps ?: return
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToggleChip("MANUAL EXP", s.manualExposure, c.manualSensor) { vm.toggleManualExposure() }
            ToggleChip("AE LOCK", s.aeLock, c.aeLockOk && !s.manualExposure) { vm.update { it.copy(aeLock = !it.aeLock) } }
            ToggleChip("AF LOCK", s.afLock, !s.manualFocus) { vm.update { it.copy(afLock = !it.afLock) } }
        }
        if (s.manualExposure) {
            LabeledSlider("ISO", "${s.iso}", ln(s.iso.toFloat()), ln(c.isoMin.toFloat())..ln(c.isoMax.toFloat())) {
                vm.update { st -> st.copy(iso = exp(it).roundToInt()) }
            }
            LabeledSlider(
                "SHUTTER", shutterText(s.shutterNs), ln(s.shutterNs.toFloat()),
                ln(c.expMin.toFloat())..ln(c.expMax.toFloat())
            ) { vm.update { st -> st.copy(shutterNs = exp(it).toLong()) } }
        } else {
            val range = c.evRange
            if (range.upper > range.lower) {
                LabeledSlider(
                    "EXPOSURE COMP (EV)", "%+.1f".format(s.ev * c.evStep), s.ev.toFloat(),
                    range.lower.toFloat()..range.upper.toFloat(), steps = range.upper - range.lower - 1
                ) { vm.update { st -> st.copy(ev = it.roundToInt()) } }
            }
            Text("Авто: ISO ${cam.curIso} · ${shutterText(cam.curExpNs)}", color = DimText, fontSize = 10.sp)
        }
        ChipRow("WHITE BALANCE", WbMode.values().toList(), s.wb, { it.label },
            enabled = { it == WbMode.AUTO || c.awbModes.contains(it.camMode) }) { vm.update { st -> st.copy(wb = it) } }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToggleChip("MANUAL FOCUS", s.manualFocus, c.manualFocusOk) { vm.update { it.copy(manualFocus = !it.manualFocus, afLock = false) } }
        }
        if (s.manualFocus && c.manualFocusOk) {
            LabeledSlider("FOCUS (∞ ← → MACRO)", "%.1f дптр".format(s.focusDiopter), s.focusDiopter, 0f..c.minFocusDist) {
                vm.update { st -> st.copy(focusDiopter = it) }
            }
        }
    }
}

// ---------------------------------------------------------------- SETTINGS

private enum class Tab(val label: String) { VIDEO("VIDEO"), PHOTO("PHOTO"), STAB("STAB"), EXTRA("EXTRA"), PROFILES("PROFILES") }

@Composable
fun SettingsPanel(vm: CameraViewModel, s: CamSettings, cam: CamState) {
    var tab by remember { mutableStateOf(Tab.VIDEO) }
    val c = cam.caps
    Column {
        Row(Modifier.padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Tab.values().forEach { t -> Chip(t.label, tab == t) { tab = t } }
        }
        Column(Modifier.verticalScroll(rememberScrollState())) {
            when (tab) {
                Tab.VIDEO -> VideoTab(vm, s, cam)
                Tab.PHOTO -> {
                    ChipRow("ASPECT", Aspect.values().toList(), s.aspect, { it.label }) { vm.update { st -> st.copy(aspect = it) } }
                    LabeledSlider("JPEG QUALITY", "${s.jpegQuality}", s.jpegQuality.toFloat(), 50f..100f) { vm.update { st -> st.copy(jpegQuality = it.roundToInt()) } }
                    ChipRow("BURST COUNT", listOf(3, 5, 10, 20), s.burstCount, { "$it" }) { vm.update { st -> st.copy(burstCount = it) } }
                    ChipRow("SELF TIMER", listOf(3, 5, 10), s.timerSec, { "${it}s" }) { vm.update { st -> st.copy(timerSec = it) } }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ToggleChip("RAW/DNG", s.raw, c?.rawOk == true) { vm.update { it.copy(raw = !it.raw) } }
                        ToggleChip("WATERMARK", s.watermark) { vm.update { it.copy(watermark = !it.watermark) } }
                    }
                    Text("RAW работает в режиме PHOTO. Водяной знак — только на фото.", color = DimText, fontSize = 10.sp)
                }
                Tab.STAB -> {
                    val avail = vm.availableStab()
                    ChipRow("STABILIZATION", StabMode.values().toList(), s.stab, { it.label }, enabled = { it in avail }) { vm.update { st -> st.copy(stab = it) } }
                    Text(
                        "OIS: ${if (c?.oisOk == true) "есть" else "нет"} · EIS: ${if (c?.eisOk == true) "есть" else "нет"}. " +
                            "STANDARD = оптическая, STRONG = оптическая + электронная, ELECTRONIC = только электронная. " +
                            "HORIZON LOCK в Camera2 недоступен — используйте электронный горизонт (EXTRA).",
                        color = DimText, fontSize = 10.sp
                    )
                }
                Tab.EXTRA -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ToggleChip("GRID 3x3", s.grid) { vm.update { it.copy(grid = !it.grid) } }
                        ToggleChip("HORIZON", s.level) { vm.update { it.copy(level = !it.level) } }
                        ToggleChip("HISTOGRAM", s.histogram) { vm.update { it.copy(histogram = !it.histogram) } }
                    }
                    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ToggleChip("PEAKING", s.peaking) { vm.update { it.copy(peaking = !it.peaking) } }
                        ToggleChip("ZEBRA", s.zebra) { vm.update { it.copy(zebra = !it.zebra) } }
                        ToggleChip("GEOTAG", s.geotag) { vm.update { it.copy(geotag = !it.geotag) } }
                    }
                    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ToggleChip("LOCK SCREEN ON REC", s.lockScreen) { vm.update { it.copy(lockScreen = !it.lockScreen) } }
                    }
                    Text("Блокировка: при записи экран блокируется, снять — долгое нажатие.", color = DimText, fontSize = 10.sp)
                }
                Tab.PROFILES -> ProfilesTab(vm)
            }
        }
    }
}

@Composable
private fun VideoTab(vm: CameraViewModel, s: CamSettings, cam: CamState) {
    val c = cam.caps
    if (c == null) { Text("Камера не готова", color = DimText); return }
    val resList = c.videoResolutions
    ChipRow("RESOLUTION", resList, resList.firstOrNull { it.w == s.resW && it.h == s.resH }, { it?.label ?: "-" }) {
        if (it != null) vm.update { st -> st.copy(resW = it.w, resH = it.h) }
    }
    val cur = resList.firstOrNull { it.w == s.resW && it.h == s.resH }
    if (cur != null) {
        ChipRow("FPS", c.fpsOptions(cur, s.codec), s.fps, { "$it" }) { vm.update { st -> st.copy(fps = it) } }
    }
    if (c.highSpeedOk) {
        ChipRow("SLOW MOTION FPS", c.slowFpsOptions, s.slowFps, { "$it" }) { vm.update { st -> st.copy(slowFps = it) } }
    } else Text("Slow Motion (120/240 fps): не поддерживается этой камерой", color = DimText, fontSize = 10.sp)
    ChipRow("CODEC", Codec.values().toList(), s.codec, { it.label }, enabled = { it == Codec.H264 || c.h265Ok }) { vm.update { st -> st.copy(codec = it) } }
    LabeledSlider("BITRATE", if (s.bitrateMbps == 0) "AUTO" else "${s.bitrateMbps} Mbps", s.bitrateMbps.toFloat(), 0f..100f) {
        vm.update { st -> st.copy(bitrateMbps = it.roundToInt().let { v -> if (v < 8) 0 else v }) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ToggleChip("AUDIO", s.audio) { vm.update { it.copy(audio = !it.audio) } }
        ToggleChip("HDR VIDEO", s.hdrVideo, c.hdrScene) { vm.update { it.copy(hdrVideo = !it.hdrVideo) } }
    }
    ChipRow("MICROPHONE", MicSource.values().toList(), s.mic, { it.label }) { vm.update { st -> st.copy(mic = it) } }
    ChipRow("MAX DURATION", listOf(0, 60, 300, 600, 1800), s.maxDurationSec, { if (it == 0) "OFF" else "${it / 60} min" }) { vm.update { st -> st.copy(maxDurationSec = it) } }
    ChipRow("AUTO SPLIT (FILE SIZE)", listOf(0, 500, 2000, 4000), s.splitMb, { if (it == 0) "OFF" else "$it MB" }) { vm.update { st -> st.copy(splitMb = it) } }
    ChipRow("LOOP: SEGMENT", listOf(100, 200, 500), s.loopSegMb, { "$it MB" }) { vm.update { st -> st.copy(loopSegMb = it) } }
    ChipRow("LOOP: KEEP TOTAL", listOf(500, 1000, 4000), s.loopTotalMb, { "$it MB" }) { vm.update { st -> st.copy(loopTotalMb = it) } }
    ChipRow("TIME LAPSE INTERVAL", listOf(1, 2, 5, 10, 30), s.tlIntervalSec, { "${it}s" }) { vm.update { st -> st.copy(tlIntervalSec = it) } }
}

@Composable
private fun ProfilesTab(vm: CameraViewModel) {
    val saved by vm.profiles.collectAsState()
    var name by remember { mutableStateOf("") }
    ChipRow("PRESETS", Preset.values().toList(), null, { it?.label ?: "" }) { if (it != null) vm.applyPreset(it) }
    if (saved.isNotEmpty()) {
        ChipRow("MY PROFILES (tap to load)", saved.keys.toList(), null, { it ?: "" }) { if (it != null) vm.loadProfile(it) }
        ChipRow("DELETE PROFILE", saved.keys.toList(), null, { "✕ ${it ?: ""}" }) { if (it != null) vm.deleteProfile(it) }
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0x33FFFFFF)).padding(horizontal = 10.dp, vertical = 6.dp)) {
            BasicTextField(
                value = name, onValueChange = { name = it.take(20) }, singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 13.sp),
                cursorBrush = SolidColor(Orange),
                decorationBox = { inner -> if (name.isEmpty()) Text("Profile name", color = DimText, fontSize = 13.sp); inner() }
            )
        }
        Chip("SAVE CURRENT", true) { vm.saveProfile(name); name = "" }
    }
}
