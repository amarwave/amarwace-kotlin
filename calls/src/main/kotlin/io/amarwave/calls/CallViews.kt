package io.amarwave.calls

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.track.VideoTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Runs [draw] for every change of a call, while the view is on the screen. */
private class Watch(private val draw: () -> Unit) {
    private var scope: CoroutineScope? = null
    private var job: Job? = null
    var call: AmarWaveCall? = null
        set(value) {
            if (field === value) return
            field = value
            watch()
        }

    fun attached() {
        scope = CoroutineScope(Dispatchers.Main.immediate)
        watch()
    }

    fun detached() {
        scope?.cancel()
        scope = null
    }

    private fun watch() {
        job?.cancel()
        val call = call ?: return draw()
        job = scope?.launch { call.changes.collect { draw() } }
    }
}

/**
 * The picture of one user in a call, for a design of your own. Without a picture it is
 * empty, so that an avatar behind it can be seen.
 *
 * ```kotlin
 * video.show(call, "karim")
 * ```
 */
public class CallVideo @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    public enum class Fit {
        /** Fills the box, unless more than 30% of the picture would be cut off. */
        AUTO,

        /** Fills the box and cuts the rest off. */
        COVER,

        /** Shows the whole picture. */
        CONTAIN,
    }

    public var fit: Fit = Fit.AUTO
        set(value) {
            field = value
            requestLayout()
        }

    /** Knows the size of the picture. */
    private inner class Picture : TextureViewRenderer(context) {
        override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
            super.onFrameResolutionChanged(videoWidth, videoHeight, rotation)
            val upright = rotation % 180 == 0
            val now = (if (upright) videoWidth else videoHeight).toFloat() / (if (upright) videoHeight else videoWidth)
            this@CallVideo.post {
                shape = now
                this@CallVideo.requestLayout()
            }
        }
    }

    private val watch = Watch(::draw)
    private var userId = ""
    private var picture: Picture? = null
    private var track: VideoTrack? = null

    /** Tells the call how big the picture is. */
    private var tell: ((width: Int, height: Int) -> Unit)? = null
    private var told = 0 to 0

    /** Width through height of the picture. */
    private var shape = 0f

    /** Show this user. Call it again for another one. */
    public fun show(call: AmarWaveCall?, userId: String) {
        val same = watch.call === call
        this.userId = userId
        watch.call = call
        if (same) draw()
    }

    private fun draw() {
        val call = watch.call
        val now = if (isAttachedToWindow) call?.picture(userId) else null
        if (now !== track) {
            drop()
            if (now != null && call != null) {
                track = now
                val user = userId
                tell = { width, height -> call.size(user, this, width, height) }
                picture = Picture().also {
                    call.prepare(it)
                    addView(it)
                    now.addRenderer(it)
                }
            }
        }
        picture?.setMirror(call != null && userId == call.me && call.frontCamera)
    }

    private fun drop() {
        val old = picture ?: return
        track?.removeRenderer(old)
        removeView(old)
        old.release()
        tell?.invoke(0, 0)
        tell = null
        told = 0 to 0
        picture = null
        track = null
        shape = 0f
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        watch.attached()
    }

    override fun onDetachedFromWindow() {
        watch.detached()
        drop()
        super.onDetachedFromWindow()
    }

    private fun covers(place: Float) = when (fit) {
        Fit.COVER -> true
        Fit.CONTAIN -> false
        Fit.AUTO -> place / shape >= 0.7f && shape / place >= 0.7f
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        setMeasuredDimension(getDefaultSize(0, widthSpec), getDefaultSize(0, heightSpec))
        place { it, width, height, _, _ -> it.measure(exactly(width), exactly(height)) }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        place { it, width, height, x, y ->
            it.layout(x, y, x + width, y + height)
            if (told != width to height) {
                told = width to height
                tell?.invoke(width, height)
            }
        }
    }

    /** The renderer fills its own box, so the box has the shape of the picture when all of it must be seen. */
    private inline fun place(what: (view: View, width: Int, height: Int, x: Int, y: Int) -> Unit) {
        val view = picture ?: return
        var width = measuredWidth
        var height = measuredHeight
        if (width > 0 && height > 0 && shape > 0 && !covers(width.toFloat() / height)) {
            if (width > height * shape) width = (height * shape).toInt() else height = (width / shape).toInt()
        }
        what(view, width, height, (measuredWidth - width) / 2, (measuredHeight - height) / 2)
    }
}

private fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

/**
 * Shows everybody in a call: one other person big with your own picture in the corner, or a
 * grid. For a design of your own use [CallVideo].
 */
public class CallView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    private val watch = Watch(::draw)
    private val tiles = LinkedHashMap<String, Tile>()

    /** One other person, and the own picture small in the corner. */
    private var two = false

    public var call: AmarWaveCall?
        get() = watch.call
        set(value) {
            watch.call = value
        }

    /** The name to show for a user ID. */
    public var name: (userId: String) -> String = { it }
        set(value) {
            field = value
            draw()
        }

    private fun draw() {
        val call = call
        val here = call?.people.orEmpty().filterValues { it == PersonState.JOINED || it == PersonState.RINGING }.keys
        val others = if (call == null) emptyList() else here.filter { it != call.me }
        two = others.size == 1
        val all = if (call == null) emptyList() else others + call.me
        for (gone in tiles.keys - all.toSet()) removeView(tiles.remove(gone))
        for (id in all) {
            val tile = tiles.getOrPut(id) { Tile(context).also(::addView) }
            tile.draw(call!!, id, name(id), small = two && id == call.me)
        }
        // The small picture lies on the big one.
        if (two) tiles[call!!.me]?.let { if (getChildAt(childCount - 1) !== it) it.bringToFront() }
        requestLayout()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        watch.attached()
    }

    override fun onDetachedFromWindow() {
        watch.detached()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        setMeasuredDimension(getDefaultSize(0, widthSpec), getDefaultSize(0, heightSpec))
        place { view, width, height, _, _ -> view.measure(exactly(width), exactly(height)) }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        place { view, width, height, x, y -> view.layout(x, y, x + width, y + height) }
    }

    private inline fun place(what: (view: View, width: Int, height: Int, x: Int, y: Int) -> Unit) {
        val me = call?.me
        val all = tiles.entries.sortedBy { it.key == me }.map { it.value }
        if (all.isEmpty()) return
        if (two) {
            what(all[0], measuredWidth, measuredHeight, 0, 0)
            what(all[1], dp(96), dp(136), measuredWidth - dp(108), dp(12))
            return
        }
        // Two in a row from four people on, so that it stays readable on a phone.
        val columns = if (all.size > 3) 2 else 1
        val rows = (all.size + columns - 1) / columns
        val gap = dp(6)
        val height = (measuredHeight - gap * (rows - 1)) / rows
        all.forEachIndexed { i, view ->
            val inRow = minOf(columns, all.size - i / columns * columns)
            val width = (measuredWidth - gap * (inRow - 1)) / inRow
            what(view, width, height, i % columns * (width + gap), i / columns * (height + gap))
        }
    }

    private fun dp(size: Int) = (size * resources.displayMetrics.density).toInt()

    /** One person: the picture or the first letter of the name, and the name below. */
    private inner class Tile(context: Context) : FrameLayout(context) {
        private val letter = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        private val video = CallVideo(context)
        private val label = TextView(context).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xA6000000.toInt())
            setPadding(dp(6), dp(2), dp(6), dp(2))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val border = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(4).toFloat() // half of it is outside
            color = 0xFF10B981.toInt()
        }
        private var speaks = false

        init {
            addView(letter, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(video, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            val below = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START)
            below.setMargins(dp(6), dp(6), dp(6), dp(6))
            addView(label, below)
        }

        @SuppressLint("SetTextI18n")
        fun draw(call: AmarWaveCall, id: String, name: String, small: Boolean) {
            val note = if (call.people[id] == PersonState.RINGING) " …" else if (call.isMuted(id)) " 🔇" else ""
            label.text = name + note
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (small) 11f else 13f)
            letter.text = if (name.isEmpty()) "" else String(Character.toChars(name.codePointAt(0))).uppercase()
            letter.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (small) 24f else 44f)
            setBackgroundColor(if (small) 0xFF374151.toInt() else 0xFF1F2937.toInt())
            speaks = id in call.speaking
            invalidate()
            video.show(call, id)
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (speaks) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), border)
        }
    }
}
