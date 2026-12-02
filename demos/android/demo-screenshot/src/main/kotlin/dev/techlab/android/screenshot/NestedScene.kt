package dev.techlab.android.screenshot

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Synthetic document with a fixed-height inner viewport and identifiable scanlines. */
internal class NestedScene(private val context: Context) {
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (density * value).roundToInt().coerceAtLeast(1)

    private data class Row(val id: Int, val label: String, val height: Int, val color: Int)
    private fun row(id: Int, label: String, color: Int) =
        Row(id, label, dp(38 + id % 4 * 6), color)

    private val prefix = (1..12).map { row(it, "外层  %02d".format(it), 0xffe6edf2.toInt()) }
    private val rowsInside = (1..7).map { row(12 + it, "内层  %02d / 07".format(it), 0xffc4e5dc.toInt()) }
    private val suffix = (1..10).map { row(19 + it, "外层  %02d".format(12 + it), 0xffe6edf2.toInt()) } +
        row(30, "页尾  END", 0xffffd787.toInt())
    private val expanded = prefix + rowsInside + suffix
    private val prefixHeight = prefix.sumOf { it.height }
    private val innerHeight = rowsInside.sumOf { it.height }
    private val fullHeight = expanded.sumOf { it.height }
    private val innerViewport = rowsInside.take(2).sumOf { it.height }

