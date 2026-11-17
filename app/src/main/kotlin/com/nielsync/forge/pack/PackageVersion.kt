package com.nielsync.forge.pack

import android.os.Build

/** SDK checks used by the pack builder (trimmed port). */
object PackageVersion {
    fun is28OrMore(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
    fun is29OrMore(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    fun is30OrMore(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
}
