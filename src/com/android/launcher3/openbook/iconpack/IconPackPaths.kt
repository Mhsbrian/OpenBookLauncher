/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack

import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import android.util.LruCache
import androidx.annotation.WorkerThread
import com.android.launcher3.Flags
import com.android.launcher3.InvariantDeviceProfile
import com.android.launcher3.LauncherPrefs
import com.android.launcher3.Utilities
import com.android.launcher3.dagger.ApplicationContext
import com.android.launcher3.dagger.LauncherAppSingleton
import com.android.launcher3.graphics.ShapeDelegate
import com.android.launcher3.graphics.ThemeManager
import com.android.launcher3.graphics.theme.MonoIconThemeFactory.MONO_THEME_CONTROLLER
import com.android.launcher3.icons.BaseIconFactory
import com.android.launcher3.icons.BaseIconFactory.IconOptions
import com.android.launcher3.icons.BitmapInfo
import com.android.launcher3.icons.BitmapRenderer
import com.android.launcher3.icons.GraphicsUtils.generateIconShape
import com.android.launcher3.icons.IconProvider
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.PATH_APP_ICONS
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.PATH_ICON
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.PATH_ICONS_VERSION
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.PATH_ICON_PACKS
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.PATH_ICON_THEME
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.STYLE_MINIMAL
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.STYLE_PACK_PREFIX
import com.android.launcher3.shapes.ShapesProvider
import com.android.launcher3.util.Executors.ORDERED_BG_EXECUTOR
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import javax.inject.Inject

/**
 * The icon paths of `com.android.launcher3.grid_control`, as `docs/theme-engine.md` §6.1 in OpenBook
 * fixes them:
 *
 * | Path | Read | Write |
 * |---|---|---|
 * | `/icon_packs` | `package`, `title`, `covered`, `total`, `has_backdrop`, `in_use` | n/a |
 * | `/icon_theme` | `value` (`default`, `minimal`, `pack:<package>`), `uncovered` (`backdrop`, `own`), `pack_installed` | `value` and/or `uncovered` |
 * | `/app_icons` | `user`, `component`, `icon` (`pack:<package>/<drawable>`, `image:<sha256>`, `own`) | `component`, optional `user`, `icon` (empty or absent clears); a picture by opening `/app_icons?component=…[&user=…]` for writing |
 * | `/icon?component=…&size=…[&user=…][&shape=…&style=…]` | the icon as a PNG; without `shape` and `style`, not found when the app draws its own | n/a |
 * | `/icons_version` | `version`, and `chosen` (1 while any icon is chosen); observers are notified when it changes | n/a |
 *
 * For the surfaces outside the launcher (ANAL-490), `/icon` also takes:
 * - `package=…` in place of `component=…`: the app as a whole, drawn as the launcher activity that
 *   stands for it ([OpenBookIcons.appComponent]); not found when it has none;
 * - `inherit=1` with `component=…`: the activity draws its app's icon, so an activity that isn't a
 *   launcher activity, and has no choice of its own, is drawn as its app ([OpenBookIcons.iconComponent]);
 * - `badge=0`: no work-profile badge, for a surface that adds its own.
 *
 * `own` for one app is an addition to the design's table: the app's own icon even while a pack is
 * in use, as Themes's "one app's icon" offers it. Writes need what the provider asks today
 * (`BIND_WALLPAPER` or `GRID_CONTROL`); `/icon` and `/icons_version` are open to system apps as well
 * ([LauncherCustomizationProvider][com.android.launcher3.graphics.LauncherCustomizationProvider]).
 */
