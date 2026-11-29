/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook

import android.content.Context
import android.graphics.drawable.Drawable
import com.android.launcher3.BubbleTextView
import com.android.launcher3.Flags
import com.android.launcher3.graphics.ThemeManager
import com.android.launcher3.icons.BitmapInfo
import com.android.launcher3.icons.IconShape
import com.android.launcher3.icons.IconThemeController
import java.util.Collections
import java.util.WeakHashMap

/**
 * One icon look on every launcher surface: the style (Default or Minimal) and the shape a person picks in Wallpaper &
 * style › Home screen › Icons.
 *
 * AOSP 17 applies both only where an icon view asks for a themed icon, which is the desktop, folders and the taskbar.
 * - All Apps never asks, so its icons keep the system mask and the apps' own colours whatever is picked. [inAllApps]
 *   adds All Apps, its suggestions and its search results to the views that ask.
 * - A task's icon (Overview's labels, Alt-Tab) is made with no style and no shape. [newTaskIcon] makes it as the
 *   taskbar makes a running app's.
 * - AOSP keeps a task's icon on the task and reuses it, so a look picked while the task is open would show only once
 *   the task list changed. [isCurrent] says whether an icon was made for the look in use now.
 */
object IconLook {

    /**
     * The look a task icon was made for. Both parts are compared by identity: [ThemeManager] replaces each when it
     * changes.
     */
    private class Look(val shape: IconShape?, val style: IconThemeController?)

    private val taskIcons: MutableMap<Drawable, Look> = Collections.synchronizedMap(WeakHashMap())

    /** Whether an icon view of [display] is in All Apps: the grid, the suggestions row or a search result. */
    @JvmStatic
    fun inAllApps(display: Int): Boolean =
        display == BubbleTextView.DISPLAY_ALL_APPS ||
            display == BubbleTextView.DISPLAY_PREDICTION_ROW ||
            display == BubbleTextView.DISPLAY_SEARCH_RESULT ||
            display == BubbleTextView.DISPLAY_SEARCH_RESULT_SMALL ||
            display == BubbleTextView.DISPLAY_SEARCH_RESULT_APP_ROW

    /**
     * A task's icon from [info] in the picked style and shape. Without a [themeManager] (before the first unlock) it
     * is AOSP's plain icon.
     */
    @JvmStatic
    fun newTaskIcon(context: Context, info: BitmapInfo, themeManager: ThemeManager?): Drawable {
        if (themeManager == null) return info.newIcon(context)
        val look = current(themeManager)
        val flags = if (look.style != null) BitmapInfo.FLAG_THEMED else 0
        return info.newIcon(context, flags, look.shape).also { taskIcons[it] = look }
    }

    /**
     * Whether a task's [icon] can be kept: there is none, or [newTaskIcon] made it for the style and shape in use now.
     */
    @JvmStatic
    fun isCurrent(icon: Drawable?, themeManager: ThemeManager?): Boolean {
        if (icon == null || themeManager == null) return true
        val made = taskIcons[icon] ?: return false
        val now = current(themeManager)
        return made.shape === now.shape && made.style === now.style
    }

    private fun current(themeManager: ThemeManager) =
        Look(
            if (Flags.enableLauncherIconShapes()) themeManager.iconShapeData.value else null,
            themeManager.themeController,
        )
}
