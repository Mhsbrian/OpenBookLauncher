/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ComponentInfo
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Process
import android.os.UserHandle
import android.util.Log
import androidx.annotation.AnyThread
import androidx.annotation.WorkerThread
import com.android.launcher3.LauncherPrefs
import com.android.launcher3.LauncherPrefs.Companion.nonRestorableItem
import com.android.launcher3.concurrent.annotations.Ui
import com.android.launcher3.dagger.ApplicationContext
import com.android.launcher3.dagger.LauncherAppComponent
import com.android.launcher3.dagger.LauncherAppSingleton
import com.android.launcher3.graphics.theme.ThemePreference
import com.android.launcher3.graphics.theme.ThemePreference.Companion.MONO_THEME_VALUE
import com.android.launcher3.graphics.theme.ThemePreference.ThemeValue
import com.android.launcher3.icons.IconProvider
import com.android.launcher3.logging.StatsLogManager.StatsLogger
import com.android.launcher3.graphics.theme.IconThemeFactory
import com.android.launcher3.icons.IconThemeController
import com.android.launcher3.util.DaggerSingletonObject
import com.android.launcher3.util.DaggerSingletonTracker
import com.android.launcher3.util.Executors.MAIN_EXECUTOR
import com.android.launcher3.util.Executors.ORDERED_BG_EXECUTOR
import com.android.launcher3.util.Executors.THREAD_POOL_EXECUTOR
import com.android.launcher3.util.SafeCloseable
import com.android.launcher3.util.SandboxContext
import com.android.launcher3.util.LooperExecutor
import com.android.launcher3.util.SimpleBroadcastReceiver
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The icon choices a person makes beyond Style and Shape: an icon pack, how a pack draws the apps it
 * has no icon for, and one app's icon. The launcher holds them (`docs/theme-engine.md` §6.1 in
 * OpenBook); OpenBook Themes and this launcher's Home settings change them through
 * `com.android.launcher3.grid_control` ([IconPackPaths]).
 *
 * - **A pack is one more icon theme.** It is stored as AOSP stores Minimal, in [ThemePreference] as
 *   `openbook-pack:<package>`, so Minimal and a pack exclude each other. [IconPackThemeFactory]
 *   gives it no theme controller: a pack's icons are bitmaps, so they come in through the icon
 *   provider ([drawableFor]) instead.
 * - **What draws an app's icon, first match wins:** the person's choice for that app; the pack's
 *   icon for it; the pack's backdrop under the app's own icon, if the person wants that for apps the
 *   pack doesn't draw; else the app's own icon in the picked shape.
 * - **A version** is part of the state the icon cache is keyed on (ThemeManager adds it to the theme
 *   code). Every change of a choice, and every update or removal of a pack a choice uses, bumps it,
 *   so the whole cache is redrawn and no stale icon survives. At 0, with nothing ever chosen, the
 *   launcher's state and cache keys are exactly AOSP's.
 * - **A missing pack keeps its place.** When the pack in use is uninstalled, its apps draw their own
 *   icons and the choice stays, as OpenBook Themes shows a missing pack; reinstalling brings it back.
 */