@LauncherAppSingleton
class IconPackPaths
@Inject
constructor(
    @ApplicationContext private val context: Context,
    val icons: OpenBookIcons,
    private val themeManager: ThemeManager,
    private val idp: InvariantDeviceProfile,
    private val prefs: LauncherPrefs,
) {

    private val pngs = LruCache<String, ByteArray>(64)
    private val debuggable by lazy { Utilities.getSystemProperty("ro.debuggable", "0") == "1" }
    private val launcherApps = context.getSystemService(LauncherApps::class.java)!!

    /** Whether [path] is one of these. */
    fun handles(path: String?) =
        path == PATH_ICON_PACKS || path == PATH_ICON_THEME || path == PATH_APP_ICONS ||
            path == PATH_ICONS_VERSION || path == PATH_ICON

    @WorkerThread
    fun query(path: String): Cursor? =
        when (path) {
            PATH_ICON_PACKS -> packs()
            PATH_ICON_THEME ->
                MatrixCursor(arrayOf(COL_VALUE, COL_UNCOVERED, COL_PACK_INSTALLED)).apply {
                    val pack = icons.packInUse()
                    addRow(arrayOf(icons.style(), icons.uncovered(), if (pack != null && icons.packs.isInstalled(pack)) 1 else 0))
                }
            PATH_APP_ICONS ->
                MatrixCursor(arrayOf(COL_USER, COL_COMPONENT, COL_ICON)).apply {
                    icons.appIcons().forEach { (user, cn, v) -> addRow(arrayOf(user, cn.flattenToString(), v)) }
                }
            PATH_ICONS_VERSION ->
                MatrixCursor(arrayOf(COL_VERSION, COL_CHOSEN)).apply {
                    addRow(arrayOf(icons.version, if (icons.hasChoices()) 1 else 0))
                }
            else -> null
        }

    /** Writes [path]; returns 1 on success, 0 when refused. */
    @WorkerThread
    fun update(path: String, values: ContentValues): Int {
        val ok =
            when (path) {
                PATH_ICON_THEME -> {
                    val value = values.getAsString(COL_VALUE)
                    val uncovered = values.getAsString(COL_UNCOVERED)
                    // All of the write or none: check both parts before applying either. The style
                    // goes first, since only it can still fail (a pack removed in between).
                    IconThemeWrite.valid(value, uncovered) { icons.packs.get(it) != null } &&
                        (value == null || icons.setStyle(value)) &&
                        (uncovered == null || icons.setUncovered(uncovered))
                }
                PATH_APP_ICONS -> {
                    val cn = values.getAsString(COL_COMPONENT)?.let(ComponentName::unflattenFromString)
                    val user = userOf(values.getAsInteger(COL_USER))
                    val icon = values.getAsString(COL_ICON)?.ifEmpty { null }
                    cn != null && user != null && icons.setAppIcon(cn, user, icon)
                }
                else -> false
            }
        return if (ok) 1 else 0
    }

    /**
     * `/icon` for reading, as a PNG; `/app_icons` for writing a picture. Called after the caller's
     * permission was checked.
     */
    fun openFile(uri: Uri, mode: String, writer: (ByteArray) -> ParcelFileDescriptor): ParcelFileDescriptor =
        when (uri.path) {
            PATH_ICON -> {
                if (mode != "r") throw FileNotFoundException("$PATH_ICON is read-only")
                writer(iconPng(uri))
            }
            PATH_APP_ICONS -> {
                if (!mode.startsWith("w")) throw FileNotFoundException("$PATH_APP_ICONS takes a picture to write")
                receivePicture(uri)
            }
            else -> throw FileNotFoundException(uri.path)
        }

    /**
     * The style Wallpaper & style picked, with OpenBook's ThemePicker patch: `default` and `minimal`
     * replace an icon pack, and `pack` keeps or brings back the last one used, so a preview that
     * tried Minimal can show the pack again.
     */
    fun setPickerStyle(style: String): Boolean =
        when (style) {
            "default" -> icons.setStyle(OpenBookIcons.STYLE_DEFAULT)
            "minimal" -> icons.setStyle(OpenBookIcons.STYLE_MINIMAL)
            "pack" -> icons.lastPack?.let { icons.setStyle(STYLE_PACK_PREFIX + it) } ?: false
            else -> false
        }

    // ---- /icon_packs ----------------------------------------------------------------------------

    private fun packs(): Cursor {
        val cursor = MatrixCursor(arrayOf(COL_PACKAGE, COL_TITLE, COL_COVERED, COL_TOTAL, COL_HAS_BACKDROP, COL_IN_USE))
        val apps = launcherApps.getActivityList(null, Process.myUserHandle()).map { it.componentName }
        val inUse = icons.packInUse()
        icons.packs.installedPackages()
            .mapNotNull { icons.packs.get(it) }
            .sortedBy { it.title.toString().lowercase() }
            .forEach { pack ->
                cursor.addRow(
                    arrayOf(
                        pack.packageName,
                        pack.title.toString(),
                        coverage(pack, apps),
                        apps.size,
                        if (pack.filter.hasBackdrop()) 1 else 0,
                        if (pack.packageName == inUse) 1 else 0,
                    )
                )
            }
        return cursor
    }

    /** How many of [apps] the pack has an icon for. */
    fun coverage(pack: IconPackStore.IconPack, apps: List<ComponentName>): Int {
        val perPackage = apps.groupingBy { it.packageName }.eachCount()
        val day = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_MONTH)
        return apps.count { pack.drawableNameFor(it, perPackage[it.packageName] == 1, day) != null }
    }

    // ---- /icon ----------------------------------------------------------------------------------

    private fun iconPng(uri: Uri): ByteArray {
        testDelay()
        val user = userOf(uri.getQueryParameter("user")?.toIntOrNull()) ?: throw FileNotFoundException("user")
        val pkg = uri.getQueryParameter("package")
        val asked =
            if (pkg != null) {
                icons.appComponent(pkg, user) ?: throw FileNotFoundException("$pkg has no launcher activity")
            } else {
                uri.getQueryParameter("component")?.let(ComponentName::unflattenFromString)
                    ?: throw FileNotFoundException("component")
            }
        val size = (uri.getQueryParameter("size")?.toIntOrNull() ?: idp.iconBitmapSize).coerceIn(MIN_SIZE, MAX_SIZE)
        val shape = uri.getQueryParameter("shape")
        val style = uri.getQueryParameter("style")
        val badge = uri.getQueryParameter("badge") != "0"
        val candidate = shape != null || style != null
        val cn =
            if (candidate || pkg != null) asked
            else
                icons.iconComponent(asked, user, uri.getQueryParameter("inherit") == "1")
                    ?: throw FileNotFoundException("$asked draws an icon of its own")
        if (!candidate && !icons.hasChosenIcon(cn, user)) {
            throw FileNotFoundException("$cn draws its own icon")
        }
        // The day too: a pack's calendar draws today's date, in any style asked for.
        val day = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_MONTH)
        val key = "$cn|${user.identifier}|$size|$shape|$style|$badge|${icons.version}|${themeManager.iconState.iconMask}|${icons.style()}|$day"
        pngs.get(key)?.let { return it }
        val bitmap = render(cn, user, size, shape, style ?: icons.style(), badge) ?: throw FileNotFoundException("$cn")
        val png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        pngs.put(key, png)
        return png
    }

    /**
     * [component]'s icon at [size] pixels as the launcher would draw it in [style] and the shape
     * [shapeKey] (the one picked when null), with [user]'s badge unless [badge] is false.
     */
    @WorkerThread
    fun render(
        component: ComponentName,
        user: UserHandle,
        size: Int,
        shapeKey: String?,
        style: String,
        badge: Boolean = true,
    ): Bitmap? {
        val info = activityInfo(component, user) ?: return null
        val density = idp.fillResIconDpi
        val minimal = style == STYLE_MINIMAL
        val drawable =
            icons.drawableFor(info, density, style)
                ?: IconProvider(context).getIcon(info, density)
                ?: return null
        val shape =
            shapeKey?.let { key -> ShapesProvider.iconShapes.firstOrNull { it.key == key } }
                ?.let { ShapeDelegate.pickBestShape(it.pathString) }
                ?: themeManager.iconShape
        BaseIconFactory(
                context,
                density,
                size,
                Flags.enableLauncherIconShapes(),
                if (minimal) MONO_THEME_CONTROLLER else null,
            )
            .use { factory ->
                val bitmapInfo = factory.createBadgedIconBitmap(drawable, IconOptions().setUser(user))
                val icon =
                    bitmapInfo.newIcon(
                        context,
                        (if (minimal) BitmapInfo.FLAG_THEMED else 0) or
                            (if (badge) 0 else BitmapInfo.FLAG_NO_BADGE),
                        generateIconShape(size, shape.getPath(size.toFloat())),
                    )
                icon.setBounds(0, 0, size, size)
                // The shape's shadow layer is a hardware bitmap, so draw through the GPU, then copy
                // to a software bitmap for the PNG.
                val hardware = BitmapRenderer.createHardwareBitmap(size, size) { icon.draw(it) }
                return hardware.copy(Bitmap.Config.ARGB_8888, false).also { hardware.recycle() }
            }
    }

    private fun activityInfo(cn: ComponentName, user: UserHandle): ActivityInfo? =
        launcherApps.resolveActivity(Intent(Intent.ACTION_MAIN).setComponent(cn), user)?.activityInfo
            ?: if (user == Process.myUserHandle()) {
                try {
                    context.packageManager.getActivityInfo(cn, PackageManager.ComponentInfoFlags.of(0))
                } catch (e: PackageManager.NameNotFoundException) {
                    null
                }
            } else null

    // ---- /app_icons, a picture ------------------------------------------------------------------

    private fun receivePicture(uri: Uri): ParcelFileDescriptor {
        val cn = uri.getQueryParameter("component")?.let(ComponentName::unflattenFromString)
            ?: throw FileNotFoundException("component")
        val user = userOf(uri.getQueryParameter("user")?.toIntOrNull()) ?: throw FileNotFoundException("user")
        val dir = File(context.cacheDir, "openbook_incoming").apply { mkdirs() }
        val file = File.createTempFile("picture", ".bin", dir)
        // The caller writes and closes; then the picture is checked, kept and applied.
        return ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE,
            Handler(ORDERED_BG_EXECUTOR.looper),
        ) { error ->
            try {
                if (error == null) {
                    val value = file.inputStream().use { icons.setAppPicture(cn, user, it) }
                    Log.i(TAG, "picture for $cn: ${value ?: "refused"}")
                } else Log.w(TAG, "picture for $cn not received: $error")
            } finally {
                file.delete()
            }
        }
    }

    /**
     * A test hook for the surfaces outside the launcher (ANAL-490): on a debuggable build,
     * `debug.openbook.icons.delay_ms` holds every `/icon` answer back, so a check can show that a
     * surface draws the app's own icon after 50 ms and then the chosen one. A `user` build ignores it.
     */
    private fun testDelay() {
        if (!debuggable) return
        val ms = Utilities.getSystemProperty(PROP_DELAY, "0").toLongOrNull() ?: return
        if (ms in 1..10_000) Thread.sleep(ms)
    }

    /** The user [id] names, the launcher's own when null; null when it isn't one of this user's profiles. */
    private fun userOf(id: Int?): UserHandle? {
        if (id == null) return Process.myUserHandle()
        return context.getSystemService(UserManager::class.java)?.userProfiles?.firstOrNull { it.identifier == id }
    }

    companion object {
        private const val TAG = "IconPackPaths"
        private const val MIN_SIZE = 16
        private const val MAX_SIZE = 512
        private const val PROP_DELAY = "debug.openbook.icons.delay_ms"

        const val COL_PACKAGE = "package"
        const val COL_TITLE = "title"
        const val COL_COVERED = "covered"
        const val COL_TOTAL = "total"
        const val COL_HAS_BACKDROP = "has_backdrop"
        const val COL_IN_USE = "in_use"
        const val COL_VALUE = "value"
        const val COL_UNCOVERED = "uncovered"
        const val COL_PACK_INSTALLED = "pack_installed"
        const val COL_USER = "user"
        const val COL_COMPONENT = "component"
        const val COL_ICON = "icon"
        const val COL_VERSION = "version"
        const val COL_CHOSEN = "chosen"
        /** With `icon_themed`, the style Wallpaper & style picked: `default`, `minimal` or `pack`. */
        const val KEY_PICKER_STYLE = "openbook_icon_style"

        /** Whether a `/icon_theme` value names a pack. */
        @JvmStatic fun isPack(value: String?) = value?.startsWith(STYLE_PACK_PREFIX) == true
    }
}
