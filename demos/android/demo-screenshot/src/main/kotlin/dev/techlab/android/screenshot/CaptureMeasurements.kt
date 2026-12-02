package dev.techlab.android.screenshot

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.view.Choreographer
import android.widget.ScrollView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil

/** Receives every actual offset change, including two changes within one display frame. */
open class TrackedScrollView(context: Context) : ScrollView(context) {
    internal var captureOffsetObserver: ((Int) -> Unit)? = null

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (t != oldt) captureOffsetObserver?.invoke(t)
    }
}

/** Compare actual main-looper dispatch gaps against a no-capture run on the same display. */
class CaptureMeasurements(
    private val activity: Activity,
    outer: ScrollView,
    inner: ScrollView,
) : Choreographer.FrameCallback {
    private val outerView = outer as TrackedScrollView
    private val innerView = inner as TrackedScrollView
    private val choreographer = Choreographer.getInstance()
    private var running = false
    private var startNs = 0L
    private var firstFrameNs = 0L
    private var previousFrameNs = 0L
    private var refreshHz = 0.0
    private val gapsNs = ArrayList<Long>()
    private lateinit var outerTrace: OffsetTrace
    private lateinit var innerTrace: OffsetTrace
    private var mainWorkCalls = 0
    private var mainWorkNs = 0L
    private var longestWorkNs = 0L

    fun start() {
        check(Looper.myLooper() === Looper.getMainLooper())
        check(!running && outerView.captureOffsetObserver == null && innerView.captureOffsetObserver == null)
        refreshHz = checkNotNull(activity.window.decorView.display).refreshRate.toDouble()
        check(refreshHz.isFinite() && refreshHz > 0) { "Display refresh rate unavailable" }
        startNs = System.nanoTime()
        firstFrameNs = 0L
        previousFrameNs = 0L
        mainWorkCalls = 0
        mainWorkNs = 0
        longestWorkNs = 0
        gapsNs.clear()
        outerTrace = OffsetTrace(outerView.scrollY, startNs)
        innerTrace = OffsetTrace(innerView.scrollY, startNs)
        outerView.captureOffsetObserver = outerTrace::record
        innerView.captureOffsetObserver = innerTrace::record
        running = true
        choreographer.postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        // The platform's frameTimeNanos is the scheduled frame time, not our callback arrival.
        val now = System.nanoTime()
        if (previousFrameNs == 0L) firstFrameNs = now else gapsNs.add(now - previousFrameNs)
        previousFrameNs = now
        choreographer.postFrameCallback(this)
    }

    /** Times only the synchronous work inside this block; async tile callbacks need their own block. */
    fun <T> measureMain(block: () -> T): T {
        check(running && Looper.myLooper() === Looper.getMainLooper())
        val began = System.nanoTime()
        try {
            return block()
        } finally {
            val elapsed = System.nanoTime() - began
            mainWorkCalls++
            mainWorkNs += elapsed
            longestWorkNs = maxOf(longestWorkNs, elapsed)
        }
    }

    fun stop(): JSONObject {
        check(running && Looper.myLooper() === Looper.getMainLooper())
        val endNs = System.nanoTime()
        running = false
        choreographer.removeFrameCallback(this)
        outerView.captureOffsetObserver = null
        innerView.captureOffsetObserver = null
        val sorted = gapsNs.sorted()
        fun percentile(fraction: Double): Any {
            if (sorted.isEmpty()) return JSONObject.NULL
            val rank = ceil(sorted.size * fraction).toInt()
            return millis(sorted[rank - 1])
        }
        val thresholdMs = 1.5 * 1000.0 / refreshHz
        return JSONObject()
            .put("durationMs", millis(endNs - startNs))
            .put("refreshHz", refreshHz)
            .put("frameGapMs", JSONObject()
                .put("samples", sorted.size)
                .put("firstFrameAtMs", if (firstFrameNs == 0L) JSONObject.NULL else millis(firstFrameNs - startNs))
                .put("raw", JSONArray(gapsNs.map(::millis)))
                .put("p95", percentile(0.95))
                .put("p99", percentile(0.99))
                .put("max", sorted.lastOrNull()?.let(::millis) ?: JSONObject.NULL)
                .put("thresholdMs", thresholdMs)
                .put("overBudget", sorted.count { millis(it) > thresholdMs }))
            .put("mainWorkMs", JSONObject()
                .put("calls", mainWorkCalls)
                .put("total", millis(mainWorkNs))
                .put("max", millis(longestWorkNs)))
            .put("scroll", JSONObject()
                .put("outer", outerTrace.json(outerView.scrollY))
                .put("inner", innerTrace.json(innerView.scrollY)))
    }
}

private class OffsetTrace(val startY: Int, val startNs: Long) {
    private val offsets = ArrayList<Pair<Long, Int>>()

    fun record(y: Int) {
        offsets.add(System.nanoTime() - startNs to y)
    }

    fun json(endY: Int): JSONObject {
        val trace = JSONArray()
        for ((time, y) in offsets) {
            trace.put(JSONObject().put("atMs", millis(time)).put("y", y))
        }
        return JSONObject()
            .put("startY", startY)
            .put("endY", endY)
            .put("changes", offsets.size)
            .put("maxDistancePx", offsets.maxOfOrNull { abs(it.second - startY) } ?: 0)
            .put("trace", trace)
    }
}

private fun millis(ns: Long): Double = ns / 1_000_000.0
