package com.nielsync.forge.xml.file

import com.nielsync.forge.xml.XmlMemoryFile

/** drawable.xml: the pack's drawable catalog (ADW icon pack convention). */
class DrawableXml : XmlMemoryFile() {
    init {
        initialize()
    }

    override fun initialize() {
        super.initialize()
        startTag("resources")
        startTag("version")
        text("1")
        endTag("version")
        startTag("category")
        attribute("title", "All Apps")
        endTag("category")
    }

    fun item(drawableName: String) {
        startTag("item")
        attribute("drawable", drawableName)
        endTag("item")
    }

    override fun readAndClose(): ByteArray {
        endTag("resources")
        return super.readAndClose()
    }
}
