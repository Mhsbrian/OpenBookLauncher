/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageManager.NameNotFoundException
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.util.Xml
import androidx.annotation.WorkerThread
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The icon packs installed for this user, found by the intent filters packs declare, and each one's
 * [AppFilter], read once per installed version of the pack.
 *
 * Packs are apps the person installed: their files are read with the limits of [AppFilter.Limits]
 * and [IconImageLimits], and a pack that fails to load draws nothing rather than taking the launcher
 * down.
 */
class IconPackStore(private val context: Context) {

    /** An installed pack: its package, its name, and how it was read. */
    class IconPack
    internal constructor(
        val packageName: String,
        val title: CharSequence,
        val lastUpdateTime: Long,
        private val res: Resources,
        val filter: AppFilter,
        private val catalogLoader: () -> List<String>,
    ) {
        private val ids = ConcurrentHashMap<String, Int>()

        /** The drawables the pack offers for one app's icon: its catalogue, else its filter's. */
        val catalog: List<String> by lazy { catalogLoader().ifEmpty { filter.drawableNames() } }

        /** The resource id of drawable [name], 0 when the pack has none. */
        fun drawableId(name: String): Int =
            ids.getOrPut(name) {
                res.getIdentifier(name, "drawable", packageName).takeIf { it != 0 }
                    ?: res.getIdentifier(name, "mipmap", packageName)
            }

        fun hasDrawable(name: String) = drawableId(name) != 0

        /**
         * Drawable [name] at [density], or null when the pack has none, it can't be loaded, or it is
         * a bitmap larger than [IconImageLimits.MAX_PACK_SIDE].
         */
        @WorkerThread
        fun load(name: String, density: Int): Drawable? {
            val id = drawableId(name)
            if (id == 0) return null
            return try {
                if (!boundsOk(id, density)) {
                    Log.w(TAG, "$packageName: $name is larger than the limit; not drawn")
                    null
                } else res.getDrawableForDensity(id, density, null)
            } catch (e: Exception) {
                Log.w(TAG, "$packageName: can't load $name: $e")
                null
            } catch (e: OutOfMemoryError) {
                // A density this check didn't see held a huge bitmap.
                Log.w(TAG, "$packageName: $name is too large to decode")
                null
            }
        }

        /** Checks a bitmap drawable's size from its header, before it is decoded. */
        private fun boundsOk(id: Int, density: Int): Boolean {
            val value = TypedValue()
            res.getValueForDensity(id, density, value, true)
            val file = value.string?.toString()?.lowercase() ?: return true
            if (BITMAP_FILES.none { file.endsWith(it) }) return true // XML: vector, adaptive, layer
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val stream =
                try {
                    res.assets.openNonAssetFd(value.assetCookie, value.string.toString())
                        .createInputStream()
                } catch (e: Exception) {
                    // Stored compressed: read the default density's header instead.
                    res.openRawResource(id)
                }
            stream.use { BitmapFactory.decodeStream(it, null, opts) }
            return IconImageLimits.packBitmapOk(opts.outWidth, opts.outHeight)
        }

        /**
         * The drawable this pack names for [component], with the day's icon for a calendar, or null.
         * [singleActivity] allows a match on the package alone ([AppFilter.drawableFor]).
         */
        fun drawableNameFor(component: ComponentName, singleActivity: Boolean, day: Int): String? {
            val pkg = component.packageName
            val cls = component.className
            filter.calendarPrefixFor(pkg, cls, singleActivity)?.let { prefix ->
                val name = prefix + day
                if (hasDrawable(name)) return name
            }
            return filter.drawableFor(pkg, cls, singleActivity)?.takeIf { hasDrawable(it) }
        }
    }

    private val packs = ConcurrentHashMap<String, IconPack>()
    private val lock = Any()

    /** The packages of the installed icon packs, by the intent filters below. */
    @WorkerThread
    fun installedPackages(): Set<String> {
        val pm = context.packageManager
        return PACK_ACTIONS.flatMapTo(LinkedHashSet()) { action ->
            pm.queryIntentActivities(Intent(action), PackageManager.ResolveInfoFlags.of(0)).map {
                it.activityInfo.packageName
            }
        } - context.packageName
    }

    fun isInstalled(pkg: String): Boolean =
        try {
            context.packageManager.getApplicationInfo(pkg, 0).enabled
        } catch (e: NameNotFoundException) {
            false
        }

    /**
     * Pack [pkg], read now if it wasn't since its last update. Null when it isn't installed or has no
     * `appfilter.xml`.
     */
    @WorkerThread
    fun get(pkg: String): IconPack? {
        val info =
            try {
                context.packageManager.getPackageInfo(pkg, 0)
            } catch (e: NameNotFoundException) {
                packs.remove(pkg)
                return null
            }
        packs[pkg]?.let { if (it.lastUpdateTime == info.lastUpdateTime) return it }
        synchronized(lock) {
            packs[pkg]?.let { if (it.lastUpdateTime == info.lastUpdateTime) return it }
            val loaded = load(pkg, info.lastUpdateTime) ?: return null
            packs[pkg] = loaded
            return loaded
        }
    }

