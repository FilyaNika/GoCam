package com.actioncam.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import java.io.FileDescriptor
import kotlin.math.exp
import kotlin.math.max

/** Exposure fusion (weighted average by well-exposedness) used when the device has no native HDR scene mode. */
object HdrFusion {
    fun fuse(frames: List<Bitmap>): Bitmap {
        val w = frames[0].width
        val h = frames[0].height
        val n = frames.size
        val px = Array(n) { k -> IntArray(w * h).also { frames[k].getPixels(it, 0, w, 0, 0, w, h) } }
        val out = IntArray(w * h)
        for (i in 0 until w * h) {
            var sr = 0f; var sg = 0f; var sb = 0f; var sw = 0f
            for (k in 0 until n) {
                val p = px[k][i]
                val r = ((p shr 16) and 255) / 255f
                val g = ((p shr 8) and 255) / 255f
                val b = (p and 255) / 255f
                val l = 0.299f * r + 0.587f * g + 0.114f * b
                val d = l - 0.5f
                val wt = exp(-d * d / 0.08f) + 1e-4f
                sr += wt * r; sg += wt * g; sb += wt * b; sw += wt
            }
            val r = (sr / sw * 255f).toInt().coerceIn(0, 255)
            val g = (sg / sw * 255f).toInt().coerceIn(0, 255)
            val b = (sb / sw * 255f).toInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }
}

/**
 * Encodes a sequence of bitmaps into an H.264 MP4 (time-lapse). Frames are drawn on the encoder's input
 * surface; presentation time is rewritten to a constant output fps so playback is accelerated.
 */
class TimelapseEncoder(
    private val w: Int,
    private val h: Int,
    private val fps: Int,
    bitrate: Int,
    fd: FileDescriptor
) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType("video/avc")
    private val input: Surface
    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var muxerStarted = false
    private var frames = 0L
    private val dst = Rect(0, 0, w, h)

    init {
        val fmt = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        input = codec.createInputSurface()
        codec.start()
    }

    /** center-crop [bmp] into the output frame */
    fun addFrame(bmp: Bitmap) {
        val c: Canvas = input.lockCanvas(null)
        try {
            val scale = max(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
            val m = Matrix()
            m.postScale(scale, scale)
            m.postTranslate((w - bmp.width * scale) / 2f, (h - bmp.height * scale) / 2f)
            c.drawColor(0xFF000000.toInt())
            c.drawBitmap(bmp, m, null)
        } finally {
            input.unlockCanvasAndPost(c)
        }
        drain(false)
    }

    fun finish() {
        try {
            codec.signalEndOfInputStream()
            drain(true)
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
            runCatching { input.release() }
        }
    }

    private fun drain(end: Boolean) {
        var tries = 0
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, if (end) 20_000 else 0)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end || ++tries > 150) return
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && info.size > 0 && muxerStarted &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    ) {
                        info.presentationTimeUs = frames * 1_000_000L / fps
                        frames++
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(track, buf, info)
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(idx, false)
                    if (eos) return
                }
            }
        }
    }
}
