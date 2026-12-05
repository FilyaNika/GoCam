package com.actioncam.data

import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.actioncam.camera.Aspect
import com.actioncam.camera.CamSettings
import com.actioncam.camera.CaptureMode
import com.actioncam.camera.Codec
import com.actioncam.camera.FovMode
import com.actioncam.camera.StabMode
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object ProfileStore {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private fun prefs(c: Context) = c.getSharedPreferences("actioncam", Context.MODE_PRIVATE)

    fun loadLast(c: Context): CamSettings = runCatching {
        json.decodeFromString<CamSettings>(prefs(c).getString("last", null)!!)
    }.getOrDefault(CamSettings())

    fun saveLast(c: Context, s: CamSettings) {
        prefs(c).edit().putString("last", json.encodeToString(s)).apply()
    }

    fun list(c: Context): Map<String, CamSettings> = runCatching {
        json.decodeFromString<Map<String, CamSettings>>(prefs(c).getString("profiles", null)!!)
    }.getOrDefault(emptyMap())

    fun save(c: Context, name: String, s: CamSettings) {
        val m = list(c).toMutableMap()
        m[name] = s.copy(uiHidden = false)
        prefs(c).edit().putString("profiles", json.encodeToString<Map<String, CamSettings>>(m)).apply()
    }

    fun delete(c: Context, name: String) {
        val m = list(c).toMutableMap()
        m.remove(name)
        prefs(c).edit().putString("profiles", json.encodeToString<Map<String, CamSettings>>(m)).apply()
    }
}

enum class Preset(val label: String) { ACTION("ACTION"), SPORT("SPORT"), CINEMATIC("CINEMATIC"), TRAVEL("TRAVEL"), NIGHT("NIGHT"), POV("POV") }

object Presets {
    /** Requested values are clamped to what the camera really supports by the ViewModel afterwards. */
    fun apply(b: CamSettings, p: Preset): CamSettings = when (p) {
        Preset.ACTION -> b.copy(mode = CaptureMode.VIDEO, resW = 1920, resH = 1080, fps = 60, codec = Codec.H264,
            stab = StabMode.STRONG, fovMode = FovMode.WIDE, fovDeg = 0f, ev = 0, manualExposure = false, bitrateMbps = 0)
        Preset.SPORT -> b.copy(mode = CaptureMode.VIDEO, resW = 1920, resH = 1080, fps = 60, codec = Codec.H264,
            stab = StabMode.STRONG, fovMode = FovMode.LINEAR, fovDeg = 0f, ev = -1, manualExposure = false, bitrateMbps = 40)
        Preset.CINEMATIC -> b.copy(mode = CaptureMode.VIDEO, resW = 3840, resH = 2160, fps = 24, codec = Codec.H265,
            stab = StabMode.STANDARD, fovMode = FovMode.LINEAR, fovDeg = 0f, ev = 0, manualExposure = false, bitrateMbps = 60, grid = true)
        Preset.TRAVEL -> b.copy(mode = CaptureMode.VIDEO, resW = 1920, resH = 1080, fps = 30, codec = Codec.H265,
            stab = StabMode.STANDARD, fovMode = FovMode.WIDE, fovDeg = 0f, ev = 0, manualExposure = false, geotag = true, grid = true, bitrateMbps = 0)
        Preset.NIGHT -> b.copy(mode = CaptureMode.NIGHT_VIDEO, resW = 1920, resH = 1080, fps = 30, codec = Codec.H264,
            stab = StabMode.STANDARD, fovMode = FovMode.WIDE, fovDeg = 0f, ev = 2, manualExposure = false, bitrateMbps = 0)
        Preset.POV -> b.copy(mode = CaptureMode.VIDEO, resW = 1920, resH = 1080, fps = 60, codec = Codec.H264,
            stab = StabMode.STRONG, fovMode = FovMode.ULTRA_WIDE, fovDeg = 0f, ev = 0, manualExposure = false, audio = true, bitrateMbps = 0,
            aspect = Aspect.R16_9)
    }
}

data class MediaEntry(
    val id: Long,
    val uri: Uri,
    val name: String,
    val video: Boolean,
    val size: Long,
    val dateAdded: Long,
    val w: Int,
    val h: Int,
    val durationMs: Long,
    val mime: String
)

data class MediaDetails(val text: String)

object MediaRepo {
    fun list(ctx: Context): List<MediaEntry> {
        val out = ArrayList<MediaEntry>()
        val base = MediaStore.Files.getContentUri("external")
        val proj = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.MIME_TYPE
        )
        val sel = "(${MediaStore.Files.FileColumns.MEDIA_TYPE}=? OR ${MediaStore.Files.FileColumns.MEDIA_TYPE}=?) AND " +
            "(${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?)"
        val args = arrayOf(
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString(),
            "Movies/ActionCam%", "Pictures/ActionCam%"
        )
        ctx.contentResolver.query(base, proj, sel, args, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val video = c.getInt(2) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val uri = ContentUris.withAppendedId(
                    if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
                )
                val mime = c.getString(8) ?: ""
                if (mime.contains("dng")) continue // DNG companions are not shown as separate thumbnails
                out.add(
                    MediaEntry(id, uri, c.getString(1) ?: "?", video, c.getLong(3), c.getLong(4),
                        c.getInt(5), c.getInt(6), c.getLong(7), mime)
                )
            }
        }
        return out
    }

    fun details(ctx: Context, e: MediaEntry): MediaDetails {
        val sb = StringBuilder()
        sb.appendLine("Имя: ${e.name}")
        sb.appendLine("Размер: ${"%.1f".format(e.size / 1048576.0)} МБ")
        sb.appendLine("Тип: ${e.mime}")
        if (e.video) {
            runCatching {
                val r = MediaMetadataRetriever()
                r.setDataSource(ctx, e.uri)
                val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: e.durationMs
                val br = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
                val frames = if (Build.VERSION.SDK_INT >= 28)
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() else null
                val cap = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                r.release()
                sb.appendLine("Разрешение: ${w}x$h")
                sb.appendLine("Длительность: ${dur / 1000} с")
                if (br != null) sb.appendLine("Битрейт: ${"%.1f".format(br / 1e6)} Мбит/с")
                val fps = cap ?: if (frames != null && dur > 0) frames * 1000f / dur else null
                if (fps != null) sb.appendLine("FPS: ${"%.1f".format(fps)}")
            }
        } else {
            sb.appendLine("Разрешение: ${e.w}x${e.h}")
        }
        return MediaDetails(sb.toString())
    }

    /** returns true if deleted immediately; otherwise [needConfirm] receives a system confirmation request */
    fun delete(ctx: Context, uris: List<Uri>, needConfirm: (IntentSender) -> Unit): Boolean {
        return try {
            uris.forEach { ctx.contentResolver.delete(it, null, null) }
            true
        } catch (se: SecurityException) {
            val sender = if (Build.VERSION.SDK_INT >= 30) {
                MediaStore.createDeleteRequest(ctx.contentResolver, uris).intentSender
            } else (se as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender
            if (sender != null) needConfirm(sender)
            false
        }
    }
}
