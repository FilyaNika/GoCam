package com.actioncam.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata as CM
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest as CR
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.location.Location
import android.location.LocationManager
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
class CameraController(private val ctx: Context) {

    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val resolver = ctx.contentResolver
    private val thread = HandlerThread("ActionCamThread").apply { start() }
    private val handler = Handler(thread.looper)
    private val scope = CoroutineScope(SupervisorJob() + handler.asCoroutineDispatcher())
    private val mutex = Mutex()

    val state = MutableStateFlow(CamState())

    private var s = CamSettings()
    private var texture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var caps: CameraCaps? = null
    private var sessionKey = ""
    private var started = false
    private var curZoom = 1f
    private var lastUiUpdate = 0L

    // recording
    private var recorder: MediaRecorder? = null
    private var recSurface: Surface? = null
    private var hsActive = false
    private var hsRange: Range<Int>? = null
    private var tlJob: Job? = null

    private class Seg(val uri: Uri, val pfd: ParcelFileDescriptor)

    private var current: Seg? = null
    private var pendingNext: Seg? = null
    private val finished = ArrayList<Seg>()
    private var loopMode = false

    private val allCaps: List<CameraCaps> by lazy {
        mgr.cameraIdList.mapNotNull { id ->
            runCatching { CameraCaps(id, mgr.getCameraCharacteristics(id)) }.getOrNull()
        }.filter { it.compatible }
    }

    val fovModel: FovModel by lazy {
        val backs = allCaps.filter { it.back }.ifEmpty { allCaps }
        if (backs.isEmpty()) FovModel(70f, 70f, 70f, 70f) else {
            val main = backs.firstOrNull { it.id == "0" } ?: backs.first()
            val max = backs.maxOf { it.fovAtZoom(min(it.zoomMin, 1f)) }
            val wide = main.hfov
            val narrow = main.fovAtZoom(min(2f, max(main.zoomMax, 1f)))
            val minF = main.fovAtZoom(min(3f, max(main.zoomMax, 1f)))
            FovModel(minF, max(max, wide), wide, narrow)
        }
    }

    // ------------------------------------------------------------------ public API

    fun notify(msg: String) {
        state.update { it.copy(message = msg, msgId = SystemClock.elapsedRealtime()) }
    }

    fun apply(ns: CamSettings) {
        scope.launch {
            mutex.withLock {
                s = ns
                if (started) reconfigure()
            }
        }
    }

    fun start() {
        scope.launch {
            mutex.withLock {
                started = true
                reconfigure()
            }
        }
    }

    fun stop() {
        scope.launch {
            mutex.withLock {
                started = false
                tlJob?.cancel()
                stopVideoLocked()
                closeAll()
            }
        }
    }

    fun setTexture(t: SurfaceTexture?) {
        scope.launch {
            mutex.withLock {
                if (t == null) {
                    closeAll()
                    texture = null
                } else {
                    texture = t
                    sessionKey = ""
                    if (started) reconfigure()
                }
            }
        }
    }

    fun release() {
        stop()
        scope.launch { mutex.withLock { thread.quitSafely() } }
    }

    fun takePhoto() {
        if (state.value.busy || state.value.recording) return
        scope.launch {
            mutex.withLock {
                state.update { it.copy(busy = true) }
                try {
                    when (s.mode) {
                        CaptureMode.BURST -> {
                            for (i in 1..s.burstCount) {
                                shoot()
                                state.update { it.copy(tlFrames = i) }
                            }
                        }
                        CaptureMode.SELF_TIMER -> {
                            for (t in s.timerSec downTo 1) {
                                state.update { it.copy(countdown = t) }
                                delay(1000)
                            }
                            state.update { it.copy(countdown = 0) }
                            shoot()
                        }
                        CaptureMode.HDR_PHOTO -> shootHdr()
                        else -> shoot()
                    }
                } catch (e: Exception) {
                    notify("Ошибка съёмки: ${e.message}")
                } finally {
                    state.update { it.copy(busy = false, countdown = 0, tlFrames = 0) }
                }
            }
        }
    }

