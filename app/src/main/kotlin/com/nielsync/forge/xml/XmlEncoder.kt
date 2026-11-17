package com.nielsync.forge.xml

import android.util.Xml
import com.reandroid.archive.ByteInputSource
import com.reandroid.arsc.chunk.PackageBlock
import com.reandroid.arsc.chunk.xml.ResXmlDocument
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream

/**
 * Compiles plain-text XML into Android binary XML for the pack being built
 * (ported from the Alembicons fork; ResXmlDocument parses "@color/..." style
 * strings into proper resource references via ARSCLib's ValueCoder).
 */
class XmlEncoder(private val packageBlock: PackageBlock) {
    fun encodeToSource(xmlFile: XmlMemoryFile, name: String): ByteInputSource {
        return encodeToSource(xmlFile.getBytes(), name)
    }

    /** Compiles raw UTF-8 XML bytes (e.g. template files shipped in assets). */
    fun encodeToSource(bytes: ByteArray, name: String): ByteInputSource {
        return ByteInputSource(encode(bytes), name)
    }

    private fun encode(bytes: ByteArray): ByteArray {
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")

        return encode(parser)
    }

    private fun encode(parser: XmlPullParser): ByteArray {
        val doc = ResXmlDocument()
        doc.packageBlock = packageBlock
        doc.parse(parser)

        return doc.bytes
    }
}
