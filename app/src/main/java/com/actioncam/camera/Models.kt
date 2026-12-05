package com.actioncam.camera

import android.hardware.camera2.CameraMetadata
import android.media.MediaRecorder
import android.net.Uri
import kotlinx.serialization.Serializable

enum class CaptureMode(val label: String, val video: Boolean) {
    VIDEO("VIDEO", true),
    SLOW_MO("SLOW MOTION", true),
    TIME_LAPSE("TIME LAPSE", true),
    NIGHT_VIDEO("NIGHT VIDEO", true),
    LOOP("LOOP", true),
    PHOTO("PHOTO", false),
    HDR_PHOTO("HDR PHOTO", false),
    BURST("BURST", false),
    NIGHT_PHOTO("NIGHT PHOTO", false),
    SELF_TIMER("SELF TIMER", false)
}

enum class FovMode(val label: String) {
    ULTRA_WIDE("ULTRA WIDE"), WIDE("WIDE"), LINEAR("LINEAR"), NARROW("NARROW")
}

enum class StabMode(val label: String) {
    OFF("OFF"), STANDARD("STANDARD"), STRONG("STRONG"), ELECTRONIC("ELECTRONIC")
}

enum class Codec(val label: String, val mime: String) {
    H264("H.264", "video/avc"), H265("H.265", "video/hevc")
}

enum class WbMode(val label: String, val camMode: Int) {
    AUTO("AUTO", CameraMetadata.CONTROL_AWB_MODE_AUTO),
    SUNNY("SUNNY", CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("CLOUDY", CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    TUNGSTEN("TUNGSTEN", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("FLUORESCENT", CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT),
    SHADE("SHADE", CameraMetadata.CONTROL_AWB_MODE_SHADE)
}

enum class MicSource(val label: String, val source: Int) {
    MIC("MIC", MediaRecorder.AudioSource.MIC),
    CAMCORDER("CAMCORDER", MediaRecorder.AudioSource.CAMCORDER),
    UNPROCESSED("RAW MIC", MediaRecorder.AudioSource.UNPROCESSED)
}

enum class Aspect(val label: String, val ratio: Float) {
    R4_3("4:3", 4f / 3f), R16_9("16:9", 16f / 9f), R1_1("1:1", 1f)
}

@Serializable
data class CamSettings(
    val mode: CaptureMode = CaptureMode.VIDEO,
    val front: Boolean = false,
    // video
    val resW: Int = 1920,
    val resH: Int = 1080,
    val fps: Int = 30,
    val slowFps: Int = 120,
    val codec: Codec = Codec.H264,
    val bitrateMbps: Int = 0, // 0 = auto
    val audio: Boolean = true,
    val mic: MicSource = MicSource.MIC,
    val hdrVideo: Boolean = false,
    val maxDurationSec: Int = 0, // 0 = off
    val splitMb: Int = 2000,     // 0 = off
    val loopSegMb: Int = 200,
    val loopTotalMb: Int = 1000,
    val tlIntervalSec: Int = 2,
    // FOV
    val fovMode: FovMode = FovMode.WIDE,
    val fovDeg: Float = 0f, // 0 = default wide lens
    val stab: StabMode = StabMode.STANDARD,
    // photo
    val aspect: Aspect = Aspect.R4_3,
    val jpegQuality: Int = 95,
    val burstCount: Int = 5,
    val timerSec: Int = 3,
    val raw: Boolean = false,
    val watermark: Boolean = false,
    val geotag: Boolean = false,
    // manual
    val manualExposure: Boolean = false,
    val iso: Int = 200,
    val shutterNs: Long = 10_000_000L,
    val ev: Int = 0,
    val wb: WbMode = WbMode.AUTO,
    val manualFocus: Boolean = false,
    val focusDiopter: Float = 0f,
    val aeLock: Boolean = false,
    val afLock: Boolean = false,
    // overlays / misc
    val grid: Boolean = false,
    val level: Boolean = true,
    val peaking: Boolean = false,
    val zebra: Boolean = false,
    val histogram: Boolean = false,
    val lockScreen: Boolean = false,
    val uiHidden: Boolean = false
)

data class FovModel(val min: Float, val max: Float, val wide: Float, val narrow: Float) {
    fun preset(m: FovMode): Float = when (m) {
        FovMode.ULTRA_WIDE -> max
        FovMode.WIDE -> wide
        FovMode.LINEAR -> (wide * 0.82f).coerceIn(min, max)
        FovMode.NARROW -> narrow
    }

    fun nearestMode(deg: Float): FovMode =
        FovMode.values().minByOrNull { kotlin.math.abs(preset(it) - deg) } ?: FovMode.WIDE
}

data class CamState(
    val caps: CameraCaps? = null,
    val fov: FovModel? = null,
    val previewW: Int = 0,
    val previewH: Int = 0,
    val recording: Boolean = false,
    val recStartMs: Long = 0L,
    val segments: Int = 0,
    val tlFrames: Int = 0,
    val countdown: Int = 0,
    val busy: Boolean = false,
    val message: String? = null,
    val msgId: Long = 0L,
    val lastUri: Uri? = null,
    val shutter: Long = 0L,
    val effFov: Float = 0f,
    val digital: Boolean = false,
    val zoom: Float = 1f,
    val curIso: Int = 100,
    val curExpNs: Long = 10_000_000L,
    val curFocus: Float = 0f
)
