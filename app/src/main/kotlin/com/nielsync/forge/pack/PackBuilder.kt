package com.nielsync.forge.pack

import android.content.Context
import android.content.pm.PackageManager
import com.nielsync.forge.trace.TracedResult
import com.nielsync.forge.util.ForgeLog
import com.nielsync.forge.xml.XmlEncoder
import com.nielsync.forge.xml.file.AdaptiveIconXml
import com.nielsync.forge.xml.file.AppFilterXml
import com.nielsync.forge.xml.file.DrawableXml
import com.nielsync.forge.xml.file.LayoutXml
import com.nielsync.forge.xml.file.VectorXml
import app.revanced.library.ApkUtils
import com.reandroid.apk.ApkModule
import com.reandroid.archive.ByteInputSource
import com.reandroid.arsc.chunk.PackageBlock
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import com.reandroid.arsc.chunk.xml.ResXmlElement
import com.reandroid.arsc.coder.ValueCoder
import com.reandroid.arsc.value.Entry
import com.reandroid.arsc.value.ValueType
import com.reandroid.dex.model.DexFile
import com.reandroid.dex.sections.SectionType
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.zip.ZipFile

/**
 * Builds, self-checks, signs and returns the generated icon pack APK -
 * straight-line port of the Alembicons fork's proven IconPackBuilder
 * (ARSCLib builds resources.arsc + manifest from scratch; ReVanced ApkUtils
 * signs with an auto-created keystore persisted in filesDir so regenerated
 * packs update in place).
 *
 * There is no configuration layer here: every entry passed in is traced
 * already, so the empty-pack failure mode that broke Alembicons on-device
 * (per-app Source/ImageModifier defaulting to None) cannot exist.
 */
