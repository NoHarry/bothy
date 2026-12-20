package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.loadPictureBytes
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.platform.decodeImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class SavedPictureLoadState(
    val loading: Boolean,
    val bitmap: ImageBitmap?,
)

@Composable
private fun rememberSavedPictureState(
    store: BothyStore,
    reference: String,
): SavedPictureLoadState {
    val state by store.state.collectAsState()
    val dataEpoch = store.dataEpoch
    val generation = state.connectionGeneration
    val connected = state.connected
    var loading by remember(reference, dataEpoch, generation, connected) { mutableStateOf(connected) }
    var bitmap by remember(reference, dataEpoch, generation, connected) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(store, reference, dataEpoch, generation, connected) {
        if (!connected) {
            bitmap = null
            loading = false
            return@LaunchedEffect
        }
        loading = true
        val bytes = store.loadPictureBytes(reference)
        bitmap = if (bytes != null && bytes.isNotEmpty()) {
            withContext(Dispatchers.Default) { decodeImageBitmap(bytes) }
        } else {
            null
        }
        loading = false
    }
    return SavedPictureLoadState(loading = loading, bitmap = bitmap)
}

/**
 * Displays a saved server picture loaded on demand via `pictures/read` (Base64),
 * decoded off the main thread via [decodeImageBitmap], with a zoomable full-screen lightbox.
 */
@Composable
fun SavedPictureCard(
    store: BothyStore,
    reference: String,
    modifier: Modifier = Modifier,
    caption: String? = null,
    height: Dp = 180.dp,
) {
    val loaded = rememberSavedPictureState(store = store, reference = reference)
    var showLightbox by remember { mutableStateOf(false) }

    when {
        loaded.loading -> PictureLoadingCard(height = height, modifier = modifier)
        loaded.bitmap == null -> PictureUnavailableCard(modifier = modifier)
        else -> PictureLoadedCard(
            bitmap = loaded.bitmap,
            caption = caption,
            height = height,
            onClick = { showLightbox = true },
            modifier = modifier,
        )
    }

    val loadedBitmap = loaded.bitmap
    if (showLightbox && loadedBitmap != null) {
        PictureLightboxDialog(
            bitmap = loadedBitmap,
            caption = caption,
            onDismiss = { showLightbox = false },
        )
    }
}

@Composable
private fun PictureLoadingCard(
    height: Dp,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(height),
        shape = RoundedCornerShape(14.dp),
        color = colors.panel,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = colors.accent,
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = strings.pictureLoading,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.muted,
                )
            }
        }
    }
}

@Composable
private fun PictureUnavailableCard(modifier: Modifier = Modifier) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.panel,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Outlined.BrokenImage,
                contentDescription = null,
                tint = colors.muted,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = strings.pictureUnavailable,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.muted,
            )
        }
    }
}

@Composable
private fun PictureLoadedCard(
    bitmap: ImageBitmap,
    caption: String?,
    height: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = colors.elevated,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Image(
                bitmap = bitmap,
                contentDescription = caption,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(height),
            )
            if (!caption.isNullOrEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.elevated)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = caption,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PictureLightboxDialog(
    bitmap: ImageBitmap,
    caption: String?,
    onDismiss: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = colors.bg,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = colors.bg,
                        titleContentColor = colors.text,
                    ),
                    title = { Text(text = caption ?: strings.previewTab, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, contentDescription = strings.close)
                        }
                    },
                )
            },
        ) { innerPadding ->
            ZoomableLightboxImage(
                bitmap = bitmap,
                caption = caption,
                modifier = Modifier.fillMaxSize().padding(innerPadding),
            )
        }
    }
}

@Composable
private fun ZoomableLightboxImage(
    bitmap: ImageBitmap,
    caption: String?,
    modifier: Modifier = Modifier,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    Box(
        modifier = modifier
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val nextScale = (scale * zoom).coerceIn(0.8f, 4f)
                    scale = nextScale
                    offset = if (nextScale <= 1f) Offset.Zero else offset + pan
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.2f
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap = bitmap,
            contentDescription = caption,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y,
                ),
        )
    }
}
