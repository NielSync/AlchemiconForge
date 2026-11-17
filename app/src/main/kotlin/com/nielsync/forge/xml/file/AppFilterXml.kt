package com.nielsync.forge.xml.file

import com.nielsync.forge.xml.XmlMemoryFile

/** appfilter.xml: component -> drawable mapping (ADW icon pack convention). */
class AppFilterXml : XmlMemoryFile() {
    init {
        initialize()
    }

    override fun initialize() {
        super.initialize()
        startTag("resources")
    }

    fun item(packageName: String, activityName: String, drawableName: String) {
        startTag("item")
        attribute("component", "ComponentInfo{${packageName}/${activityName}}")
        attribute("drawable", drawableName)
        endTag("item")
    }

    override fun readAndClose(): ByteArray {
        endTag("resources")
        return super.readAndClose()
    }
}
