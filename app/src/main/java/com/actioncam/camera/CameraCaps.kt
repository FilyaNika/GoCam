package com.actioncam.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraMetadata as CM
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import kotlin.math.atan
import kotlin.math.tan

data class Res(val w: Int, val h: Int, val label: String)
data class HsOption(val size: Size, val ranges: List<Range<Int>>)

val ALL_RES = listOf(
    Res(3840, 2160, "4K"),
    Res(2704, 1520, "2.7K"),
    Res(2560, 1440, "1440p"),
    Res(1920, 1080, "1080p"),
    Res(1280, 720, "720p")
)
val ALL_FPS = listOf(24, 25, 30, 50, 60, 120, 240)

object Codecs {
    private val infos by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
    }

    fun hasEncoder(mime: String): Boolean =
        infos.any { i -> i.supportedTypes.any { it.equals(mime, true) } }

    fun supports(mime: String, w: Int, h: Int, fps: Int): Boolean = infos.any { info ->
        info.supportedTypes.any { it.equals(mime, true) } && runCatching {
            info.getCapabilitiesForType(mime).videoCapabilities
                .areSizeAndRateSupported(w, h, fps.toDouble())
        }.getOrDefault(false)
    }
}

/** Everything the hardware of one camera id can do. Every UI option is derived from this. */
class CameraCaps(val id: String, val ch: CC) {
    val map = ch.get(CC.SCALER_STREAM_CONFIGURATION_MAP)!!
    private val capabilities: IntArray = ch.get(CC.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
    val compatible = capabilities.contains(CM.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
    val back = ch.get(CC.LENS_FACING) == CC.LENS_FACING_BACK
    val sensorOrientation = ch.get(CC.SENSOR_ORIENTATION) ?: 90
    val activeArray: Rect = ch.get(CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!

    val manualSensor = capabilities.contains(CM.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    val rawOk = capabilities.contains(CM.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
        (map.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true)

    private val isoRange: Range<Int> = ch.get(CC.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 800)
    private val expRange: Range<Long> = ch.get(CC.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 100_000_000L)
    val isoMin = isoRange.lower
    val isoMax = isoRange.upper
    val expMin = expRange.lower
    // very long exposures make the live view unusable, cap manual shutter at 1/2 s
    val expMax = minOf(expRange.upper, 500_000_000L)

    val evRange: Range<Int> = ch.get(CC.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Float = ch.get(CC.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    val aeLockOk = ch.get(CC.CONTROL_AE_LOCK_AVAILABLE) == true

    val minFocusDist: Float = ch.get(CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val manualFocusOk = minFocusDist > 0f

    val oisOk = ch.get(CC.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        ?.contains(CM.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
    val eisOk = ch.get(CC.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        ?.contains(CM.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true

    private val sceneModes: IntArray = ch.get(CC.CONTROL_AVAILABLE_SCENE_MODES) ?: IntArray(0)
    val hdrScene = sceneModes.contains(CM.CONTROL_SCENE_MODE_HDR)
    val nightScene = sceneModes.contains(CM.CONTROL_SCENE_MODE_NIGHT)
    /** HDR photo is possible either natively or via our own exposure bracketing (+-2 EV needed) */
    val hdrPhotoOk = hdrScene || (evStep > 0f && evRange.upper * evStep >= 1.5f && evRange.lower * evStep <= -1.5f)

    val awbModes: IntArray = ch.get(CC.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
    val distortionModes: IntArray = ch.get(CC.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)
    val aeRanges: List<Range<Int>> =
        (ch.get(CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()).toList()

    // ---- FOV ----
    val focal: Float = ch.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.0f
    private val sensorSize = ch.get(CC.SENSOR_INFO_PHYSICAL_SIZE)
    val hfov: Float = if (sensorSize != null)
        Math.toDegrees(2.0 * atan(sensorSize.width / (2.0 * focal))).toFloat() else 70f

    private val zoomRatioRange: Range<Float>? =
        if (Build.VERSION.SDK_INT >= 30) ch.get(CC.CONTROL_ZOOM_RATIO_RANGE) else null
    val hasZoomRatio = zoomRatioRange != null
    val zoomMin: Float = zoomRatioRange?.lower ?: 1f
    val zoomMax: Float = zoomRatioRange?.upper ?: (ch.get(CC.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)

    fun fovAtZoom(z: Float): Float =
        Math.toDegrees(2.0 * atan(tan(Math.toRadians(hfov / 2.0)) / z)).toFloat()

    fun zoomForFov(fov: Float): Float =
        (tan(Math.toRadians(hfov / 2.0)) / tan(Math.toRadians(fov / 2.0))).toFloat()

    // ---- video ----
    val videoResolutions: List<Res> by lazy {
        val sizes = map.getOutputSizes(MediaRecorder::class.java)?.toList() ?: emptyList()
        ALL_RES.filter { r ->
            sizes.any { it.width == r.w && it.height == r.h } && Codecs.supports("video/avc", r.w, r.h, 30)
        }
    }

    fun fpsOptions(r: Res, codec: Codec): List<Int> {
        val ups = aeRanges.map { it.upper }.toSet()
        val opts = ALL_FPS.filter { it in ups && Codecs.supports(codec.mime, r.w, r.h, it) }
        return opts.ifEmpty { listOf(30) }
    }

    val h265Ok: Boolean by lazy { Codecs.hasEncoder("video/hevc") }

    val highSpeed: List<HsOption> by lazy {
        runCatching {
            map.highSpeedVideoSizes.map { sz ->
                HsOption(sz, map.getHighSpeedVideoFpsRangesFor(sz).filter { it.upper >= 60 })
            }.filter { it.ranges.isNotEmpty() }
        }.getOrDefault(emptyList())
    }
    val highSpeedOk get() = highSpeed.isNotEmpty()
    val slowFpsOptions: List<Int> get() =
        highSpeed.flatMap { o -> o.ranges.map { it.upper } }.distinct().sorted()

    val jpegSizes: List<Size> = map.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
}
