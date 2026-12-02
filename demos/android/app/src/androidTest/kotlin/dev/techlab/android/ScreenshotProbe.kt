package dev.techlab.android

import android.app.Instrumentation
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import dev.techlab.android.screenshot.ScreenshotActivity
import org.json.JSONObject
import java.io.File
import java.util.concurrent.FutureTask

/** Drives the same button and checks the same saved artifacts as an interactive run. */
internal class ScreenshotProbe(private val instrumentation: Instrumentation) {
    fun run(repetitions: Int) {
        require(repetitions > 0) { "repeat must be positive" }
        val intent = Intent(instrumentation.targetContext, ScreenshotActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as ScreenshotActivity
        try {
            repeat(repetitions) { run ->
                val clicked = await("enabled run button") {
                    onMain {
                        if (activity.runButton.isEnabled) activity.runButton.performClick() else null
                    }
                }
                check(clicked) { "Run button did not accept click" }
                val report = await("capture report") {
                    onMain {
                        activity.lastFailure?.let { error(it) }
                        activity.lastReport
                    }
                }
                status("run=${run + 1} report=${report.absolutePath}")
                validate(report)
            }
        } finally {
            onMain { activity.finish() }
        }
    }

    private fun validate(report: File) {
        val trials = JSONObject(report.readText()).getJSONArray("trials")
        val pending = mutableSetOf("baseline", "offscreen", "live")
        for (i in 0 until trials.length()) {
            val trial = trials.getJSONObject(i)
            val mode = trial.getString("mode")
            check(pending.remove(mode)) { "Duplicate or unknown mode: $mode" }
            val metrics = trial.getJSONObject("measurements")
            val frames = metrics.getJSONObject("frameGapMs")
            check(frames.getInt("samples") > 0) { "$mode: no frame samples" }
            val scroll = metrics.getJSONObject("scroll")
            for (layer in listOf("outer", "inner")) {
                val movement = scroll.getJSONObject(layer)
                val changed = movement.getInt("changes")
                check(if (mode == "live") changed > 0 else changed == 0) {
                    "$mode $layer: $changed offset changes"
                }
                val start = movement.getInt("startY")
                check(start == movement.getInt("endY")) { "$mode $layer: offset not restored" }
            }
            if (mode != "baseline") {
                val pixels = trial.getJSONObject("pixels")
                check(pixels.getBoolean("complete")) { "$mode: pixel check failed: $pixels" }
                val image = File(report.parentFile, trial.getString("image"))
                val bitmap = checkNotNull(BitmapFactory.decodeFile(image.absolutePath)) {
                    "$mode: could not decode ${image.absolutePath}"
                }
                try {
                    status("$mode PNG ${bitmap.width}x${bitmap.height} ${image.absolutePath}")
                } finally {
                    bitmap.recycle()
                }
            }
            status("$mode frames=${frames.getInt("samples")} p95=${frames.getDouble("p95")}ms " +
                "max=${frames.getDouble("max")}ms scroll(outer/inner)=" +
                "${scroll.getJSONObject("outer").getInt("changes")}/${scroll.getJSONObject("inner").getInt("changes")}")
        }
        check(pending.isEmpty()) { "Missing modes: $pending" }
    }

    private fun <T : Any> await(label: String, read: () -> T?): T {
        val until = SystemClock.elapsedRealtime() + 120_000
        while (SystemClock.elapsedRealtime() < until) {
            read()?.let { return it }
            SystemClock.sleep(500)
        }
        error("Timed out waiting for $label")
    }

    private fun <T> onMain(action: () -> T): T {
        val task = FutureTask { action() }
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    private fun status(line: String) =
        instrumentation.sendStatus(1, Bundle().apply { putString("stream", "\n$line\n") })
}
