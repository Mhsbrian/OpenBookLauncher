/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook

import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.util.Log
import androidx.annotation.WorkerThread
import com.android.launcher3.LauncherSettings.Favorites
import com.android.launcher3.graphics.GridCustomizationsProxy
import com.android.launcher3.model.ModelDbController
import com.android.launcher3.openbook.iconpack.IconPackPaths

/**
 * What OpenBook Themes asks of the launcher to draw a desk (docs/theme-engine.md §4.8, §8; ANAL-488).
 *
 * - `/pinned_apps`: the taskbar's pinned apps, in order, read-only. Themes draws a desk's taskbar from it.
 * - A preview request (`get_preview`, `get_preview_bitmap`) may carry the icon shape and style it previews, so a saved
 *   card shows a candidate theme's icons. They go to that preview's own preferences, exactly as the live preview's
 *   update messages do, and never reach the real desktop.
 *
 * Callers are the provider's: BIND_WALLPAPER or GRID_CONTROL (LauncherCustomizationProvider).
 */
object ThemesDesk {
    private const val TAG = "ThemesDesk"

    const val PINNED_APPS = "/pinned_apps"
    const val COLUMN_COMPONENT = "component"
    const val COLUMN_RANK = "rank"
    const val COLUMN_PROFILE_ID = "profile_id"

    /** Request keys. `shape_key` is the provider's own key; an empty value is the system shape. */
    const val KEY_SHAPE = GridCustomizationsProxy.KEY_SHAPE_KEY
    const val KEY_ICON_THEMED = "icon_themed"

    /** The pinned apps as the taskbar holds them: hotseat apps and shortcuts, by rank. */
    @JvmStatic
    @WorkerThread
    fun pinnedApps(db: ModelDbController): Cursor {
        val out = MatrixCursor(arrayOf(COLUMN_COMPONENT, COLUMN_RANK, COLUMN_PROFILE_ID))
        try {
            db.query(
                    arrayOf(Favorites.INTENT, Favorites.SCREEN, Favorites.PROFILE_ID),
                    "${Favorites.CONTAINER} = ? AND ${Favorites.ITEM_TYPE} IN (?, ?)",
                    arrayOf(
                        Favorites.CONTAINER_HOTSEAT.toString(),
                        Favorites.ITEM_TYPE_APPLICATION.toString(),
                        Favorites.ITEM_TYPE_DEEP_SHORTCUT.toString(),
                    ),
                    "${Favorites.SCREEN} ASC",
                )
                .use { c ->
                    val intent = c.getColumnIndexOrThrow(Favorites.INTENT)
                    val screen = c.getColumnIndexOrThrow(Favorites.SCREEN)
                    val profile = c.getColumnIndexOrThrow(Favorites.PROFILE_ID)
                    while (c.moveToNext()) {
                        val component = componentOf(c.getString(intent)) ?: continue
                        out.addRow(arrayOf<Any>(component, c.getInt(screen), c.getLong(profile)))
                    }
                }
        } catch (e: Exception) {
            Log.w(TAG, "pinned apps unavailable", e)
        }
        return out
    }

    /** The flattened component of a launcher intent, or null when it has none. */
    @JvmStatic
    fun componentOf(uri: String?): String? =
        try {
            uri?.let { Intent.parseUri(it, 0).component?.flattenToShortString() }
        } catch (e: Exception) {
            null
        }

    /**
     * Applies the shape and icon style a preview request carries to that preview's own preferences, before its first
     * render. A request without them previews the desktop's current look, as before.
     */
    @JvmStatic
    fun applyIconLook(request: Bundle, preview: GridCustomizationsProxy) {
        if (request.containsKey(KEY_SHAPE)) {
            preview.handleUpdate(
                GridCustomizationsProxy.SET_SHAPE,
                ContentValues().apply { put(KEY_SHAPE, request.getString(KEY_SHAPE) ?: "") },
                null,
            )
        }
        if (request.containsKey(KEY_ICON_THEMED)) {
            val minimal = request.getBoolean(KEY_ICON_THEMED)
            preview.handleUpdate(
                GridCustomizationsProxy.ICON_THEMED,
                ContentValues().apply {
                    put(GridCustomizationsProxy.BOOLEAN_VALUE, minimal)
                    // Named, so an icon pack in use on the desktop doesn't show in a theme's preview.
                    put(IconPackPaths.KEY_PICKER_STYLE, if (minimal) "minimal" else "default")
                },
                null,
            )
        }
    }
}