    val outer = TrackedScrollView(context)
    val inner = object : TrackedScrollView(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
            return super.dispatchTouchEvent(event)
        }
    }
    private val liveContent = column()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var active: ScrollCapture? = null
    @Volatile private var expectedWidth = 0

    init {
        for (viewport in listOf(outer, inner)) {
            viewport.isVerticalScrollBarEnabled = false
            viewport.isVerticalFadingEdgeEnabled = false
            viewport.overScrollMode = View.OVER_SCROLL_NEVER
            viewport.setPadding(0, 0, 0, 0)
            viewport.setBackgroundColor(Color.WHITE)
        }
        addRows(liveContent, prefix)
        val inside = column()
        addRows(inside, rowsInside)
        inner.addView(inside)
        liveContent.addView(inner, LinearLayout.LayoutParams(-1, innerViewport))
        addRows(liveContent, suffix)
        outer.addView(liveContent)
    }

    private fun column() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.WHITE)
    }

    private fun addRows(parent: LinearLayout, rows: List<Row>) {
        for (r in rows) parent.addView(MarkerRow(r), LinearLayout.LayoutParams(-1, r.height))
    }

    // R identifies the row, G/B identify every individual scanline. The right rail is inverted.
    private fun marker(id: Int, y: Int) = Color.rgb(32 + id * 5, y ushr 8, y and 255)
    private fun rightMarker(left: Int) = left xor 0x00ffffff

    private inner class MarkerRow(private val row: Row) : View(this@NestedScene.context) {
        private val paint = Paint()
        private val rail = dp(6)
        private val sourceRect = Rect()
        private val destination = Rect()
        private val strip = Bitmap.createBitmap(2 * rail, row.height, Bitmap.Config.ARGB_8888).also { bitmap ->
            val stride = 2 * rail
            val colors = IntArray(stride * row.height)
            for (y in 0 until row.height) {
                val color = marker(row.id, y)
                colors.fill(color, y * stride, y * stride + rail)
                colors.fill(rightMarker(color), y * stride + rail, (y + 1) * stride)
            }
            bitmap.setPixels(colors, 0, stride, 0, 0, stride, row.height)
        }
        init { contentDescription = row.label }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(row.color)
            paint.isAntiAlias = false
            paint.color = Color.WHITE
            canvas.drawRect(0f, (height - 1).toFloat(), width.toFloat(), height.toFloat(), paint)
            paint.isAntiAlias = true
            paint.textSize = dp(16).toFloat()
            paint.color = 0xff182e32.toInt()
            val baseline = (height - paint.ascent() - paint.descent()) / 2
            canvas.drawText(row.label, dp(17).toFloat(), baseline, paint)
            paint.isFilterBitmap = false
            paint.isAntiAlias = false
            paint.isDither = false
            sourceRect.set(0, 0, rail, height)
            destination.set(0, 0, rail, height)
            canvas.drawBitmap(strip, sourceRect, destination, paint)
            sourceRect.offset(rail, 0)
            destination.set(width - rail, 0, width, height)
            canvas.drawBitmap(strip, sourceRect, destination, paint)
        }
    }

    fun resetAnchors() {
        outer.scrollTo(0, (prefixHeight - outer.height / 3).coerceAtLeast(0))
        inner.scrollTo(0, (innerHeight - innerViewport) / 2)
    }

    private fun newOutput(): Bitmap {
        val width = outer.width
        require(width > 2 && outer.height > 0) { "等待滚动容器完成布局" }
        val size = width.toLong() * fullHeight * 4
        require(size <= 96L * 1024 * 1024) { "截图像素超过 96 MiB 实验上限" }
        expectedWidth = width
        return Bitmap.createBitmap(width, fullHeight, Bitmap.Config.ARGB_8888)
    }

    /** This deliberately performs real View construction, layout and drawing on the UI thread. */
    fun captureOffscreen(): Bitmap {
        val bitmap = newOutput()
        val replica = column()
        addRows(replica, expanded)
        replica.measure(View.MeasureSpec.makeMeasureSpec(bitmap.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        check(replica.measuredHeight == fullHeight)
        replica.layout(0, 0, bitmap.width, replica.measuredHeight)
        replica.draw(Canvas(bitmap))
        return bitmap
    }

    fun captureByScrolling(
        onComplete: (Bitmap) -> Unit,
        onError: (Throwable) -> Unit,
        mainStep: (() -> Unit) -> Unit = { it() },
    ) {
        check(active == null) { "滚动截图已在运行" }
        val session = ScrollCapture(onComplete, onError, mainStep)
        active = session
        session.next()
    }

    fun cancelCapture(restore: Boolean = true) {
        active?.stop(restore)
    }

    private fun hostActivity(): Activity {
        var owner: Context = context
        while (owner is ContextWrapper) {
            if (owner is Activity) return owner
            owner = owner.baseContext
        }
        error("滚动取帧需要 Activity 窗口")
    }

    private inner class ScrollCapture(
        private val onComplete: (Bitmap) -> Unit,
        private val onError: (Throwable) -> Unit,
        private val mainStep: (() -> Unit) -> Unit,
    ) {
        private val originalOuter = outer.scrollY
        private val originalInner = inner.scrollY
        private val timeout = Runnable { fail(IllegalStateException("等待绘制或窗口取帧超时")) }
        private var output: Bitmap? = null
        private var y = 0
        private var staleRetries = 0

        fun next(): Unit = guarded {
            val image = output ?: newOutput().also { output = it }
            if (y == fullHeight) {
                output = null
                stop(restore = true)
                onComplete(image)
            } else {
                check(outer.isShown && outer.width == image.width && outer.height > 0) { "前台视口已改变" }
                val contentY: Int
                val remaining: Int
                when {
                    y < prefixHeight -> {
                        contentY = y
                        remaining = prefixHeight - y
                    }
                    y < prefixHeight + innerHeight -> {
                        val inDocument = y - prefixHeight
                        inner.scrollTo(0, inDocument)
                        val inViewport = inDocument - inner.scrollY
                        contentY = prefixHeight + inViewport
                        remaining = minOf(innerViewport - inViewport, innerHeight - inDocument)
                    }
                    else -> {
                        contentY = y - innerHeight + innerViewport
                        remaining = fullHeight - y
                    }
                }
                outer.scrollTo(0, contentY)
                val localTop = contentY - outer.scrollY
                val height = minOf(remaining, outer.height - localTop, dp(260))
                check(localTop >= 0 && height > 0) { "前台视口未覆盖目标行 $y" }
                val location = IntArray(2)
                outer.getLocationInWindow(location)
                val source = Rect(location[0], location[1] + localTop,
                    location[0] + image.width, location[1] + localTop + height)
                awaitFrame(source)
            }
        }

        private fun awaitFrame(source: Rect) {
            mainHandler.removeCallbacks(timeout)
            mainHandler.postDelayed(timeout, 5000)
            if (Build.VERSION.SDK_INT >= 29 && outer.isHardwareAccelerated) {
                outer.viewTreeObserver.registerFrameCommitCallback { copy(source) }
            } else {
                // On older APIs allow the invalidated traversal to draw before issuing PixelCopy.
                outer.postOnAnimation { outer.postOnAnimation { copy(source) } }
            }
            outer.invalidate()
        }

        private fun copy(source: Rect): Unit = guarded {
            val tile = Bitmap.createBitmap(source.width(), source.height(), Bitmap.Config.ARGB_8888)
            PixelCopy.request(hostActivity().window, source, tile, { result ->
                if (active === this) guarded {
                    check(result == PixelCopy.SUCCESS) { "PixelCopy 错误 $result" }
                    val expected = expectedMarkerAt(y)
                    if (tile.getPixel(1, 0) != expected && staleRetries++ < 2) {
                        tile.recycle()
                        awaitFrame(source)
                    } else {
                        val image = checkNotNull(output)
                        Canvas(image).drawBitmap(tile, null, Rect(0, y, image.width, y + tile.height), null)
                        y += tile.height
                        tile.recycle()
                        staleRetries = 0
                        mainHandler.removeCallbacks(timeout)
                        // Do not nest one measured main-thread step inside another.
                        mainHandler.post { next() }
                    }
                } else tile.recycle()
            }, mainHandler)
        }

        private fun guarded(action: () -> Unit) {
            if (active !== this) return
            try { mainStep(action) } catch (e: Exception) { fail(e) } catch (e: OutOfMemoryError) { fail(e) }
        }

        fun stop(restore: Boolean) {
            mainHandler.removeCallbacks(timeout)
            active = null
            output?.recycle()
            output = null
            if (restore) {
                inner.scrollTo(0, originalInner)
                outer.scrollTo(0, originalOuter)
            }
        }

        private fun fail(error: Throwable) {
            if (active !== this) return
            stop(restore = true)
            onError(error)
        }
    }

    private fun expectedMarkerAt(y: Int): Int {
        var localY = y
        for (row in expanded) {
            if (localY < row.height) return marker(row.id, localY)
            localY -= row.height
        }
        error("文档坐标超界 $y")
    }

    /** Reads the finished pixels only (safe on a worker). Never consults the live View tree. */
    fun verify(bitmap: Bitmap): JSONObject {
        val dimensionsMatch = bitmap.width == expectedWidth && bitmap.height == fullHeight
        val count = minOf(fullHeight, bitmap.height)
        val left = IntArray(count)
        val right = IntArray(count)
        bitmap.getPixels(left, 0, 1, 1, 0, 1, count)
        bitmap.getPixels(right, 0, 1, bitmap.width - 2, 0, 1, count)
        var y = 0
        var badLines = 0
        val badRows = JSONArray()
        var firstBadY = -1
        for (row in expanded) {
            var rowMatches = true
            for (line in 0 until row.height) {
                val expected = marker(row.id, line)
                if (y >= count || left[y] != expected || right[y] != rightMarker(expected)) {
                    rowMatches = false
                    if (firstBadY == -1) firstBadY = y
                    badLines++
                }
                y++
            }
            if (!rowMatches) badRows.put(row.label)
        }
        return JSONObject().apply {
            put("complete", dimensionsMatch && badLines == 0)
            put("width", bitmap.width)
            put("height", bitmap.height)
            put("expectedWidth", expectedWidth)
            put("expectedHeight", fullHeight)
            put("outerPrefixRows", prefix.size)
            put("innerRows", rowsInside.size)
            put("outerSuffixRowsIncludingFooter", suffix.size)
            put("scanlinesChecked", count)
            put("mismatchedScanlines", badLines)
            put("firstMismatchY", firstBadY)
            put("mismatchedRows", badRows)
        }
    }
}
