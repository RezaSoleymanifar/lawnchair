package app.lawnchair.crt

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.view.Choreographer
import android.view.View
import androidx.annotation.RequiresApi
import kotlin.random.Random

/**
 * CRT look for the home screen (Reza 2026-12-04).
 *
 * Always on, and free once drawn: two-tone green phosphor (dark to black, light to green), pixelated, a visible barrel curve with dark
 * bezel corners, scanlines and a vignette. Animated only in short bursts, so the screen is otherwise static:
 *  - scanline waves roll top to bottom at random times (every ~4 to 11 s), sometimes two in a row, tearing rows sideways;
 *  - about one wave in three brings a short TV-style shake (glitch);
 *  - gentle flickers, a few frames long, every ~2.5 to 7 s.
 * Runs only while the launcher is in front (start in onResume, stop in onPause).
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
    private var nextWave = 0L
    private var wave1Start = -1L
    private var wave2Start = -1L
    private var nextFlicker = 0L
    private var flickerEnd = 0L
    private var glitchEnd = 0L
    private var t0 = 0L

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(nanos: Long) {
            if (!running) return
            val now = nanos / 1_000_000
            if (wave1Start < 0 && wave2Start < 0 && now >= nextWave) {
                wave1Start = now
                glitchEnd = if (Random.nextFloat() < 0.3f) now + 150 + Random.nextLong(250) else 0L
                if (Random.nextFloat() < 0.35f) {
                    wave2Start = now + 300 + Random.nextLong(600)
                }
                nextWave = now + 4000 + Random.nextLong(7000)
            }
            val wave1 = progress(now, wave1Start)
            if (wave1 > 1f) wave1Start = -1
            val wave2 = progress(now, wave2Start)
            if (wave2 > 1f) wave2Start = -1
            if (now >= nextFlicker && flickerEnd < now) {
                flickerEnd = now + 50 + Random.nextLong(110)
                nextFlicker = now + 2500 + Random.nextLong(4500)
            }
            val flick = if (now < flickerEnd) 0.05f + Random.nextFloat() * 0.07f else 0f
            val glitch = if (now < glitchEnd) 1f else 0f
            apply(if (wave1 in 0f..1f) wave1 else -1f, if (wave2 in 0f..1f) wave2 else -1f, flick, glitch, (now - t0) / 1000f)
            // Keep ticking only while something moves; otherwise wake up shortly before the next burst.
            val busy = wave1Start >= 0 || wave2Start >= 0 || now < flickerEnd || now < glitchEnd
            if (busy) {
                choreographer.postFrameCallback(this)
            } else {
                animating = false
                val wait = minOf(nextWave, nextFlicker) - now
                view.postDelayed({ resume() }, wait.coerceAtLeast(16))
            }
        }
    }

    private fun progress(now: Long, start: Long): Float = if (start < 0 || now < start) -1f else (now - start) / WAVE_MS.toFloat()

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
        nextWave = now + 1500 + Random.nextLong(3000)
        nextFlicker = now + 2000 + Random.nextLong(3000)
        view.post { if (running) apply(-1f, -1f, 0f, 0f, 0f) }
        animating = true
        choreographer.postFrameCallback(frame)
    }

    fun stop() {
        running = false
        animating = false
        choreographer.removeFrameCallback(frame)
    }

    private fun apply(wave1: Float, wave2: Float, flick: Float, glitch: Float, t: Float) {
        if (enabled) applyEffect(wave1, wave2, flick, glitch, t)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun makeShader(): RuntimeShader = RuntimeShader(AGSL)

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyEffect(wave1: Float, wave2: Float, flick: Float, glitch: Float, t: Float) {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = shader as RuntimeShader
        s.setFloatUniform("size", w, h)
        s.setFloatUniform("wave1", wave1)
        s.setFloatUniform("wave2", wave2)
        s.setFloatUniform("flick", flick)
        s.setFloatUniform("glitch", glitch)
        s.setFloatUniform("t", t)
        view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(s, "content"))
    }

    companion object {
        private const val WAVE_MS = 1500L

        private const val AGSL = """
            uniform shader content;
            uniform float2 size;
            uniform float wave1;
            uniform float wave2;
            uniform float flick;
            uniform float glitch;
            uniform float t;

            float hash(float n) { return fract(sin(n) * 43758.5453); }

            float band(float w, float y, float h) {
                if (w < 0.0) return 0.0;
                float c = (w * 1.3 - 0.15) * h;
                return exp(-pow((y - c) / 70.0, 2.0));
            }

            half4 main(float2 p) {
                float2 c = p / size - 0.5;
                float r2 = dot(c, c);
                float2 q = (c * (1.0 + 0.12 * r2) + 0.5) * size;
                float2 e = min(q, size - q);
                float edge = min(e.x, e.y);
                if (edge < 0.0) return half4(0.0, 0.0, 0.0, 1.0);
                float b = band(wave1, p.y, size.y) + band(wave2, p.y, size.y);
                // inside a wave: rows tear sideways a little; during a glitch the whole picture shakes
                float row = floor(p.y / 6.0);
                q.x += b * (hash(row + floor(t * 30.0)) - 0.5) * 18.0;
                q.x += glitch * sin(p.y * 0.035 + t * 47.0) * 9.0;
                q.y += glitch * (hash(floor(t * 20.0)) - 0.5) * 6.0;
                float px = 2.0;
                q = (floor(q / px) + 0.5) * px;
                half4 col = content.eval(q);
                float lum = dot(col.rgb, half3(0.30, 0.59, 0.11)) / max(col.a, 0.001);
                // two-tone phosphor: dark parts go black, light parts go bright green, a soft edge keeps text smooth
                float ink = smoothstep(0.22, 0.52, lum);
                float scan = 0.93 + 0.07 * sin(p.y * 3.14159 / 1.5);
                float vig = 1.0 - 0.35 * r2;
                float bezel = smoothstep(0.0, 40.0, edge);
                float k = scan * vig * (1.0 + 0.35 * b) * (1.0 - flick) * bezel;
                half3 green = half3(0.22, 1.0, 0.45) * (ink * k + 0.18 * b * col.a);
                float a = max(col.a, 1.0 - bezel);
                return half4(green * col.a, a);
            }
        """
    }
}