@LauncherAppSingleton
class OpenBookIcons
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val prefs: LauncherPrefs,
    private val themePreference: ThemePreference,
    @Ui mainExecutor: LooperExecutor,
    lifecycle: DaggerSingletonTracker,
) {

    val packs = IconPackStore(context)

    /** A preview has preferences of its own; it never listens to packages or notifies others. */
    private val isPreview = context is SandboxContext
    private val listeners = CopyOnWriteArrayList<Runnable>()
    private val ownIcons = IconProvider(context)
    /** Each app's launcher activities by `user|package`, the one that stands for the app first. */
    private val launcherActivities = ConcurrentHashMap<String, List<ComponentName>>()
    private val launcherApps = context.getSystemService(LauncherApps::class.java)

    @Volatile private var appIcons: Map<String, String> = readAppIcons()
    @Volatile var version: Long = prefs.get(ICONS_VERSION)
        private set

    private var lastStyle = style()
    @Volatile private var lastDay = today()

    /** The pack most recently in use, kept when Minimal or Default replaces it. */
    @Volatile var lastPack: String? = packInUse()
        private set

    init {
        // Before ThemeManager's own listener on the same executor, so it sees the new version with
        // the new style and the launcher reloads once.
        lifecycle.addCloseable(themePreference.forEach(mainExecutor) { onStyleChanged() })
        // Read the pack in use now, off the main thread, so the first icon that needs it waits less.
        packInUse()?.let { pkg -> THREAD_POOL_EXECUTOR.execute { packs.get(pkg) } }
        if (!isPreview) {
            val packageReceiver =
                SimpleBroadcastReceiver(context, ORDERED_BG_EXECUTOR) { onPackageEvent(it) }
            packageReceiver.register(
                SimpleBroadcastReceiver.packageFilter(
                    null,
                    Intent.ACTION_PACKAGE_ADDED,
                    Intent.ACTION_PACKAGE_REMOVED,
                    Intent.ACTION_PACKAGE_REPLACED,
                    Intent.ACTION_PACKAGE_CHANGED,
                )
            )
            lifecycle.addCloseable(packageReceiver)
            val dayReceiver =
                SimpleBroadcastReceiver(context, ORDERED_BG_EXECUTOR) { onDayChanged() }
            dayReceiver.register(
                SimpleBroadcastReceiver.actionsFilter(
                    Intent.ACTION_DATE_CHANGED,
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED,
                )
            )
            lifecycle.addCloseable(dayReceiver)
        }
    }

    // ---- The choices ----------------------------------------------------------------------------

    /** The package of the pack in use, installed or not; null with Default or Minimal. */
    fun packInUse(): String? =
        themePreference.value?.takeIf { it.factoryId == PACK_FACTORY_ID }?.themeId?.ifEmpty { null }

    /** The style: [STYLE_DEFAULT], [STYLE_MINIMAL], or [STYLE_PACK_PREFIX] and a package. */
    fun style(): String =
        when (val v = themePreference.value) {
            null -> STYLE_DEFAULT
            MONO_THEME_VALUE -> STYLE_MINIMAL
            else ->
                if (v.factoryId == PACK_FACTORY_ID && v.themeId.isNotEmpty())
                    STYLE_PACK_PREFIX + v.themeId
                else STYLE_DEFAULT
        }

    /**
     * Sets the style. A pack must be installed. Returns false for anything else, changing nothing.
     */
    fun setStyle(style: String): Boolean {
        val value =
            when {
                style == STYLE_DEFAULT -> null
                style == STYLE_MINIMAL -> MONO_THEME_VALUE
                style.startsWith(STYLE_PACK_PREFIX) -> {
                    val pkg = style.removePrefix(STYLE_PACK_PREFIX)
                    if (pkg.isEmpty() || packs.get(pkg) == null) return false
                    ThemeValue(PACK_FACTORY_ID, pkg)
                }
                else -> return false
            }
        themePreference.setValue(value)
        return true
    }

    /** Any change of style, from here, Wallpaper & style or a preview, bumps the version. */
    private fun onStyleChanged() {
        val now = style()
        if (now == lastStyle) return
        lastStyle = now
        packInUse()?.let { lastPack = it }
        bump(dispatch = false)
        notifyObservers(PATH_ICON_THEME, PATH_ICONS_VERSION)
    }

    /** Whether apps a pack doesn't draw go on the pack's backdrop ([UNCOVERED_BACKDROP]). */
    fun uncovered(): String = prefs.get(UNCOVERED).takeIf { it == UNCOVERED_OWN } ?: UNCOVERED_BACKDROP

    fun setUncovered(mode: String): Boolean {
        if (mode != UNCOVERED_BACKDROP && mode != UNCOVERED_OWN) return false
        if (uncovered() == mode) return true
        prefs.put(UNCOVERED, mode)
        if (packInUse() != null) bump() else notifyObservers(PATH_ICONS_VERSION)
        notifyObservers(PATH_ICON_THEME)
        return true
    }

    /** One app's icon: `pack:<package>/<drawable>`, `image:<sha256>`, `own`, or null for none. */
    fun appIcon(component: ComponentName, user: UserHandle): String? =
        appIcons[key(component, user)]

    /** Every app's icon chosen, as `user id` to component to value. */
    fun appIcons(): List<Triple<Int, ComponentName, String>> =
        appIcons.mapNotNull { (k, v) ->
            val (user, flat) = k.split('|', limit = 2).let { it[0].toIntOrNull() to it.getOrNull(1) }
            val cn = flat?.let(ComponentName::unflattenFromString)
            if (user == null || cn == null) null else Triple(user, cn, v)
        }

    /** Sets or, with null, clears one app's icon. Returns false for a malformed value. */
    @Synchronized
    fun setAppIcon(component: ComponentName, user: UserHandle, value: String?): Boolean {
        if (value != null && !isAppIconValue(value)) return false
        val k = key(component, user)
        val next = appIcons.toMutableMap()
        if (value == null) next.remove(k) else next[k] = value
        if (next == appIcons) return true
        appIcons = next
        prefs.put(APP_ICONS, next.map { (key, v) -> "$key|$v" }.toSet())
        bump()
        notifyObservers(PATH_APP_ICONS)
        removeUnusedImages()
        return true
    }

    /**
     * Keeps a picture a person chose for one app and makes it that app's icon. The picture is read
     * with the limits of [IconImageLimits], decoded, and stored as a square PNG of
     * [IconImageLimits.STORED_SIDE]: nothing of the original file is kept. Returns the value set, or
     * null when the picture is refused.
     */
    @WorkerThread
    fun setAppPicture(component: ComponentName, user: UserHandle, input: InputStream): String? {
        val bytes =
            try {
                IconImageLimits.readAtMost(input, IconImageLimits.MAX_PICTURE_BYTES)
            } catch (e: Exception) {
                Log.w(TAG, "picture for $component refused: $e")
                return null
            }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (!IconImageLimits.pictureOk(bounds.outWidth, bounds.outHeight)) {
            Log.w(TAG, "picture for $component refused: ${bounds.outWidth}x${bounds.outHeight}")
            return null
        }
        val opts =
            BitmapFactory.Options().apply {
                inSampleSize = IconImageLimits.sampleSize(bounds.outWidth, bounds.outHeight)
            }
        val decoded =
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: return null.also { Log.w(TAG, "picture for $component doesn't decode") }
        val side = IconImageLimits.STORED_SIDE
        val square = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val fit = side.toFloat() / max(decoded.width, decoded.height)
        val w = (decoded.width * fit).roundToInt()
        val h = (decoded.height * fit).roundToInt()
        Canvas(square)
            .drawBitmap(
                decoded,
                null,
                Rect((side - w) / 2, (side - h) / 2, (side + w) / 2, (side + h) / 2),
                Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG),
            )
        decoded.recycle()
        val png = java.io.ByteArrayOutputStream().also { square.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        square.recycle()
        val sha = MessageDigest.getInstance("SHA-256").digest(png).joinToString("") { "%02x".format(it) }
        val dir = picturesDir().apply { mkdirs() }
        val file = File(dir, "$sha.png")
        if (!file.exists()) {
            val tmp = File(dir, "$sha.tmp")
            tmp.writeBytes(png)
            if (!tmp.renameTo(file)) return null.also { tmp.delete() }
        }
        val value = IMAGE_PREFIX + sha
        return if (setAppIcon(component, user, value)) value else null
    }

    // ---- Version and change listeners -----------------------------------------------------------

    /** Suffix ThemeManager adds to its theme code; empty while nothing was ever chosen. */
    fun themeCodeSuffix(): String = if (version == 0L) "" else "#icons$version"

    /** Runs [listener] on the main thread after every version change. */
    fun addVersionListener(listener: Runnable): SafeCloseable {
        listeners.add(listener)
        return SafeCloseable { listeners.remove(listener) }
    }

    private fun bump(dispatch: Boolean = true) {
        synchronized(this) {
            version += 1
            prefs.put(ICONS_VERSION, version)
        }
        if (dispatch) {
            MAIN_EXECUTOR.execute { listeners.forEach { it.run() } }
            notifyObservers(PATH_ICONS_VERSION)
        }
    }

    private fun notifyObservers(vararg paths: String) {
        if (isPreview) return
        val resolver = context.contentResolver
        paths.forEach { resolver.notifyChange(uri(context, it), null) }
    }

    // ---- Drawing --------------------------------------------------------------------------------

    /** Whether any choice can change an icon: a pack in use, or one app's icon. */
    fun isActive(): Boolean = packInUse() != null || appIcons.isNotEmpty()

    /**
     * Whether any icon is chosen now: a pack in use that is installed, or one app's icon other than
     * [OWN]. Unlike the version, which only grows, this is false again after going back to Default,
     * so the surfaces outside the launcher can skip `/icon` altogether (ANAL-490).
     */
    fun hasChoices(): Boolean =
        packInUse()?.let { packs.isInstalled(it) } == true || appIcons.values.any { it != OWN }

    /**
     * The icon to draw for activity [info] instead of the app's own, or null to draw the app's own.
     * [style] is the style to draw for, the one in use by default.
     */
    @WorkerThread
    fun drawableFor(info: ComponentInfo, density: Int, style: String = style()): Drawable? {
        val pack = style.takeIf { it.startsWith(STYLE_PACK_PREFIX) }?.removePrefix(STYLE_PACK_PREFIX)
        if (pack == null && appIcons.isEmpty()) return null
        val component = ComponentName(info.packageName, info.name)
        val user = UserHandle.getUserHandleForUid(info.applicationInfo.uid)
        return try {
            chosen(component, user, density)
                ?: pack?.let { fromPack(it, component, user, density) { ownIcons.getIcon(info, density) } }
        } catch (e: Exception) {
            Log.w(TAG, "icon for $component: $e")
            null
        }
    }

    /**
     * The icon for app [info] as a whole (no activity), which the launcher draws for installs and
     * shortcuts' badges: the pack's icon when it names the package unambiguously, else null.
     */
    @WorkerThread
    fun drawableFor(info: ApplicationInfo, density: Int): Drawable? {
        val pkg = packInUse() ?: return null
        val pack = packs.get(pkg) ?: return null
        val name =
            pack.filter.drawableFor(info.packageName, "", true)?.takeIf { pack.hasDrawable(it) }
                ?: return null
        return pack.load(name, density)?.let(ChosenIconDrawable::of)
    }

    /** Whether [component] draws something other than its own icon in the style in use. */
    @WorkerThread
    fun hasChosenIcon(component: ComponentName, user: UserHandle): Boolean {
        val choice = appIcon(component, user)
        if (choice != null && choice != OWN) return true
        if (choice == OWN) return false
        val pack = packInUse()?.let { packs.get(it) } ?: return false
        return pack.drawableNameFor(component, isSingleActivity(component.packageName, user), today()) != null ||
            (uncovered() == UNCOVERED_BACKDROP && pack.filter.hasBackdrop())
    }

    private fun chosen(component: ComponentName, user: UserHandle, density: Int): Drawable? {
        val choice = appIcon(component, user) ?: return null
        return when {
            choice == OWN -> null
            choice.startsWith(IMAGE_PREFIX) -> picture(choice.removePrefix(IMAGE_PREFIX))
            choice.startsWith(PACK_PREFIX) -> {
                val (pkg, name) = choice.removePrefix(PACK_PREFIX).split('/', limit = 2)
                packs.get(pkg)?.load(name, density)
            }
            else -> null
        }?.let(ChosenIconDrawable::of)
    }

    /** One app's icon when [OWN]: no pack draws it. */
    private fun isOwn(component: ComponentName, user: UserHandle) = appIcon(component, user) == OWN

    private fun fromPack(
        pkg: String,
        component: ComponentName,
        user: UserHandle,
        density: Int,
        own: () -> Drawable?,
    ): Drawable? {
        if (isOwn(component, user)) return null
        val pack = packs.get(pkg) ?: return null // not installed: the app's own icon
        val name = pack.drawableNameFor(component, isSingleActivity(component.packageName, user), today())
        if (name != null) return pack.load(name, density)?.let(ChosenIconDrawable::of)
        if (uncovered() != UNCOVERED_BACKDROP || !pack.filter.hasBackdrop()) return null
        val backs = pack.filter.backs()
        // The same back for an app every time, spread over the pack's backs.
        val back =
            pack.load(backs[Math.floorMod(component.packageName.hashCode(), backs.size)], density)
                ?: return null
        val icon = own() ?: return null
        val mask = pack.filter.mask()?.let { pack.load(it, density) }
        val upon = pack.filter.upon()?.let { pack.load(it, density) }
        return ChosenIconDrawable(BackdropIconDrawable(back, icon, mask, upon, pack.filter.scale()))
    }

    private fun isSingleActivity(pkg: String, user: UserHandle): Boolean =
        launcherActivities(pkg, user).size == 1

    /**
     * [pkg]'s launcher activities for [user], as All Apps lists them. The first stands for the app as a
     * whole: an activity that draws the app's own icon before one with an icon of its own, then by
     * component name, so the choice doesn't depend on the order the system lists them in.
     */
    private fun launcherActivities(pkg: String, user: UserHandle): List<ComponentName> =
        launcherActivities.getOrPut("${user.identifier}|$pkg") {
            (launcherApps?.getActivityList(pkg, user) ?: emptyList())
                .sortedWith(
                    compareBy(
                        { info ->
                            val icon = info.activityInfo.icon
                            if (icon == 0 || icon == info.applicationInfo.icon) 0 else 1
                        },
                        { info -> info.componentName.flattenToString() },
                    )
                )
                .map { it.componentName }
        }

    /** The launcher activity that stands for app [pkg] of [user], or null when it has none. */
    fun appComponent(pkg: String, user: UserHandle): ComponentName? =
        launcherActivities(pkg, user).firstOrNull()

    /**
     * Whose icon `/icon` draws for activity [component] outside the launcher (window headers, the
     * splash screen, the share sheet; ANAL-490):
     * - the activity itself when it has a choice of its own (`own` included, which ends the search)
     *   or is one of its app's launcher activities;
     * - else, with [inherit] (the activity draws its app's icon), the launcher activity that stands
     *   for the app ([appComponent]);
     * - else null: an activity with an icon of its own keeps it.
     */
    fun iconComponent(component: ComponentName, user: UserHandle, inherit: Boolean): ComponentName? {
        if (appIcon(component, user) != null) return component
        val activities = launcherActivities(component.packageName, user)
        return when {
            component in activities -> component
            inherit -> activities.firstOrNull()
            else -> null
        }
    }

    private fun picture(sha: String): Drawable? {
        if (!SHA256.matches(sha)) return null
        val file = File(picturesDir(), "$sha.png")
        val bitmap = if (file.isFile) BitmapFactory.decodeFile(file.path) else null
        return bitmap?.let { BitmapDrawable(context.resources, it) }
    }

    /**
     * What the icon cache adds to an app's state: the day, for an app the pack in use draws with a
     * calendar's day icons. Null for every other app, so their cache keys stay as they are.
     */
    @WorkerThread
    fun stateExtra(appInfo: ApplicationInfo): String? {
        val pkg = packInUse() ?: return null
        val pack = packs.get(pkg) ?: return null
        return if (pack.filter.hasCalendar(appInfo.packageName)) "day${today()}" else null
    }

    // ---- Package and day events -----------------------------------------------------------------

    private fun onPackageEvent(intent: Intent) {
        val pkg = intent.data?.schemeSpecificPart ?: return
        val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
        if (replacing && intent.action != Intent.ACTION_PACKAGE_REPLACED) return
        launcherActivities.keys.removeIf { it.endsWith("|$pkg") }
        packs.invalidate(pkg)
        val used = pkg == packInUse() || appIcons.values.any { it.startsWith("$PACK_PREFIX$pkg/") }
        if (used) {
            Log.i(TAG, "$pkg, an icon pack in use, was ${intent.action}; redrawing icons")
            bump()
        }
        if (intent.action != Intent.ACTION_PACKAGE_CHANGED) notifyObservers(PATH_ICON_PACKS, PATH_ICON_THEME)
    }

    /**
     * A new day changes a calendar the pack in use draws: the version is bumped, so the launcher
     * redraws it, and `/icon` and its observers move to the new day's icon.
     */
    private fun onDayChanged() {
        val day = today()
        if (day == lastDay) return
        lastDay = day
        val pkg = packInUse() ?: return
        val pack = packs.get(pkg) ?: return
        val drawsCalendar =
            launcherApps?.profiles?.any { user ->
                launcherApps.getActivityList(null, user).any {
                    pack.filter.hasCalendar(it.componentName.packageName)
                }
            } ?: false
        if (drawsCalendar) {
            Log.i(TAG, "a new day: $pkg draws a calendar; redrawing icons")
            bump()
        }
    }

    // ---- Storage --------------------------------------------------------------------------------

    private fun readAppIcons(): Map<String, String> =
        prefs.get(APP_ICONS).mapNotNull { entry ->
            val last = entry.lastIndexOf('|')
            if (last <= 0) null else entry.substring(0, last) to entry.substring(last + 1)
        }.filter { isAppIconValue(it.second) }.toMap()

    private fun picturesDir() = File(context.filesDir, PICTURES_DIR)

    private fun removeUnusedImages() {
        val used = appIcons.values.filter { it.startsWith(IMAGE_PREFIX) }.map { it.removePrefix(IMAGE_PREFIX) }.toSet()
        // Pictures no app uses any more; a .tmp is a picture still being written.
        picturesDir().listFiles()?.forEach { f ->
            if (f.name.endsWith(".png") && f.name.removeSuffix(".png") !in used) f.delete()
        }
    }

    companion object {
        private const val TAG = "OpenBookIcons"

        @JvmField val INSTANCE = DaggerSingletonObject(LauncherAppComponent::getOpenBookIcons)

        const val PACK_FACTORY_ID = "openbook-pack"
        const val STYLE_DEFAULT = "default"
        const val STYLE_MINIMAL = "minimal"
        const val STYLE_PACK_PREFIX = "pack:"
        const val UNCOVERED_BACKDROP = "backdrop"
        const val UNCOVERED_OWN = "own"
        const val PACK_PREFIX = "pack:"
        const val IMAGE_PREFIX = "image:"
        const val OWN = "own"

        const val PATH_ICON_PACKS = "/icon_packs"
        const val PATH_ICON_THEME = "/icon_theme"
        const val PATH_APP_ICONS = "/app_icons"
        const val PATH_ICON = "/icon"
        const val PATH_ICONS_VERSION = "/icons_version"

        private const val PICTURES_DIR = "openbook_app_icons"
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")

        private val ICONS_VERSION = nonRestorableItem("openbook_icons_version", 0L)
        private val UNCOVERED = nonRestorableItem("openbook_icon_pack_uncovered", UNCOVERED_BACKDROP)
        private val APP_ICONS = nonRestorableItem("openbook_app_icons", emptySet<String>())

        @JvmStatic
        fun uri(context: Context, path: String): Uri =
            Uri.parse("content://${context.packageName}.grid_control$path")

        /** Whether [value] is a well-formed choice for one app. */
        @JvmStatic
        fun isAppIconValue(value: String): Boolean =
            when {
                value == OWN -> true
                value.startsWith(IMAGE_PREFIX) -> SHA256.matches(value.removePrefix(IMAGE_PREFIX))
                value.startsWith(PACK_PREFIX) -> {
                    val parts = value.removePrefix(PACK_PREFIX).split('/')
                    parts.size == 2 && PACKAGE.matches(parts[0]) && AppFilter.drawableName(parts[1]) == parts[1]
                }
                else -> false
            }

        private fun key(component: ComponentName, user: UserHandle) =
            "${user.identifier}|${component.flattenToString()}"

        private fun today() = Calendar.getInstance().get(Calendar.DAY_OF_MONTH)

        @JvmStatic fun currentUser(): UserHandle = Process.myUserHandle()
    }
}

/**
 * Icon packs as icon themes: `openbook-pack:<package>` in [ThemePreference]. A pack has no theme
 * controller, since its icons are bitmaps; [OpenBookIcons] draws them through the icon provider.
 */
object IconPackThemeFactory : IconThemeFactory {
    override fun createController(themeId: String): IconThemeController? = null

    override fun logThemeEvent(themeId: String, logger: StatsLogger) {}
}
