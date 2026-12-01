/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Looper
import android.os.UserHandle
import android.util.Log
import androidx.annotation.WorkerThread
import com.android.launcher3.BubbleTextView
import com.android.launcher3.Flags
import com.android.launcher3.deviceprofile.DeviceProperties
import com.android.launcher3.deviceprofile.WorkspaceProfile
import com.android.launcher3.graphics.ThemeManager
import com.android.launcher3.icons.BitmapInfo
import com.android.launcher3.icons.IconCache
import com.android.launcher3.icons.IconShape
import com.android.launcher3.icons.IconThemeController
import com.android.launcher3.icons.cache.CacheLookupFlag
import com.android.launcher3.model.data.AppInfo
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
 * - A task's icon is made afresh from the task: from a bitmap the app set itself (Contacts, Messaging) or from the
 *   activity's icon. In Minimal, a mono layer made afresh can land on the other of the style's two tones (the
 *   luminance delta MonoThemedBitmap keeps), so one app showed light on the taskbar, in Overview and Alt-Tab and dark
 *   on the desktop and in All Apps. While a style is on, [appIcon] gives a task the launcher's own icon for its app.
 *
 * Names off hides the desktop's names only on a responsive grid in AOSP 17, and OpenBook's desktop grid isn't one, so
 * the setting was stored and nothing changed. [withNamesHidden] applies it to the other grids.
 */
object IconLook {

    private const val TAG = "IconLook"
    private const val APP_ICON_WAIT_MS = 1000L

    /**
     * The look a task icon was made for. Shape and style are compared by identity: [ThemeManager] replaces each when
     * it changes. The theme code also changes with an icon pack and with every change to one app's icon.
     */
    private class Look(val shape: IconShape?, val style: IconThemeController?, val code: String)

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
     * Whether a task's icon is its app's icon from the launcher's cache ([appIcon]): while a style is on, and while an
     * icon pack or one app's icon may change it. Otherwise Overview and Alt-Tab would draw the app's own.
     */
    @JvmStatic
    fun usesAppIcon(themeManager: ThemeManager?): Boolean =
        themeManager != null && (themeManager.themeController != null || themeManager.openBookIcons.isActive())

    /**
     * The launcher's own icon for the app of a task whose activity is [component], as the desktop and All Apps draw
     * it; the app's icon when that activity isn't a launcher entry. Null when the cache has only the default icon, or
     * hasn't answered in [APP_ICON_WAIT_MS]: the cache may only be read on its own thread, so the lookup is posted
     * there and waited for.
     */
    @JvmStatic
    @WorkerThread
    fun appIcon(cache: IconCache, component: ComponentName, user: UserHandle): BitmapInfo? {
        if (Looper.myLooper() == cache.workerHandler.looper) return lookUpAppIcon(cache, component, user)
        val result = CompletableFuture<BitmapInfo?>()
        cache.workerHandler.post { result.complete(lookUpAppIcon(cache, component, user)) }
        return try {
            result.get(APP_ICON_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            Log.w(TAG, "no launcher icon for $component in $APP_ICON_WAIT_MS ms; AOSP's task icon instead")
            null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    private fun lookUpAppIcon(cache: IconCache, component: ComponentName, user: UserHandle): BitmapInfo? {
        val info = AppInfo().apply {
            componentName = component
            intent = AppInfo.makeLaunchIntent(component)
            this.user = user
        }
        cache.getTitleAndIcon(info, CacheLookupFlag.DEFAULT_LOOKUP_FLAG.withThemeIcon())
        return info.bitmap.takeUnless { it.isLowRes || cache.isDefaultIcon(it, user) }
    }

    /**
     * [profile] with no names on the desktop when Wallpaper & style › Icons › Names is off: no text, no gap above it,
     * no lines, as AOSP 17's responsive grid has it (WorkspaceProfile.createWorkspaceProfileResponsiveGrid). The cells
     * keep their size, so no icon moves, and [WorkspaceProfile.isItemsLabelHidden] stays as it was, so the All Apps
     * cells aren't resized.
     */
    @JvmStatic
    fun withNamesHidden(profile: WorkspaceProfile, deviceProperties: DeviceProperties): WorkspaceProfile =
        if (
            deviceProperties.deviceConfiguration.isWorkspaceItemsLabelHidden &&
                com.android.systemui.shared.Flags.workspaceItemsLabelHidden()
        ) {
            profile.copy(iconTextSizePx = 0, iconDrawablePaddingPx = 0, maxIconTextLineCount = 0)
        } else profile

    /**
     * Whether a task's [icon] can be kept: there is none, or [newTaskIcon] made it for the style and shape in use now.
     */
    @JvmStatic
    fun isCurrent(icon: Drawable?, themeManager: ThemeManager?): Boolean {
        if (icon == null || themeManager == null) return true
        val made = taskIcons[icon] ?: return false
        val now = current(themeManager)
        return made.shape === now.shape && made.style === now.style && made.code == now.code
    }

    private fun current(themeManager: ThemeManager) =
        Look(
            if (Flags.enableLauncherIconShapes()) themeManager.iconShapeData.value else null,
            themeManager.themeController,
            themeManager.iconState.themeCode,
        )
}
