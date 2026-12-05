package com.actioncam.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.actioncam.camera.CamSettings
import com.actioncam.camera.CameraCaps
import com.actioncam.camera.CameraController
import com.actioncam.camera.CaptureMode
import com.actioncam.camera.Codec
import com.actioncam.camera.FovMode
import com.actioncam.camera.StabMode
import com.actioncam.camera.WbMode
import com.actioncam.data.Preset
import com.actioncam.data.Presets
import com.actioncam.data.ProfileStore
import com.actioncam.util.DeviceInfo
import com.actioncam.util.DeviceStatus
import com.actioncam.util.LevelSensor
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

class CameraViewModel(app: Application) : AndroidViewModel(app) {
    val controller = CameraController(app)
    val cam = controller.state
    val settings = MutableStateFlow(ProfileStore.loadLast(app).copy(uiHidden = false))
    val device = MutableStateFlow(DeviceInfo())
    val roll = MutableStateFlow(0f)
    val profiles = MutableStateFlow(ProfileStore.list(app))

    private val level = LevelSensor(app) { roll.value = it }
    private var poll: Job? = null

    init {
        controller.apply(settings.value)
        // when the active lens changes, re-validate settings against its real capabilities
        viewModelScope.launch {
            cam.map { it.caps }.distinctUntilChanged().collect { update { s -> s } }
        }
    }

    fun onResume() {
        controller.start()
        level.start()
        poll?.cancel()
        poll = viewModelScope.launch {
            while (isActive) {
                val d = DeviceStatus.read(getApplication())
                device.value = d
                if (cam.value.recording && (d.hot || d.lowSpace)) {
                    controller.stopRecording()
                    controller.notify(if (d.hot) "Запись остановлена: перегрев" else "Запись остановлена: мало места")
                }
                delay(2000)
            }
        }
    }

    fun onPause() {
        controller.stop()
        level.stop()
        poll?.cancel()
    }

    override fun onCleared() {
        controller.release()
    }

    // ---------------------------------------------------------------- settings

    fun update(f: (CamSettings) -> CamSettings) {
        val n = fix(f(settings.value))
        if (n == settings.value) return
        settings.value = n
        controller.apply(n)
        ProfileStore.saveLast(getApplication(), n)
    }

    /** Clamp settings to what the current camera really supports (never promise unsupported features). */
    private fun fix(s: CamSettings): CamSettings {
        val c: CameraCaps = cam.value.caps ?: return s
        var r = s
        if (r.mode == CaptureMode.SLOW_MO && !c.highSpeedOk) r = r.copy(mode = CaptureMode.VIDEO)
        if (r.mode == CaptureMode.HDR_PHOTO && !c.hdrPhotoOk) r = r.copy(mode = CaptureMode.PHOTO)
        val list = c.videoResolutions
        if (list.isNotEmpty() && list.none { it.w == r.resW && it.h == r.resH }) {
            val pick = list.filter { it.w * it.h <= r.resW * r.resH }.maxByOrNull { it.w * it.h } ?: list.last()
            r = r.copy(resW = pick.w, resH = pick.h)
        }
        if (r.codec == Codec.H265 && !c.h265Ok) r = r.copy(codec = Codec.H264)
        val res = list.firstOrNull { it.w == r.resW && it.h == r.resH }
        if (res != null) {
            val fpsOpts = c.fpsOptions(res, r.codec)
            if (r.fps !in fpsOpts) r = r.copy(fps = fpsOpts.minByOrNull { abs(it - r.fps) } ?: 30)
        }
        if (c.highSpeedOk) {
            val sl = c.slowFpsOptions
            if (r.slowFps !in sl) r = r.copy(slowFps = sl.minByOrNull { abs(it - r.slowFps) } ?: r.slowFps)
        }
        if (!c.eisOk && (r.stab == StabMode.STRONG || r.stab == StabMode.ELECTRONIC))
            r = r.copy(stab = if (c.oisOk) StabMode.STANDARD else StabMode.OFF)
        if (!c.oisOk && r.stab == StabMode.STANDARD) r = r.copy(stab = if (c.eisOk) StabMode.ELECTRONIC else StabMode.OFF)
        if (!c.rawOk) r = r.copy(raw = false)
        if (!c.manualSensor) r = r.copy(manualExposure = false)
        if (!c.manualFocusOk) r = r.copy(manualFocus = false)
        if (!c.hdrScene) r = r.copy(hdrVideo = false)
        if (r.wb != WbMode.AUTO && !c.awbModes.contains(r.wb.camMode)) r = r.copy(wb = WbMode.AUTO)
        r = r.copy(ev = r.ev.coerceIn(c.evRange.lower, c.evRange.upper))
        return r
    }

    fun availableStab(): List<StabMode> {
        val c = cam.value.caps ?: return StabMode.values().toList()
        return StabMode.values().filter {
            when (it) {
                StabMode.OFF -> true
                StabMode.STANDARD -> c.oisOk
                StabMode.STRONG -> c.oisOk && c.eisOk
                StabMode.ELECTRONIC -> c.eisOk
            }
        }
    }

    fun cycleStab() {
        val opts = availableStab()
        val cur = settings.value.stab
        val next = opts[(opts.indexOf(cur) + 1).mod(opts.size)]
        update { it.copy(stab = next) }
    }

    fun setMode(m: CaptureMode) = update { it.copy(mode = m) }

    fun toggleVideoPhoto() {
        val s = settings.value
        update { it.copy(mode = if (s.mode.video) CaptureMode.PHOTO else CaptureMode.VIDEO) }
    }

    fun flipCamera() = update { it.copy(front = !it.front, fovDeg = 0f, fovMode = FovMode.WIDE) }

    fun setFovMode(m: FovMode) {
        val fov = cam.value.fov ?: controller.fovModel
        update { it.copy(fovMode = m, fovDeg = fov.preset(m)) }
    }

    fun setFovDeg(deg: Float) {
        val fov = cam.value.fov ?: controller.fovModel
        update { it.copy(fovDeg = deg, fovMode = fov.nearestMode(deg)) }
    }

    fun toggleManualExposure() {
        val st = cam.value
        update {
            if (!it.manualExposure) it.copy(manualExposure = true, iso = st.curIso, shutterNs = st.curExpNs, aeLock = false)
            else it.copy(manualExposure = false)
        }
    }

    fun onShutter() {
        val s = settings.value
        if (s.mode.video) {
            if (cam.value.recording) controller.stopRecording() else controller.startRecording()
        } else controller.takePhoto()
    }

    // ---------------------------------------------------------------- profiles

    fun applyPreset(p: Preset) = update { Presets.apply(it, p) }

    fun saveProfile(name: String) {
        if (name.isBlank()) return
        ProfileStore.save(getApplication(), name.trim(), settings.value)
        profiles.value = ProfileStore.list(getApplication())
    }

    fun loadProfile(name: String) {
        profiles.value[name]?.let { p -> update { p } }
    }

    fun deleteProfile(name: String) {
        ProfileStore.delete(getApplication(), name)
        profiles.value = ProfileStore.list(getApplication())
    }
}
