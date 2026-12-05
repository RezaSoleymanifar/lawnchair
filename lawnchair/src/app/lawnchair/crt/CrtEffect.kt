package app.lawnchair.crt

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import androidx.annotation.RequiresApi
import java.lang.ref.WeakReference
import kotlin.random.Random

/**
 * CRT look for the home screen (Reza 2026-12-04).
 *
 * Always on, and free once drawn: two-tone green phosphor (dark to black, light to green) with a slight horizontal phosphor blur,
 * pixelated, a visible barrel curve with dark bezel corners, scanlines and a vignette.
 * Anomalies are rare and very fast: one at a time, every 15 to 45 s at random (no flicker), each a fraction of a second. The type is random and
 * weighted by severity: flicker most often, then a fast scanline wave, then row tearing, and a whole-screen shake least often.
 * Between them nothing animates. Runs only while the launcher is in front (start in onResume, stop in onPause).
 *
 * The calendar widget (com.reza.matrix.HomeWidget) is the one exception to pixelation and blur: its small text stays crisp.
 * Its week list also snaps: scroll freely inside a week, and a scroll that stops across a week boundary flips to the next
 * (or previous) week.
 *
 * Every look setting is live (Reza 2026-12-05): no rebuild to change it. Settings are kept in the "reza_crt" preferences and
 * changed by a broadcast only the shell may send (it needs WRITE_SECURE_SETTINGS), e.g.
 *   am broadcast -a app.lawnchair.CRT_SET --es color 5CCCB8 --es pixel 2
 * Keys: on (true/false), color (hex RRGGBB), pixel (px), blur (px), curve, scan, vignette, glitch_min and glitch_max
 * (seconds between glitches; glitch_max 0 turns glitches off), reset (true: back to defaults). Box tool: bin/phone-theme.
 */
