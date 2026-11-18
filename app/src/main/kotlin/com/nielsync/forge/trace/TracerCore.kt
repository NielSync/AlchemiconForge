package com.nielsync.forge.trace

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Pure-Kotlin tracing core (no Android dependencies) so the exact same code
 * runs in the app and in the desktop JVM validation harness.
 *
 * Pipeline (ported from the Alembicons fork's proven tracer, extended with
 * background suppression and glyph normalization per user feedback):
 *
 *     pixels -> median denoise (5) -> flatten over black
 *            -> k-means quantization (16 colors, 3+1 cycles)
 *            -> merge near-identical palette entries
 *            -> majority-filter despeckle of the label map (2 passes)
 *            -> thin-region removal (2*area/perimeter < 3, 4 passes)
 *            -> background suppression (border seeds + similar-color
 *               absorption + disk/squircle shell test)
 *            -> per-layer crack-boundary tracing of FOREGROUND labels only
 *            -> Douglas-Peucker simplification (~1px = ltres/qtres)
 *            -> glyph normalization (rescale union bbox to FILL_RATIO)
 *            -> closed loops as stroked paths (fill none,
 *               stroke width = viewportHeight / 48)
 *
 * Background suppression kills the contours the user flagged: background
 * squircle/circle outlines, gradient band rings ("contour lines replicating
 * depth or gradient"), drop-shadow outlines and subtle background patterns.
 * Normalization removes the "zooming" inconsistency caused by icons whose
 * drawable is an inscribed circle/squircle instead of a full square.
 */
object TracerCore {
    private const val NUM_COLORS = 16        // ImageTracer numberofcolors
    private const val QUANT_CYCLES = 3       // ImageTracer colorquantcycles
    private const val PATH_OMIT = 5          // ImageTracer pathomit (min vertices; low to keep thin lines)
    private const val SIMPLIFY_TOL = 1.0F    // px, ~ ltres/qtres = 1
    private const val MERGE_DIST = 6.0F      // palette merge threshold (max channel diff)
    private const val DENOISE = 3            // median filter size (3 - larger medians erase thin lines)
    private const val SPECKLE_ITERS = 2      // label-map majority-filter passes
    private const val THIN_WIDTH = 3.0F      // candidate width; real strokes are protected by contrast below
    private const val THIN_MAX_AREA_FRAC = 0.25F
    private const val THIN_MAX_ITERS = 4
    private const val STROKE_DIV = 48F       // stroke width = viewportHeight / 48


    // --- Thin-region protection (contrast-aware) ---
    // A thin region is REAL (protected) when it contrasts with its neighbors;
    // it is an AA blend band (removed) when its color sits midway between the
    // two regions it separates.
    private const val LINE_PROTECT_MIN_DIST = 80F      // euclidean RGB to each flank
    private const val BLEND_RATIO = 0.55F              // midway test vs flank separation

    // --- Background suppression tuning ---
    private const val BG_BORDER_MIN_AREA_FRAC = 0.01F  // border seed must own >=1% pixels
    private const val EDGE_SMOOTH_ABSORB = 30F         // avg cross-boundary delta for smooth (shading) absorption
    private const val BG_SHELL_MIN_AREA_FRAC = 0.22F   // disk/squircle shell: >=22% of canvas
    private const val BG_SHELL_MIN_SPAN = 0.55F        // ...bbox spans >=55% width AND height
    private const val BG_SHELL_MIN_FILL = 0.45F        // ...and fills >=45% of its bbox (disk ~0.785)
    private const val BG_MAX_ROUNDS = 8
    private const val BG_MIN_FG_FRAC = 0.02F           // below this foreground, suppress is reverted
    private const val BG_FRAME_MIN_COVERAGE = 0.08F    // frame seed must own >=8% of the frame pixels

    // --- Embedded-text cleanup ---
    private const val SMALL_LOOP_AREA_FRAC = 0.009F    // loops enclosing <0.9% of canvas are dropped

    // Per-component cleanup: kills leftover anti-alias rings and full-canvas
    // divider artifacts left around suppressed backgrounds - small area but
    // spanning most of the canvas in BOTH dimensions. Real drawings (arrows,
    // letters, sun rays) never span that wide in both dims at such small area.
    private const val COMP_DROP_MAX_AREA_FRAC = 0.09F
    private const val COMP_DROP_MIN_SPAN = 0.65F
    private const val RING_MIN_HOLE_FRAC = 0.01F      // enclosed hole must be >=1% of the bbox
    private const val BG_FRAGMENT_TOTAL_FRAC = 0.10F      // full-bleed-glyph guard: total fg
    private const val BG_FRAGMENT_COMPONENT_FRAC = 0.05F  // ...and every component below this

    // --- Normalization tuning ---
    const val FILL_RATIO = 0.68F           // glyph union bbox fills this share of the viewport

    // Crack directions; LEFT/RIGHT are screen turns with y pointing down.
    private const val L = 0
    private const val R = 1
    private const val U = 2
    private const val D = 3

    private val DIRS = arrayOf(intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1))
    private val LEFT = intArrayOf(D, U, L, R)   // LEFT[R]=U, LEFT[U]=L, LEFT[L]=D, LEFT[D]=R
    private val RIGHT = intArrayOf(U, D, R, L)  // RIGHT[R]=D, RIGHT[D]=L, RIGHT[L]=U, RIGHT[U]=R
    private val OPP = intArrayOf(R, L, D, U)

    /** Optional diagnostics sink for the JVM harness; null in the app. */
    var debugLog: ((String) -> Unit)? = null

    class TracedLoops(
        val loops: List<List<Pair<Float, Float>>>,
        val width: Int,
        val height: Int,
        val strokeWidth: Float,
        val backgroundSuppressed: Boolean
    )

    /**
     * Traces ARGB pixels (same layout as android Bitmap.getPixels) into
     * closed stroked loops in viewport coordinates, or null when nothing
     * could be traced. [suppress]/[normalize] default to the v2 behavior;
     * the JVM harness passes false/false to reproduce the v1 output.
     */
    fun tracePixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        suppress: Boolean = true,
        normalize: Boolean = true
    ): TracedLoops? {
        if (w <= 0 || h <= 0 || pixels.size < w * h) {
            return null
        }

        val n = w * h

        // Median-denoise each channel (captures carry dither/JPEG speckle
        // that k-means otherwise turns into noise labels).
        val channels = medianFilterChannels(pixels, w, h)

        // Flatten over black: Android toBitmap() leaves transparent pixels
        // RGB=0, so live icons and captures trace identically.
        val rgb = FloatArray(3 * n)
        val alpha = channels[0]
        for (i in 0 until n) {
            val a = alpha[i] / 255F
            rgb[3 * i] = channels[1][i] * a
            rgb[3 * i + 1] = channels[2][i] * a
            rgb[3 * i + 2] = channels[3][i] * a
        }

        val rng = Random(pixels.contentHashCode().toLong())
        var labels = quantize(rgb, n, rng)
        labels = despeckleLabels(labels, w, h)
        labels = removeThinRegions(labels, rgb, w, h)

        val strokeWidth = max(w, h) / STROKE_DIV

        var loops: List<List<Pair<Float, Float>>>
        var didSuppress = false

        if (suppress) {
            // Foreground-only trace with background suppression; fall back
            // to the unsuppressed trace when suppression eats (almost)
            // everything.
            val masked = suppressBackground(labels, rgb, w, h)
            loops = traceLayers(masked, rgb, w, h)
            didSuppress = true
            if (loops.isEmpty()) {
                loops = traceLayers(labels, rgb, w, h)
                didSuppress = false
            }
        } else {
            loops = traceLayers(labels, rgb, w, h)
        }

        if (loops.isEmpty()) {
            return null
        }

        val final = if (normalize) normalizeGlyph(loops, w, h) else loops
        return TracedLoops(final, w, h, strokeWidth, didSuppress)
    }

    /**
     * Marks background labels as -1. Background seeds are regions touching
     * the canvas border; neighbors with a similar mean color are absorbed
     * iteratively (gradient bands, shadows, subtle patterns chain-absorb),
     * and large disk/squircle "shells" (inscribed circle backgrounds) are
     * absorbed by a shape test regardless of color.
     */
    private fun suppressBackground(labels: IntArray, rgb: FloatArray, w: Int, h: Int): IntArray {
        val n = w * h
        val k = NUM_COLORS

        // Labels owning pixels in the outer frame (scaled with the icon)
        // are border-touching candidates: this catches anti-alias bands that
        // sit 1-2px inside the canvas edge around full-bleed shapes. The
        // coverage requirement (share of ALL frame pixels) keeps partial
        // frame contact - a logo tip merely reaching the edge - unseeded.
        val frame = maxOf(3, w / 64)

        val area = IntArray(k)
        val frameTouch = IntArray(k)
        var frameTotal = 0
        val minX = IntArray(k) { Int.MAX_VALUE }
        val minY = IntArray(k) { Int.MAX_VALUE }
        val maxX = IntArray(k) { Int.MIN_VALUE }
        val maxY = IntArray(k) { Int.MIN_VALUE }

        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val l = labels[i]
                area[l]++
                if (x < minX[l]) minX[l] = x
                if (x > maxX[l]) maxX[l] = x
                if (y < minY[l]) minY[l] = y
                if (y > maxY[l]) maxY[l] = y
                if (x < frame || x >= w - frame || y < frame || y >= h - frame) {
                    frameTouch[l]++
                    frameTotal++
                }
            }
        }

        val isBg = BooleanArray(k)
        val frameSeedMin = maxOf(12, (BG_FRAME_MIN_COVERAGE * frameTotal).toInt())
        for (l in 0 until k) {
            if (frameTouch[l] > 0 && area[l] >= BG_BORDER_MIN_AREA_FRAC * n && frameTouch[l] >= frameSeedMin) {
                isBg[l] = true
            }
        }

        // Label adjacency: shared boundary length + mean cross-boundary
        // luminance delta between label pairs (smooth = shading boundary).
        val adjacency = HashMap<Long, LongArray>()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val l = labels[i]
                val lum = 0.299F * rgb[3 * i] + 0.587F * rgb[3 * i + 1] + 0.114F * rgb[3 * i + 2]
                if (x + 1 < w) {
                    val r = labels[i + 1]
                    if (r != l) {
                        val rl = 0.299F * rgb[3 * (i + 1)] + 0.587F * rgb[3 * (i + 1) + 1] + 0.114F * rgb[3 * (i + 1) + 2]
                        bumpAdjacency(adjacency, l, r, abs(lum - rl))
                    }
                }
                if (y + 1 < h) {
                    val d = labels[i + w]
                    if (d != l) {
                        val dl = 0.299F * rgb[3 * (i + w)] + 0.587F * rgb[3 * (i + w) + 1] + 0.114F * rgb[3 * (i + w) + 2]
                        bumpAdjacency(adjacency, l, d, abs(lum - dl))
                    }
                }
            }
        }

        repeat(BG_MAX_ROUNDS) {
            var changed = false
            for ((key, stats) in adjacency) {
                val a = (key / k).toInt()
                val b = (key % k).toInt()
                val avgDelta = (stats[1] / stats[0].coerceAtLeast(1)).toFloat()

                if (!isBg[a] && isBg[b]
                    && (avgDelta < EDGE_SMOOTH_ABSORB
                        || isShell(a, area, minX, minY, maxX, maxY, n, w, h))
                ) {
                    isBg[a] = true
                    changed = true
                } else if (!isBg[b] && isBg[a]
                    && (avgDelta < EDGE_SMOOTH_ABSORB
                        || isShell(b, area, minX, minY, maxX, maxY, n, w, h))
                ) {
                    isBg[b] = true
                    changed = true
                }
            }
            if (!changed) {
                return@repeat
            }
        }

        var fgPixels = 0
        val seedsDesc = StringBuilder()
        for (l in 0 until k) {
            if (isBg[l]) {
                seedsDesc.append(l).append('(').append((100F * area[l] / n).toInt()).append("%) ")
            } else {
                fgPixels += area[l]
            }
        }
        debugLog?.invoke(
            "suppress: seeds=${seedsDesc.toString().ifEmpty { "none" }} fg=${"%.1f".format(100F * fgPixels / n)}%"
        )

        // Suppression must never eat the drawing; revert when nearly all
        // pixels were classified as background.
        if (fgPixels < BG_MIN_FG_FRAC * n) {
            debugLog?.invoke("suppress: REVERT - foreground under ${100 * BG_MIN_FG_FRAC}%")
            return labels
        }

        val out = labels.copyOf()
        for (i in 0 until n) {
            if (isBg[out[i]]) {
                out[i] = -1
            }
        }

        val components = findComponents(out, w, h)

        // Full-bleed-glyph guard: when the "background" WAS the drawing
        // (e.g. a mascot icon filling the whole canvas), suppression leaves
        // only tiny fragments - revert to the unsuppressed trace.
        if (components.isNotEmpty()
            && fgPixels < BG_FRAGMENT_TOTAL_FRAC * n
            && components.all { it.area < BG_FRAGMENT_COMPONENT_FRAC * n }
        ) {
            debugLog?.invoke("suppress: REVERT - full-bleed glyph guard (${components.size} fragments)")
            return labels
        }

        // Per-component cleanup: anti-alias rings around suppressed shapes.
        for (component in components) {
            val cSpanX = (component.maxX - component.minX + 1) / w.toFloat()
            val cSpanY = (component.maxY - component.minY + 1) / h.toFloat()
            val enclosed = if (component.area < COMP_DROP_MAX_AREA_FRAC * n
                && cSpanX >= COMP_DROP_MIN_SPAN && cSpanY >= COMP_DROP_MIN_SPAN
            ) {
                val member = BooleanArray(n)
                for (i in component.members) {
                    member[i] = true
                }
                enclosesInterior(labels, w, h, member, component.minX, component.minY, component.maxX, component.maxY)
            } else {
                false
            }
            debugLog?.invoke(
                "comp: area=${"%.2f".format(100F * component.area / n)}% " +
                    "span=${"%.2f".format(cSpanX)}x${"%.2f".format(cSpanY)} enclosed=$enclosed"
            )
            if (!enclosed) {
                continue
            }
            for (i in component.members) {
                out[i] = -1
            }
        }

        return out
    }

    private class Component(
        val members: List<Int>,
        val area: Int,
        val minX: Int,
        val minY: Int,
        val maxX: Int,
        val maxY: Int
    )

    private fun findComponents(labels: IntArray, w: Int, h: Int): List<Component> {
        val n = w * h
        val visited = BooleanArray(n)
        val stack = IntArray(n)
        val components = ArrayList<Component>()

        for (start in 0 until n) {
            if (labels[start] < 0 || visited[start]) {
                continue
            }

            var top = 0
            stack[top++] = start
            visited[start] = true
            var area = 0
            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE
            val members = ArrayList<Int>()

            while (top > 0) {
                val i = stack[--top]
                members.add(i)
                area++
                val x = i % w
                val y = i / w
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y

                if (x > 0 && !visited[i - 1] && labels[i - 1] >= 0) {
                    visited[i - 1] = true
                    stack[top++] = i - 1
                }
                if (x + 1 < w && !visited[i + 1] && labels[i + 1] >= 0) {
                    visited[i + 1] = true
                    stack[top++] = i + 1
                }
                if (y > 0 && !visited[i - w] && labels[i - w] >= 0) {
                    visited[i - w] = true
                    stack[top++] = i - w
                }
                if (y + 1 < h && !visited[i + w] && labels[i + w] >= 0) {
                    visited[i + w] = true
                    stack[top++] = i + w
                }
            }

            components.add(Component(members, area, minX, minY, maxX, maxY))
        }

        return components
    }

    /**
     * Floods the component's bbox from its border over non-member pixels;
     * returns true when a meaningful amount of non-member area inside the
     * bbox is unreachable (i.e. the component is a closed ring around it).
     */
    private fun enclosesInterior(
        labels: IntArray,
        w: Int,
        h: Int,
        member: BooleanArray,
        bx0: Int, by0: Int, bx1: Int, by1: Int
    ): Boolean {
        val bw = bx1 - bx0 + 1
        val bh = by1 - by0 + 1
        val reached = BooleanArray(bw * bh)
        val queue = IntArray(bw * bh)
        var head = 0
        var tail = 0

        fun trySeed(x: Int, y: Int) {
            val i = y * w + x
            val li = (y - by0) * bw + (x - bx0)
            if (!member[i] && !reached[li]) {
                reached[li] = true
                queue[tail++] = i
            }
        }

        for (x in bx0..bx1) {
            trySeed(x, by0)
            trySeed(x, by1)
        }
        for (y in by0..by1) {
            trySeed(bx0, y)
            trySeed(bx1, y)
        }

        while (head < tail) {
            val i = queue[head++]
            val x = i % w
            val y = i / w

            fun visit(nx: Int, ny: Int) {
                if (nx < bx0 || nx > bx1 || ny < by0 || ny > by1) {
                    return
                }
                val ni = ny * w + nx
                val li = (ny - by0) * bw + (nx - bx0)
                if (!member[ni] && !reached[li]) {
                    reached[li] = true
                    queue[tail++] = ni
                }
            }

            visit(x - 1, y)
            visit(x + 1, y)
            visit(x, y - 1)
            visit(x, y + 1)
        }

        var unreached = 0
        for (y in by0..by1) {
            for (x in bx0..bx1) {
                val i = y * w + x
                val li = (y - by0) * bw + (x - bx0)
                if (!member[i] && !reached[li]) {
                    unreached++
                }
            }
        }

        return unreached >= RING_MIN_HOLE_FRAC * bw * bh
    }

    /**
     * Large central disk/squircle shell (inscribed circle background on
     * transparent padding): big area, wide bbox, disk-like fill.
     */
    private fun isShell(
        label: Int,
        area: IntArray,
        minX: IntArray, minY: IntArray, maxX: IntArray, maxY: IntArray,
        n: Int,
        w: Int,
        h: Int
    ): Boolean {
        val bw = maxX[label] - minX[label] + 1
        val bh = maxY[label] - minY[label] + 1
        val spanX = bw / w.toFloat()
        val spanY = bh / h.toFloat()
        val fill = area[label].toFloat() / (bw * bh).coerceAtLeast(1)
        return area[label] >= BG_SHELL_MIN_AREA_FRAC * n
            && spanX >= BG_SHELL_MIN_SPAN && spanY >= BG_SHELL_MIN_SPAN
            && fill >= BG_SHELL_MIN_FILL
    }

    private fun bumpAdjacency(adjacency: HashMap<Long, LongArray>, a: Int, b: Int, delta: Float) {
        val lo = min(a, b)
        val hi = max(a, b)
        val key = lo.toLong() * NUM_COLORS + hi
        val stats = adjacency.getOrPut(key) { LongArray(2) }
        stats[0]++
        stats[1] += delta.toLong()
    }

    /**
     * Rescales the union bbox of all loops to fill [FILL_RATIO] of the
     * viewport (aspect-preserving, centered) so every icon carries the same
     * visual weight - removes the "zoomed" look of inscribed-circle icons.
     */
    private fun normalizeGlyph(
        loops: List<List<Pair<Float, Float>>>,
        w: Int,
        h: Int
    ): List<List<Pair<Float, Float>>> {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = Float.MIN_VALUE
        var maxY = Float.MIN_VALUE

        for (loop in loops) {
            for ((x, y) in loop) {
                if (x < minX) minX = x
                if (y < minY) minY = y
                if (x > maxX) maxX = x
                if (y > maxY) maxY = y
            }
        }

        val bw = maxX - minX
        val bh = maxY - minY
        if (bw < 2F || bh < 2F) {
            return loops
        }

        val scale = min(FILL_RATIO * w / bw, FILL_RATIO * h / bh)
        val cx = w / 2F
        val cy = h / 2F
        val gx = (minX + maxX) / 2F
        val gy = (minY + maxY) / 2F

        return loops.map { loop ->
            loop.map { (x, y) ->
                Pair(
                    round1(cx + (x - gx) * scale),
                    round1(cy + (y - gy) * scale)
                )
            }
        }
    }

    /**
     * Per-channel 5x5 median over the ARGB pixels; returns [A, R, G, B].
     */
    private fun medianFilterChannels(pixels: IntArray, w: Int, h: Int): Array<FloatArray> {
        val n = w * h
        val channels = Array(4) { FloatArray(n) }
        for (i in 0 until n) {
            val p = pixels[i]
            channels[0][i] = (p ushr 24).toFloat()
            channels[1][i] = ((p shr 16) and 0xFF).toFloat()
            channels[2][i] = ((p shr 8) and 0xFF).toFloat()
            channels[3][i] = (p and 0xFF).toFloat()
        }

        if (DENOISE < 3) {
            return channels
        }

        val window = FloatArray(DENOISE * DENOISE)
        val radius = DENOISE / 2
        val mid = window.size / 2

        for (channel in channels) {
            val source = channel.copyOf()
            for (y in 0 until h) {
                for (x in 0 until w) {
                    var count = 0
                    for (dy in -radius..radius) {
                        val sy = (y + dy).coerceIn(0, h - 1)
                        for (dx in -radius..radius) {
                            val sx = (x + dx).coerceIn(0, w - 1)
                            window[count++] = source[sy * w + sx]
                        }
                    }

                    // Insertion sort of the small window, take the middle.
                    for (j in 1 until count) {
                        val v = window[j]
                        var k = j - 1
                        while (k >= 0 && window[k] > v) {
                            window[k + 1] = window[k]
                            k--
                        }
                        window[k + 1] = v
                    }

                    channel[y * w + x] = window[mid]
                }
            }
        }

        return channels
    }

    /**
     * k-means palette quantization, ImageTracer-style, followed by a merge
     * of near-identical palette entries so flat regions cannot split into
     * duplicate labels.
     */
    private fun quantize(rgb: FloatArray, n: Int, rng: Random): IntArray {
        val k = if (n < NUM_COLORS) n else NUM_COLORS
        val palette = FloatArray(3 * k)

        val chosen = HashSet<Int>(k)
        while (chosen.size < k) {
            chosen.add(rng.nextInt(n))
        }
        for ((j, index) in chosen.withIndex()) {
            palette[3 * j] = rgb[3 * index]
            palette[3 * j + 1] = rgb[3 * index + 1]
            palette[3 * j + 2] = rgb[3 * index + 2]
        }

        val labels = IntArray(n)
        val sums = FloatArray(3 * k)
        val counts = IntArray(k)

        repeat(QUANT_CYCLES + 1) {
            for (i in 0 until n) {
                val r0 = rgb[3 * i]
                val g0 = rgb[3 * i + 1]
                val b0 = rgb[3 * i + 2]

                var best = 0
                var bestDistance = Float.MAX_VALUE
                for (c in 0 until k) {
                    val dr = r0 - palette[3 * c]
                    val dg = g0 - palette[3 * c + 1]
                    val db = b0 - palette[3 * c + 2]
                    val distance = dr * dr + dg * dg + db * db
                    if (distance < bestDistance) {
                        bestDistance = distance
                        best = c
                    }
                }
                labels[i] = best
            }

            sums.fill(0F)
            counts.fill(0)
            for (i in 0 until n) {
                val c = labels[i]
                sums[3 * c] += rgb[3 * i]
                sums[3 * c + 1] += rgb[3 * i + 1]
                sums[3 * c + 2] += rgb[3 * i + 2]
                counts[c]++
            }
            for (c in 0 until k) {
                if (counts[c] > 0) {
                    palette[3 * c] = sums[3 * c] / counts[c]
                    palette[3 * c + 1] = sums[3 * c + 1] / counts[c]
                    palette[3 * c + 2] = sums[3 * c + 2] / counts[c]
                }
            }
        }

        // Merge near-identical palette entries (transitive chains resolved).
        val remap = IntArray(k) { it }
        for (a in 0 until k) {
            for (b in a + 1 until k) {
                if (abs(palette[3 * a] - palette[3 * b]) < MERGE_DIST
                    && abs(palette[3 * a + 1] - palette[3 * b + 1]) < MERGE_DIST
                    && abs(palette[3 * a + 2] - palette[3 * b + 2]) < MERGE_DIST
                ) {
                    remap[b] = a
                }
            }
        }
        for (i in 0 until k) {
            var r = remap[i]
            while (r != remap[r]) {
                r = remap[r]
            }
            remap[i] = r
        }
        for (i in 0 until n) {
            labels[i] = remap[labels[i]]
        }

        return labels
    }

    /**
     * Reassigns pixels whose 3x3 window majority disagrees with them; each
     * pass reads from a frozen snapshot. Connected thin lines are protected:
     * a pixel whose own label still owns >=2 window pixels (part of a line)
     * is never reassigned, so 1px strokes survive while isolated noise dies.
     */
    private fun despeckleLabels(labels: IntArray, w: Int, h: Int): IntArray {
        val k = NUM_COLORS
        val windowCounts = IntArray(k)

        repeat(SPECKLE_ITERS) {
            val snapshot = labels.copyOf()
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = y * w + x

                    windowCounts.fill(0)
                    for (dy in -1..1) {
                        val sy = (y + dy).coerceIn(0, h - 1)
                        for (dx in -1..1) {
                            val sx = (x + dx).coerceIn(0, w - 1)
                            windowCounts[snapshot[sy * w + sx]]++
                        }
                    }

                    var majority = 0
                    var maxCount = -1
                    for (c in 0 until k) {
                        if (windowCounts[c] > maxCount) {
                            maxCount = windowCounts[c]
                            majority = c
                        }
                    }

                    val own = windowCounts[snapshot[i]]
                    if (maxCount > own && own < 3 && maxCount >= 5) {
                        labels[i] = majority
                    }
                }
            }
        }

        return labels
    }

    /**
     * Removes anti-alias blend bands while PROTECTING real thin strokes.
     * A region whose estimated width (2*area/perimeter) is below
     * [THIN_WIDTH] is only removed when it is a blend band: its color sits
     * midway between the two regions it separates (the signature of an
     * anti-alias ramp). Real strokes contrast with their neighbors and are
     * protected, so thin outlines (shields, star tips, stroke icons)
     * survive.
     */
    private fun removeThinRegions(labels: IntArray, rgb: FloatArray, w: Int, h: Int): IntArray {
        val k = NUM_COLORS
        val n = w * h
        val counts = ByteArray(k * n)

        repeat(THIN_MAX_ITERS) {
            counts.fill(0)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = y * w + x
                    for (dy in -1..1) {
                        val sy = (y + dy).coerceIn(0, h - 1)
                        for (dx in -1..1) {
                            val sx = (x + dx).coerceIn(0, w - 1)
                            counts[labels[sy * w + sx] * n + i]++
                        }
                    }
                }
            }

            // Label means on the current map (used by the contrast tests).
            val area = IntArray(k)
            val mean = FloatArray(3 * k)
            for (i in 0 until n) {
                val l = labels[i]
                area[l]++
                mean[3 * l] += rgb[3 * i]
                mean[3 * l + 1] += rgb[3 * i + 1]
                mean[3 * l + 2] += rgb[3 * i + 2]
            }
            for (l in 0 until k) {
                if (area[l] > 0) {
                    mean[3 * l] /= area[l]
                    mean[3 * l + 1] /= area[l]
                    mean[3 * l + 2] /= area[l]
                }
            }

            var changed = false
            for (c in 0 until k) {
                var cArea = 0
                for (i in 0 until n) {
                    if (labels[i] == c) {
                        cArea++
                    }
                }
                if (cArea == 0 || cArea > THIN_MAX_AREA_FRAC * n) {
                    continue
                }

                var perimeter = 0
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        if (labels[y * w + x] != c) {
                            continue
                        }
                        val up = labels[(y - 1).coerceIn(0, h - 1) * w + x] == c
                        val down = labels[(y + 1).coerceIn(0, h - 1) * w + x] == c
                        val left = labels[y * w + (x - 1).coerceIn(0, w - 1)] == c
                        val right = labels[y * w + (x + 1).coerceIn(0, w - 1)] == c
                        if (!(up && down && left && right)) {
                            perimeter++
                        }
                    }
                }
                if (perimeter == 0 || 2F * cArea / perimeter >= THIN_WIDTH) {
                    continue
                }

                // Thin candidate. Find its top-2 neighbor labels by shared
                // boundary length, then apply the contrast test.
                val neighborCount = IntArray(k)
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        if (labels[y * w + x] != c) {
                            continue
                        }
                        if (x > 0 && labels[y * w + x - 1] != c) neighborCount[labels[y * w + x - 1]]++
                        if (x + 1 < w && labels[y * w + x + 1] != c) neighborCount[labels[y * w + x + 1]]++
                        if (y > 0 && labels[(y - 1) * w + x] != c) neighborCount[labels[(y - 1) * w + x]]++
                        if (y + 1 < h && labels[(y + 1) * w + x] != c) neighborCount[labels[(y + 1) * w + x]]++
                    }
                }

                var n1 = -1
                var n2 = -1
                for (l in 0 until k) {
                    if (l == c || neighborCount[l] == 0) {
                        continue
                    }
                    if (n1 == -1 || neighborCount[l] > neighborCount[n1]) {
                        n2 = n1
                        n1 = l
                    } else if (n2 == -1 || neighborCount[l] > neighborCount[n2]) {
                        n2 = l
                    }
                }

                var protect = false
                if (n1 >= 0) {
                    val dc1 = colorDist(mean[3 * c], mean[3 * c + 1], mean[3 * c + 2], mean[3 * n1], mean[3 * n1 + 1], mean[3 * n1 + 2])
                    if (n2 < 0 || n1 == n2) {
                        // Inside a uniform region: a real stroke contrasts.
                        protect = dc1 >= LINE_PROTECT_MIN_DIST
                    } else {
                        val dc2 = colorDist(mean[3 * c], mean[3 * c + 1], mean[3 * c + 2], mean[3 * n2], mean[3 * n2 + 1], mean[3 * n2 + 2])
                        val d12 = colorDist(mean[3 * n1], mean[3 * n1 + 1], mean[3 * n1 + 2], mean[3 * n2], mean[3 * n2 + 1], mean[3 * n2 + 2])
                        // Midway between two flanks = blend band (removed);
                        // strongly contrasting on both sides = real stroke.
                        val isBlend = dc1 < BLEND_RATIO * d12 + 10F && dc2 < BLEND_RATIO * d12 + 10F
                        protect = !isBlend && dc1 >= LINE_PROTECT_MIN_DIST && dc2 >= LINE_PROTECT_MIN_DIST
                    }
                }

                if (protect) {
                    continue
                }

                changed = true
                for (i in 0 until n) {
                    if (labels[i] != c) {
                        continue
                    }

                    var majority = -1
                    var maxCount = -1
                    for (other in 0 until k) {
                        if (other == c) {
                            continue
                        }
                        val count = counts[other * n + i].toInt()
                        if (count > maxCount) {
                            maxCount = count
                            majority = other
                        }
                    }
                    if (majority >= 0) {
                        labels[i] = majority
                    }
                }
            }

            if (!changed) {
                return labels
            }
        }

        return labels
    }

    private fun colorDist(
        ar: Float, ag: Float, ab: Float,
        br: Float, bg: Float, bb: Float
    ): Float {
        val dr = ar - br
        val dg = ag - bg
        val db = ab - bb
        return sqrt(dr * dr + dg * dg + db * db)
    }

    private fun traceLayers(labels: IntArray, rgb: FloatArray, w: Int, h: Int): List<List<Pair<Float, Float>>> {
        val n = w * h
        val loops = mutableListOf<List<Int>>()

        for (c in 0 until NUM_COLORS) {
            loops.addAll(layerLoops(labels, w, h, c))
        }

        val simplified = loops.filter { it.size >= PATH_OMIT }
            .map { roundCoords(simplifyClosed(it)) }

        // Drop tiny enclosed loops (embedded tiny text and specks); tiny text
        // INSIDE a symbol adds clutter the user does not want, while real
        // details and wordmark letters are well above this size. The largest
        // loop is always kept.
        val final = mutableListOf<List<Pair<Float, Float>>>()
        var maxArea = 0F
        val areas = FloatArray(simplified.size)
        for ((ri, loop) in simplified.withIndex()) {
            areas[ri] = shoelaceArea(loop)
            if (areas[ri] > maxArea) {
                maxArea = areas[ri]
            }
        }
        for ((ri, loop) in simplified.withIndex()) {
            if (simplified.size > 1 && areas[ri] < SMALL_LOOP_AREA_FRAC * n && areas[ri] < maxArea) {
                continue
            }
            final.add(loop)
        }
        return final
    }

    /** Absolute enclosed area of a closed loop (shoelace formula). */
    private fun shoelaceArea(loop: List<Pair<Float, Float>>): Float {
        var sum = 0F
        for (i in loop.indices) {
            val (x1, y1) = loop[i]
            val (x2, y2) = loop[(i + 1) % loop.size]
            sum += x1 * y2 - x2 * y1
        }
        return abs(sum) / 2F
    }

    // Vertices are packed as (x shl 16) or y; numeric order = x-first, y-second.
    private fun packVertex(x: Int, y: Int): Int {
        return (x shl 16) or y
    }

    private fun unpackX(vertex: Int): Int {
        return vertex shr 16
    }

    private fun unpackY(vertex: Int): Int {
        return vertex and 0xFFFF
    }

    private fun layerLoops(labels: IntArray, w: Int, h: Int, c: Int): List<List<Int>> {
        val paddedW = w + 2
        val paddedH = h + 2
        val padded = BooleanArray(paddedW * paddedH)
        val outMap = HashMap<Int, MutableList<Pair<Int, Int>>>()

        var hasPixels = false
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (labels[y * w + x] != c) {
                    continue
                }
                hasPixels = true
                padded[(y + 1) * paddedW + (x + 1)] = true
            }
        }

        if (!hasPixels) {
            return emptyList()
        }

        for (y in 0 until h) {
            for (x in 0 until w) {
                if (!padded[(y + 1) * paddedW + (x + 1)]) {
                    continue
                }

                // Each boundary edge is emitted once, directed by the inside
                // cell; the mask is fully built before this pass. Loop-level
                // contrast filtering happens in traceLayers (edge-level
                // filtering would break the closed crack walks).
                if (!padded[y * paddedW + (x + 1)]) {
                    addEdge(outMap, x + 1, y, L)
                }
                if (!padded[(y + 2) * paddedW + (x + 1)]) {
                    addEdge(outMap, x, y + 1, R)
                }
                if (!padded[(y + 1) * paddedW + x]) {
                    addEdge(outMap, x, y, D)
                }
                if (!padded[(y + 1) * paddedW + (x + 2)]) {
                    addEdge(outMap, x + 1, y + 1, U)
                }
            }
        }

        val loops = mutableListOf<List<Int>>()
        val startOrder = outMap.keys.toIntArray()
        startOrder.sort()

        for (v0 in startOrder) {
            val startEdges = outMap[v0] ?: continue
            while (startEdges.isNotEmpty()) {
                val (d0, nv0) = startEdges.removeAt(0)
                val loop = mutableListOf(v0)
                var d = d0
                var nv = nv0

                while (nv != v0) {
                    val cands = outMap[nv]
                    if (cands.isNullOrEmpty()) {
                        break // malformed boundary; abort this loop defensively
                    }

                    val picked: Pair<Int, Int>
                    if (cands.size == 1) {
                        picked = cands.removeAt(0)
                    } else {
                        val wantOrder = intArrayOf(LEFT[d], d, RIGHT[d], OPP[d])
                        var pick = -1
                        for (want in wantOrder) {
                            val index = cands.indexOfFirst { it.first == want }
                            if (index >= 0) {
                                pick = index
                                break
                            }
                        }
                        picked = cands.removeAt(if (pick >= 0) pick else 0)
                    }

                    loop.add(nv)
                    d = picked.first
                    nv = picked.second

                    if (loop.size > 4 * w * h) {
                        break // safety net against runaway loops
                    }
                }

                if (nv == v0 && loop.size >= 2) {
                    loops.add(loop)
                }
            }
        }

        return loops
    }

    private fun addEdge(outMap: HashMap<Int, MutableList<Pair<Int, Int>>>, x: Int, y: Int, d: Int) {
        val dx = DIRS[d][0]
        val dy = DIRS[d][1]
        val key = packVertex(x, y)
        val edge = Pair(d, packVertex(x + dx, y + dy))
        outMap.getOrPut(key) { mutableListOf() }.add(edge)
    }

    private fun dist2(
        ax: Int, ay: Int,
        bx: Int, by: Int
    ): Long {
        val dx = (ax - bx).toLong()
        val dy = (ay - by).toLong()
        return dx * dx + dy * dy
    }

    /**
     * Douglas-Peucker on an open polyline (iterative).
     */
    private fun simplifyOpen(points: List<Int>, tolerance: Float): List<Int> {
        if (points.size < 3) {
            return points.toList()
        }

        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.size - 1] = true
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.addLast(Pair(0, points.size - 1))
        val tol2 = (tolerance * tolerance).toDouble()

        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            if (b <= a + 1) {
                continue
            }

            val ax = unpackX(points[a])
            val ay = unpackY(points[a])
            val bx = unpackX(points[b])
            val by = unpackY(points[b])
            val dx = (bx - ax).toLong()
            val dy = (by - ay).toLong()
            val norm2 = (dx * dx + dy * dy).toDouble()

            var imax = a
            var dmax = -1.0
            for (i in a + 1 until b) {
                val px = unpackX(points[i])
                val py = unpackY(points[i])
                val d2 = if (norm2 == 0.0) {
                    val ex = (px - ax).toLong()
                    val ey = (py - ay).toLong()
                    (ex * ex + ey * ey).toDouble()
                } else {
                    val ex = (px - ax).toLong()
                    val ey = (py - ay).toLong()
                    val t = ((ex * dx + ey * dy) / norm2).coerceIn(0.0, 1.0)
                    val fx = ex - t * dx
                    val fy = ey - t * dy
                    fx * fx + fy * fy
                }
                if (d2 > dmax) {
                    dmax = d2
                    imax = i
                }
            }

            if (dmax > tol2) {
                keep[imax] = true
                stack.addLast(Pair(a, imax))
                stack.addLast(Pair(imax, b))
            }
        }

        return points.filterIndexed { index, _ -> keep[index] }
    }

    /**
     * Splits a closed loop at its farthest vertex pair, Douglas-Peucker each
     * half.
     */
    private fun simplifyClosed(points: List<Int>): List<Int> {
        val n = points.size
        if (n < 4) {
            return points.toList()
        }

        val first = points[0]
        var i1 = 0
        var best = -1L
        for (i in 0 until n) {
            val d = dist2(unpackX(points[i]), unpackY(points[i]), unpackX(first), unpackY(first))
            if (d > best) {
                best = d
                i1 = i
            }
        }
        if (i1 == 0) {
            i1 = n / 2
        }

        val chain1 = simplifyOpen(points.subList(0, i1 + 1), SIMPLIFY_TOL)
        val chain2 = simplifyOpen(points.subList(i1, n) + first, SIMPLIFY_TOL)
        return chain1.dropLast(1) + chain2.dropLast(1)
    }

    /**
     * Rounds to 1 decimal and drops consecutive duplicate vertices.
     */
    private fun roundCoords(loop: List<Int>): List<Pair<Float, Float>> {
        val rounded = loop.map { vertex ->
            Pair(round1(unpackX(vertex).toFloat()), round1(unpackY(vertex).toFloat()))
        }
        val deduped = mutableListOf<Pair<Float, Float>>()
        for (point in rounded) {
            if (deduped.isEmpty() || point != deduped.last()) {
                deduped.add(point)
            }
        }
        if (deduped.size > 1 && deduped.first() == deduped.last()) {
            deduped.removeAt(deduped.size - 1)
        }
        return deduped
    }

    private fun round1(value: Float): Float {
        return Math.round(value * 10F) / 10F
    }
}
