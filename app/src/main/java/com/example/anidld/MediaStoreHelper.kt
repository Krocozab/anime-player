package com.example.anidld

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Locale

class VideoTarget(
    val uri: Uri?,
    val stream: OutputStream,
    private val context: Context,
    private val legacyFile: File? = null
) {
    fun finish(success: Boolean) {
        try {
            stream.close()
        } catch (_: IOException) {
        }
        if (!success) legacyFile?.delete()
        if (uri != null) {
            val values = ContentValues()
            if (success) {
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            } else {
                context.contentResolver.delete(uri, null, null)
            }
        }
    }
}

/** Saves videos into a public "Movies" folder with <Anime>/Сезон N/Серия NN.mp4 structure. */
object MediaStoreHelper {
    fun folderName(anime: String): String = EpisodeParser.sanitizeFolder(anime)

    fun relativePath(anime: String, season: Int): String =
        "${Environment.DIRECTORY_MOVIES}/${folderName(anime)}/Сезон $season/"

    fun fileName(season: Int, number: Int): String =
        "Сезон %d Серия %02d.mp4".format(Locale.ROOT, season, number)

    private fun legacyDir(anime: String, season: Int): File =
        File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "${folderName(anime)}/Сезон $season"
        )

    fun exists(context: Context, anime: String, season: Int, number: Int): Boolean {
        val name = fileName(season, number)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val selection =
                "${MediaStore.Video.Media.RELATIVE_PATH}=? AND " +
                    "${MediaStore.Video.Media.DISPLAY_NAME}=? AND " +
                    "${MediaStore.Video.Media.IS_PENDING}=0 AND " +
                    "${MediaStore.Video.Media.SIZE}>0"
            val args = arrayOf(relativePath(anime, season), name)
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media._ID),
                selection,
                args,
                null
            )?.use { return it.count > 0 }
            return false
        }
        val file = File(legacyDir(anime, season), name)
        return file.isFile && file.length() > 0
    }

    fun open(context: Context, anime: String, season: Int, number: Int): VideoTarget {
        val name = fileName(season, number)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, relativePath(anime, season))
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Не удалось создать файл в папке Фильмы")
            val stream = try {
                context.contentResolver.openOutputStream(uri)
                    ?: throw IOException("Не удалось открыть файл для записи")
            } catch (e: Exception) {
                context.contentResolver.delete(uri, null, null)
                throw e
            }
            return VideoTarget(uri, stream, context)
        } else {
            val dir = legacyDir(anime, season)
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Не удалось создать папку $dir")
            val file = File(dir, name)
            return VideoTarget(null, FileOutputStream(file), context, file)
        }
    }
}
