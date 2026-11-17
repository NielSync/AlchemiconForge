package com.nielsync.forge.listing

import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.PackageManager.ResolveInfoFlags
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Process
import android.os.UserManager
import androidx.core.graphics.drawable.toBitmap
import com.nielsync.forge.util.ForgeLog

/**
 * Lists every launchable app and extracts its icon in one pass.
 *
 * Ported from the hardened Alembicons fork listing (proven on MIUI/HyperOS 15
 * and OneUI): guarded userProfiles, per-profile getActivityList try/catch,
 * per-app loadLabel/loadIcon try/catch, PackageManager fallback. One broken
 * app or inaccessible profile is skipped and logged - it can never leave the
 * pipeline silently empty.
 */
class AppLister(private val ctx: Context) {
    private val pm = ctx.packageManager

    fun list(): List<ForgeApp> {
        val userManager = ctx.getSystemService(Context.USER_SERVICE) as UserManager
        val launcherApps = ctx.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps

        val apps = mutableListOf<ForgeApp>()
        val seen = HashSet<Pair<String, String>>()

        val profiles = try {
            userManager.userProfiles
        } catch (e: Exception) {
            ForgeLog.error("Failed to read user profiles, falling back to calling user", e)
            listOf(Process.myUserHandle())
        }

        ForgeLog.debug("Listing installed apps across ${profiles.size} profile(s)")

        for (user in profiles) {
            // LauncherApps.getActivityList only catches RemoteException; an OEM
            // service can throw SecurityException for inaccessible profiles
            // (work profile, private space, MIUI clone users).
            val usrApps = try {
                launcherApps.getActivityList(null, user)
            } catch (e: Exception) {
                ForgeLog.error("getActivityList failed for user $user, skipping profile", e)
                null
            }

            if (usrApps.isNullOrEmpty()) {
                ForgeLog.debug("User $user: no launchable activities returned")
                continue
            }

            ForgeLog.debug("User $user: ${usrApps.size} launchable activities")

            for (entry in usrApps) {
                val app = try {
                    loadApp(
                        appName = entry.applicationInfo.loadLabel(pm).toString(),
                        packageName = entry.componentName.packageName,
                        activityName = entry.componentName.className,
                        icon = entry.applicationInfo.loadIcon(pm)
                    )
                } catch (e: Exception) {
                    ForgeLog.error("Failed to load ${entry.componentName}, skipping entry", e)
                    null
                } ?: continue

                val key = app.packageName to app.activityName
                if (seen.add(key)) {
                    apps.add(app)
                }
            }
        }

        if (apps.isEmpty()) {
            ForgeLog.error("LauncherApps returned no apps, falling back to PackageManager")
            apps.addAll(listFromPackageManager())
        }

        ForgeLog.debug("Installed apps listed: ${apps.size} (icons extracted)")
        return apps.sortedBy { it.appName.lowercase() }
    }

    private fun listFromPackageManager(): List<ForgeApp> {
        val launchIntent = Intent(Intent.ACTION_MAIN)
        launchIntent.addCategory(Intent.CATEGORY_LAUNCHER)

        val resolves = try {
            if (is33OrMore())
                pm.queryIntentActivities(launchIntent, PackageManager.ResolveInfoFlags.of(0))
            else
                pm.queryIntentActivities(launchIntent, 0)
        } catch (e: Exception) {
            ForgeLog.error("PackageManager fallback query failed", e)
            emptyList()
        }

        val apps = mutableListOf<ForgeApp>()
        val seen = HashSet<Pair<String, String>>()

        for (resolve in resolves) {
            val app = try {
                loadApp(
                    appName = resolve.loadLabel(pm).toString(),
                    packageName = resolve.activityInfo.packageName,
                    activityName = resolve.activityInfo.name,
                    icon = resolve.activityInfo.loadIcon(pm)
                )
            } catch (e: Exception) {
                ForgeLog.error("Fallback: failed to load ${resolve.activityInfo}, skipping entry", e)
                null
            } ?: continue

            val key = app.packageName to app.activityName
            if (seen.add(key)) {
                apps.add(app)
            }
        }

        ForgeLog.debug("PackageManager fallback listed: ${apps.size}")
        return apps
    }

    private fun loadApp(appName: String, packageName: String, activityName: String, icon: Drawable): ForgeApp {
        val bitmap = icon.toBitmap(maxDim = MAX_ICON_PX)
        return ForgeApp(appName, packageName, activityName, bitmap)
    }

    private fun Drawable.toBitmap(maxDim: Int): Bitmap {
        val w = if (intrinsicWidth > 0) intrinsicWidth else maxDim
        val h = if (intrinsicHeight > 0) intrinsicHeight else maxDim
        // Only shrink oversized icons - never upscale (keeps tracing on the
        // icon's native resolution, matching the validated on-device behavior).
        val scale = minOf(1F, maxDim / maxOf(w, h).toFloat())
        val targetW = (w * scale).toInt().coerceAtLeast(1)
        val targetH = (h * scale).toInt().coerceAtLeast(1)

        val base = if (w > 0 && h > 0) {
            toBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        } else {
            toBitmap(maxDim, maxDim, Bitmap.Config.ARGB_8888)
        }
        return base
    }

    companion object {
        const val MAX_ICON_PX = 256

        private fun is33OrMore(): Boolean {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        }
    }
}