class CrtEffect(private val view: View) {
    // A shader that fails to compile turns the effect off instead of crashing the home screen.
    private val shader: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        try {
            makeShader()
        } catch (e: Throwable) {
            android.util.Log.e("CrtEffect", "shader failed, effect off", e)
            null
        }
    } else {
        null
    }
    private val enabled = shader != null
    private val choreographer = Choreographer.getInstance()
    private var running = false
    private var animating = false
    private var next = 0L
    private var kind = NONE
    private var start = 0L
    private var end = 0L
    private var t0 = 0L
    private var chan = 0f
    private val chanRect = FloatArray(4)
    private var lastWave = -1f
    private var lastFlick = 0f
    private var lastTear = 0f
    private var lastGlitch = 0f
    private var lastT = 0f
    private var calendar: WeakReference<View>? = null
    private val crisp = FloatArray(4) { -1f }
    private val loc = IntArray(2)
    private val snapped = java.util.WeakHashMap<View, Boolean>()
    private val snaps = java.util.WeakHashMap<View, WeekSnap>()
    private val prefs = view.context.getSharedPreferences("reza_crt", android.content.Context.MODE_PRIVATE)
    private var on = true
    private val color = FloatArray(3)
    private var pixel = 2f
    private var blur = 1.6f
    private var curve = 0.12f
    private var scanAmt = 0.07f
    private var vignette = 0.35f
    private var glitchMin = 15_000L
    private var glitchMax = 45_000L

    private fun load() {
        on = prefs.getBoolean("on", true)
        val c = prefs.getString("color", DEFAULT_COLOR)?.trim()?.removePrefix("#")?.toLongOrNull(16) ?: DEFAULT_COLOR.toLong(16)
        color[0] = ((c shr 16) and 0xFF) / 255f
        color[1] = ((c shr 8) and 0xFF) / 255f
        color[2] = (c and 0xFF) / 255f
        pixel = prefs.getFloat("pixel", 2f).coerceIn(1f, 12f)
        blur = prefs.getFloat("blur", 1.6f).coerceIn(0f, 12f)
        curve = prefs.getFloat("curve", 0.12f).coerceIn(0f, 0.5f)
        scanAmt = prefs.getFloat("scan", 0.07f).coerceIn(0f, 0.5f)
        vignette = prefs.getFloat("vignette", 0.35f).coerceIn(0f, 1f)
        glitchMin = (prefs.getFloat("glitch_min", 15f) * 1000).toLong().coerceAtLeast(1000)
        glitchMax = (prefs.getFloat("glitch_max", 45f) * 1000).toLong().coerceAtLeast(0)
    }

    private fun nextGlitch(now: Long): Long = if (glitchMax <= 0L) {
        Long.MAX_VALUE
    } else {
        now + glitchMin + Random.nextLong((glitchMax - glitchMin).coerceAtLeast(1L))
    }

    // Live settings from the shell (bin/phone-theme): store, reload, redraw.
    private val set = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            val e = prefs.edit()
            if (intent.getStringExtra("reset") == "true") e.clear()
            intent.getStringExtra("on")?.let { e.putBoolean("on", it.toBoolean()) }
            intent.getStringExtra("color")?.let { v ->
                val hex = v.trim().removePrefix("#")
                if (hex.length == 6 && hex.toLongOrNull(16) != null) e.putString("color", hex.uppercase())
            }
            for (k in listOf("pixel", "blur", "curve", "scan", "vignette", "glitch_min", "glitch_max")) {
                intent.getStringExtra(k)?.toFloatOrNull()?.let { e.putFloat(k, it) }
            }
            e.apply()
            load()
            android.util.Log.i("CrtEffect", "settings: ${prefs.all}")
            if (!on) {
                view.setRenderEffect(null)
            } else if (running) {
                val now = System.nanoTime() / 1_000_000
                if (kind == NONE) next = nextGlitch(now)
                apply(lastWave, lastFlick, lastTear, lastGlitch, lastT)
                resume()
            }
        }
    }

    // The calendar widget asks to jump to a week (TODAY button, unlock): place it exactly, scrolled `offset` px into the week.
    private val jump = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            val pos = intent.getIntExtra("pos", -1)
            val offset = intent.getIntExtra("offset", 0)
            if (pos < 0) return
            val list = findCalendar()?.let { findList(it) } ?: return
            if (intent.getBooleanExtra("fx", false)) channelOver(list)
            list.post {
                snaps[list]?.jumped(pos)
                (list as? android.widget.ListView)?.setSelectionFromTop(pos, -offset) ?: list.setSelection(pos)
            }
        }
    }

    // Mail filter or calendar week changed: an old-TV channel switch (picture rolls, static, then settles).
    private val channel = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            if (!running) return
            val widget = if (intent.getStringExtra("w") == "mail") MAIL else CALENDAR
            val list = findWidget(view, widget)?.let { findList(it) } ?: return
            channelOver(list)
        }
    }

    /** Old-TV channel switch over this list only. */
    private fun channelOver(list: View) {
        run {
            if (!running) return
            list.getLocationInWindow(loc)
            chanRect[0] = loc[0].toFloat()
            chanRect[1] = loc[1].toFloat()
            chanRect[2] = chanRect[0] + list.width
            chanRect[3] = chanRect[1] + list.height
            val now = System.nanoTime() / 1_000_000
            kind = CHANNEL
            start = now
            end = now + 450
            resume()
        }
    }

    init {
        load()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            view.context.registerReceiver(
                channel,
                android.content.IntentFilter("com.reza.matrix.CHANNEL"),
                android.content.Context.RECEIVER_EXPORTED,
            )
            view.context.registerReceiver(
                jump,
                android.content.IntentFilter("com.reza.matrix.CAL_JUMP"),
                android.content.Context.RECEIVER_EXPORTED,
            )
            view.context.registerReceiver(
                set,
                android.content.IntentFilter("app.lawnchair.CRT_SET"),
                android.Manifest.permission.WRITE_SECURE_SETTINGS,
                null,
                android.content.Context.RECEIVER_EXPORTED,
            )
        }
    }

    // Follow the calendar while pages slide, so the crisp area moves with it.
    private val preDraw = android.view.ViewTreeObserver.OnPreDrawListener {
        if (running && updateCrisp()) apply(lastWave, lastFlick, lastTear, lastGlitch, lastT)
        true
    }

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(nanos: Long) {
            if (!running) return
            val now = nanos / 1_000_000
            if (kind == NONE && now >= next) begin(now)
            if (kind != NONE && now >= end) {
                kind = NONE
                next = nextGlitch(now)
            }
            val f = if (kind == NONE) 0f else (now - start).toFloat() / (end - start).coerceAtLeast(1)
            val flick = if (kind == FLICKER) {
                if (Random.nextBoolean()) 0.10f + Random.nextFloat() * 0.25f else 0f
            } else {
                0f
            }
            val wave = if (kind == WAVE) f else -1f
            val tear = if (kind == TEAR) 1f else 0f
            val glitch = if (kind == SHAKE) 1f else 0f
            chan = if (kind == CHANNEL) (1f - f).coerceIn(0f, 1f) else 0f
            apply(wave, flick, tear, glitch, (now - t0) / 1000f)
            if (kind != NONE) {
                choreographer.postFrameCallback(this)
            } else {
                animating = false
                if (next != Long.MAX_VALUE) view.postDelayed({ resume() }, (next - now).coerceAtLeast(16))
            }
        }
    }

    private fun begin(now: Long) {
        val roll = Random.nextFloat()
        // no flicker (Reza): waves most often, tearing sometimes, the shake rarely
        kind = when {
            roll < 0.65f -> WAVE
            roll < 0.88f -> TEAR
            else -> SHAKE
        }
        val ms = when (kind) {
            FLICKER -> 120 + Random.nextLong(130)
            WAVE -> 280 + Random.nextLong(120)
            TEAR -> 90 + Random.nextLong(110)
            else -> 160 + Random.nextLong(140)
        }
        start = now
        end = now + ms
    }

    private fun resume() {
        if (running && !animating) {
            animating = true
            choreographer.postFrameCallback(frame)
        }
    }

    fun start() {
        if (!enabled || running) return
        running = true
        val now = System.nanoTime() / 1_000_000
        t0 = now
        kind = NONE
        next = nextGlitch(now)
        view.viewTreeObserver.addOnPreDrawListener(preDraw)
        view.post {
            if (running) {
                updateCrisp()
                apply(-1f, 0f, 0f, 0f, 0f)
            }
        }
        animating = true
        choreographer.postFrameCallback(frame)
    }

    fun stop() {
        view.viewTreeObserver.removeOnPreDrawListener(preDraw)
        running = false
        animating = false
        choreographer.removeFrameCallback(frame)
    }

    private fun apply(wave: Float, flick: Float, tear: Float, glitch: Float, t: Float) {
        lastWave = wave
        lastFlick = flick
        lastTear = tear
        lastGlitch = glitch
        lastT = t
        if (enabled && on) applyEffect(wave, flick, tear, glitch, t)
    }

    /**
     * Touches land where the picture shows them: the curve draws the content at q(p) under the finger at p, so move the
     * touch to q(p) too. Without this, taps near the edges (the filter chips, TODAY) hit the wrong spot.
     */
    fun mapTouch(ev: android.view.MotionEvent) {
        if (!enabled || !running || !on) return
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = ev.x / w - 0.5f
        val cy = ev.y / h - 0.5f
        val k = 1f + curve * (cx * cx + cy * cy)
        ev.offsetLocation((cx * k + 0.5f) * w - ev.x, (cy * k + 0.5f) * h - ev.y)
    }

    private fun findCalendar(): View? {
        val cached = calendar?.get()
        val found = if (cached != null && cached.isAttachedToWindow) cached else find(view)
        calendar = found?.let { WeakReference(it) }
        // The widget re-inflates its list on every update, so check the snap listener each time.
        found?.let { attachSnap(it) }
        return found
    }

    private fun find(v: View): View? = findWidget(v, CALENDAR)

    private fun findWidget(v: View, provider: String): View? {
        if (v is android.appwidget.AppWidgetHostView && v.appWidgetInfo?.provider?.className == provider) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findWidget(v.getChildAt(i), provider)?.let { return it }
            }
        }
        return null
    }

    /** Recomputes the calendar's on-screen rectangle; true when it changed. */
    private fun updateCrisp(): Boolean {
        val cal = findCalendar()
        val l: Float
        val t: Float
        val r: Float
        val b: Float
        if (cal == null || !cal.isShown) {
            l = -1f
            t = -1f
            r = -1f
            b = -1f
        } else {
            cal.getLocationInWindow(loc)
            l = loc[0].toFloat()
            t = loc[1].toFloat()
            r = l + cal.width
            b = t + cal.height
        }
        if (crisp[0] == l && crisp[1] == t && crisp[2] == r && crisp[3] == b) return false
        crisp[0] = l
        crisp[1] = t
        crisp[2] = r
        crisp[3] = b
        return true
    }

    private fun attachSnap(host: View) {
        val list = findList(host) ?: return
        if (snapped.containsKey(list)) return
        snapped[list] = true
        android.util.Log.i("CrtEffect", "week walls attached")
        val snap = WeekSnap()
        snaps[list] = snap
        list.setOnScrollListener(snap)
        list.setOnTouchListener(snap)
    }

    private fun findList(v: View): AbsListView? {
        if (v is AbsListView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findList(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /**
     * Each week is a walled room: scroll freely inside it, and the list stops dead at the week's top and bottom edges.
     * A swipe that hits a wall just stops there. Swiping against that same wall once more flips to the next (or
     * previous) week.
     */
    private class WeekSnap :
        AbsListView.OnScrollListener,
        View.OnTouchListener {
        private var cur = -1
        private var down = false
        private var push = 0
        private var busy = false

        // The wall the last swipe ended against: 1 = bottom, -1 = top, 0 = none.
        private var armed = 0
        private var hit = 0

        // After a flip, hold the new week still until the finger is lifted and put down again.
        private var hold = Int.MIN_VALUE

        private var downX = 0f
        private var downY = 0f
        private var downAt = 0L

        override fun onTouch(v: View, ev: android.view.MotionEvent): Boolean {
            if (ev.actionMasked == android.view.MotionEvent.ACTION_UP && v is ViewGroup &&
                Math.hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble()) < 24 &&
                ev.eventTime - downAt < 500
            ) {
                // A widget list item delivers only one tap target, so the event boxes are opened from here.
                val tag = pillAt(v, ev.x, ev.y)
                if (tag != null && openEvent(v, tag)) {
                    down = false
                    return true
                }
                if (tag == null && newEventAt(v, ev.x, ev.y)) {
                    down = false
                    return true
                }
            }
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    downAt = ev.eventTime
                    down = true
                    push = 0
                    hit = 0
                    hold = Int.MIN_VALUE
                }

                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    down = false
                    armed = hit
                }
            }
            return false
        }

        /** The "ev:id:begin:end" description of the event box under (x, y) in the list, if any. */
        private fun pillAt(list: ViewGroup, x: Float, y: Float): String? {
            for (i in 0 until list.childCount) {
                val item = list.getChildAt(i)
                if (y < item.top || y >= item.bottom) continue
                return find(item, x - item.left, y - item.top)
            }
            return null
        }

        private fun find(v: View, x: Float, y: Float): String? {
            if (v.visibility != View.VISIBLE) return null
            val d = v.contentDescription?.toString()
            if (d != null && d.startsWith("ev:") && x >= 0 && y >= 0 && x < v.width && y < v.height) return d
            if (v is ViewGroup) {
                for (i in v.childCount - 1 downTo 0) {
                    val c = v.getChildAt(i)
                    find(c, x - c.left, y - c.top)?.let { return it }
                }
            }
            return null
        }

        /** Empty spot in the week grid: open a new event at that day and time (half-hour steps), one hour long. */
        private fun newEventAt(list: ViewGroup, x: Float, y: Float): Boolean {
            for (i in 0 until list.childCount) {
                val item = list.getChildAt(i)
                if (y < item.top || y >= item.bottom) continue
                val grid = findGrid(item)
                android.util.Log.i("CrtEffect", "empty tap y=$y item=$i grid=${grid?.contentDescription}")
                if (grid == null) return false
                val p = grid.contentDescription.toString().split(":")
                if (p.size < 7) return false
                val mon = p[1].toLongOrNull() ?: return false
                val gutter = p[2].toFloat()
                val top = p[3].toFloat()
                val hourH = p[4].toFloat()
                val colW = p[5].toFloat()
                val h0 = p[6].toFloat()
                val gx = x - item.left - grid.left
                val gy = y - item.top - grid.top
                if (gx < gutter || gy < top) return false
                val day = ((gx - gutter) / colW).toInt().coerceIn(0, 6)
                val hours = h0 + Math.floor(((gy - top) / hourH) * 2.0).toFloat() / 2f
                val cal = java.util.Calendar.getInstance()
                cal.timeInMillis = mon + 3_600_000L
                cal.add(java.util.Calendar.DAY_OF_MONTH, day)
                cal.set(java.util.Calendar.HOUR_OF_DAY, hours.toInt())
                cal.set(java.util.Calendar.MINUTE, if (hours % 1f >= 0.5f) 30 else 0)
                cal.set(java.util.Calendar.SECOND, 0)
                cal.set(java.util.Calendar.MILLISECOND, 0)
                val begin = cal.timeInMillis
                val intent = android.content.Intent(android.content.Intent.ACTION_INSERT, android.provider.CalendarContract.Events.CONTENT_URI)
                    .putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                    .putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, begin + 3_600_000L)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                return start(list, intent)
            }
            return false
        }

        private fun findGrid(v: View): View? {
            if (v.contentDescription?.startsWith("grid:") == true) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    findGrid(v.getChildAt(i))?.let { return it }
                }
            }
            return null
        }

        private fun start(v: View, intent: android.content.Intent): Boolean = try {
            v.context.startActivity(android.content.Intent(intent).setPackage("com.google.android.calendar"))
            true
        } catch (e: Exception) {
            try {
                v.context.startActivity(intent)
                true
            } catch (e2: Exception) {
                false
            }
        }

        private fun openEvent(v: View, tag: String): Boolean {
            val p = tag.split(":")
            if (p.size < 4) return false
            val id = p[1].toLongOrNull() ?: return false
            val uri = android.content.ContentUris.withAppendedId(android.provider.CalendarContract.Events.CONTENT_URI, id)
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                .putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, p[2].toLongOrNull() ?: 0L)
                .putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, p[3].toLongOrNull() ?: 0L)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                v.context.startActivity(android.content.Intent(intent).setPackage("com.google.android.calendar"))
                true
            } catch (e: Exception) {
                try {
                    v.context.startActivity(intent)
                    true
                } catch (e2: Exception) {
                    false
                }
            }
        }

        fun jumped(pos: Int) {
            hold = Int.MIN_VALUE
            cur = pos
            push = 0
            armed = 0
            hit = 0
        }

        override fun onScrollStateChanged(lv: AbsListView, state: Int) = Unit

        override fun onScroll(lv: AbsListView, first: Int, visible: Int, total: Int) {
            if (busy || lv.childCount == 0) return
            val lvl = lv as? android.widget.ListView ?: return
            val h = lv.height
            if (hold != Int.MIN_VALUE) {
                busy = true
                lvl.setSelectionFromTop(cur, hold)
                busy = false
                return
            }
            if (cur < 0) cur = first
            val curView = lv.getChildAt(cur - first)
            if (curView != null && curView.bottom < h && curView.top < 0) {
                busy = true
                lv.scrollListBy(curView.bottom - h)
                busy = false
                return
            }
            if (curView != null && curView.top > 0 && curView.bottom > h) {
                busy = true
                lv.scrollListBy(curView.top)
                busy = false
                return
            }
            if (first > cur) {
                clampOrFlip(lvl, h, below = true, over = h)
            } else if (first < cur) {
                clampOrFlip(lvl, h, below = false, over = lv.getChildAt(cur - first)?.top ?: h)
            } else if (curView != null && curView.bottom < h) {
                clampOrFlip(lvl, h, below = true, over = h - curView.bottom)
            } else if (down && curView != null && curView.top < 0 && curView.bottom > h) {
                // moved away from the walls: forget an earlier hit
                if (curView.top < -h / 10 && curView.bottom > h + h / 10) armed = 0
            }
        }

        private fun clampOrFlip(lv: android.widget.ListView, h: Int, below: Boolean, over: Int) {
            val itemH = lv.getChildAt(0)?.height ?: return
            val dir = if (below) 1 else -1
            busy = true
            if (down) {
                push += over.coerceAtLeast(0)
                hit = dir
            }
            // stop at the wall; weeks change only with the widget's arrow buttons (Reza)
            lv.setSelectionFromTop(cur, if (below) h - itemH else 0)
            busy = false
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun makeShader(): RuntimeShader = RuntimeShader(AGSL)

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyEffect(wave: Float, flick: Float, tear: Float, glitch: Float, t: Float) {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = shader as RuntimeShader
        s.setFloatUniform("size", w, h)
        s.setFloatUniform("wave", wave)
        s.setFloatUniform("tear", tear)
        s.setFloatUniform("flick", flick)
        s.setFloatUniform("glitch", glitch)
        s.setFloatUniform("t", t)
        s.setFloatUniform("crisp", crisp[0], crisp[1], crisp[2], crisp[3])
        s.setFloatUniform("chan", chan)
        s.setFloatUniform("chanRect", chanRect[0], chanRect[1], chanRect[2], chanRect[3])
        s.setFloatUniform("tint", color[0], color[1], color[2])
        s.setFloatUniform("pixel", pixel)
        s.setFloatUniform("blur", blur)
        s.setFloatUniform("curve", curve)
        s.setFloatUniform("scanAmt", scanAmt)
        s.setFloatUniform("vignette", vignette)
        view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(s, "content"))
    }

    companion object {
        private const val NONE = 0
        private const val FLICKER = 1
        private const val WAVE = 2
        private const val TEAR = 3
        private const val SHAKE = 4
        private const val CHANNEL = 5
        private const val CALENDAR = "com.reza.matrix.HomeWidget"
        private const val MAIL = "com.reza.matrix.MailWidget"
        private const val DEFAULT_COLOR = "5CCCB8"

        private const val AGSL = """
            uniform shader content;
            uniform float2 size;
            uniform float wave;
            uniform float tear;
            uniform float flick;
            uniform float glitch;
            uniform float t;
            uniform float4 crisp;
            uniform float chan;
            uniform float4 chanRect;
            uniform float3 tint;
            uniform float pixel;
            uniform float blur;
            uniform float curve;
            uniform float scanAmt;
            uniform float vignette;

            float hash(float n) { return fract(sin(n) * 43758.5453); }

            float band(float w, float y, float h) {
                if (w < 0.0) return 0.0;
                float c = (w * 1.3 - 0.15) * h;
                return exp(-pow((y - c) / 70.0, 2.0));
            }

            half4 main(float2 p) {
                float2 c = p / size - 0.5;
                float r2 = dot(c, c);
                float2 q = (c * (1.0 + curve * r2) + 0.5) * size;
                float2 e = min(q, size - q);
                float edge = min(e.x, e.y);
                if (edge < 0.0) return half4(0.0, 0.0, 0.0, 1.0);
                float b = band(wave, p.y, size.y);
                // inside a wave: rows tear sideways a little; during a glitch the whole picture shakes
                float row = floor(p.y / 6.0);
                q.x += max(b, tear) * (hash(row + floor(t * 60.0)) - 0.5) * 18.0;
                q.x += glitch * sin(p.y * 0.035 + t * 47.0) * 9.0;
                q.y += glitch * (hash(floor(t * 20.0)) - 0.5) * 6.0;
                // channel switch, in place and only over the widget's content: rows tear, the picture jitters, static
                float ch = (p.x > chanRect.x && p.x < chanRect.z && p.y > chanRect.y && p.y < chanRect.w) ? chan : 0.0;
                q.x += ch * (hash(floor(p.y / 3.0) + floor(t * 90.0)) - 0.5) * 60.0;
                q.y += ch * (hash(floor(t * 45.0)) - 0.5) * 14.0;
                // the calendar stays crisp: no pixels, no blur
                float sharp = (q.x > crisp.x && q.x < crisp.z && q.y > crisp.y && q.y < crisp.w) ? 1.0 : 0.0;
                float px = mix(pixel, 1.0, sharp);
                q = (floor(q / px) + 0.5) * px;
                half4 col = content.eval(q);
                // slight horizontal phosphor blur, like a real tube
                float bl = blur * (1.0 - sharp);
                half4 sl = content.eval(q - float2(bl, 0.0));
                half4 sr = content.eval(q + float2(bl, 0.0));
                half3 w = half3(0.30, 0.59, 0.11);
                float lum = (0.6 * dot(col.rgb, w) + 0.2 * dot(sl.rgb, w) + 0.2 * dot(sr.rgb, w)) / max(col.a, 0.001);
                // two-tone phosphor: dark parts go black, light parts go bright green, a soft edge keeps text smooth
                float ink = smoothstep(0.20, 0.56, lum);
                float scan = 1.0 - scanAmt + scanAmt * sin(p.y * 3.14159 / 1.5);
                float vig = 1.0 - vignette * r2;
                float bezel = smoothstep(0.0, 40.0, edge);
                float k = scan * vig * (1.0 + 0.35 * b) * (1.0 - flick) * bezel;
                half3 green = half3(tint) * (ink * k + 0.18 * b * col.a);
                float a = max(col.a, 1.0 - bezel);
                // static noise during a channel switch
                float n = hash(floor(p.x / 3.0) * 13.1 + floor(p.y / 3.0) * 71.7 + floor(t * 60.0));
                green = mix(green, half3(tint) * n * 0.8, ch * 0.7);
                return half4(green * max(col.a, ch * 0.7), max(a, ch * 0.7));
            }
        """
    }
}
