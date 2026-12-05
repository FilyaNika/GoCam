package com.actioncam.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.actioncam.data.MediaEntry
import com.actioncam.data.MediaRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Sort(val label: String) { DATE("DATE"), SIZE("SIZE"), NAME("NAME") }
private enum class Filter(val label: String) { ALL("ALL"), PHOTO("PHOTO"), VIDEO("VIDEO") }

@Composable
fun GalleryScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<MediaEntry>>(emptyList()) }
    var sort by remember { mutableStateOf(Sort.DATE) }
    var filter by remember { mutableStateOf(Filter.ALL) }
    var open by remember { mutableStateOf<MediaEntry?>(null) }

    val reload: () -> Unit = { scope.launch { items = withContext(Dispatchers.IO) { MediaRepo.list(ctx) } } }
    LaunchedEffect(Unit) { reload() }
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        open = null
        reload()
    }

    val shown = remember(items, sort, filter) {
        items.filter {
            when (filter) { Filter.ALL -> true; Filter.PHOTO -> !it.video; Filter.VIDEO -> it.video }
        }.let {
            when (sort) {
                Sort.DATE -> it.sortedByDescending { e -> e.dateAdded }
                Sort.SIZE -> it.sortedByDescending { e -> e.size }
                Sort.NAME -> it.sortedBy { e -> e.name }
            }
        }
    }

    BackHandler { if (open != null) open = null else onBack() }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val cur = open
        if (cur == null) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.padding(8.dp)) {
                    androidx.compose.foundation.layout.Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        IconBtn(Icons.Default.ArrowBack, "Back", onClick = onBack)
                        Sort.values().forEach { Chip(it.label, sort == it) { sort = it } }
                        Filter.values().forEach { Chip(it.label, filter == it) { filter = it } }
                        Text("${shown.size}", color = DimText, fontSize = 11.sp)
                    }
                }
                if (shown.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Нет снятых материалов", color = DimText)
                } else LazyVerticalGrid(
                    GridCells.Adaptive(120.dp), Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(shown, key = { it.id }) { e -> Thumb(e) { open = e } }
                }
            }
        } else {
            Viewer(cur, onClose = { open = null }, onDelete = {
                if (MediaRepo.delete(ctx, listOf(cur.uri)) { sender ->
                        deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                    }) { open = null; reload() }
            })
        }
    }
}

@Composable
private fun Thumb(e: MediaEntry, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val bmp by produceState<Bitmap?>(null, e.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching { ctx.contentResolver.loadThumbnail(e.uri, Size(256, 256), null) }.getOrNull()
        }
    }
    Box(Modifier.aspectRatio(1f).background(Graphite).clickable(onClick = onClick)) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (e.video) Text(
            "▶ ${e.durationMs / 1000}s", Modifier.align(Alignment.BottomStart).padding(4.dp)
                .background(Color(0x99000000)).padding(horizontal = 4.dp),
            color = Color.White, fontSize = 10.sp
        )
    }
}

@Composable
private fun Viewer(e: MediaEntry, onClose: () -> Unit, onDelete: () -> Unit) {
    val ctx = LocalContext.current
    var showInfo by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        if (e.video) VideoPlayer(e.uri) else PhotoView(e.uri)
        Row(Modifier.align(Alignment.TopStart).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconBtn(Icons.Default.ArrowBack, "Back", onClick = onClose)
        }
        Row(Modifier.align(Alignment.TopEnd).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconBtn(Icons.Default.Share, "Share", onClick = { share(ctx, e) })
            IconBtn(Icons.Default.Info, "Info", onClick = { showInfo = true })
            IconBtn(Icons.Default.Delete, "Delete", tint = Color(0xFFFF3B30), onClick = { confirmDelete = true })
        }
    }
    if (showInfo) {
        val d = remember(e) { MediaRepo.details(ctx, e).text }
        AlertDialog(onDismissRequest = { showInfo = false }, confirmButton = {
            TextButton(onClick = { showInfo = false }) { Text("OK") }
        }, title = { Text("Информация") }, text = { Text(d) })
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("Удалить") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена") } },
        title = { Text("Удалить файл?") }, text = { Text(e.name) }
    )
}

private fun share(ctx: Context, e: MediaEntry) {
    val i = Intent(Intent.ACTION_SEND).apply {
        type = e.mime
        putExtra(Intent.EXTRA_STREAM, e.uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(i, "Поделиться").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

@Composable
private fun PhotoView(uri: Uri) {
    val ctx = LocalContext.current
    val bmp by produceState<Bitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                ctx.contentResolver.openInputStream(uri)!!.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 })
                }
            }.getOrNull()
        }
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var ox by remember { mutableFloatStateOf(0f) }
    var oy by remember { mutableFloatStateOf(0f) }
    Box(
        Modifier.fillMaxSize().pointerInput(Unit) {
            detectTransformGestures { _, pan, zoom, _ ->
                scale = (scale * zoom).coerceIn(1f, 6f)
                ox += pan.x; oy += pan.y
                if (scale == 1f) { ox = 0f; oy = 0f }
            }
        },
        contentAlignment = Alignment.Center
    ) {
        bmp?.let {
            Image(
                it.asImageBitmap(), null,
                Modifier.fillMaxSize().graphicsLayer(scaleX = scale, scaleY = scale, translationX = ox, translationY = oy),
                contentScale = ContentScale.Fit
            )
        }
    }
}

@Composable
private fun VideoPlayer(uri: Uri) {
    val ctx = LocalContext.current
    val player = remember {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(MediaItem.fromUri(uri)); prepare(); playWhenReady = true
        }
    }
    DisposableEffect(Unit) { onDispose { player.release() } }
    var speed by remember { mutableFloatStateOf(1f) }
    Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = true } }, modifier = Modifier.fillMaxSize())
        Row(
            Modifier.align(Alignment.BottomStart).padding(start = 10.dp, bottom = 56.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(0.25f, 0.5f, 1f, 2f).forEach {
                Chip("${it}x", speed == it) { speed = it; player.setPlaybackSpeed(it) }
            }
        }
    }
}
