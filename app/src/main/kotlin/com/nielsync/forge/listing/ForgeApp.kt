package com.nielsync.forge.listing

import android.graphics.Bitmap
import java.text.Normalizer

/**
 * One launchable app with its extracted icon bitmap. The bitmap is the
 * extraction product: it is what the preview grid shows before any icon is
 * generated, and the input to both generation modes.
 */
data class ForgeApp(
    val appName: String,
    val packageName: String,
    val activityName: String,
    val icon: Bitmap
) {
    /** Drawable resource name inside the generated pack (dots -> underscores). */
    val fileName: String
        get() = packageName.replace('.', '_')

    private val normalizedName: String
        get() = Normalizer.normalize(appName, Normalizer.Form.NFD).replace("\\p{Mn}+".toRegex(), "")
}
