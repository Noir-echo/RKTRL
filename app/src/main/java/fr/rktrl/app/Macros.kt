package fr.rktrl.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Résolution des macros : 8 tics par pas (1 pas = double croche). */
const val MACRO_TPS = 8
const val MACRO_MAX_STEPS = 64

/**
 * Macro = automation de CC, comme dans un DAW : une ou plusieurs « lignes » (un paramètre = canal + CC),
 * avec des points posés au tic près. Entre deux points, la valeur glisse en ligne droite.
 */
class Macro {
    var length = 16                                  // en pas
    /** Jeu libre (placement exact) ou accroché aux pas (enregistrement et départ calés sur la grille). */
    var free = false
    val lanes = LinkedHashMap<Int, IntArray>()       // (canal << 7 | cc) → valeur par tic (-1 = pas de point)

    val ticks get() = length * MACRO_TPS
    fun isEmpty() = lanes.values.all { a -> a.all { it < 0 } }

    fun lane(key: Int): IntArray {
        val cur = lanes[key]
        if (cur != null && cur.size == MACRO_MAX_STEPS * MACRO_TPS) return cur
        val a = IntArray(MACRO_MAX_STEPS * MACRO_TPS) { -1 }
        cur?.copyInto(a, 0, 0, minOf(cur.size, a.size))
        lanes[key] = a
        return a
    }

    fun clear() { lanes.clear() }

    /** Valeurs « continues » d'une ligne : -1 avant le premier point, puis interpolation linéaire, puis maintien. */
    fun dense(key: Int): IntArray {
        val src = lanes[key] ?: return IntArray(0)
        val n = ticks
        val out = IntArray(n) { -1 }
        var lastT = -1
        var lastV = -1
        for (t in 0 until minOf(n, src.size)) {
            val v = src[t]
            if (v < 0) continue
            if (lastT >= 0) {
                for (k in lastT + 1 until t) out[k] = (lastV + (v - lastV) * (k - lastT).toFloat() / (t - lastT)).roundToInt()
            }
            out[t] = v
            lastT = t; lastV = v
        }
        if (lastT >= 0) for (k in lastT + 1 until n) out[k] = -2      // après le dernier point : plus rien à envoyer
        return out
    }

    fun toJson(): JSONObject {
        val l = JSONObject()
        for ((k, a) in lanes) {
            val pts = JSONArray()
            a.forEachIndexed { t, v -> if (v >= 0) { pts.put(t); pts.put(v) } }
            if (pts.length() > 0) l.put(k.toString(), pts)
        }
        return JSONObject().put("len", length).put("free", free).put("lanes", l)
    }

    fun fromJson(o: JSONObject) {
        lanes.clear()
        length = o.optInt("len", 16).coerceIn(1, MACRO_MAX_STEPS)
        free = o.optBoolean("free", false)
        val l = o.optJSONObject("lanes") ?: return
        for (k in l.keys()) {
            val key = k.toIntOrNull() ?: continue
            if (key !in 0..(16 * 128 + 127)) continue
            val pts = l.optJSONArray(k) ?: continue
            val a = lane(key)
            var i = 0
            while (i + 1 < pts.length()) {
                val t = pts.optInt(i); val v = pts.optInt(i + 1)
                if (t in a.indices) a[t] = v.coerceIn(0, 127)
                i += 2
            }
        }
    }
}

object Macros {
    val slots = Array(4) { Macro() }

    fun toJson(): JSONArray = JSONArray().also { a -> slots.forEach { a.put(it.toJson()) } }
    fun fromJson(a: JSONArray?) {
        if (a == null) return
        for (i in 0 until minOf(4, a.length())) a.optJSONObject(i)?.let { slots[i].fromJson(it) }
    }
}

/**
 * Lecture des macros sur un thread à part : chaque tic, les valeurs qui changent partent en CC.
 * onValue est appelé (sur ce thread) pour que l'écran suive.
 */
class MacroPlayer(private val midi: MidiHub, private val seq: Sequencer, private val onValue: (Int, Int, Int) -> Unit) {
    private class Run(val slot: Int, val start: Long, val dense: Map<Int, IntArray>, val ticks: Int) {
        val last = HashMap<Int, Int>()
    }
    private val runs = ArrayList<Run>()
    private val lock = Object()
    @Volatile private var alive = true
    var onStateChanged: (() -> Unit)? = null

    private val thread = Thread({ loop() }, "rktrl-macros").also { it.isDaemon = true; it.start() }

    /** Durée d'une double croche au tempo actuel. */
    private fun sixteenth(): Double = 60_000_000_000.0 / seq.bpm.coerceIn(20, 300) / 4.0

    fun isPlaying(slot: Int) = synchronized(lock) { runs.any { it.slot == slot } }

