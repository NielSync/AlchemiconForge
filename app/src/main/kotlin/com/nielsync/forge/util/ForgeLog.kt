package com.nielsync.forge.util

import android.util.Log

/**
 * Single logcat tag for the whole app - every pipeline stage logs here, so
 * `adb logcat -s AlchemiconForge` tells the full story end to end.
 */
object ForgeLog {
    const val TAG = "AlchemiconForge"

    fun debug(message: String) {
        Log.d(TAG, message)
    }

    fun error(message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e(TAG, message, throwable)
        } else {
            Log.e(TAG, message)
        }
    }
}
