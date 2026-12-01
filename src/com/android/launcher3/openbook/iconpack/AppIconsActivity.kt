/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.android.launcher3.R
import com.android.launcher3.dagger.LauncherComponentProvider.appComponent
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.OWN
import com.android.launcher3.openbook.iconpack.OpenBookIcons.Companion.PACK_PREFIX
import com.android.launcher3.util.Executors.MAIN_EXECUTOR
import com.android.launcher3.util.Executors.THREAD_POOL_EXECUTOR

/**
 * Home settings › Icons › One app's icon: the person's apps, a mark on those changed, and for one app
 * the theme's icon, its own, any installed pack's icon, or a picture.
 */
class AppIconsActivity : Activity() {

    private val paths by lazy { appComponent.gridCustomizationsProxy.iconPaths }
    private val icons by lazy { paths.icons }
    private val user = Process.myUserHandle()
    private lateinit var list: ListView
    private var apps: List<App> = emptyList()
    private var pickingFor: ComponentName? = null

    private class App(val component: ComponentName, val label: String, val icon: Bitmap?, val changed: Boolean)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.openbook_app_icon_header)
        list = ListView(this).apply { fitsSystemWindows = true }
        list.setOnItemClickListener { _, _, position, _ -> if (position > 0) choose(apps[position - 1]) }
        list.addHeaderView(
            TextView(this).apply {
                setText(R.string.openbook_app_icon_note)
                setTextAppearance(android.R.style.TextAppearance_Material_Caption)
                setPadding(dp(24), dp(16), dp(24), dp(8))
            },
            null,
            false,
        )
        setContentView(list)
        savedInstanceState?.getString(KEY_PICKING)?.let { pickingFor = ComponentName.unflattenFromString(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pickingFor?.let { outState.putString(KEY_PICKING, it.flattenToString()) }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        THREAD_POOL_EXECUTOR.execute {
            val la = getSystemService(LauncherApps::class.java)!!
            val size = dp(40)
            val loaded =
                la.getActivityList(null, user).sortedBy { it.label.toString().lowercase() }.map {
                    App(
                        it.componentName,
                        it.label.toString(),
                        paths.render(it.componentName, user, size, null, icons.style()),
                        icons.appIcon(it.componentName, user) != null,
                    )
                }
            MAIN_EXECUTOR.execute {
                if (isDestroyed) return@execute
                apps = loaded
                list.adapter = AppsAdapter(loaded)
            }
        }
    }

    private fun choose(app: App) {
        THREAD_POOL_EXECUTOR.execute {
            val packs = icons.packs.installedPackages().mapNotNull { icons.packs.get(it) }.sortedBy { it.title.toString().lowercase() }
            MAIN_EXECUTOR.execute {
                if (isDestroyed) return@execute
                val labels =
                    listOf(getString(R.string.openbook_app_icon_theme), getString(R.string.openbook_app_icon_own)) +
                        packs.map { getString(R.string.openbook_app_icon_from_pack, it.title) } +
                        getString(R.string.openbook_app_icon_picture)
                AlertDialog.Builder(this)
                    .setTitle(app.label)
                    .setItems(labels.toTypedArray()) { _, which ->
                        when {
                            which == 0 -> set(app.component, null)
                            which == 1 -> set(app.component, OWN)
                            which - 2 < packs.size -> pickFromPack(app, packs[which - 2])
                            else -> pickPicture(app.component)
                        }
                    }
                    .show()
            }
        }
    }

    private fun set(component: ComponentName, value: String?) {
        THREAD_POOL_EXECUTOR.execute {
            icons.setAppIcon(component, user, value)
            MAIN_EXECUTOR.execute { if (!isDestroyed) reload() }
        }
    }

    private fun pickPicture(component: ComponentName) {
        pickingFor = component
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"),
            REQUEST_PICTURE,
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val component = pickingFor ?: return
        val uri = data?.data
        if (requestCode != REQUEST_PICTURE || resultCode != RESULT_OK || uri == null) return
        pickingFor = null
        THREAD_POOL_EXECUTOR.execute {
            val value =
                try {
                    contentResolver.openInputStream(uri)?.use { icons.setAppPicture(component, user, it) }
                } catch (e: Exception) {
                    null
                }
            MAIN_EXECUTOR.execute {
                if (isDestroyed) return@execute
                if (value == null) {
                    Toast.makeText(this, R.string.openbook_app_icon_picture_refused, Toast.LENGTH_LONG).show()
                }
                reload()
            }
        }
    }

    /** A search field over the pack's icons and a grid of them. */
    private fun pickFromPack(app: App, pack: IconPackStore.IconPack) {
        val density = resources.displayMetrics.densityDpi
        val cache = LruCache<String, Drawable>(200)
        var shown = pack.catalog
        lateinit var dialog: AlertDialog
        val adapter =
            object : BaseAdapter() {
                override fun getCount() = shown.size

                override fun getItem(position: Int) = shown[position]

                override fun getItemId(position: Int) = position.toLong()

                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val view = (convertView as? ImageView) ?: ImageView(parent.context).apply {
                        layoutParams = ViewGroup.LayoutParams(dp(56), dp(56))
                        setPadding(dp(6), dp(6), dp(6), dp(6))
                    }
                    val name = shown[position]
                    view.tag = name
                    view.contentDescription = name.replace('_', ' ')
                    val cached = cache.get(name)
                    view.setImageDrawable(cached)
                    if (cached == null) {
                        THREAD_POOL_EXECUTOR.execute {
                            val d = pack.load(name, density) ?: return@execute
                            MAIN_EXECUTOR.execute {
                                cache.put(name, d)
                                if (view.tag == name) view.setImageDrawable(d)
                            }
                        }
                    }
                    return view
                }
            }
        val grid =
            GridView(this).apply {
                numColumns = GridView.AUTO_FIT
                columnWidth = dp(56)
                gravity = Gravity.CENTER
                this.adapter = adapter
                setOnItemClickListener { _, _, position, _ ->
                    set(app.component, "$PACK_PREFIX${pack.packageName}/${shown[position]}")
                    dialog.dismiss()
                }
            }
        val search =
            EditText(this).apply {
                setHint(R.string.openbook_app_icon_search)
                isSingleLine = true
                addTextChangedListener(
                    object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}

                        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}

                        override fun afterTextChanged(s: Editable?) {
                            val q = s.toString().trim().lowercase().replace(' ', '_')
                            shown = if (q.isEmpty()) pack.catalog else pack.catalog.filter { it.lowercase().contains(q) }
                            adapter.notifyDataSetChanged()
                        }
                    }
                )
            }
        val body =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(8), dp(16), 0)
                addView(search)
                addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)))
            }
        dialog =
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.openbook_app_icon_from_pack, pack.title))
                .setView(body)
                .setNegativeButton(android.R.string.cancel, null)
                .show()
    }

    private inner class AppsAdapter(private val items: List<App>) : BaseAdapter() {
        override fun getCount() = items.size

        override fun getItem(position: Int) = items[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val app = items[position]
            return LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(24), dp(8), dp(24), dp(8))
                addView(ImageView(context).apply { setImageBitmap(app.icon) }, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(16), 0, 0, 0)
                        addView(
                            TextView(context).apply {
                                text = app.label
                                setTextAppearance(android.R.style.TextAppearance_Material_Subhead)
                            }
                        )
                        if (app.changed) {
                            addView(
                                TextView(context).apply {
                                    // The dot marks a changed app, as in OpenBook Themes.
                                    text = "● " + getString(R.string.openbook_app_icon_changed)
                                    setTextAppearance(android.R.style.TextAppearance_Material_Body1)
                                    alpha = 0.7f
                                }
                            )
                        }
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
        }
    }

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val REQUEST_PICTURE = 1
        private const val KEY_PICKING = "picking"
    }
}
