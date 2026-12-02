/*
 * Copyright (C) 2023 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.launcher3.graphics

import android.Manifest.permission.BIND_WALLPAPER
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.android.launcher3.BuildConfig.APPLICATION_ID
import com.android.launcher3.R
import com.android.launcher3.dagger.LauncherComponentProvider.appComponent
import com.android.launcher3.openbook.iconpack.OpenBookIcons
import com.android.launcher3.util.ContentProviderProxy
import java.security.MessageDigest

/** Provider for various Launcher customizations exposed via a ContentProvider API */
class LauncherCustomizationProvider : ContentProviderProxy() {

    override fun getProxy(ctx: Context): ProxyProvider? {
        // Check if the caller has access
        enforceCallerPermission(ctx)
        return ctx.appComponent.gridCustomizationsProxy
    }

    // OpenBook: an app's chosen icon and the icon version are open to system apps as well, for the
    // window header, notifications, Settings and the share sheet (docs/theme-engine.md §6.1).
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        if (uri.path == OpenBookIcons.PATH_ICONS_VERSION) {
            val ctx = context ?: return null
            enforceSystemOrPermission(ctx)
            return ctx.appComponent.gridCustomizationsProxy.iconPaths.query(uri.path!!)
        }
        return super.query(uri, projection, selection, selectionArgs, sortOrder)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        if (uri.path == OpenBookIcons.PATH_ICON && mode == "r") enforceSystemOrPermission(ctx)
        else enforceCallerPermission(ctx)
        return ctx.appComponent.gridCustomizationsProxy.iconPaths.openFile(uri, mode) { png ->
            openPipeHelper(
                uri,
                "image/png",
                null,
                png,
                PipeDataWriter<ByteArray> { out, _, _, _, bytes ->
                    ParcelFileDescriptor.AutoCloseOutputStream(out).use { it.write(bytes) }
                },
            )
        }
    }

    private fun enforceSystemOrPermission(ctx: Context) {
        val uid = Binder.getCallingUid()
        // The app id is the uid within its user (UserHandle.PER_USER_RANGE).
        if (uid == Process.myUid() || uid % 100_000 < Process.FIRST_APPLICATION_UID) return
        // A caller from another user reached this user's provider through content://<user>@…, which
        // the system allows only with INTERACT_ACROSS_USERS: SystemUI drawing a second user's window.
        // Looking its packages up from this user would need INTERACT_ACROSS_USERS_FULL here.
        if (uid / 100_000 != Process.myUid() / 100_000) return
        val pm = ctx.packageManager
        val system =
            pm.getPackagesForUid(uid)?.any {
                try {
                    pm.getApplicationInfo(it, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
                } catch (e: PackageManager.NameNotFoundException) {
                    false
                }
            } ?: false
        if (!system) enforceCallerPermission(ctx)
    }

    private fun enforceCallerPermission(ctx: Context) {
        if (ctx.checkCallingPermission(BIND_WALLPAPER) == PackageManager.PERMISSION_GRANTED) return
        if (ctx.checkCallingPermission(PERM_GRID_CONTROL) == PackageManager.PERMISSION_GRANTED)
            return

        // Temporary change until the clients migrate to the new permission
        val source = callingAttributionSource?.packageName ?: throw genericAccessException()
        val signatures =
            ctx.packageManager.getPackageInfo(source, PackageManager.GET_SIGNATURES)?.signatures
                ?: throw genericAccessException()
        val signature =
            MessageDigest.getInstance("SHA-256")
                .apply { signatures.forEach { update(it.toByteArray()) } }
                .digest()
                .joinToString("") { String.format("%02x", it) }
        if (ctx.resources.getStringArray(R.array.grid_control_known_signers).contains(signature))
            return
        throw genericAccessException()
    }

    private fun genericAccessException() =
        SecurityException(
            "Permission Denial: opening provider com.android.launcher3.graphics.LauncherCustomizationProvider (pid=${Binder.getCallingPid()}, uid=${Binder.getCallingUid()}) requires $BIND_WALLPAPER or $PERM_GRID_CONTROL"
        )

    override fun getType(uri: Uri) = "vnd.android.cursor.dir/launcher_grid"

    companion object {

        private const val PERM_GRID_CONTROL = "$APPLICATION_ID.permission.GRID_CONTROL"
    }
}