    fun startRecording() {
        if (state.value.recording) return
        if (tlJobActive()) return
        scope.launch {
            mutex.withLock {
                try {
                    if (s.mode == CaptureMode.TIME_LAPSE) startTimelapse() else startVideoLocked()
                } catch (e: Exception) {
                    cleanupRecorder(false)
                    state.update { it.copy(recording = false) }
                    sessionKey = ""
                    notify("Не удалось начать запись: ${e.message}")
                    runCatching { reconfigure() }
                }
            }
        }
    }

    fun stopRecording() {
        if (tlJobActive()) {
            tlJob?.cancel()
            return
        }
        scope.launch { mutex.withLock { stopVideoLocked() } }
    }

    private fun tlJobActive() = tlJob?.isActive == true

    // ------------------------------------------------------------------ lens selection / session

    private fun pickLens(): Pair<CameraCaps, Float>? {
        val facing = !s.front
        val cand = allCaps.filter { it.back == facing }.ifEmpty { allCaps }
        if (cand.isEmpty()) return null
        if (s.front || cand.size == 1 && cand[0].zoomMax <= 1f) return cand[0] to 1f
        val wide = fovModel.wide
        val target = if (s.fovDeg <= 0f) wide else s.fovDeg
        var best: Pair<CameraCaps, Float>? = null
        var bestScore = Float.MAX_VALUE
        for (c in cand) {
            val z = c.zoomForFov(target)
            if (z < c.zoomMin - 0.02f || z > c.zoomMax + 0.02f) continue
            // prefer the lens that needs the least magnification; z < 1 is optical (logical camera)
            val score = if (z >= 1f) ln(z) else 0.05f + ln(1f / z) * 0.5f
            if (score < bestScore) { bestScore = score; best = c to z.coerceIn(c.zoomMin, c.zoomMax) }
        }
        if (best != null) return best
        val main = cand.firstOrNull { it.id == "0" } ?: cand[0]
        return main to main.zoomForFov(target).coerceIn(main.zoomMin, main.zoomMax)
    }

