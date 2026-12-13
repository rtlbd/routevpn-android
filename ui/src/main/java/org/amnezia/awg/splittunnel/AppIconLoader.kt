/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * App icons for the split-tunnelling list, read from PackageManager off the main thread (at most
 * two at a time) as [sizePx] bitmaps, and kept in a small LRU cache (at most [MAX_CACHE_BYTES], or
 * 1/16 of the heap if that is less) so scrolling back does not read them again. One per screen,
 * kept by `SplitTunnelViewModel` so a rotation keeps the cache. Holds only the PackageManager.
 */
class AppIconLoader(context: Context, private val sizePx: Int) {
    private val packageManager: PackageManager = context.applicationContext.packageManager
    private val io = Dispatchers.IO.limitedParallelism(2)

    private val cache = object : LruCache<String, Bitmap>(cacheKilobytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    /** The icon if it is already loaded (main thread). */
    fun cached(packageName: String): Bitmap? = cache.get(packageName)

    /** Loads the icon (the default app icon if the app has none or is gone); null if that fails too. */
    suspend fun load(packageName: String): Bitmap? {
        cache.get(packageName)?.let { return it }
        val bitmap = withContext(io) {
            try {
                val drawable = try {
                    packageManager.getApplicationIcon(packageName)
                } catch (e: PackageManager.NameNotFoundException) {
                    packageManager.defaultActivityIcon
                }
                drawable.toBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            } catch (e: RuntimeException) {
                null
            }
        } ?: return null
        cache.put(packageName, bitmap)
        return bitmap
    }

    private companion object {
        const val MAX_CACHE_BYTES = 8L * 1024 * 1024

        fun cacheKilobytes(): Int = (minOf(MAX_CACHE_BYTES, Runtime.getRuntime().maxMemory() / 16) / 1024).toInt()
    }
}
