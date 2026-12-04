package app.lawnchair.crt

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.Choreographer
import android.view.View
import androidx.annotation.RequiresApi
import kotlin.random.Random

/**
 * Subtle CRT look for the home screen (Reza 2026-12-04).
 *
 * Always on, and free once drawn: a slight barrel curve, faint scanlines, a soft vignette and a light blur.
 * Animated only in short bursts, so the screen is otherwise static and costs no extra frames:
 *  - a soft bright band rolls from top to bottom every ~10 s (1.6 s long);
 *  - an occasional gentle flicker, a few frames long, every ~8 to 20 s.
 * Runs only while the launcher is in front (start in onResume, stop in onPause).
 */
class CrtEffect(private val view: View) {
    private val enabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    private val shader: Any? = if (enabled) makeShader() else null
    private val choreographer = Choreographer.getInstance()
    private var running = false
    private var animating = false
    private var t0 = 0L
    private var nextWave = 0L
    private var waveStart = -1L
    private var nextFlicker = 0L
    private var flickerEnd = 0L

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(nanos: Long) {
            if (!running) return
            val now = nanos / 1_000_000
            var wave = -1f
            if (waveStart < 0 && now >= nextWave) waveStart = now
            if (waveStart >= 0) {
                wave = (now - waveStart) / WAVE_MS.toFloat()
                if (wave > 1f) { wave = -1f; waveStart = -1; nextWave = now + WAVE_EVERY_MS + Random.nextLong(3000) }
            }
            var flick = 0f
            if (now >= nextFlicker && flickerEnd < now) { flickerEnd = now + 60 + Random.nextLong(90); nextFlicker = now + 8000 + Random.nextLong(12000) }
            if (now < flickerEnd) flick = 0.04f + Random.nextFloat() * 0.04f
            apply(wave, flick)
            // keep ticking only while something moves; otherwise wake up shortly before the next burst
            val busy = waveStart >= 0 || now < flickerEnd
            if (busy) choreographer.postFrameCallback(this)
            else {
                animating = false
                val wait = minOf(nextWave, nextFlicker) - now
                view.postDelayed({ if (running && !animating) { animating = true; choreographer.postFrameCallback(this) } }, wait.coerceAtLeast(16))
            }
        }
    }

    fun start() {
        if (!enabled || running) return
        running = true
        val now = System.nanoTime() / 1_000_000
        t0 = now; nextWave = now + 2500; nextFlicker = now + 6000 + Random.nextLong(6000)
        view.post { if (running) apply(-1f, 0f) }
        animating = true
        choreographer.postFrameCallback(frame)
    }

    fun stop() {
        running = false
        animating = false
        choreographer.removeFrameCallback(frame)
    }

    private fun apply(wave: Float, flick: Float) {
        if (!enabled) return
        applyEffect(wave, flick)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun makeShader(): RuntimeShader = RuntimeShader(AGSL)

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyEffect(wave: Float, flick: Float) {
        val w = view.width.toFloat(); val h = view.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = shader as RuntimeShader
        s.setFloatUniform("size", w, h)
        s.setFloatUniform("wave", wave)
        s.setFloatUniform("flick", flick)
        val crt = RenderEffect.createRuntimeShaderEffect(s, "content")
        val blur = RenderEffect.createBlurEffect(BLUR, BLUR, Shader.TileMode.CLAMP)
        view.setRenderEffect(RenderEffect.createChainEffect(crt, blur))
    }

    companion object {
        private const val WAVE_MS = 1600L
        private const val WAVE_EVERY_MS = 9000L
        private const val BLUR = 0.9f

        private const val AGSL = """
            uniform shader content;
            uniform float2 size;
            uniform float wave;   // 0..1 while the band rolls down, < 0 otherwise
            uniform float flick;  // 0 normally, a few percent during a flicker

            half4 main(float2 p) {
                float2 c = p / size - 0.5;
                float r2 = dot(c, c);
                float2 q = (c * (1.0 + 0.035 * r2) + 0.5) * size;   // slight barrel curve
                if (q.x < 0.0 || q.y < 0.0 || q.x > size.x || q.y > size.y) return half4(0.0);
                float band = 0.0;
                if (wave >= 0.0) {
                    float y = (wave * 1.3 - 0.15) * size.y;
                    band = exp(-pow((p.y - y) / 50.0, 2.0));
                    q.x += band * 2.0;                                 // tiny horizontal wobble inside the band
                }
                half4 col = content.eval(q);
                float scan = 0.94 + 0.06 * sin(p.y * 3.14159 / 2.0);  // faint scanlines
                float vig = 1.0 - 0.45 * r2;                           // soft corners
                float k = scan * vig * (1.0 + 0.07 * band) * (1.0 - flick);
                return half4(col.rgb * k, col.a);
            }
        """
    }
}