    private fun previewSizeFor(c: CameraCaps): Size {
        if (s.mode == CaptureMode.SLOW_MO && c.highSpeedOk) return hsChoice(c).first
        val aspect = when {
            s.mode.video -> s.resW.toFloat() / s.resH
            s.aspect == Aspect.R16_9 -> 16f / 9f
            else -> 4f / 3f
        }
        val list = c.map.getOutputSizes(SurfaceTexture::class.java).toList()
        return list.filter { abs(it.width.toFloat() / it.height - aspect) < 0.03f && it.width <= 1920 && it.height <= 1440 }
            .maxByOrNull { it.width * it.height }
            ?: list.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height }
            ?: list.first()
    }

    private fun jpegSizeFor(c: CameraCaps): Size? {
        val sizes = c.jpegSizes
        if (sizes.isEmpty()) return null
        val tl = s.mode == CaptureMode.TIME_LAPSE
        val aspect = if (tl) s.resW.toFloat() / s.resH else if (s.aspect == Aspect.R16_9) 16f / 9f else 4f / 3f
        val limit = if (tl) 8_500_000 else Int.MAX_VALUE
        return sizes.filter { abs(it.width.toFloat() / it.height - aspect) < 0.03f && it.width * it.height <= limit }
            .maxByOrNull { it.width * it.height }
            ?: sizes.filter { it.width * it.height <= limit }.maxByOrNull { it.width * it.height }
            ?: sizes.maxByOrNull { it.width * it.height }
    }

    private suspend fun reconfigure() {
        val tex = texture?.takeIf { !it.isReleased } ?: return
        if (!started) return
        if (state.value.recording) { startRepeating(); return }
        val pl = pickLens()
        if (pl == null) { notify("Камера не найдена"); return }
        val lens = pl.first
        curZoom = pl.second
        val photoKind = !s.mode.video || s.mode == CaptureMode.TIME_LAPSE
        val pv = previewSizeFor(lens)
        val jpg = if (photoKind) jpegSizeFor(lens) else null
        val raw = if (photoKind && s.raw && lens.rawOk && s.mode == CaptureMode.PHOTO)
            lens.map.getOutputSizes(ImageFormat.RAW_SENSOR).maxByOrNull { it.width * it.height } else null
        val key = "${lens.id}|$photoKind|$pv|$jpg|$raw"
        try {
            if (key != sessionKey || session == null || device == null) {
                closeSession()
                if (device?.id != lens.id) {
                    closeDevice()
                    device = openDevice(lens.id)
                }
                caps = lens
                tex.setDefaultBufferSize(pv.width, pv.height)
                previewSurface?.release()
                previewSurface = Surface(tex)
                val surfaces = mutableListOf(previewSurface!!)
                if (jpg != null) {
                    jpegReader = ImageReader.newInstance(jpg.width, jpg.height, ImageFormat.JPEG, 2)
                    surfaces.add(jpegReader!!.surface)
                }
                if (raw != null) {
                    rawReader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 2)
                    surfaces.add(rawReader!!.surface)
                }
                session = createSession(device!!, surfaces, false)
                sessionKey = key
            }
            startRepeating()
            val eff = lens.fovAtZoom(curZoom)
            state.update {
                it.copy(
                    caps = lens, fov = fovModel, previewW = pv.width, previewH = pv.height,
                    effFov = eff, zoom = curZoom, digital = curZoom > 1.02f
                )
            }
        } catch (e: Exception) {
            sessionKey = ""
            notify("Ошибка камеры: ${e.message}")
        }
    }

    private suspend fun openDevice(id: String): CameraDevice = suspendCancellableCoroutine { cont ->
        mgr.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                if (cont.isActive) cont.resume(d) else d.close()
            }

            override fun onDisconnected(d: CameraDevice) {
                d.close()
                if (device === d) { device = null; session = null; sessionKey = "" }
                if (cont.isActive) cont.resumeWithException(IOException("камера отключена"))
                else notify("Камера отключена")
            }

            override fun onError(d: CameraDevice, error: Int) {
                d.close()
                if (device === d) { device = null; session = null; sessionKey = "" }
                if (cont.isActive) cont.resumeWithException(IOException("ошибка камеры $error"))
                else notify("Ошибка камеры ($error)")
            }
        }, handler)
    }

    private suspend fun createSession(d: CameraDevice, surfaces: List<Surface>, hs: Boolean): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            val cb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(sess: CameraCaptureSession) {
                    if (cont.isActive) cont.resume(sess) else sess.close()
                }

                override fun onConfigureFailed(sess: CameraCaptureSession) {
                    if (cont.isActive) cont.resumeWithException(IOException("конфигурация сессии не удалась"))
                }
            }
            if (hs) d.createConstrainedHighSpeedCaptureSession(surfaces, cb, handler)
            else d.createCaptureSession(surfaces, cb, handler)
        }

    private fun closeSession() {
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        runCatching { jpegReader?.close() }
        runCatching { rawReader?.close() }
        jpegReader = null
        rawReader = null
        sessionKey = ""
    }

    private fun closeDevice() {
        runCatching { device?.close() }
        device = null
    }

    private fun closeAll() {
        closeSession()
        closeDevice()
        runCatching { previewSurface?.release() }
        previewSurface = null
    }

    // ------------------------------------------------------------------ request building

    private fun sceneFor(c: CameraCaps): Int? = when {
        (s.mode == CaptureMode.HDR_PHOTO || (s.hdrVideo && s.mode.video)) && c.hdrScene -> CM.CONTROL_SCENE_MODE_HDR
        (s.mode == CaptureMode.NIGHT_PHOTO || s.mode == CaptureMode.NIGHT_VIDEO) && c.nightScene -> CM.CONTROL_SCENE_MODE_NIGHT
        else -> null
    }

    private fun targetFps(): Int = if (s.mode == CaptureMode.SLOW_MO) s.slowFps else s.fps

    private fun fpsRangeFor(c: CameraCaps, forVideo: Boolean): Range<Int>? {
        val r = c.aeRanges
        if (r.isEmpty()) return null
        val night = s.mode == CaptureMode.NIGHT_VIDEO || s.mode == CaptureMode.NIGHT_PHOTO
        return if (forVideo) {
            val f = targetFps()
            if (night) r.filter { it.upper == f }.minByOrNull { it.lower }
            else r.firstOrNull { it.lower == f && it.upper == f } ?: r.filter { it.upper == f }.maxByOrNull { it.lower }
        } else {
            val cands = r.filter { it.upper in 24..30 }
            if (night) cands.minByOrNull { it.lower } else cands.maxByOrNull { it.lower }
        } ?: r.maxByOrNull { it.upper }
    }

    private fun applySettings(b: CR.Builder, c: CameraCaps, still: Boolean, evOverride: Int?) {
        val video = s.mode.video && s.mode != CaptureMode.TIME_LAPSE
        val scene = sceneFor(c)
        if (scene != null) {
            b.set(CR.CONTROL_MODE, CM.CONTROL_MODE_USE_SCENE_MODE)
            b.set(CR.CONTROL_SCENE_MODE, scene)
        } else b.set(CR.CONTROL_MODE, CM.CONTROL_MODE_AUTO)

        if (s.manualExposure && c.manualSensor) {
            b.set(CR.CONTROL_AE_MODE, CM.CONTROL_AE_MODE_OFF)
            b.set(CR.SENSOR_SENSITIVITY, s.iso.coerceIn(c.isoMin, c.isoMax))
            val exp = s.shutterNs.coerceIn(c.expMin, c.expMax)
            b.set(CR.SENSOR_EXPOSURE_TIME, exp)
            val frameNs = 1_000_000_000L / max(1, if (video) targetFps() else 30)
            if (exp > frameNs) b.set(CR.SENSOR_FRAME_DURATION, exp)
        } else {
            b.set(CR.CONTROL_AE_MODE, CM.CONTROL_AE_MODE_ON)
            b.set(CR.CONTROL_AE_EXPOSURE_COMPENSATION, evOverride ?: s.ev)
            if (c.aeLockOk) b.set(CR.CONTROL_AE_LOCK, s.aeLock)
            fpsRangeFor(c, video)?.let { b.set(CR.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }

        // white balance
        val wbm = if (s.wb != WbMode.AUTO && c.awbModes.contains(s.wb.camMode)) s.wb.camMode else CM.CONTROL_AWB_MODE_AUTO
        b.set(CR.CONTROL_AWB_MODE, wbm)

        // focus
        if (s.manualFocus && c.manualFocusOk) {
            b.set(CR.CONTROL_AF_MODE, CM.CONTROL_AF_MODE_OFF)
            b.set(CR.LENS_FOCUS_DISTANCE, s.focusDiopter.coerceIn(0f, c.minFocusDist))
        } else if (s.afLock) {
            b.set(CR.CONTROL_AF_MODE, CM.CONTROL_AF_MODE_AUTO)
        } else {
            b.set(
                CR.CONTROL_AF_MODE,
                if (video) CM.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CM.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
        }

        // stabilization
        val ois = (s.stab == StabMode.STANDARD || s.stab == StabMode.STRONG) && c.oisOk
        b.set(CR.LENS_OPTICAL_STABILIZATION_MODE, if (ois) CM.LENS_OPTICAL_STABILIZATION_MODE_ON else CM.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        val eis = (s.stab == StabMode.STRONG || s.stab == StabMode.ELECTRONIC) && c.eisOk && video && !still
        b.set(CR.CONTROL_VIDEO_STABILIZATION_MODE, if (eis) CM.CONTROL_VIDEO_STABILIZATION_MODE_ON else CM.CONTROL_VIDEO_STABILIZATION_MODE_OFF)

        // FOV: zoom ratio / crop region
        if (c.hasZoomRatio && Build.VERSION.SDK_INT >= 30) {
            b.set(CR.CONTROL_ZOOM_RATIO, curZoom.coerceIn(c.zoomMin, c.zoomMax))
        } else if (curZoom > 1.001f) {
            val a = c.activeArray
            val cw = (a.width() / curZoom).toInt()
            val ch2 = (a.height() / curZoom).toInt()
            val r = Rect(a.centerX() - cw / 2, a.centerY() - ch2 / 2, a.centerX() + cw / 2, a.centerY() + ch2 / 2)
            b.set(CR.SCALER_CROP_REGION, r)
        }

        // lens distortion: LINEAR = corrected, ULTRA WIDE = uncorrected (true wide view)
        if (c.distortionModes.isNotEmpty()) {
            val m = when {
                s.fovMode == FovMode.ULTRA_WIDE && c.distortionModes.contains(CM.DISTORTION_CORRECTION_MODE_OFF) -> CM.DISTORTION_CORRECTION_MODE_OFF
                s.fovMode == FovMode.LINEAR && c.distortionModes.contains(CM.DISTORTION_CORRECTION_MODE_HIGH_QUALITY) -> CM.DISTORTION_CORRECTION_MODE_HIGH_QUALITY
                else -> null
            }
            if (m != null) b.set(CR.DISTORTION_CORRECTION_MODE, m)
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(sess: CameraCaptureSession, req: CR, result: TotalCaptureResult) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastUiUpdate < 300) return
            lastUiUpdate = now
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val foc = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            state.update {
                it.copy(
                    curIso = iso ?: it.curIso,
                    curExpNs = exp ?: it.curExpNs,
                    curFocus = foc ?: it.curFocus
                )
            }
        }
    }

    private fun startRepeating(ev: Int? = null) {
        val sess = session ?: return
        val d = device ?: return
        val c = caps ?: return
        val pv = previewSurface ?: return
        val targets = mutableListOf(pv)
        recSurface?.let { targets.add(it) }
        try {
            val recording = recSurface != null
            val b = d.createCaptureRequest(if (recording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            targets.forEach { b.addTarget(it) }
            applySettings(b, c, false, ev)
            if (hsActive && sess is CameraConstrainedHighSpeedCaptureSession) {
                hsRange?.let { b.set(CR.CONTROL_AE_TARGET_FPS_RANGE, it) }
                val list = sess.createHighSpeedRequestList(b.build())
                sess.setRepeatingBurst(list, null, handler)
            } else {
                sess.setRepeatingRequest(b.build(), previewCallback, handler)
            }
        } catch (e: Exception) {
            notify("Ошибка запроса камеры: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ orientation helpers

    private fun displayDegrees(): Int {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return when (wm.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun orientationHint(c: CameraCaps): Int {
        val d = displayDegrees()
        return if (c.back) (c.sensorOrientation - d + 360) % 360 else (c.sensorOrientation + d) % 360
    }

    private fun exifOri(deg: Int) = when (deg) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    // ------------------------------------------------------------------ still capture

    private class Shot(val jpeg: ByteArray, val raw: Image?, val result: TotalCaptureResult?)

    private suspend fun captureShot(withRaw: Boolean, evOverride: Int? = null): Shot {
        val sess = session ?: throw IOException("нет сессии")
        val d = device ?: throw IOException("нет камеры")
        val c = caps ?: throw IOException("нет данных камеры")
        val jr = jpegReader ?: throw IOException("JPEG недоступен в этом режиме")
        val rr = if (withRaw) rawReader else null
        return withTimeout(10_000) {
            suspendCancellableCoroutine { cont ->
                var jpeg: ByteArray? = null
                var rawImg: Image? = null
                var result: TotalCaptureResult? = null
                fun tryFinish() {
                    val j = jpeg ?: return
                    if (rr == null || (rawImg != null && result != null)) {
                        if (cont.isActive) cont.resume(Shot(j, rawImg, result))
                    }
                }
                jr.acquireLatestImage()?.close()
                rr?.acquireLatestImage()?.close()
                jr.setOnImageAvailableListener({ r ->
                    val img = r.acquireNextImage()
                    if (img != null) {
                        try {
                            val buf = img.planes[0].buffer
                            val arr = ByteArray(buf.remaining())
                            buf.get(arr)
                            jpeg = arr
                        } finally { img.close() }
                        tryFinish()
                    }
                }, handler)
                rr?.setOnImageAvailableListener({ r ->
                    val img = r.acquireNextImage()
                    if (img != null) { rawImg = img; tryFinish() }
                }, handler)
                cont.invokeOnCancellation { rawImg?.close() }
                try {
                    val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    b.addTarget(jr.surface)
                    rr?.let { b.addTarget(it.surface) }
                    applySettings(b, c, true, evOverride)
                    b.set(CR.JPEG_ORIENTATION, orientationHint(c))
                    b.set(CR.JPEG_QUALITY, (if (needsProcessing()) 97 else s.jpegQuality).toByte())
                    sess.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(se: CameraCaptureSession, rq: CR, res: TotalCaptureResult) {
                            result = res
                            tryFinish()
                        }

                        override fun onCaptureFailed(se: CameraCaptureSession, rq: CR, f: CaptureFailure) {
                            if (cont.isActive) cont.resumeWithException(IOException("кадр потерян"))
                        }
                    }, handler)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        }
    }

    private fun needsProcessing() = s.aspect == Aspect.R1_1 || s.watermark

    private suspend fun shoot() {
        val c = caps ?: return
        val wantRaw = s.raw && c.rawOk && rawReader != null && s.mode == CaptureMode.PHOTO
        val shot = captureShot(wantRaw)
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val ori = orientationHint(c)
        try {
            val out = processJpeg(shot.jpeg)
            val uri = savePhoto(out, "ACTIONCAM_$ts.jpg", "image/jpeg", if (out !== shot.jpeg) ori else null)
            if (wantRaw && shot.raw != null && shot.result != null) {
                saveDng(c, shot, "ACTIONCAM_$ts.dng", ori)
            }
            state.update { it.copy(lastUri = uri, shutter = SystemClock.elapsedRealtime()) }
        } finally {
            shot.raw?.close()
        }
    }

    private suspend fun shootHdr() {
        val c = caps ?: return
        if (c.hdrScene || s.manualExposure) { shoot(); return }
        val e = (2f / c.evStep).roundToInt().coerceAtMost(c.evRange.upper)
        val frames = ArrayList<Bitmap>()
        try {
            for (ev in listOf(-e, 0, e)) {
                startRepeating(ev)
                delay(450)
                val shot = captureShot(false, ev)
                frames += decodeSampled(shot.jpeg, 2)
            }
        } finally {
            startRepeating()
        }
        val fused = withContext(kotlinx.coroutines.Dispatchers.Default) { HdrFusion.fuse(frames) }
        frames.forEach { it.recycle() }
        val bos = ByteArrayOutputStream()
        val out = if (s.watermark) drawWatermark(fused) else fused
        out.compress(Bitmap.CompressFormat.JPEG, s.jpegQuality, bos)
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val uri = savePhoto(bos.toByteArray(), "ACTIONCAM_HDR_$ts.jpg", "image/jpeg", orientationHint(c))
        state.update { it.copy(lastUri = uri, shutter = SystemClock.elapsedRealtime()) }
    }

    private fun decodeSampled(bytes: ByteArray, sample: Int): Bitmap {
        val o = BitmapFactory.Options().apply { inSampleSize = sample; inMutable = true }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    }

    private fun drawWatermark(src: Bitmap): Bitmap {
        val bmp = if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true)
        val cv = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = max(bmp.width, bmp.height) / 45f
            setShadowLayer(4f, 1f, 1f, 0xFF000000.toInt())
        }
        val text = "ACTION CAM  " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val w = p.measureText(text)
        cv.drawText(text, bmp.width - w - p.textSize, bmp.height - p.textSize, p)
        return bmp
    }

    private fun processJpeg(bytes: ByteArray): ByteArray {
        if (!needsProcessing()) return bytes
        val o = BitmapFactory.Options().apply { inMutable = true }
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return bytes
        if (s.aspect == Aspect.R1_1) {
            val side = min(bmp.width, bmp.height)
            bmp = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
        }
        if (s.watermark) bmp = drawWatermark(bmp)
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, s.jpegQuality, bos)
        bmp.recycle()
        return bos.toByteArray()
    }

    private fun savePhoto(bytes: ByteArray, name: String, mime: String, exifOrientationDeg: Int?): Uri {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/ActionCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: throw IOException("MediaStore insert")
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
        val loc = if (s.geotag) lastLocation() else null
        if (loc != null || exifOrientationDeg != null) {
            runCatching {
                resolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                    val ex = ExifInterface(pfd.fileDescriptor)
                    exifOrientationDeg?.let { ex.setAttribute(ExifInterface.TAG_ORIENTATION, exifOri(it).toString()) }
                    loc?.let { ex.setGpsInfo(it) }
                    ex.saveAttributes()
                }
            }
        }
        v.clear()
        v.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, v, null, null)
        return uri
    }

    private fun saveDng(c: CameraCaps, shot: Shot, name: String, ori: Int) {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/ActionCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return
        val dng = DngCreator(c.ch, shot.result!!)
        try {
            dng.setOrientation(exifOri(ori))
            resolver.openOutputStream(uri)!!.use { dng.writeImage(it, shot.raw!!) }
        } finally { dng.close() }
        v.clear()
        v.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, v, null, null)
    }

    private fun lastLocation(): Location? = runCatching {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
    }.getOrNull()

    // ------------------------------------------------------------------ video

    private val tsFmt get() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private fun newSeg(suffix: String): Seg {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "ACTIONCAM_${tsFmt.format(Date())}$suffix.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/ActionCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: throw IOException("MediaStore insert")
        val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("openFileDescriptor")
        return Seg(uri, pfd)
    }

    private fun finalizeSeg(seg: Seg, keep: Boolean) {
        runCatching { seg.pfd.close() }
        if (keep) {
            val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            runCatching { resolver.update(seg.uri, v, null, null) }
        } else runCatching { resolver.delete(seg.uri, null, null) }
    }

    private fun segSize(seg: Seg): Long = runCatching {
        resolver.query(seg.uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        } ?: 0L
    }.getOrDefault(0L)

    private fun trimLoop() {
        val limit = s.loopTotalMb.toLong() * 1024 * 1024
        while (finished.size > 1 && finished.sumOf { segSize(it) } > limit) {
            val old = finished.removeAt(0)
            runCatching { resolver.delete(old.uri, null, null) }
        }
    }

    private fun autoBitrate(w: Int, h: Int, fps: Int, codec: Codec): Int {
        val base = when {
            h >= 2000 -> 60
            h >= 1500 -> 45
            h >= 1400 -> 40
            h >= 1000 -> 24
            else -> 12
        }
        val fpsFactor = max(1f, fps / 30f * 0.8f)
        val codecFactor = if (codec == Codec.H265) 0.7f else 1f
        return (base * 1_000_000f * fpsFactor * codecFactor).toInt()
    }

    private fun hsChoice(c: CameraCaps): Triple<Size, Range<Int>, Int> {
        val target = max(s.resW * s.resH, 1280 * 720)
        val opts = c.highSpeed
        val opt = opts.filter { it.size.width * it.size.height <= target }.maxByOrNull { it.size.width * it.size.height }
            ?: opts.minByOrNull { it.size.width * it.size.height }!!
        val r = opt.ranges.filter { it.upper <= s.slowFps }
            .maxWithOrNull(compareBy<Range<Int>>({ it.upper }, { if (it.lower == it.upper) 1 else 0 }))
            ?: opt.ranges.minByOrNull { it.upper }!!
        return Triple(opt.size, r, r.upper)
    }

    private fun freeBytes(): Long = runCatching {
        android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    private suspend fun startVideoLocked() {
        val c = caps ?: throw IOException("камера не готова")
        if (freeBytes() < 300L * 1024 * 1024) throw IOException("недостаточно свободного места")
        val hs = s.mode == CaptureMode.SLOW_MO && c.highSpeedOk
        loopMode = s.mode == CaptureMode.LOOP
        val size: Size
        val fps: Int
        if (hs) {
            val ch = hsChoice(c)
            size = ch.first; hsRange = ch.second; fps = ch.third
        } else {
            size = Size(s.resW, s.resH); fps = s.fps; hsRange = null
        }
        val pv = previewSurface ?: throw IOException("нет поверхности предпросмотра")
        // stop plain preview session, build the recording one
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null

        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
        recorder = rec
        val audio = s.audio && !hs && ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (audio) rec.setAudioSource(s.mic.source)
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        val first = newSeg("")
        current = first
        pendingNext = null
        finished.clear()
        rec.setOutputFile(first.pfd.fileDescriptor)
        val codec = if (s.codec == Codec.H265 && c.h265Ok) Codec.H265 else Codec.H264
        rec.setVideoEncoder(if (codec == Codec.H265) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
        rec.setVideoSize(size.width, size.height)
        rec.setVideoFrameRate(fps)
        if (hs) rec.setCaptureRate(fps.toDouble())
        val bitrate = if (s.bitrateMbps > 0) s.bitrateMbps * 1_000_000 else autoBitrate(size.width, size.height, fps, codec)
        rec.setVideoEncodingBitRate(bitrate)
        if (audio) {
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioEncodingBitRate(128_000)
            rec.setAudioSamplingRate(44_100)
            rec.setAudioChannels(2)
        }
        rec.setOrientationHint(orientationHint(c))
        if (s.geotag) lastLocation()?.let { rec.setLocation(it.latitude.toFloat(), it.longitude.toFloat()) }
        if (s.maxDurationSec > 0 && !loopMode) rec.setMaxDuration(s.maxDurationSec * 1000)
        val segMb = if (loopMode) s.loopSegMb else s.splitMb
        if (segMb > 0) rec.setMaxFileSize(segMb.toLong() * 1024 * 1024)
        rec.setOnInfoListener { _, what, _ -> onRecorderInfo(what) }
        rec.setOnErrorListener { _, what, _ ->
            scope.launch { mutex.withLock { notify("Ошибка рекордера ($what)"); stopVideoLocked() } }
        }
        rec.prepare()
        recSurface = rec.surface
        hsActive = hs
        session = createSession(device!!, listOf(pv, recSurface!!), hs)
        startRepeating()
        rec.start()
        state.update { it.copy(recording = true, recStartMs = SystemClock.elapsedRealtime(), segments = 1) }
    }

    private fun onRecorderInfo(what: Int) {
        val rec = recorder ?: return
        when (what) {
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING -> {
                if (pendingNext == null) runCatching {
                    val n = newSeg("_p${finished.size + 2}")
                    pendingNext = n
                    rec.setNextOutputFile(n.pfd.fileDescriptor)
                }
            }
            MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED -> {
                current?.let { finalizeSeg(it, true); finished.add(it) }
                current = pendingNext
                pendingNext = null
                if (loopMode) trimLoop()
                state.update { it.copy(segments = it.segments + 1) }
            }
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED,
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED -> {
                scope.launch {
                    mutex.withLock {
                        notify("Достигнут лимит записи")
                        stopVideoLocked()
                    }
                }
            }
        }
    }

    private fun cleanupRecorder(ok: Boolean) {
        recorder?.let {
            runCatching { it.reset() }
            runCatching { it.release() }
        }
        recorder = null
        recSurface = null
        hsActive = false
        pendingNext?.let { finalizeSeg(it, false) }
        pendingNext = null
        current?.let { finalizeSeg(it, ok) }
        current = null
        finished.clear()
    }

    private suspend fun stopVideoLocked() {
        val r = recorder ?: return
        var ok = true
        runCatching { session?.stopRepeating() }
        runCatching { session?.abortCaptures() }
        try { r.stop() } catch (e: RuntimeException) { ok = false }
        cleanupRecorder(ok)
        runCatching { session?.close() }
        session = null
        state.update { it.copy(recording = false, segments = 0) }
        if (!ok) notify("Запись слишком короткая и не сохранена") else notify("Видео сохранено")
        sessionKey = ""
        reconfigure()
    }

    // ------------------------------------------------------------------ time-lapse (still frames -> MediaCodec -> MP4)

    private fun startTimelapse() {
        val c = caps ?: throw IOException("камера не готова")
        if (jpegReader == null) throw IOException("JPEG недоступен")
        if (freeBytes() < 300L * 1024 * 1024) throw IOException("недостаточно свободного места")
        val w = s.resW and 1.inv()
        val h = s.resH and 1.inv()
        val seg = newSeg("_TL")
        val enc = TimelapseEncoder(w, h, 30, autoBitrate(w, h, 30, Codec.H264), seg.pfd.fileDescriptor)
        val ori = orientationHint(c)
        val interval = s.tlIntervalSec * 1000L
        state.update { it.copy(recording = true, recStartMs = SystemClock.elapsedRealtime(), tlFrames = 0) }
        tlJob = scope.launch {
            var n = 0
            try {
                while (isActive) {
                    val t0 = SystemClock.elapsedRealtime()
                    val shot = mutex.withLock { captureShot(false) }
                    var bmp = BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size,
                        BitmapFactory.Options().apply { inSampleSize = 2 })
                    if (ori != 0 && bmp != null) {
                        val m = Matrix().apply { postRotate(ori.toFloat()) }
                        bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    }
                    if (bmp != null) {
                        enc.addFrame(bmp)
                        bmp.recycle()
                        n++
                        state.update { it.copy(tlFrames = n) }
                    }
                    if (freeBytes() < 200L * 1024 * 1024) { notify("Мало места: таймлапс остановлен"); break }
                    delay(max(0L, interval - (SystemClock.elapsedRealtime() - t0)))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // normal stop
            } catch (e: Exception) {
                notify("Ошибка таймлапса: ${e.message}")
            } finally {
                withContext(NonCancellable) {
                    runCatching { enc.finish() }
                    finalizeSeg(seg, n > 0)
                    state.update { it.copy(recording = false, tlFrames = 0) }
                    if (n > 0) notify("Таймлапс сохранён ($n кадров)")
                }
            }
        }
    }
}
