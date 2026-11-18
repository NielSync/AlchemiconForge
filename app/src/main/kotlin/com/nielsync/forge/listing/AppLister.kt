package com.nielsync.forge.listing

import android.content.Context
import android.content.Intent
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.PackageManager.ResolveInfoFlags
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.util.DisplayMetrics
import androidx.core.graphics.drawable.toBitmap
import com.nielsync.forge.util.ForgeLog

/**
 * Lists every launchable app and extracts its icon in one pass.
 *
 * Icons are loaded at HIGH DENSITY (XXXHIGH, 640dpi) via
 * [LauncherActivityInfo.getBadgedIcon] so the tracer sees 4-6px strokes
 * instead of 1px ones - at launcher-default density (~192px) thin outlines
 * disintegrate before k-means even runs (the round-3 on-device failures).
 * The grid keeps a small preview copy; [loadHighResIcon] re-loads the
 * high-density bitmap at generation time.
 *
 * Ported from the hardened Alembicons fork listing (proven on MIUI/HyperOS 15
 * and OneUI): guarded userProfiles, per-profile getActivityList try/catch,
 * per-app loadLabel/loadIcon try/catch, PackageManager fallback.
 */
class AppLister(private val ctx: Context) {
    private val pm = ctx.packageManager
    private val launcherInfoByActivity = HashMap<String, LauncherActivityInfo>()

    fun list(): List<ForgeApp> {
        val userManager = ctx.getSystemService(Context.USER_SERVICE) as UserManager
        val launcherApps = ctx.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps

        val apps = mutableListOf<ForgeApp>()
        val seen = HashSet<Pair<String, String>>()
        launcherInfoByActivity.clear()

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
                val key = entry.componentName.packageName to entry.componentName.className
                val app = try {
                    loadApp(
                        appName = entry.applicationInfo.loadLabel(pm).toString(),
                        packageName = entry.componentName.packageName,
                        activityName = entry.componentName.className,
                        icon = entry.getBadgedIcon(HIGH_DENSITY)
                    )
                } catch (e: Exception) {
                    ForgeLog.error("Failed to load ${entry.componentName}, skipping entry", e)
                    null
                } ?: continue

                if (seen.add(key)) {
                    launcherInfoByActivity[key.first + "/" + key.second] = entry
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

    /**
     * Re-loads the high-density icon for one app (used at generation time so
     * the tracer always works on the best available resolution).
     */
    fun loadHighResIcon(app: ForgeApp): Bitmap? {
        launcherInfoByActivity[app.packageName + "/" + app.activityName]?.let { entry ->
            return try {
                drawableToBitmap(entry.getBadgedIcon(HIGH_DENSITY), MAX_TRACE_PX)
            } catch (e: Exception) {
                ForgeLog.error("High-density icon reload failed for ${app.packageName}", e)
                null
            }
        }

        // PM fallback (apps listed through the fallback path).
        return try {
            val appInfo = pm.getApplicationInfo(app.packageName, 0)
            val res = pm.getResourcesForApplication(appInfo)
            val drawable = if (appInfo.icon != 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                res.getDrawableForDensity(appInfo.icon, DisplayMetrics.DENSITY_XXXHIGH, null)
                    ?: appInfo.loadIcon(pm)
            } else {
                appInfo.loadIcon(pm)
            }
            drawableToBitmap(drawable, MAX_TRACE_PX)
        } catch (e: Exception) {
            ForgeLog.error("PM high-density icon reload failed for ${app.packageName}", e)
            null
        }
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
        // Grid preview stays small; tracing re-loads the high-density icon.
        val preview = drawableToBitmap(icon, PREVIEW_PX)
        return ForgeApp(appName, packageName, activityName, preview)
    }

    private fun drawableToBitmap(drawable: Drawable, maxDim: Int): Bitmap {
        val w = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else maxDim
        val h = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else maxDim
        // Only shrink oversized icons - never upscale.
        val scale = minOf(1F, maxDim / maxOf(w, h).toFloat())
        val targetW = (w * scale).toInt().coerceAtLeast(1)
        val targetH = (h * scale).toInt().coerceAtLeast(1)

        return drawable.toBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
    }

    companion object {
        const val PREVIEW_PX = 128
        const val MAX_TRACE_PX = 512
        private val HIGH_DENSITY = DisplayMetrics.DENSITY_XXXHIGH

        private fun is33OrMore(): Boolean {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        }
    }
}