    /** Lance (ou relance) une macro. En mode GRILLE, elle part sur la prochaine double croche du séquenceur. */
    fun trigger(slot: Int) {
        val m = Macros.slots[slot]
        if (m.isEmpty()) return
        val now = System.nanoTime()
        var start = now
        if (!m.free && seq.running) {
            val s16 = sixteenth()
            val ref = seq.tracks.firstOrNull { it.pos >= 0 && it.div == Divs.D16 } ?: seq.tracks.firstOrNull { it.pos >= 0 }
            if (ref != null && ref.posTime > 0) {
                val k = Math.ceil((now - ref.posTime) / s16)
                start = ref.posTime + (k * s16).toLong()
            }
        }
        val dense = m.lanes.keys.associateWith { m.dense(it) }
        synchronized(lock) {
            runs.removeAll { it.slot == slot }
            runs.add(Run(slot, start, dense, m.ticks))
            lock.notifyAll()
        }
        onStateChanged?.invoke()
    }

    fun stop(slot: Int) {
        synchronized(lock) { runs.removeAll { it.slot == slot } }
        onStateChanged?.invoke()
    }

    fun shutdown() { alive = false; synchronized(lock) { lock.notifyAll() } }

    private fun loop() {
        while (alive) {
            val list = synchronized(lock) {
                if (runs.isEmpty()) { try { lock.wait() } catch (_: InterruptedException) {}; null } else ArrayList(runs)
            } ?: continue
            val now = System.nanoTime()
            val tickN = sixteenth() / MACRO_TPS
            var finished = false
            for (r in list) {
                if (now < r.start) continue
                val t = ((now - r.start) / tickN).toInt()
                if (t >= r.ticks) {
                    synchronized(lock) { runs.remove(r) }
                    finished = true
                    continue
                }
                for ((key, d) in r.dense) {
                    if (t >= d.size) continue
                    val v = d[t]
                    if (v < 0) continue
                    if (r.last[key] == v) continue
                    r.last[key] = v
                    val ch = key shr 7; val cc = key and 0x7F
                    midi.sendCC(ch, cc, v)
                    onValue(ch, cc, v)
                }
            }
            if (finished) onStateChanged?.invoke()
            try { Thread.sleep(2) } catch (_: InterruptedException) {}
        }
    }
}

/**
 * Éditeur d'une ligne de macro : une colonne par pas, on dessine la courbe au doigt.
 * Mode GOMME : efface les points touchés.
 */
@SuppressLint("ViewConstructor")
class MacroLaneView(ctx: Context) : View(ctx) {
    var macro: Macro? = null
    var key = -1
    var erase = false
    var onEdit: (() -> Unit)? = null

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    private fun colW() = width / (macro?.length ?: 16).toFloat()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val m = macro ?: return false
        if (key < 0) return false
        parent?.requestDisallowInterceptTouchEvent(true)
        if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE) {
            val step = (e.x / colW()).toInt().coerceIn(0, m.length - 1)
            val a = m.lane(key)
            // un seul point par pas quand on programme
            for (t in step * MACRO_TPS until (step + 1) * MACRO_TPS) a[t] = -1
            if (!erase) {
                val v = ((1f - e.y / height) * 127f).roundToInt().coerceIn(0, 127)
                a[step * MACRO_TPS] = v
            }
            onEdit?.invoke()
            invalidate()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f) return
        val m = macro
        val sw = dp(Tdr.strokeDp)
        p.style = Paint.Style.FILL
        p.color = Tdr.PANEL
        canvas.drawRect(0f, 0f, w, h, p)
        val len = m?.length ?: 16
        val cw = w / len
        // grille : traits fins par pas, plus marqués tous les 4
        for (s in 0..len) {
            p.color = if (s % 4 == 0) Tdr.WHITE else Tdr.GRID
            val lw = if (s % 4 == 0) sw * 0.7f else dp(0.7f)
            canvas.drawRect(s * cw - lw / 2, 0f, s * cw + lw / 2, h, p)
        }
        p.color = Tdr.GRID
        canvas.drawRect(0f, h / 2 - dp(0.5f), w, h / 2 + dp(0.5f), p)
        if (m != null && key >= 0) {
            // courbe interpolée
            val d = m.dense(key)
            path.reset()
            var started = false
            val tw = w / m.ticks
            for (t in d.indices) {
                val v = d[t]
                if (v < 0) { started = false; continue }
                val x = t * tw; val y = h - v / 127f * h
                if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
            }
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(2.5f)
            p.color = Tdr.ACCENT
            canvas.drawPath(path, p)
            // points posés
            p.style = Paint.Style.FILL
            val a = m.lanes[key]
            if (a != null) for (t in 0 until minOf(m.ticks, a.size)) {
                val v = a[t]
                if (v < 0) continue
                val x = t * tw; val y = h - v / 127f * h
                p.color = Tdr.WHITE
                canvas.drawCircle(x, y, dp(4f), p)
                p.color = Tdr.ACCENT
                canvas.drawCircle(x, y, dp(2.4f), p)
            }
        }
        p.style = Paint.Style.STROKE
        p.strokeWidth = sw
        p.color = Tdr.WHITE
        canvas.drawRect(sw / 2, sw / 2, w - sw / 2, h - sw / 2, p)
    }
}
