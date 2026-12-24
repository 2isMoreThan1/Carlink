package com.carlink.clustericons

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.LinkedHashMap

/** Stores artwork published by Templates Host and exposes read-only PNGs to the cluster. */
open class ClusterIconProvider : ContentProvider() {
    private lateinit var authority: String
    private val icons = lruMap<Icon>(MAX_ICONS)
    private val contentKeysByHostId = lruMap<String>(MAX_HOST_IDS)

    private class Icon(val png: ByteArray, val width: Int, val height: Int)

    override fun attachInfo(context: Context, info: ProviderInfo) {
        authority = info.authority
        super.attachInfo(context, info)
    }

    override fun onCreate(): Boolean {
        log(Log.INFO, "Cluster icon provider registered (authority=$authority)")
        return true
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        // Android verifies callingPackage against the caller's UID. The cluster
        // reader needs read access, but only Templates Host may publish artwork.
        if (Binder.getCallingUid() != Process.myUid() && callingPackage != TEMPLATES_HOST) {
            throw SecurityException("Only Templates Host may publish cluster icons")
        }

        val iconId = values?.getAsString("iconId")
        val png = values?.getAsByteArray("data")
        if (iconId.isNullOrEmpty() || iconId.length > MAX_ICON_ID_LENGTH || png == null || png.size > MAX_PNG_BYTES) {
            log(Log.WARN, "Ignoring invalid icon ID or payload size")
            return iconUri("unknown")
        }

        // Templates Host can assign a new ID on each trip update. Use the PNG's
        // identity for the URI so the HUD can keep displaying identical artwork.
        val key = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(png),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        synchronized(icons) {
            if (icons[key] != null) {
                contentKeysByHostId[iconId] = key
                return iconUri(key)
            }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
        if (bounds.outMimeType != PNG_MIME_TYPE ||
            bounds.outWidth !in 1..MAX_SOURCE_DIMENSION ||
            bounds.outHeight !in 1..MAX_SOURCE_DIMENSION
        ) {
            log(Log.WARN, "Ignoring invalid cluster PNG")
            // A null insert result can disable icon delivery for the Host session.
            return iconUri("unknown")
        }

        synchronized(icons) {
            icons[key] = Icon(png, bounds.outWidth, bounds.outHeight)
            contentKeysByHostId[iconId] = key
        }
        return iconUri(key)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = MatrixCursor(arrayOf("contentUri", "aspectRatio"))
        if (selection != null) {
            synchronized(icons) {
                val key = contentKeysByHostId[selection]
                val icon = key?.let { icons[it] }
                if (icon != null) {
                    cursor.addRow(arrayOf<Any>(iconUri(key).toString(), icon.width.toDouble() / icon.height))
                }
            }
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val path = uri.pathSegments
        if (mode != "r" || path.size != 2 || path[0] != "img") {
            throw FileNotFoundException(uri.toString())
        }
        val icon = synchronized(icons) { icons[path[1]] } ?: throw FileNotFoundException(uri.toString())
        val width = uri.getQueryParameter("w")?.toIntOrNull()
        val height = uri.getQueryParameter("h")?.toIntOrNull()
        val png =
            if (width != null && height != null &&
                width in 1..MAX_TARGET_DIMENSION && height in 1..MAX_TARGET_DIMENSION &&
                (width != icon.width || height != icon.height)
            ) {
                fitIcon(icon, width, height)
            } else {
                icon.png
            }

        return openPipeHelper(uri, PNG_MIME_TYPE, null, png) { output, _, _, _, bytes ->
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(output).use { it.write(bytes) }
            } catch (e: IOException) {
                log(Log.WARN, "Cluster icon pipe closed: ${e.message}")
            }
        }
    }

    private fun fitIcon(icon: Icon, width: Int, height: Int): ByteArray {
        val source = BitmapFactory.decodeByteArray(icon.png, 0, icon.png.size) ?: return icon.png
        try {
            val scale = minOf(width.toFloat() / source.width, height.toFloat() / source.height)
            val fittedWidth = source.width * scale
            val fittedHeight = source.height * scale
            val left = (width - fittedWidth) / 2
            val top = (height - fittedHeight) / 2
            val destination = RectF(left, top, left + fittedWidth, top + fittedHeight)
            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                Canvas(output).drawBitmap(source, null, destination, Paint(Paint.FILTER_BITMAP_FLAG))
                val out = ByteArrayOutputStream()
                return if (output.compress(Bitmap.CompressFormat.PNG, 100, out)) out.toByteArray() else icon.png
            } finally {
                output.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    private fun iconUri(key: String): Uri =
        Uri.Builder()
            .scheme("content")
            .authority(authority)
            .appendPath("img")
            .appendPath(key)
            .build()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun getType(uri: Uri): String = PNG_MIME_TYPE

    protected open fun log(priority: Int, message: String) {
        Log.println(priority, "ICON_SHIM", message)
    }

    private companion object {
        const val TEMPLATES_HOST = "com.google.android.apps.automotive.templates.host"
        const val PNG_MIME_TYPE = "image/png"
        const val MAX_ICONS = 20
        const val MAX_HOST_IDS = 256
        const val MAX_ICON_ID_LENGTH = 128
        const val MAX_PNG_BYTES = 512 * 1024
        const val MAX_SOURCE_DIMENSION = 2048
        const val MAX_TARGET_DIMENSION = 1024

        fun <V> lruMap(maxEntries: Int): MutableMap<String, V> =
            object : LinkedHashMap<String, V>(maxEntries, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean = size > maxEntries
            }
    }
}
