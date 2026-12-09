package fr.rktrl.app

/**
 * Lecture d'un fichier MIDI standard (.mid, formats 0 et 1) : notes, tempo, noms de pistes.
 * Chaque « partie » proposée à l'import = une piste du fichier + un canal (un fichier de format 0
 * met tout dans une seule piste : on le sépare par canal).
 */
class MidiFile(bytes: ByteArray) {

    class Note(val tick: Long, val len: Long, val note: Int, val vel: Int)
    class Part(val track: Int, val channel: Int, val name: String, val notes: List<Note>)

    var ppq = 96
        private set
    /** Premier tempo trouvé (BPM), null si le fichier n'en indique pas. */
    var bpm: Int? = null
        private set
    val parts = ArrayList<Part>()

    private val b = bytes
    private var p = 0

    init {
        require(b.size >= 14 && String(b, 0, 4, Charsets.ISO_8859_1) == "MThd") { "not a MIDI file" }
        p = 8
        val hdrLen = u32(4)
        val format = u16(8)
        val ntrk = u16(10)
        val div = u16(12)
        require(div and 0x8000 == 0) { "SMPTE timing not supported" }
        require(format in 0..1) { "format 2 not supported" }
        ppq = div.coerceAtLeast(1)
        p = 8 + hdrLen.toInt()
        var t = 0
        while (t < ntrk && p + 8 <= b.size) {
            val id = String(b, p, 4, Charsets.ISO_8859_1)
            val len = u32(p + 4).toInt()
            val start = p + 8
            val end = minOf(b.size, start + len)
            if (id == "MTrk") { readTrack(t, start, end); t++ }
            p = end
        }
    }

    private fun u16(at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)
    private fun u32(at: Int) = ((b[at].toLong() and 0xFF) shl 24) or ((b[at + 1].toLong() and 0xFF) shl 16) or
        ((b[at + 2].toLong() and 0xFF) shl 8) or (b[at + 3].toLong() and 0xFF)

    private fun readTrack(index: Int, start: Int, end: Int) {
        var i = start
        var tick = 0L
        var status = 0
        var name = ""
        // note en cours : (canal << 7 | note) → (début, vélocité)
        val open = HashMap<Int, Pair<Long, Int>>()
        val byCh = HashMap<Int, ArrayList<Note>>()

        fun vlq(): Long {
            var v = 0L
            var n = 0
            while (i < end && n < 4) {
                val c = b[i++].toInt() and 0xFF
                v = (v shl 7) or (c and 0x7F).toLong()
                n++
                if (c and 0x80 == 0) break
            }
            return v
        }
        fun close(ch: Int, note: Int) {
            val k = (ch shl 7) or note
            val o = open.remove(k) ?: return
            byCh.getOrPut(ch) { ArrayList() }.add(Note(o.first, (tick - o.first).coerceAtLeast(1), note, o.second))
        }

        while (i < end) {
            tick += vlq()
            if (i >= end) break
            var c = b[i].toInt() and 0xFF
            if (c >= 0x80) { i++; if (c < 0xF0) status = c } else c = status    // running status
            when {
                c == 0xFF -> {                                     // méta-événement
                    if (i >= end) break
                    val type = b[i++].toInt() and 0xFF
                    val len = vlq().toInt()
                    if (type == 0x51 && len == 3 && i + 3 <= end && bpm == null) {
                        val us = ((b[i].toInt() and 0xFF) shl 16) or ((b[i + 1].toInt() and 0xFF) shl 8) or (b[i + 2].toInt() and 0xFF)
                        if (us > 0) bpm = (60_000_000.0 / us).let { Math.round(it).toInt() }
                    }
                    if (type == 0x03 && name.isEmpty() && i + len <= end) name = String(b, i, len, Charsets.ISO_8859_1).trim().take(24)
                    i += len
                }
                c == 0xF0 || c == 0xF7 -> { val len = vlq().toInt(); i += len }
                c >= 0x80 -> {
                    val type = c and 0xF0
                    val ch = c and 0x0F
                    val n = if (type == 0xC0 || type == 0xD0) 1 else 2
                    if (i + n > end) break
                    val d1 = b[i].toInt() and 0x7F
                    val d2 = if (n == 2) b[i + 1].toInt() and 0x7F else 0
                    i += n
                    when {
                        type == 0x90 && d2 > 0 -> { close(ch, d1); open[(ch shl 7) or d1] = tick to d2 }
                        type == 0x80 || (type == 0x90 && d2 == 0) -> close(ch, d1)
                    }
                }
                else -> i++                                        // octet inattendu : on l'ignore
            }
        }
        for (k in open.keys.toList()) close(k shr 7, k and 0x7F)
        for ((ch, list) in byCh.toSortedMap()) {
            if (list.isEmpty()) continue
            list.sortBy { it.tick }
            parts.add(Part(index, ch + 1, name, list))
        }
    }

    companion object {
        /**
         * Pose une partie du fichier sur les pas d'une piste (1 pas = double croche).
         * free = garde le placement exact (décalage dans le pas), sinon accroche au pas le plus proche.
         * Renvoie (longueur de la piste en pas, nombre de notes hors des 1024 pas).
         */
        fun toSteps(part: Part, ppq: Int, free: Boolean, steps: Array<Step>, transpose: Int): Pair<Int, Int> {
            val stepTicks = ppq / 4.0
            steps.forEach { it.reset() }
            class Acc(val notes: ArrayList<Int> = ArrayList(), var vel: Int = 1, var len: Long = 0, var micro: Int = 0)
            val acc = java.util.TreeMap<Int, Acc>()
            var dropped = 0
            for (n in part.notes) {
                val pos = n.tick / stepTicks
                val idx = if (free) Math.floor(pos).toInt() else Math.round(pos).toInt()
                if (idx !in 0 until MAX_STEPS) { dropped++; continue }
                val a = acc.getOrPut(idx) { Acc(micro = if (free) ((pos - idx) * 100).toInt().coerceIn(0, 95) else 0) }
                a.notes.add((n.note - transpose).coerceIn(0, 127))
                a.vel = maxOf(a.vel, n.vel)
                a.len = maxOf(a.len, n.len)
            }
            for ((idx, a) in acc) {
                val st = steps[idx]
                st.on = true
                st.setNotes(a.notes)
                st.vel = a.vel.coerceIn(1, 127)
                st.dur = Durs.nearest((a.len * 100 / stepTicks).toInt().coerceAtLeast(10))
                st.micro = a.micro
            }
            val last = if (acc.isEmpty()) 0 else acc.lastKey()
            val length = (((last + 1) + 15) / 16 * 16).coerceIn(16, MAX_STEPS)
            return length to dropped
        }
    }
}
