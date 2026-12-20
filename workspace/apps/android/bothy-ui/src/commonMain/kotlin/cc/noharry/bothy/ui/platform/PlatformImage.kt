package cc.noharry.bothy.ui.platform

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Decodes encoded image bytes (PNG, JPEG, WebP, etc.) into a Compose [ImageBitmap],
 * returning `null` if [bytes] is empty or cannot be decoded.
 *
 * Callers should invoke this off the main thread for large images.
 */
expect fun decodeImageBitmap(bytes: ByteArray): ImageBitmap?
