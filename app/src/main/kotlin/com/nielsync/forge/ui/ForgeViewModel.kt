package com.nielsync.forge.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nielsync.forge.install.ApkInstaller
import com.nielsync.forge.listing.AppLister
import com.nielsync.forge.listing.ForgeApp
import com.nielsync.forge.pack.PackBuilder
import com.nielsync.forge.trace.AlchemiconTracer
import com.nielsync.forge.trace.TracedResult
import com.nielsync.forge.util.ForgeLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class Phase { IDLE, LISTING, GENERATING, BUILDING, INSTALLING, DONE, ERROR }

/** Per-app generation product (traced loops; persisted across process death). */
data class GeneratedIcon(
    val traced: TracedResult
)

data class ForgeState(
    val phase: Phase = Phase.IDLE,
    val phaseDetail: String = "",
    val apps: List<ForgeApp> = emptyList(),
    val selected: Set<Int> = emptySet(),
    val generated: Map<Int, GeneratedIcon> = emptyMap(),
    val skipped: Int = 0,
    val buildResult: PackBuilder.BuildResult? = null,
    val installMessage: String? = null,
    val error: String? = null
)

class ForgeViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(ForgeState())
    val state = _state.asStateFlow()

    private val lister = AppLister(application)

    fun listApps() {
        viewModelScope.launch {
            _state.update { it.copy(phase = Phase.LISTING, phaseDetail = "Listing installed apps...") }
            try {
                val apps = withContext(Dispatchers.IO) {
                    lister.list()
                }
                val restored = withContext(Dispatchers.IO) { restore(apps) }
                if (restored.isNotEmpty()) {
                    ForgeLog.debug("Restored ${restored.size} generated icons from last session")
                }
                _state.update {
                    it.copy(
                        phase = Phase.IDLE,
                        apps = apps,
                        selected = apps.indices.toSet(),
                        generated = restored,
                        phaseDetail = ""
                    )
                }
            } catch (e: Exception) {
                ForgeLog.error("Listing failed", e)
                _state.update { it.copy(phase = Phase.ERROR, error = "Listing failed: ${e.message}") }
            }
        }
    }

    fun toggle(index: Int) {
        _state.update {
            val next = if (index in it.selected) it.selected - index else it.selected + index
            it.copy(selected = next)
        }
    }

    fun selectAll() {
        _state.update { it.copy(selected = it.apps.indices.toSet()) }
    }

    fun selectNone() {
        _state.update { it.copy(selected = emptySet()) }
    }

    fun dismissError() {
        _state.update { it.copy(phase = Phase.IDLE, error = null, phaseDetail = "") }
    }

    /**
     * Path-traces every selected app (Alchemicon style). Failures are
     * counted and logged per app - never silent. The result is persisted so
     * switching windows / process death does not reset the session.
     */
    fun generate() {
        val current = _state.value
        if (current.phase != Phase.IDLE) return

        viewModelScope.launch {
            _state.update {
                it.copy(phase = Phase.GENERATING, phaseDetail = "Preparing...", generated = emptyMap(), skipped = 0)
            }

            val traceDispatcher = Dispatchers.Default.limitedParallelism(4)
            val generated = HashMap<Int, GeneratedIcon>()
            var skipped = 0
            var done = 0
            val selected = current.selected.sorted()

            try {
                val results = selected.map { index ->
                    val app = current.apps[index]
                    viewModelScope.launch(traceDispatcher) {
                        // Trace from the HIGH-DENSITY icon (grid holds only a
                        // small preview) - 4-6px strokes instead of 1px ones.
                        val hiRes = withContext(Dispatchers.IO) {
                            lister.loadHighResIcon(app)
                        } ?: app.icon

                        val icon = try {
                            AlchemiconTracer.trace(hiRes)?.let { GeneratedIcon(traced = it) }
                        } catch (e: Exception) {
                            ForgeLog.error("Generation failed for ${app.packageName}, skipping", e)
                            null
                        } finally {
                            if (hiRes !== app.icon) {
                                hiRes.recycle()
                            }
                        }

                        // Snapshot must be taken UNDER the same lock that
                        // mutates the map - otherwise HashMap(generated)
                        // races a concurrent put and throws CME.
                        val detail: String
                        val snapshot: Map<Int, GeneratedIcon>
                        val skippedNow: Int
                        synchronized(generated) {
                            done++
                            if (icon != null) {
                                generated[index] = icon
                            } else {
                                skipped++
                            }
                            snapshot = HashMap(generated)
                            skippedNow = skipped
                            detail = "Generating $done/${selected.size}: ${app.appName}"
                        }

                        _state.update {
                            it.copy(
                                phaseDetail = detail,
                                generated = snapshot,
                                skipped = skippedNow
                            )
                        }
                    }
                }

                results.forEach { it.join() }
            } catch (e: Exception) {
                ForgeLog.error("Generation crashed", e)
                _state.update { it.copy(phase = Phase.ERROR, error = "Generation failed: ${e.message}") }
                return@launch
            }

            ForgeLog.debug("Generation done: ${generated.size} generated, $skipped skipped")

            if (generated.isEmpty()) {
                _state.update {
                    it.copy(
                        phase = Phase.ERROR,
                        error = "No icons could be generated ($skipped skipped). Check logcat tag ${ForgeLog.TAG}."
                    )
                }
                return@launch
            }

            withContext(Dispatchers.IO) { persist(generated, current.apps) }

            _state.update {
                it.copy(phase = Phase.IDLE, generated = generated, skipped = skipped, phaseDetail = "")
            }
        }
    }

    /** Builds, self-checks, signs and installs the pack from the generated icons. */
    fun buildAndInstallPack() {
        val current = _state.value
        if (current.phase != Phase.IDLE) return

        val entries = current.generated.mapNotNull { (index, icon) ->
            val app = current.apps.getOrNull(index) ?: return@mapNotNull null
            PackBuilder.PackEntry(app.packageName, app.activityName, icon.traced)
        }

        if (entries.isEmpty()) {
            _state.update { it.copy(phase = Phase.ERROR, error = "Nothing traced yet - generate first") }
            return
        }

        viewModelScope.launch {
            try {
                _state.update { it.copy(phase = Phase.BUILDING, phaseDetail = "Building...") }

                val result = withContext(Dispatchers.IO) {
                    PackBuilder(getApplication(), entries).buildAndSign { progress ->
                        _state.update { it.copy(phaseDetail = progress) }
                    }
                }

                _state.update {
                    it.copy(
                        phase = Phase.INSTALLING,
                        buildResult = result,
                        phaseDetail = "Installing ${result.iconCount}-icon pack (v${result.versionCode})..."
                    )
                }

                val uri: Uri = Uri.fromFile(result.apk)
                val installed = ApkInstaller(getApplication()).install(uri)

                val message = when {
                    installed -> "Pack installed: ${result.iconCount} icons"
                    else -> "Install did not complete - the APK is at ${result.apk.absolutePath}"
                }

                _state.update { it.copy(phase = Phase.DONE, installMessage = message, phaseDetail = "") }
            } catch (e: Exception) {
                ForgeLog.error("Pack build failed", e)
                _state.update { it.copy(phase = Phase.ERROR, error = "Pack build failed: ${e.message}") }
            }
        }
    }

    // --- Session persistence (survives process death on window switch) ---

    private fun stateFile(): File = File(getApplication<Application>().filesDir, "state.json")

    private fun persist(generated: Map<Int, GeneratedIcon>, apps: List<ForgeApp>) {
        try {
            val arr = JSONArray()
            for ((index, icon) in generated) {
                val app = apps.getOrNull(index) ?: continue
                val traced = icon.traced
                val o = JSONObject()
                o.put("pkg", app.packageName)
                o.put("act", app.activityName)
                o.put("w", traced.width)
                o.put("h", traced.height)
                o.put("sw", traced.strokeWidth.toDouble())
                val loops = JSONArray()
                for (loop in traced.loops) {
                    val points = JSONArray()
                    for ((x, y) in loop) {
                        points.put(JSONArray().put(x.toDouble()).put(y.toDouble()))
                    }
                    loops.put(points)
                }
                o.put("loops", loops)
                arr.put(o)
            }
            stateFile().writeText(JSONObject().put("generated", arr).toString())
            ForgeLog.debug("Persisted ${arr.length()} generated icons")
        } catch (e: Exception) {
            ForgeLog.error("Persist failed", e)
        }
    }

    private fun restore(apps: List<ForgeApp>): Map<Int, GeneratedIcon> {
        val file = stateFile()
        if (!file.exists()) {
            return emptyMap()
        }

        return try {
            val root = JSONObject(file.readText())
            val arr = root.getJSONArray("generated")
            val byKey = HashMap<String, TracedResult>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val loops = ArrayList<List<Pair<Float, Float>>>()
                val jsonLoops = o.getJSONArray("loops")
                for (li in 0 until jsonLoops.length()) {
                    val points = ArrayList<Pair<Float, Float>>()
                    val jsonPoints = jsonLoops.getJSONArray(li)
                    for (pi in 0 until jsonPoints.length()) {
                        val pair = jsonPoints.getJSONArray(pi)
                        points.add(Pair(pair.getDouble(0).toFloat(), pair.getDouble(1).toFloat()))
                    }
                    loops.add(points)
                }
                val key = o.getString("pkg") + "/" + o.getString("act")
                byKey[key] = TracedResult(
                    loops,
                    o.getInt("w"),
                    o.getInt("h"),
                    o.getDouble("sw").toFloat()
                )
            }

            val restored = HashMap<Int, GeneratedIcon>()
            apps.forEachIndexed { index, app ->
                byKey[app.packageName + "/" + app.activityName]?.let { restored[index] = GeneratedIcon(it) }
            }
            restored
        } catch (e: Exception) {
            ForgeLog.error("Restore failed", e)
            emptyMap()
        }
    }
}