    /** Forgets what was read of [pkg], after it was updated or removed. */
    fun invalidate(pkg: String) {
        packs.remove(pkg)
        if (!isInstalled(pkg)) indexDir.listFiles { f -> f.name.startsWith("$pkg-") }?.forEach { it.delete() }
    }

    private fun load(pkg: String, lastUpdateTime: Long): IconPack? {
        val start = SystemClock.elapsedRealtime()
        val pm = context.packageManager
        val res =
            try {
                pm.getResourcesForApplication(pkg)
            } catch (e: Exception) {
                Log.w(TAG, "$pkg: no resources: $e")
                return null
            }
        val filter =
            readIndex(pkg, lastUpdateTime)
                ?: readXml(res, pkg, "appfilter") { AppFilter.parse(it, AppFilter.Limits.DEFAULT) }
                    ?.also { writeIndex(pkg, lastUpdateTime, it) }
        if (filter == null) {
            Log.i(TAG, "$pkg declares an icon pack but has no appfilter.xml")
            return null
        }
        if (filter.truncated()) Log.w(TAG, "$pkg: appfilter.xml read in part: ${filter.problem()}")
        val title =
            try {
                pm.getApplicationInfo(pkg, 0).loadLabel(pm)
            } catch (e: NameNotFoundException) {
                pkg
            }
        Log.i(
            TAG,
            "$pkg: ${filter.size()} entries, ${filter.calendarCount()} calendars, " +
                "${filter.backs().size} backs, read in ${SystemClock.elapsedRealtime() - start} ms",
        )
        return IconPack(pkg, title, lastUpdateTime, res, filter) {
            readXml(res, pkg, "drawable") { AppFilter.parseCatalog(it, MAX_CATALOG) } ?: emptyList()
        }
    }

    // ---- The index on disk: a pack is parsed once per installed version ---------------------------

    private val indexDir = File(context.cacheDir, INDEX_DIR)

    private fun indexFile(pkg: String, lastUpdateTime: Long) = File(indexDir, "$pkg-$lastUpdateTime.idx")

    private fun readIndex(pkg: String, lastUpdateTime: Long): AppFilter? {
        val file = indexFile(pkg, lastUpdateTime)
        if (!file.isFile) return null
        return try {
            DataInputStream(BufferedInputStream(file.inputStream(), 1 shl 16)).use {
                AppFilter.readFrom(it, AppFilter.Limits.DEFAULT)
            }
        } catch (e: Exception) {
            Log.w(TAG, "$pkg: index unreadable, parsing the pack again: $e")
            file.delete()
            null
        }
    }

    private fun writeIndex(pkg: String, lastUpdateTime: Long, filter: AppFilter) {
        try {
            indexDir.mkdirs()
            // Earlier versions of this pack.
            indexDir.listFiles { f -> f.name.startsWith("$pkg-") }?.forEach { it.delete() }
            val file = indexFile(pkg, lastUpdateTime)
            val tmp = File(indexDir, file.name + ".tmp")
            DataOutputStream(BufferedOutputStream(tmp.outputStream(), 1 shl 16)).use { filter.writeTo(it) }
            if (!tmp.renameTo(file)) tmp.delete()
        } catch (e: Exception) {
            Log.w(TAG, "$pkg: index not written: $e")
        }
    }

    /** Reads `res/xml/[name].xml`, or else `assets/[name].xml`; null when the pack has neither. */
    private fun <T> readXml(
        res: Resources,
        pkg: String,
        name: String,
        read: (org.xmlpull.v1.XmlPullParser) -> T,
    ): T? {
        val id = res.getIdentifier(name, "xml", pkg)
        if (id != 0) {
            return try {
                res.getXml(id).use(read)
            } catch (e: Exception) {
                Log.w(TAG, "$pkg: res/xml/$name.xml: $e")
                null
            }
        }
        val stream =
            try {
                res.assets.open("$name.xml")
            } catch (e: Exception) {
                return null
            }
        return try {
            AppFilter.limit(stream, AppFilter.Limits.DEFAULT.maxBytes).use {
                val parser = Xml.newPullParser()
                parser.setInput(it, null)
                read(parser)
            }
        } catch (e: Exception) {
            Log.w(TAG, "$pkg: assets/$name.xml: $e")
            null
        }
    }

    companion object {
        private const val TAG = "IconPackStore"
        private const val MAX_CATALOG = 50_000
        private const val INDEX_DIR = "openbook_icon_packs"
        private val BITMAP_FILES = listOf(".png", ".webp", ".jpg", ".jpeg")

        /**
         * The actions icon packs declare so that launchers find them. These are the names packs
         * use in their manifests; none is shown to the person.
         */
        val PACK_ACTIONS =
            listOf(
                "org.adw.launcher.THEMES",
                "org.adw.launcher.icons.ACTION_PICK_ICON",
                "com.gau.go.launcherex.theme",
                "com.novalauncher.THEME",
                "com.teslacoilsw.launcher.THEME",
                "com.anddoes.launcher.THEME",
            )
    }
}
