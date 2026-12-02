package com.example.anatomylens.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.util.Log
import android.view.View
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Utility class for capturing screenshots and sharing them.
 */
object ScreenshotUtils {
    private const val TAG = "ScreenshotUtils"
    private const val FILE_PROVIDER_AUTHORITY = "com.example.anatomylens.fileprovider"

    /**
     * Shares a bitmap image.
     * 
     * @param context The context
     * @param bitmap The bitmap to share
     * @param title The title for the share dialog
     */
    fun shareImage(context: Context, bitmap: Bitmap, title: String = "AnatomyLens Screenshot") {
        try {
            // Save bitmap to cache directory
            val file = saveBitmapToFile(context, bitmap)
            
            // Create share intent
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, getUriForFile(context, file))
                putExtra(Intent.EXTRA_SUBJECT, "AnatomyLens Screenshot")
                putExtra(Intent.EXTRA_TEXT, "Check out this anatomy visualization from AnatomyLens!")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            
            // Start share activity
            context.startActivity(Intent.createChooser(shareIntent, title))
        } catch (e: Exception) {
            Log.e(TAG, "Error sharing image", e)
        }
    }

    /**
     * Shares an ImageBitmap (from Compose).
     */
    fun shareImageBitmap(context: Context, imageBitmap: ImageBitmap, title: String = "AnatomyLens Screenshot") {
        shareImage(context, imageBitmap.asAndroidBitmap(), title)
    }

    /**
     * Saves a bitmap to a file in the app's cache directory.
     */
    private fun saveBitmapToFile(context: Context, bitmap: Bitmap): File {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val fileName = "AnatomyLens_$timeStamp.png"
        
        val storageDir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
        val file = File(storageDir, fileName)
        
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        
        return file
    }

    /**
     * Gets a content URI for a file using FileProvider.
     */
    private fun getUriForFile(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(
            context,
            FILE_PROVIDER_AUTHORITY,
            file
        )
    }

    /**
     * Captures a screenshot of a Compose view.
     * Note: This works best when called from a Composable that has access to the view.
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
}
