package com.nielsync.forge.xml.file

import com.nielsync.forge.xml.XmlMemoryFile

/** adaptive-icon XML for the pack's themed icons. */
class AdaptiveIconXml : XmlMemoryFile() {
    private val androidNamespace = "http://schemas.android.com/apk/res/android"

    init {
        initialize()
    }

    override fun initialize() {
        super.initialize()
        namespace("android", androidNamespace)
        startTag("adaptive-icon")
    }

    fun foreground(drawableName: String) {
        startTag("foreground")
        attribute("drawable", "@drawable/${drawableName}_foreground", androidNamespace)
        endTag("foreground")
    }

    fun background(value: String) {
        startTag("background")
        attribute("drawable", value, androidNamespace)
        endTag("background")
    }

    /** Monochrome layer: lets stock launchers (Android 13+) theme the icon. */
    fun monochrome(drawableName: String) {
        startTag("monochrome")
        attribute("drawable", "@drawable/$drawableName", androidNamespace)
        endTag("monochrome")
    }

    override fun readAndClose(): ByteArray {
        endTag("adaptive-icon")
        return super.readAndClose()
    }
}
