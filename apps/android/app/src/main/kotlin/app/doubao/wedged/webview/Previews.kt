package app.doubao.wedged.webview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.HardwareBufferRenderer
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.util.AtomicFile
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import app.doubao.wedged.core.SurfaceOwner
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Duration
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
fun WebViewPreview(bitmap: Bitmap, modifier: Modifier = Modifier) {
    Image(
        bitmap.asImageBitmap(), contentDescription = null, modifier = modifier,
        alignment = AbsoluteAlignment.TopLeft, contentScale = ContentScale.Crop,
    )
}

/** Record the page itself, excluding sibling chrome and window transforms. Never wait on the GPU on Main. */
private fun capture(view: NestedScrollWebView): CompletableDeferred<Bitmap?> {
    val scale = minOf(1f, 1280f / maxOf(view.width, view.height))
    val w = (view.width * scale).roundToInt().coerceAtLeast(1)
    val h = (view.height * scale).roundToInt().coerceAtLeast(1)
    val node = RenderNode("Wedged preview")
    node.setPosition(0, 0, w, h)
    val canvas = node.beginRecording()
    try {
        canvas.scale(scale, scale)
        canvas.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
        view.draw(canvas)
    } finally {
        node.endRecording()
    }
    val result = CompletableDeferred<Bitmap?>()
    val buffer = HardwareBuffer.create(
        w, h, HardwareBuffer.RGBA_8888, 1,
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
    )
    try {
        val renderer = HardwareBufferRenderer(buffer)
        try {
            renderer.setContentRoot(node)
            renderer.obtainRenderRequest().draw(Dispatchers.IO.asExecutor()) { frame ->
                buffer.use {
                    renderer.use {
                        result.complete(runCatching {
                            frame.fence.use { fence ->
                                if (frame.status == HardwareBufferRenderer.RenderResult.SUCCESS &&
                                    fence.await(Duration.ofMillis(200))
                                ) Bitmap.wrapHardwareBuffer(buffer, null) else null
                            }
                        }.getOrNull())
                    }
                }
            }
        } catch (failure: Throwable) {
            renderer.close()
            throw failure
        }
    } catch (failure: Throwable) {
        buffer.close()
        throw failure
    }
    return result
}

/**
 * Hardware-backed bitmaps from [Bitmap.wrapHardwareBuffer] cannot be passed directly to
 * [Bitmap.compress]. Copy to a temporary software bitmap on the worker thread and always recycle
 * only that temporary copy, leaving the cached source bitmap intact.
 */
internal inline fun <T : Any, C : Any> encodeCompressibleBitmap(
    bitmap: T,
    hardwareConfig: C,
    softwareConfig: C,
    configOf: (T) -> C?,
    copy: (T, C, Boolean) -> T?,
    recycle: (T) -> Unit,
    compress: (T) -> Boolean,
): Boolean {
    val needsSoftwareCopy = configOf(bitmap) == hardwareConfig
    val target = if (needsSoftwareCopy) {
        copy(bitmap, softwareConfig, false) ?: return false
    } else {
        bitmap
    }
    return try {
        compress(target)
    } finally {
        if (needsSoftwareCopy && target !== bitmap) {
            recycle(target)
        }
    }
}

internal fun encodePreviewBitmap(bitmap: Bitmap, output: OutputStream): Boolean =
    encodeCompressibleBitmap(
        bitmap = bitmap,
        hardwareConfig = Bitmap.Config.HARDWARE,
        softwareConfig = Bitmap.Config.ARGB_8888,
        configOf = { it.config },
        copy = { src, config, mutable -> src.copy(config, mutable) },
        recycle = { it.recycle() },
        compress = { it.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, output) },
    )

internal class Previews(private val context: Context, private val scope: CoroutineScope) {
    private val bitmaps = mutableStateMapOf<SurfaceOwner, Bitmap?>()
    private val order = LinkedHashSet<SurfaceOwner>()
    private val pending = mutableMapOf<SurfaceOwner, Job>()
    private val disk = Dispatchers.IO.limitedParallelism(1)

    fun pending() = pending.values.toList()

    private fun file(owner: SurfaceOwner): AtomicFile {
        val key = listOf(owner.profile, owner.role.name, owner.id).joinToString { "${it.length}:$it" }
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).toHexString()
        return AtomicFile(File(context.cacheDir, "web-previews/$hash.webp"))
    }

    fun get(owner: SurfaceOwner): Bitmap? {
        if (!bitmaps.containsKey(owner) && owner !in pending) {
            pending[owner] = scope.launch(Dispatchers.Main) {
                val bitmap = withContext(disk) {
                    runCatching {
                        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.HARDWARE }
                        file(owner).openRead().use { BitmapFactory.decodeStream(it, null, opts) }
                    }.getOrNull()
                }
                put(owner, bitmap)
                pending.remove(owner)
            }
        }
        return bitmaps[owner]
    }

    private fun put(owner: SurfaceOwner, bitmap: Bitmap?) {
        order.remove(owner)
        order.add(owner)
        bitmaps[owner] = bitmap
        while (order.size > 6) bitmaps.remove(order.first().also { order.remove(it) })
    }

    fun refresh(owner: SurfaceOwner, view: NestedScrollWebView): Job? {
        if (view.width <= 0 || view.height <= 0 || !view.isAttachedToWindow) return pending[owner]
        val frame = runCatching { capture(view) }.getOrNull() ?: return pending[owner]
        pending.remove(owner)?.cancel()
        return scope.launch(Dispatchers.Main) {
            try {
                val bitmap = withTimeoutOrNull(250) { frame.await() } ?: return@launch
                put(owner, bitmap)
                withContext(disk) {
                    val file = file(owner)
                    val output = file.startWrite()
                    var committed = false
                    try {
                        if (encodePreviewBitmap(bitmap, output)) {
                            file.finishWrite(output)
                            committed = true
                        }
                    } finally {
                        if (!committed) file.failWrite(output)
                    }
                }
            } finally {
                pending.remove(owner, coroutineContext[Job])
            }
        }.also { pending[owner] = it }
    }
}