class PackBuilder(
    private val ctx: Context,
    private val entries: List<PackEntry>
) {
    data class PackEntry(
        val packageName: String,
        val activityName: String,
        val traced: TracedResult
    )

    data class BuildResult(
        val apk: File,
        val iconCount: Int,
        val sizeBytes: Long,
        val versionCode: Long
    )

    private val apkDir = ctx.cacheDir.resolve("apk")
    private val unsignedApk = apkDir.resolve("app-release-unsigned.apk")
    private val signedApk = apkDir.resolve("app-release.apk")
    private val keyStoreFile = ctx.filesDir.resolve("alchemiconforge.keystore")

    private val iconPackName = "com.nielsync.alchemiconforge.pack"
    private val frameworkVersion = 34
    private val minSdkVersion = 26

    fun buildAndSign(onProgress: (String) -> Unit): BuildResult {
        if (entries.isEmpty()) {
            throw IllegalStateException("No traced icons selected - refusing to build an empty pack")
        }

        apkDir.mkdirs()

        val apkModule = ApkModule()
        val tableBlock = TableBlock()
        val manifest = AndroidManifestBlock()

        apkModule.tableBlock = tableBlock
        apkModule.setManifest(manifest)

        onProgress("Initializing framework")
        val framework = apkModule.initializeAndroidFramework(frameworkVersion)
        val packageBlock = tableBlock.newPackage(0x7f, iconPackName)

        val installedVersion = getInstalledVersion()
        val installedVersionCode = installedVersion?.versionCode ?: 0L
        val newVersion = Version(installedVersionCode + 1, 0)

        onProgress("Generating manifest")
        manifest.packageName = iconPackName
        manifest.versionCode = newVersion.versionCode.toInt()
        manifest.versionName = newVersion.versionName
        manifest.compileSdkVersion = framework.versionCode
        manifest.compileSdkVersionCodename = framework.versionName
        manifest.platformBuildVersionCode = framework.versionCode
        manifest.platformBuildVersionName = framework.versionName

        setSdkVersions(manifest.manifestElement, minSdkVersion, framework.versionCode)
        manifest.setApplicationLabel("Alchemicon Forge Pack")

        createMainActivity(manifest)

        insertIconPackAppIcons(apkModule, packageBlock, manifest)

        // Stroke/background colors for the themed icons. The v31 variants
        // resolve to the system accent colors on Android 12+.
        createColorResource(packageBlock, "icon_color", "#FFFFFF")
        createColorResource(packageBlock, "icon_background_color", "#000000")
        createRefColor31Resource(packageBlock, "icon_color", "@android:color/system_accent1_100")
        createRefColor31Resource(packageBlock, "icon_background_color", "@android:color/system_accent1_800")

        onProgress("Exporting icons")
        val drawableXml = DrawableXml()
        val appfilterXml = AppFilterXml()
        val exportedNames = mutableListOf<String>()
        var exported = 0

        for (entry in entries) {
            val fileName = entry.packageName.replace('.', '_')

            // One broken icon must not abort the whole pack build.
            try {
                val traced = entry.traced

                val vectorXml = VectorXml()
                vectorXml.vectorSize(
                    "${traced.width}dp",
                    "${traced.height}dp",
                    traced.width.toFloat(),
                    traced.height.toFloat()
                )
                vectorXml.path(
                    traced.toPathData(),
                    "0",                     // miter join
                    traced.strokeWidth,
                    "#00000000",             // fill none
                    "@color/icon_color",     // themed stroke (accent on 12+)
                    "0",                     // nonZero fill type
                    "0",                     // butt cap
                    1.0F,
                    1.0F
                )
                createXmlDrawableResource(apkModule, packageBlock, vectorXml, fileName + "_foreground")

                val adaptive = AdaptiveIconXml()
                adaptive.foreground(fileName)
                adaptive.background("@color/icon_background_color")
                createXmlDrawableResource(apkModule, packageBlock, adaptive, fileName)

                drawableXml.item(fileName)
                appfilterXml.item(entry.packageName, entry.activityName, fileName)
                exportedNames.add(fileName)
                exported++
            } catch (e: Exception) {
                ForgeLog.error("Failed to export icon of ${entry.packageName}, skipping app in pack", e)
            }
        }

        if (exported == 0) {
            throw IllegalStateException("No icons could be exported - pack would be empty")
        }

        apkModule.add(ByteInputSource(drawableXml.getBytes(), "assets/drawable.xml"))
        apkModule.add(ByteInputSource(appfilterXml.getBytes(), "assets/appfilter.xml"))

        createXmlResource(apkModule, packageBlock, drawableXml, "drawable")
        createXmlResource(apkModule, packageBlock, appfilterXml, "appfilter")

        onProgress("Building APK")
        val layout = createXmlLayoutResource(apkModule, packageBlock, createLayout(), "main_activity")

        buildDex(apkModule, layout.resourceId)
        apkModule.uncompressedFiles.addCommonExtensions()
        apkModule.writeApk(unsignedApk)

        onProgress("Signing APK")
        signApk(unsignedApk, signedApk)

        onProgress("Verifying pack")
        verifyPack(signedApk, exportedNames)

        ForgeLog.debug("Pack built: $exported icons, ${signedApk.length()} bytes, versionCode ${newVersion.versionCode}")
        onProgress("Done")

        return BuildResult(signedApk, exported, signedApk.length(), newVersion.versionCode)
    }

    private fun setSdkVersions(manifest: ResXmlElement, minSdkVersion: Int, targetSdkVersion: Int) {
        val useSdk = manifest.createChildElement(AndroidManifestBlock.TAG_uses_sdk)

        val minSdk = useSdk.getOrCreateAndroidAttribute(
            AndroidManifestBlock.NAME_minSdkVersion,
            AndroidManifestBlock.ID_minSdkVersion
        )
        minSdk.setTypeAndData(ValueType.DEC, minSdkVersion)

        val targetSdk = useSdk.getOrCreateAndroidAttribute(
            AndroidManifestBlock.NAME_targetSdkVersion,
            AndroidManifestBlock.ID_targetSdkVersion
        )
        targetSdk.setTypeAndData(ValueType.DEC, targetSdkVersion)
    }

    private fun createMainActivity(manifest: AndroidManifestBlock) {
        val application = manifest.orCreateApplicationElement
        val activity = application.createChildElement(AndroidManifestBlock.TAG_activity)

        createIntentFilter(activity, arrayOf(AndroidManifestBlock.VALUE_android_intent_action_MAIN), arrayOf("android.intent.category.LAUNCHER"))
        createIntentFilter(activity, arrayOf("org.adw.launcher.THEMES"), arrayOf("android.intent.category.DEFAULT")) //ADW Launcher
        createIntentFilter(activity, arrayOf("org.adw.launcher.icons.ACTION_PICK_ICON"), arrayOf("android.intent.category.DEFAULT")) //ADW Launcher Custom Icon Picker
        createIntentFilter(activity, arrayOf(AndroidManifestBlock.VALUE_android_intent_action_MAIN), arrayOf("com.anddoes.launcher.THEME")) //Apex Launcher
        createIntentFilter(activity, arrayOf(AndroidManifestBlock.VALUE_android_intent_action_MAIN, "com.gau.go.launcherex.theme"), arrayOf("android.intent.category.DEFAULT")) //GO Launcher
        createIntentFilter(activity, arrayOf("com.dlto.atom.launcher.THEME"), emptyArray()) //Atom Launcher
        createIntentFilter(activity, arrayOf("com.phonemetra.turbo.launcher.icons.ACTION_PICK_ICON"), arrayOf("android.intent.category.DEFAULT")) //Turbo Launcher Custom Icon Picker
        createIntentFilter(activity, arrayOf("com.gridappsinc.launcher.theme.apk_action"), arrayOf("android.intent.category.DEFAULT")) //Nine Launcher
        createIntentFilter(activity, arrayOf("com.motorola.launcher.ACTION_ICON_PACK", "com.motorola.launcher3.ICON_PACK_CHANGED"), arrayOf("android.intent.category.DEFAULT")) //Moto Launcher
        createIntentFilter(activity, arrayOf("ch.deletescape.lawnchair.ICONPACK"), arrayOf("ch.deletescape.lawnchair.PICK_ICON")) //Lawnchair
        createIntentFilter(activity, arrayOf("com.novalauncher.THEME"), arrayOf("com.novalauncher.category.CUSTOM_ICON_PICKER")) //Nova Launcher Custom Icon Picker
        createIntentFilter(activity, arrayOf(AndroidManifestBlock.VALUE_android_intent_action_MAIN, "home.solo.launcher.free.THEMES", "home.solo.launcher.free.ACTION_ICON"), emptyArray()) //Solo Launcher
        createIntentFilter(activity, arrayOf(AndroidManifestBlock.VALUE_android_intent_action_MAIN, "com.lge.launcher2.THEME"), arrayOf("android.intent.category.DEFAULT")) //LG Home
        createIntentFilter(activity, arrayOf("net.oneplus.launcher.icons.ACTION_PICK_ICON"), arrayOf("android.intent.category.DEFAULT")) //OnePlus Launcher
        createIntentFilter(activity, arrayOf("com.spocky.projengmenu.icons.ACTION_PICK_ICON"), arrayOf("android.intent.category.DEFAULT")) //Projectivy Launcher
        createIntentFilter(activity, arrayOf("com.tsf.shell.themes"), arrayOf("android.intent.category.DEFAULT")) //TSF Shell
        createIntentFilter(activity, arrayOf("ginlemon.smartlauncher.THEMES"), arrayOf("android.intent.category.DEFAULT")) //Smart Launcher
        createIntentFilter(activity, arrayOf("com.sonymobile.home.ICON_PACK"), arrayOf("android.intent.category.DEFAULT")) //Sony Launcher
        createIntentFilter(activity, arrayOf("com.gau.go.launcherex.theme", "com.zeroteam.zerolauncher.theme", AndroidManifestBlock.VALUE_android_intent_action_MAIN), emptyArray()) //GO Launcher & Zero Launcher
        createIntentFilter(activity, arrayOf("jp.co.a_tm.android.launcher.icons.ACTION_PICK_ICON"), arrayOf("android.intent.category.DEFAULT")) //+HOME Icon Picker
        createIntentFilter(activity, arrayOf(AndroidManifestBlock.VALUE_android_intent_action_MAIN, "com.vivid.launcher.theme"), arrayOf("android.intent.category.DEFAULT")) //V Launcher

        val activityName = activity.getOrCreateAndroidAttribute(
            AndroidManifestBlock.NAME_name,
            AndroidManifestBlock.ID_name
        )
        activityName.valueAsString = "$iconPackName.MainActivity"

        val exported = activity.getOrCreateAndroidAttribute(
            AndroidManifestBlock.NAME_exported,
            AndroidManifestBlock.ID_exported
        )
        exported.valueAsBoolean = true
    }

    private fun createIntentFilter(activity: ResXmlElement, actions: Array<String>, categories: Array<String>) {
        val intentFilter = activity.createChildElement(AndroidManifestBlock.TAG_intent_filter)

        for (actionValue in actions) {
            val action = intentFilter.createChildElement(AndroidManifestBlock.TAG_action)
            val attribute = action.getOrCreateAndroidAttribute(
                AndroidManifestBlock.NAME_name,
                AndroidManifestBlock.ID_name
            )
            attribute.valueAsString = actionValue
        }

        for (categoryValue in categories) {
            val category = intentFilter.createChildElement(AndroidManifestBlock.TAG_category)
            val attribute = category.getOrCreateAndroidAttribute(
                AndroidManifestBlock.NAME_name,
                AndroidManifestBlock.ID_name
            )
            attribute.valueAsString = categoryValue
        }
    }

    private fun createXmlLayoutResource(apkModule: ApkModule, packageBlock: PackageBlock, xmlFile: LayoutXml, name: String): Entry {
        val resPath = "res/${name}.xml"
        val xmlEncoder = XmlEncoder(packageBlock)

        val res = packageBlock.getOrCreate("", "layout", name)
        res.setValueAsString(resPath)

        apkModule.add(xmlEncoder.encodeToSource(xmlFile, resPath))
        return res
    }

    private fun createXmlResource(apkModule: ApkModule, packageBlock: PackageBlock, xmlFile: com.nielsync.forge.xml.XmlMemoryFile, name: String) {
        val resPath = "res/${name}.xml"
        val xmlEncoder = XmlEncoder(packageBlock)

        val res = packageBlock.getOrCreate("", "xml", name)
        res.setValueAsString(resPath)

        apkModule.add(xmlEncoder.encodeToSource(xmlFile, resPath))
    }

    private fun createXmlDrawableResource(apkModule: ApkModule, packageBlock: PackageBlock, xmlFile: com.nielsync.forge.xml.XmlMemoryFile, name: String, qualifier: String = "", type: String = "drawable"): Entry {
        val resPath = "res/${name}.xml"
        val xmlEncoder = XmlEncoder(packageBlock)

        val res = packageBlock.getOrCreate(qualifier, type, name)
        res.setValueAsString(resPath)

        apkModule.add(xmlEncoder.encodeToSource(xmlFile, resPath))
        return res
    }

    private fun createRawXmlResource(apkModule: ApkModule, packageBlock: PackageBlock, bytes: ByteArray, name: String, qualifier: String = "", type: String = "drawable"): Entry {
        val resPath = "res/${name}.xml"
        val xmlEncoder = XmlEncoder(packageBlock)

        val res = packageBlock.getOrCreate(qualifier, type, name)
        res.setValueAsString(resPath)

        apkModule.add(xmlEncoder.encodeToSource(bytes, resPath))
        return res
    }

    private fun createColorResource(packageBlock: PackageBlock, name: String, color: String) {
        val res = packageBlock.getOrCreate("", "color", name)
        val coder = ValueCoder.encode(color)
        res.setValueAsRaw(coder.valueType, coder.value)
    }

    private fun createRefColor31Resource(packageBlock: PackageBlock, name: String, reference: String) {
        val res = packageBlock.getOrCreate("v31", "color", name)
        val coder = ValueCoder.encodeReference(packageBlock, reference)
        res.setValueAsRaw(coder.valueType, coder.value)
    }

    /**
     * The generated pack's own launcher icon: adaptive icon only (pack
     * minSdk is 26), foreground from the template vector shipped in assets.
     */
    private fun insertIconPackAppIcons(apkModule: ApkModule, packageBlock: PackageBlock, manifest: AndroidManifestBlock) {
        val foregroundBytes = ctx.assets.open(PACK_FOREGROUND_ASSET).use { it.readBytes() }
        createRawXmlResource(apkModule, packageBlock, foregroundBytes, "ic_launcher_foreground")

        val launcher = AdaptiveIconXml()
        launcher.foreground("ic_launcher")
        launcher.background("#340E7D")
        // Monochrome layer so stock launchers can theme the pack's own icon.
        launcher.monochrome("ic_launcher_foreground")

        createXmlDrawableResource(apkModule, packageBlock, launcher, "ic_launcher", "anydpi-v26", "mipmap")
        createXmlDrawableResource(apkModule, packageBlock, launcher, "ic_launcher_round", "anydpi-v26", "mipmap")

        val appIcon = ValueCoder.encodeReference(packageBlock, "@mipmap/ic_launcher")
        val appIconRound = ValueCoder.encodeReference(packageBlock, "@mipmap/ic_launcher_round")

        manifest.iconResourceId = appIcon.value
        manifest.roundIconResourceId = appIconRound.value
    }

    private fun getInstalledVersion(): Version? {
        val pack = try {
            ctx.packageManager.getPackageInfo(iconPackName, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        } ?: return null

        val versionCode = if (PackageVersion.is28OrMore())
            pack.longVersionCode
        else
            pack.versionCode.toLong()

        return Version(versionCode, pack.versionName ?: "")
    }

    private fun buildDex(apkModule: ApkModule, resourceId: Int) {
        buildClasses(apkModule, resourceId)
        buildClasses2(apkModule, resourceId)
    }

    private fun buildClasses(apkModule: ApkModule, resourceId: Int) {
        val dex = DexFile.createDefault()
        val dexBuilder = DexClassBuilder(dex.dexLayout.sectionList)

        dexBuilder.buildRClass()
        dexBuilder.buildRLayoutClass(resourceId)
        dex.refresh()
        dex.version = apiToDexVersion(minSdkVersion)
        dex.clearEmptySections()
        dex.sortSection(SectionType.getR8Order())
        dex.shrink()
        dex.refreshFull()
        val bytes = dex.bytes
        dex.close()

        apkModule.add(ByteInputSource(bytes, "classes.dex"))
    }

    private fun buildClasses2(apkModule: ApkModule, resourceId: Int) {
        val dex = DexFile.createDefault()
        val dexBuilder = DexClassBuilder(dex.dexLayout.sectionList)

        dexBuilder.buildMainActivityClass(resourceId)
        dexBuilder.buildBuildConfig()
        dex.refresh()
        dex.version = apiToDexVersion(minSdkVersion)
        dex.clearEmptySections()
        dex.sortSection(SectionType.getR8Order())
        dex.shrink()
        dex.refreshFull()
        val bytes = dex.bytes
        dex.close()

        apkModule.add(ByteInputSource(bytes, "classes2.dex"))
    }

    private fun apiToDexVersion(api: Int): Int {
        return when {
            api <= 23 -> 35
            api in 24..25 -> 37
            api in 26..27 -> 38
            api in 29..34 -> 40
            api == 35 -> 41

            else -> 39
        }
    }

    private fun createLayout(): LayoutXml {
        val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        val currentDateTime = LocalDateTime.now().format(dateFormatter)

        val xml = LayoutXml()
        xml.textView("Icon pack created: $currentDateTime")
        xml.readAndClose()
        return xml
    }

    private fun signApk(file: File, outFile: File) {
        val pwd = "s3cur3p@ssw0rd"

        val dtl = ApkUtils.KeyStoreDetails(keyStoreFile, pwd, "alias", pwd)
        ApkUtils.signApk(file, outFile, "AlchemiconForge", dtl)
    }

    /**
     * Self-check on the signed APK: this is the guard that makes the
     * "installed pack has no icons" failure mode impossible to repeat. It
     * verifies every exported icon's foreground resource actually exists in
     * the archive, plus arsc and appfilter presence.
     */
    private fun verifyPack(apk: File, expectedFileNames: List<String>) {
        ZipFile(apk).use { zip ->
            val entries = Collections.list(zip.entries())
            val foregrounds = entries.filter { it.name.startsWith("res/") && it.name.endsWith("_foreground.xml") }
            val arsc = entries.firstOrNull { it.name == "resources.arsc" }
            val appfilterAsset = entries.firstOrNull { it.name == "assets/appfilter.xml" }
            val appfilterRes = entries.firstOrNull { it.name == "res/appfilter.xml" }

            val missing = expectedFileNames.filter { name ->
                foregrounds.none { it.name == "res/${name}_foreground.xml" }
            }

            for (name in missing) {
                ForgeLog.error("Pack verify: missing resource for $name")
            }

            val arscOk = arsc != null && arsc.size > 500L
            ForgeLog.debug(
                "Pack verify: ${foregrounds.size} foreground resources, " +
                    "arsc ${arsc?.size ?: 0} bytes, " +
                    "appfilter asset=${appfilterAsset != null} res=${appfilterRes != null}, missing=${missing.size}"
            )

            if (missing.isNotEmpty() || !arscOk || appfilterAsset == null || appfilterRes == null) {
                throw IllegalStateException(
                    "Pack verification failed (missing=${missing.size}, arscOk=$arscOk, " +
                        "appfilterAsset=${appfilterAsset != null}, appfilterRes=${appfilterRes != null})"
                )
            }
        }
    }

    companion object {
        private const val PACK_FOREGROUND_ASSET = "pack_ic_launcher_foreground.xml"
    }
}
