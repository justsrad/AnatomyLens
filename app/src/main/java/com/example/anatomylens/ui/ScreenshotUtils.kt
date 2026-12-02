package com.example.anatomylens.ui

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.PixelCopy
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.camera.view.PreviewView
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Multi-layer screenshot capture, Gallery saving (`MediaStore`), and sharing helpers.
 *
 * AnatomyLens stacks multiple rendering surfaces on screen simultaneously:
 * 1. CameraX [PreviewView] (when ARCore is unavailable)
 * 2. [GLSurfaceView] (ARCore camera image and/or OpenGL 3D anatomy)
 * 3. [TextureView] (Filament PBR 3D anatomy)
 * 4. Jetpack Compose canvas/UI ([MeshLabels], 2D anatomy fallback, structure pills)
 *
 * A plain `View.draw(canvas)` call leaves hardware surfaces (`PreviewView`, `GLSurfaceView`, and
 * `TextureView`) blank, so [captureAndSaveScreenshot] captures each visible layer with the proper
 * Android API (`PreviewView.bitmap`, `PixelCopy.request`, `TextureView.bitmap`, and `View.draw`),
 * composites them in window coordinates, and saves the PNG to `Pictures/AnatomyLens`.
 */
object ScreenshotUtils {
    private const val TAG = "ScreenshotUtils"
    private const val FILE_PROVIDER_AUTHORITY = "com.example.anatomylens.fileprovider"
    private const val PIXEL_COPY_TIMEOUT_MS = 600L

    /**
     * Captures the full anatomy + camera composition inside [composeView], saves it to the
     * device Photos gallery (`Pictures/AnatomyLens`), and returns its content [Uri], or `null`
     * if capture or saving failed.
     */
    suspend fun captureAndSaveScreenshot(
        context: Context,
        composeView: View,
        captureGlSurface: Boolean,
    ): Uri? {
        val composited = withContext(Dispatchers.Main) {
            if (composeView.width <= 0 || composeView.height <= 0) {
                return@withContext null
            }

            // Locate hardware camera/3D surfaces across the window root hierarchy.
            val surfaces = SurfaceViews()
            collectSurfaceViews(composeView.rootView, insidePreviewView = false, out = surfaces)

            val result = Bitmap.createBitmap(composeView.width, composeView.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(result)
            // Dark studio backdrop ensures clean output even if no camera surface is active.
            canvas.drawColor(Color.rgb(11, 15, 20))

            val composeLoc = IntArray(2).also { composeView.getLocationInWindow(it) }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            /** Draws [layerBitmap] aligned to [targetView]'s window position inside [composeView]. */
            fun compositeLayer(targetView: View, layerBitmap: Bitmap, alpha: Float = 1f) {
                val loc = IntArray(2).also { targetView.getLocationInWindow(it) }
                val b = computeLayerBounds(
                    composeLocX = composeLoc[0],
                    composeLocY = composeLoc[1],
                    viewLocX = loc[0],
                    viewLocY = loc[1],
                    width = targetView.width,
                    height = targetView.height,
                )
                paint.alpha = (alpha.coerceIn(0f, 1f) * 255f).toInt()
                canvas.drawBitmap(layerBitmap, null, RectF(b[0], b[1], b[2], b[3]), paint)
            }

            // Layer 1: CameraX PreviewView (when ARCore is not driving the background).
            surfaces.previewView?.let { preview ->
                val camBmp = try {
                    preview.bitmap
                } catch (e: Exception) {
                    Log.w(TAG, "Could not read CameraX PreviewView bitmap", e)
                    null
                }
                if (camBmp != null) {
                    compositeLayer(preview, camBmp)
                    camBmp.recycle()
                }
            }

            // Layer 2: ARCore camera + OpenGL 3D GLSurfaceView via PixelCopy.
            val glView = surfaces.glView
            if (captureGlSurface && glView != null && glView.holder.surface.isValid) {
                val glBitmap = Bitmap.createBitmap(glView.width, glView.height, Bitmap.Config.ARGB_8888)
                val copyStatus = withTimeoutOrNull(PIXEL_COPY_TIMEOUT_MS) {
                    pixelCopyAwait(glView, glBitmap)
                }
                if (copyStatus == PixelCopy.SUCCESS) {
                    compositeLayer(glView, glBitmap)
                } else {
                    Log.w(TAG, "PixelCopy on GLSurfaceView finished with status=$copyStatus")
                }
                glBitmap.recycle()
            }

            // Layer 3: Standalone TextureViews (Filament 3D PBR anatomy), honoring view alpha/opacity.
            for (tv in surfaces.textureViews) {
                val tvBitmap = try {
                    tv.bitmap
                } catch (e: Exception) {
                    Log.w(TAG, "Could not read Filament TextureView bitmap", e)
                    null
                }
                if (tvBitmap != null) {
                    compositeLayer(tv, tvBitmap, alpha = tv.alpha)
                    tvBitmap.recycle()
                }
            }

            // Layer 4: Compose overlay (labels, 2D anatomy renderer, highlighted structure pill).
            val uiBitmap = Bitmap.createBitmap(composeView.width, composeView.height, Bitmap.Config.ARGB_8888)
            composeView.draw(Canvas(uiBitmap))
            paint.alpha = 255
            canvas.drawBitmap(uiBitmap, 0f, 0f, paint)
            uiBitmap.recycle()

            result
        } ?: return null

        return withContext(Dispatchers.IO) {
            try {
                saveBitmapToGallery(context.applicationContext, composited)
            } finally {
                composited.recycle()
            }
        }
    }

    /**
     * Saves [bitmap] into the public `Pictures/AnatomyLens` collection via [MediaStore] on Android Q+,
     * falling back to app-private pictures + [FileProvider] if [MediaStore] insertion returns null.
     */
    internal fun saveBitmapToGallery(context: Context, bitmap: Bitmap): Uri? {
        val fileName = buildScreenshotFileName()
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AnatomyLens")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val mediaUri = try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore insert failed, falling back to app storage", e)
            null
        }

