package com.nielsync.forge.xml.file

import com.nielsync.forge.xml.XmlMemoryFile

/**
 * Vector drawable XML builder (ported from the Alembicons fork).
 *
 * Attribute value conventions match upstream's VectorExporter output, which
 * is proven to survive ResXmlDocument/ValueCoder compilation and inflation:
 * strokeLineJoin/strokeLineCap/fillType are emitted as enum ints ("0" =
 * miter/butt/nonZero - TypedArray parses string ints for enum attributes),
 * "@color/icon_color" compiles into a resource reference, and "#00000000"
 * compiles into a color int.
 */
class VectorXml : XmlMemoryFile() {
    private val androidNamespace = "http://schemas.android.com/apk/res/android"

    init {
        initialize()
    }

    override fun initialize() {
        super.initialize()
        namespace("android", androidNamespace)
        startTag("vector")
    }

    fun vectorSize(width: String, height: String, viewportWidth: Float, viewportHeight: Float) {
        attribute("width", width, androidNamespace)
        attribute("height", height, androidNamespace)
        attribute("viewportWidth", viewportWidth.toString(), androidNamespace)
        attribute("viewportHeight", viewportHeight.toString(), androidNamespace)
    }

    @Suppress("SameParameterValue")
    fun path(
        pathData: String,
        strokeLineJoin: String,
        strokeWidth: Float,
        fillColor: String,
        strokeColor: String,
        fillType: String,
        strokeLineCap: String,
        fillAlpha: Float,
        strokeAlpha: Float
    ) {
        startTag("path")
        attribute("pathData", pathData, androidNamespace)
        attribute("strokeLineJoin", strokeLineJoin, androidNamespace)
        attribute("strokeWidth", strokeWidth.toString(), androidNamespace)
        attribute("fillColor", fillColor, androidNamespace)
        attribute("strokeColor", strokeColor, androidNamespace)
        attribute("fillType", fillType, androidNamespace)
        attribute("strokeLineCap", strokeLineCap, androidNamespace)
        attribute("fillAlpha", fillAlpha.toString(), androidNamespace)
        attribute("strokeAlpha", strokeAlpha.toString(), androidNamespace)
        endTag("path")
    }

    override fun readAndClose(): ByteArray {
        endTag("vector")
        return super.readAndClose()
    }
}
