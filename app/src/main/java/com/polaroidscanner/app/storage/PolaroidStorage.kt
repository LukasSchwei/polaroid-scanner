package com.polaroidscanner.app.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedPolaroidResult(
    val uri: Uri?,
    val displayPath: String
)

object PolaroidStorage {

    private const val PREFS_NAME = "polaroid_scanner_prefs"
    private const val KEY_SAVE_DIR = "save_relative_dir"

    val KNOWN_POLAROID_DIRS = listOf(
        "Pictures/PolaroidOriginals",
        "Pictures/Polaroid",
        "DCIM/Polaroid",
        "Pictures/Polaroid Originals"
    )

    fun getSelectedDirectory(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_SAVE_DIR, null)
        if (saved != null && saved in KNOWN_POLAROID_DIRS) {
            return saved
        }
        val detected = detectExistingPolaroidDirectory()
        prefs.edit().putString(KEY_SAVE_DIR, detected).apply()
        return detected
    }

    fun setSelectedDirectory(context: Context, relativeDir: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVE_DIR, relativeDir)
            .apply()
    }

    @Suppress("DEPRECATION")
    fun detectExistingPolaroidDirectory(): String {
        val root = Environment.getExternalStorageDirectory()
        for (rel in KNOWN_POLAROID_DIRS) {
            val dir = File(root, rel)
            if (dir.exists() && dir.isDirectory) {
                return rel
            }
        }
        return KNOWN_POLAROID_DIRS.first()
    }

    fun savePolaroidJpeg(
        context: Context,
        bitmap: Bitmap,
        relativeDir: String = getSelectedDirectory(context)
    ): SavedPolaroidResult {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "Polaroid_$timestamp.jpg"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, relativeDir)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }

            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore-Eintrag konnte nicht erstellt werden.")

            try {
                resolver.openOutputStream(uri)?.use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)) {
                        throw IllegalStateException("JPEG-Komprimierung fehlgeschlagen.")
                    }
                } ?: throw IllegalStateException("Ausgabestream konnte nicht geöffnet werden.")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                return SavedPolaroidResult(uri, "$relativeDir/$fileName")
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStorageDirectory(), relativeDir)
            if (!dir.exists() && !dir.mkdirs()) {
                throw IllegalStateException("Ordner $relativeDir konnte nicht erstellt werden.")
            }
            val outFile = File(dir, fileName)
            FileOutputStream(outFile).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)) {
                    throw IllegalStateException("JPEG-Komprimierung fehlgeschlagen.")
                }
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(outFile.absolutePath),
                arrayOf("image/jpeg"),
                null
            )
            return SavedPolaroidResult(Uri.fromFile(outFile), "$relativeDir/$fileName")
        }
    }
}