        if (mediaUri != null) {
            return try {
                resolver.openOutputStream(mediaUri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                } ?: throw IllegalStateException("MediaStore openOutputStream returned null")

                // Mark pending = 0 so Photos / Gallery indexes the completed file immediately.
                val publish = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(mediaUri, publish, null, null)
                mediaUri
            } catch (e: Exception) {
                Log.e(TAG, "Failed writing screenshot to MediaStore", e)
                runCatching { resolver.delete(mediaUri, null, null) }
                null
            }
        }

        // Fallback: save to app-specific Pictures directory and expose via FileProvider.
        return try {
            val file = saveBitmapToFile(context, bitmap, fileName)
            getUriForFile(context, file)
        } catch (e: Exception) {
            Log.e(TAG, "Fallback screenshot save failed", e)
            null
        }
    }

    /**
     * Opens the Android share sheet for a previously saved screenshot [uri].
     */
    fun shareUri(context: Context, uri: Uri, title: String = "AnatomyLens Screenshot") {
        try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "AnatomyLens Screenshot")
                putExtra(Intent.EXTRA_TEXT, "Check out this anatomy visualization from AnatomyLens!")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(shareIntent, title).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.e(TAG, "Error sharing screenshot URI", e)
        }
    }

    /**
     * Saves and shares a bitmap image.
     */
    fun shareImage(context: Context, bitmap: Bitmap, title: String = "AnatomyLens Screenshot") {
        val uri = saveBitmapToGallery(context, bitmap)
        if (uri != null) {
            shareUri(context, uri, title)
        }
    }

    /**
     * Shares an ImageBitmap (from Compose).
     */
    fun shareImageBitmap(context: Context, imageBitmap: ImageBitmap, title: String = "AnatomyLens Screenshot") {
        shareImage(context, imageBitmap.asAndroidBitmap(), title)
    }

    /**
     * Captures a software-drawn Compose view directly (without hardware SurfaceViews/TextureViews).
     */
    fun captureView(view: View): Bitmap {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)
        return bitmap
    }

    /**
     * Creates a bitmap with a white background for transparent screenshots.
     */
    fun addWhiteBackground(bitmap: Bitmap): Bitmap {
        val result = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return result
    }

    /** Generates a timestamped PNG filename for AnatomyLens screenshots. */
    internal fun buildScreenshotFileName(epochMs: Long = System.currentTimeMillis()): String {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(epochMs))
        return "AnatomyLens_$timeStamp.png"
    }

    /**
     * Computes `[left, top, right, bottom]` bounds of a child surface in [composeView]-local
     * coordinates given both views' window origins.
     */
    internal fun computeLayerBounds(
        composeLocX: Int,
        composeLocY: Int,
        viewLocX: Int,
        viewLocY: Int,
        width: Int,
        height: Int,
    ): FloatArray {
        val left = (viewLocX - composeLocX).toFloat()
        val top = (viewLocY - composeLocY).toFloat()
        return floatArrayOf(left, top, left + width.toFloat(), top + height.toFloat())
    }

    /** Holds hardware surface views discovered in the window hierarchy. */
    private class SurfaceViews(
        var previewView: PreviewView? = null,
        var glView: GLSurfaceView? = null,
        val textureViews: MutableList<TextureView> = ArrayList(),
    )

    /**
     * Recursively collects visible [PreviewView], [GLSurfaceView], and standalone [TextureView]
     * instances while skipping internal [TextureView] children owned by CameraX's [PreviewView].
     */
    private fun collectSurfaceViews(view: View, insidePreviewView: Boolean, out: SurfaceViews) {
        if (!view.isShown || view.width <= 0 || view.height <= 0) return

        val isPreview = view is PreviewView
        when {
            isPreview && out.previewView == null -> out.previewView = view
            view is GLSurfaceView && out.glView == null -> out.glView = view
            view is TextureView && !insidePreviewView && view.isAvailable -> out.textureViews += view
        }

        if (view is ViewGroup) {
            val childInsidePreview = insidePreviewView || isPreview
            for (i in 0 until view.childCount) {
                collectSurfaceViews(view.getChildAt(i), childInsidePreview, out)
            }
        }
    }

    /** Awaits a hardware [PixelCopy.request] readback from a [GLSurfaceView] into [dest]. */
    private suspend fun pixelCopyAwait(surfaceView: GLSurfaceView, dest: Bitmap): Int =
        suspendCancellableCoroutine { cont ->
            try {
                PixelCopy.request(
                    surfaceView,
                    dest,
                    { result -> if (cont.isActive) cont.resume(result) },
                    Handler(Looper.getMainLooper()),
                )
            } catch (e: Exception) {
                Log.w(TAG, "PixelCopy.request failed", e)
                if (cont.isActive) cont.resume(PixelCopy.ERROR_UNKNOWN)
            }
        }

    /** Saves a bitmap to app-external Pictures storage as a FileProvider fallback. */
    private fun saveBitmapToFile(context: Context, bitmap: Bitmap, fileName: String): File {
        val storageDir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.cacheDir
        storageDir.mkdirs()
        val file = File(storageDir, fileName)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return file
    }

    /** Gets a content URI for a file using FileProvider. */
    private fun getUriForFile(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(
            context,
            FILE_PROVIDER_AUTHORITY,
            file,
        )
    }
}
