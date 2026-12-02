package dev.techlab.android.screenshot

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors

internal class CaptureExperiment(
    private val activity: Activity,
    private val scene: NestedScene,
    private val onStatus: (String) -> Unit,
    private val onFinished: (File, JSONObject) -> Unit,
    private val onFailure: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val frames = Choreographer.getInstance()
    private val modes = listOf("baseline", "offscreen", "live")
    private var current: Run? = null
    private var measuring: CaptureMeasurements? = null
    private var closed = false

    val running: Boolean get() = current != null
    var drivingViewport = false
        private set

    // Publish the entire directory at once. Cancelled and failed runs never appear in nested-capture/.
    private class Run(files: File, val report: JSONObject) {
        private val id = UUID.randomUUID().toString()
        val staging = File(files, ".nested-capture-$id")
        val destination = File(files, "nested-capture/$id")
        val trials: JSONArray = report.getJSONArray("trials")
    }

    fun start() {
        checkMain()
        if (running || closed) return
        if (scene.outer.width <= 0 || scene.outer.height <= 0 || !scene.outer.isAttachedToWindow) {
            onFailure("视口尚未完成布局")
            return
        }
        val display = activity.window.decorView.display
        val report = JSONObject()
            .put("startedAt", Instant.now().toString())
            .put("device", JSONObject()
                .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT).put("release", Build.VERSION.RELEASE)
                .put("buildId", Build.ID))
            .put("display", JSONObject()
                .put("widthPx", activity.window.decorView.width)
                .put("heightPx", activity.window.decorView.height)
                .put("densityDpi", activity.resources.displayMetrics.densityDpi)
                .put("refreshHz", checkNotNull(display).refreshRate.toDouble())
                .put("outerWidthPx", scene.outer.width).put("outerHeightPx", scene.outer.height)
                .put("innerHeightPx", scene.inner.height))
            .put("minimumObservationMs", MIN_OBSERVATION_MS)
            .put("warmupFrames", 3).put("drainFrames", 2).put("trials", JSONArray())
        val run = Run(activity.filesDir, report)
        current = run
        background(run, {
            check(run.staging.mkdir()) { "无法创建输出目录" }
            val parent = checkNotNull(run.destination.parentFile)
            check(parent.isDirectory || parent.mkdirs()) { "无法创建报告目录" }
        }) { startTrial(run) }
    }

    private fun startTrial(run: Run) {
        val mode = modes[run.trials.length()]
        val label = when (mode) {
            "baseline" -> "无截图基线"
            "offscreen" -> "离屏展开绘制"
            else -> "前台滚动拼接"
        }
        onStatus("第 ${run.trials.length() + 1}/3 组 · $label")
        // Allow the status text and preceding trial's report work to settle before observing.
        afterFrames(run, 2) {
            val probe = CaptureMeasurements(activity, scene.outer, scene.inner)
            val origin = System.nanoTime()
            probe.start()
            measuring = probe
            val trial = JSONObject().put("mode", mode)
            afterFrames(run, 3) {
                if (mode == "baseline") {
                    finishObservation(run, trial, origin, null)
                } else {
                    val captureStart = System.nanoTime()
                    trial.put("captureStartAtMs", ms(captureStart - origin))
                    when (mode) {
                        "offscreen" -> {
                            val bitmap = probe.measureMain { scene.captureOffscreen() }
                            saveImage(run, trial, origin, captureStart, bitmap)
                        }
                        "live" -> {
                            drivingViewport = true
                            scene.captureByScrolling(
                                onComplete = { bitmap ->
                                    if (current === run) {
                                        drivingViewport = false
                                        guarded(run) { saveImage(run, trial, origin, captureStart, bitmap) }
                                    } else {
                                        bitmap.recycle()
                                    }
                                },
                                onError = { error -> fail(run, error) },
                                mainStep = { step -> probe.measureMain(step) },
                            )
                        }
                        else -> error("未知实验模式：$mode")
                    }
                }
            }
        }
    }

    private fun saveImage(run: Run, trial: JSONObject, origin: Long, captureStart: Long, bitmap: Bitmap) {
        val readyNs = System.nanoTime()
        val image = File(run.staging, "${trial.getString("mode")}.png")
        trial.put("image", image.name)
            .put("captureMs", ms(readyNs - captureStart))
            .put("pixelsReadyAtMs", ms(readyNs - origin))
        background(run, {
            val begin = System.nanoTime()
            try {
                image.outputStream().buffered().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG 编码失败" }
                }
                begin to System.nanoTime()
            } finally {
                bitmap.recycle()
            }
        }) { (begin, end) ->
            trial.put("encodeMs", ms(end - begin)).put("encodeDoneAtMs", ms(end - origin))
            finishObservation(run, trial, origin, image)
        }
    }

    private fun finishObservation(run: Run, trial: JSONObject, origin: Long, image: File?) {
        val remaining = (MIN_OBSERVATION_MS - (System.nanoTime() - origin) / 1_000_000L).coerceAtLeast(0)
        main.postDelayed({
            if (current === run) afterFrames(run, 2) {
                trial.put("measurements", checkNotNull(measuring).stop())
                measuring = null
                if (image == null) {
                    completeTrial(run, trial)
                } else {
                    // Reopen the delivered PNG. The pixel oracle runs outside the timing window.
                    background(run, {
                        val decoded = checkNotNull(BitmapFactory.decodeFile(image.path)) { "PNG 读取失败" }
                        try {
                            scene.verify(decoded)
                        } finally {
                            decoded.recycle()
                        }
                    }) { audit ->
                        trial.put("pixels", audit)
                        completeTrial(run, trial)
                    }
                }
            }
        }, remaining)
    }

    private fun completeTrial(run: Run, trial: JSONObject) {
        run.trials.put(trial)
        if (run.trials.length() < modes.size) {
            startTrial(run)
            return
        }
        run.report.put("finishedAt", Instant.now().toString())
        background(run, { File(run.staging, "report.json").writeText(run.report.toString(2)) }) {
            check(run.staging.renameTo(run.destination)) { "报告发布失败" }
            current = null
            onFinished(File(run.destination, "report.json"), run.report)
        }
    }

    private fun afterFrames(run: Run, count: Int, action: () -> Unit) {
        frames.postFrameCallback {
            guarded(run) {
                if (count == 1) action() else afterFrames(run, count - 1, action)
            }
        }
    }

    private fun <T> background(run: Run, work: () -> T, deliver: (T) -> Unit) {
        worker.execute {
            val result = runCatching(work)
            main.post { guarded(run) { deliver(result.getOrThrow()) } }
        }
    }

    private fun guarded(run: Run, action: () -> Unit) {
        if (current !== run) return
        try {
            action()
        } catch (error: Throwable) {
            fail(run, error)
        }
    }

    private fun fail(run: Run, error: Throwable) {
        if (current !== run) return
        cancel()
        onFailure(error.localizedMessage ?: error.javaClass.simpleName)
    }

    fun cancel(restore: Boolean = true) {
        checkMain()
        val run = current ?: return
        current = null
        drivingViewport = false
        scene.cancelCapture(restore)
        measuring?.stop()
        measuring = null
        // A running encoder/decoder owns its buffers until it exits the single-thread queue.
        worker.execute { run.staging.deleteRecursively() }
    }

    fun close() {
        checkMain()
        if (closed) return
        closed = true
        cancel()
        worker.shutdown()
    }

    private fun checkMain() = check(Looper.myLooper() === Looper.getMainLooper())
    private fun ms(nanos: Long): Double = nanos / 1_000_000.0

    private companion object {
        const val MIN_OBSERVATION_MS = 1500L
    }
}
