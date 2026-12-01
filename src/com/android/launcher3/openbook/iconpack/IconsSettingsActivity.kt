/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Process
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import com.android.launcher3.R
import com.android.launcher3.dagger.LauncherComponentProvider.appComponent
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.STYLE_DEFAULT
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.STYLE_PACK_PREFIX
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.UNCOVERED_BACKDROP
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.UNCOVERED_OWN
import com.android.launcher3.util.Executors.MAIN_EXECUTOR
import com.android.launcher3.util.Executors.THREAD_POOL_EXECUTOR

/**
 * Home settings › Icons: a plain picker for an icon pack, how it draws the apps it doesn't cover,
 * and one app's icon. OpenBook Themes is the full editor; this lets the launcher's part be used and
 * checked on its own. Every choice goes through [OpenBookIcons], as the provider's do.
 */
class IconsSettingsActivity : Activity() {

    private lateinit var content: LinearLayout
    private val paths by lazy { appComponent.gridCustomizationsProxy.iconPaths }
    private val icons by lazy { paths.icons }

    /** What one screen shows, read off the main thread. */
    private class PackRow(
        val pkg: String,
        val title: String,
        val covered: Int,
        val total: Int,
        val hasBackdrop: Boolean,
        val previews: List<Bitmap>,
    )

    private class State(
        val style: String,
        val uncovered: String,
        val packs: List<PackRow>,
        val missingPack: String?,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(
            ScrollView(this).apply {
                fitsSystemWindows = true
                addView(content)
            }
        )
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        THREAD_POOL_EXECUTOR.execute {
            val state = readState()
            MAIN_EXECUTOR.execute { if (!isDestroyed) show(state) }
        }
    }

    private fun readState(): State {
        val user = Process.myUserHandle()
        val launcherApps = getSystemService(LauncherApps::class.java)!!
        val apps =
            launcherApps.getActivityList(null, user).sortedBy { it.label.toString().lowercase() }
        val components = apps.map { it.componentName }
        val size = dp(36)
        val rows =
            icons.packs.installedPackages().mapNotNull { icons.packs.get(it) }.map { pack ->
                // Four of the person's apps as the pack draws them, those it covers first.
                val day = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_MONTH)
                val sample =
                    components.sortedBy { pack.drawableNameFor(it, true, day) == null }.take(4)
                PackRow(
                    pack.packageName,
                    pack.title.toString(),
                    paths.coverage(pack, components),
                    components.size,
                    pack.filter.hasBackdrop(),
                    sample.mapNotNull {
                        paths.render(it, user, size, null, STYLE_PACK_PREFIX + pack.packageName)
                    },
                )
            }.sortedBy { it.title.lowercase() }
        val inUse = icons.packInUse()
        return State(
            icons.style(),
            icons.uncovered(),
            rows,
            inUse?.takeIf { pkg -> rows.none { it.pkg == pkg } },
        )
    }

    private fun show(state: State) {
        content.removeAllViews()
        header(R.string.openbook_icon_pack_header)
        val packInUse = state.style.takeIf { it.startsWith(STYLE_PACK_PREFIX) }
        radioRow(
            getString(R.string.openbook_icon_pack_none),
            getString(R.string.openbook_icon_pack_none_summary),
            checked = packInUse == null,
        ) {
            choose { icons.setStyle(STYLE_DEFAULT) }
        }
        state.missingPack?.let {
            radioRow(it, getString(R.string.openbook_icon_pack_missing), checked = true) {}
        }
        state.packs.forEach { row ->
            radioRow(
                row.title,
                getString(R.string.openbook_icon_pack_coverage, row.covered, row.total),
                checked = packInUse == STYLE_PACK_PREFIX + row.pkg,
                previews = row.previews,
            ) {
                choose { icons.setStyle(STYLE_PACK_PREFIX + row.pkg) }
            }
        }
        note(R.string.openbook_icon_pack_note)

        val current = state.packs.firstOrNull { STYLE_PACK_PREFIX + it.pkg == packInUse }
        if (current != null) {
            header(R.string.openbook_uncovered_header)
            radioRow(
                getString(R.string.openbook_uncovered_backdrop),
                if (current.hasBackdrop) null else getString(R.string.openbook_uncovered_no_backdrop),
                checked = state.uncovered == UNCOVERED_BACKDROP && current.hasBackdrop,
                enabled = current.hasBackdrop,
            ) {
                choose { icons.setUncovered(UNCOVERED_BACKDROP) }
            }
            radioRow(
                getString(R.string.openbook_uncovered_own),
                null,
                checked = state.uncovered == UNCOVERED_OWN || !current.hasBackdrop,
            ) {
                choose { icons.setUncovered(UNCOVERED_OWN) }
            }
        }

        header(R.string.openbook_app_icon_header)
        textRow(
            getString(R.string.openbook_app_icon_header),
            getString(R.string.openbook_app_icon_summary),
        ) {
            startActivity(Intent(this, AppIconsActivity::class.java))
        }
    }

    private fun choose(action: () -> Unit) {
        THREAD_POOL_EXECUTOR.execute {
            action()
            MAIN_EXECUTOR.execute { if (!isDestroyed) reload() }
        }
    }

    // ---- Plain views ----------------------------------------------------------------------------

    private fun header(text: Int) {
        content.addView(
            TextView(this).apply {
                setText(text)
                setTextAppearance(android.R.style.TextAppearance_Material_Body2)
                setTextColor(themeColor(android.R.attr.colorAccent))
                setPadding(dp(24), dp(24), dp(24), dp(8))
            }
        )
    }

    private fun note(text: Int) {
        content.addView(
            TextView(this).apply {
                setText(text)
                setTextAppearance(android.R.style.TextAppearance_Material_Caption)
                setPadding(dp(24), dp(4), dp(24), dp(8))
            }
        )
    }

    private fun radioRow(
        title: String,
        summary: String?,
        checked: Boolean,
        enabled: Boolean = true,
        previews: List<Bitmap> = emptyList(),
        onClick: () -> Unit,
    ) {
        val radio =
            RadioButton(this).apply {
                isChecked = checked
                isClickable = false
                isFocusable = false
                this.isEnabled = enabled
            }
        content.addView(row(title, summary, radio, previews, enabled, onClick))
    }

    private fun textRow(title: String, summary: String?, onClick: () -> Unit) {
        content.addView(row(title, summary, null, emptyList(), true, onClick))
    }

    private fun row(
        title: String,
        summary: String?,
        start: View?,
        previews: List<Bitmap>,
        enabled: Boolean,
        onClick: () -> Unit,
    ): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(16), dp(8), dp(24), dp(8))
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.5f
            background = getDrawable(themeResource(android.R.attr.selectableItemBackground))
            if (enabled) setOnClickListener { onClick() }
            start?.let { addView(it) }
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), 0, dp(8), 0)
                    addView(
                        TextView(context).apply {
                            text = title
                            setTextAppearance(android.R.style.TextAppearance_Material_Subhead)
                        }
                    )
                    summary?.let {
                        addView(
                            TextView(context).apply {
                                text = it
                                setTextAppearance(android.R.style.TextAppearance_Material_Body1)
                                alpha = 0.7f
                            }
                        )
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            previews.forEach { bitmap ->
                addView(
                    ImageView(context).apply { setImageBitmap(bitmap) },
                    LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(6) },
                )
            }
        }

    private fun Context.dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics)
            .toInt()

    private fun themeResource(attr: Int) =
        TypedValue().also { theme.resolveAttribute(attr, it, true) }.resourceId

    private fun themeColor(attr: Int) =
        TypedValue().also { theme.resolveAttribute(attr, it, true) }.data
}
