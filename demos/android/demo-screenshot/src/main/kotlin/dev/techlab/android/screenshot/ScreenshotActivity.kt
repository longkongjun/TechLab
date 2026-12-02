package dev.techlab.android.screenshot

import android.app.Activity
import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.util.Locale

class ScreenshotActivity : Activity() {
    lateinit var runButton: Button
        private set
    var lastReport: File? = null
        private set
    var lastFailure: String? = null
        private set
    private lateinit var scene: NestedScene
    private lateinit var experiment: CaptureExperiment
    private lateinit var status: TextView
    private lateinit var details: Button
    private lateinit var pulse: View
    private var reportData: JSONObject? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scene = NestedScene(this)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.WHITE)
        }
        page.addView(label("嵌套滚动截图", 22))
        page.addView(label("两层均从中段开始。运行时观察下方色条是否停顿，以及列表是否移位。", 14))
        val controls = LinearLayout(this)
        runButton = Button(this).apply {
            text = "运行三组对照"
            isEnabled = false
            setOnClickListener {
                if (experiment.running) cancelRun(true) else startRun()
            }
        }
        details = Button(this).apply {
            text = "结果与长图"
            isEnabled = false
            setOnClickListener { showResults() }
        }
        for (button in listOf(runButton, details)) {
            controls.addView(button, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        page.addView(controls)
        status = label("准备中", 14).apply {
            // Keep the viewport geometry identical when the phase or its measurements change.
            setLines(3)
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusHeight = kotlin.math.ceil(status.lineHeight * 3.5).toInt() + dp(4)
        page.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, statusHeight))
        pulse = object : View(this) {
            private val paint = Paint().apply { color = Color.rgb(17, 104, 94) }

            override fun onDraw(canvas: Canvas) {
                canvas.drawColor(Color.rgb(221, 230, 227))
                if (!::experiment.isInitialized || !experiment.running) return
                val length = width / 6f
                val phase = (SystemClock.uptimeMillis() % 1600) / 800f
                val left = (1f - kotlin.math.abs(phase - 1f)) * (width - length)
                canvas.drawRect(left, 0f, left + length, height.toFloat(), paint)
                postInvalidateOnAnimation()
            }
        }
        page.addView(pulse, LinearLayout.LayoutParams(MATCH_PARENT, dp(4)))
        page.addView(scene.outer, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(page)
        experiment = CaptureExperiment(this, scene, { status.text = it }, ::finished, ::failed)
        scene.outer.post {
            scene.resetAnchors()
            status.text = "就绪。可先上下滑动两个容器，再运行对照。"
            runButton.isEnabled = true
        }
    }

    private fun startRun() {
        lastFailure = null
        lastReport = null
        reportData = null
        details.isEnabled = false
        runButton.text = "取消对照"
        experiment.start()
        pulse.invalidate()
    }

    private fun cancelRun(restore: Boolean) {
        experiment.cancel(restore)
        failed(if (restore) "对照已取消" else "已停止自动滚动，可继续操作")
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && ::experiment.isInitialized &&
            experiment.drivingViewport && isTouchInside(scene.outer, event)
        ) {
            cancelRun(false)
        }
        return super.dispatchTouchEvent(event)
    }

    private fun isTouchInside(view: View, event: MotionEvent): Boolean {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return event.rawX >= location[0] && event.rawX < location[0] + view.width &&
            event.rawY >= location[1] && event.rawY < location[1] + view.height
    }

    private fun finished(file: File, report: JSONObject) {
        reportData = report
        runButton.text = "再次运行"
        details.isEnabled = true
        status.text = summaries(report, detailed = false)
        lastReport = file
    }

    private fun failed(message: String) {
        lastFailure = message
        runButton.text = "重新运行"
        status.text = message
    }

    private fun summaries(report: JSONObject, detailed: Boolean): String {
        val trials = report.getJSONArray("trials")
        return (0 until trials.length()).joinToString(if (detailed) "\n\n" else "\n") { i ->
            val trial = trials.getJSONObject(i)
            val name = when (trial.getString("mode")) {
                "baseline" -> "基线"
                "offscreen" -> "离屏"
                else -> "拼接"
            }
            val measurements = trial.getJSONObject("measurements")
            val gaps = measurements.getJSONObject("frameGapMs")
            val scroll = measurements.getJSONObject("scroll")
            val outer = scroll.getJSONObject("outer")
            val inner = scroll.getJSONObject("inner")
            val coverage = trial.optJSONObject("pixels")?.let {
                if (it.getBoolean("complete")) "完整" else "缺损"
            } ?: "空载"
            val max = metric(gaps, "max")
            if (detailed) {
                val work = measurements.getJSONObject("mainWorkMs")
                "$name · $coverage\n" +
                    "外层移动 ${outer.getInt("changes")} 次，内层 ${inner.getInt("changes")} 次\n" +
                    "主线程帧回调间隔 P95 / P99 / 最大  ${metric(gaps,"p95")} / ${metric(gaps,"p99")} / $max ms\n" +
                    "超过 ${metric(gaps,"thresholdMs")} ms  ${gaps.getInt("overBudget")} / ${gaps.getInt("samples")} 次\n" +
                    "同步采集单段最长 ${metric(work, "max")} ms"
            } else {
                "$name · $coverage　外/内移动 ${outer.getInt("changes")}/${inner.getInt("changes")}　最长 ${max}ms"
            }
        }
    }

    private fun metric(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "—" else String.format(Locale.ROOT, "%.1f", obj.getDouble(key))

    private fun showResults() {
        val report = reportData ?: return
        AlertDialog.Builder(this)
            .setTitle("完整性、前台滚动与主线程")
            .setMessage(summaries(report, detailed = true))
            .setNeutralButton("离屏图") { _, _ -> preview(report, "offscreen") }
            .setNegativeButton("拼接图") { _, _ -> preview(report, "live") }
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun preview(report: JSONObject, mode: String) {
        val dir = lastReport?.parentFile ?: return
        val trials = report.getJSONArray("trials")
        val trial = (0 until trials.length()).map { trials.getJSONObject(it) }.first { it.getString("mode") == mode }
        val path = File(dir, trial.getString("image")).path
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        opts.inSampleSize = 1
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > 2400) opts.inSampleSize *= 2
        opts.inJustDecodeBounds = false
        val image = BitmapFactory.decodeFile(path, opts) ?: return
        val view = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(image)
        }
        AlertDialog.Builder(this).setTitle(if (mode == "live") "前台拼接长图" else "离屏长图")
            .setView(view).setPositiveButton("关闭", null)
            .setOnDismissListener { view.setImageDrawable(null); image.recycle() }.show()
    }

    private fun label(value: String, size: Int) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(Color.rgb(24, 36, 48))
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value + .5f).toInt()

    override fun onStop() {
        if (experiment.running) cancelRun(true)
        super.onStop()
    }

    override fun onDestroy() {
        experiment.close()
        super.onDestroy()
    }
}
