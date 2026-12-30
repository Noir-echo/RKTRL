package fr.rktrl.app

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Page 2 — séquenceur inspiré du Zaquencer (BCR32) :
 * 16 pistes x 1024 pas (pages A/B), réglages par piste, édition NOTE / VEL / DURÉE / ACCORD / COND / RATCH,
 * RANDOM, AUTO, EUCLIDE, EDIT (copier / couper / coller / annuler), KILL.
 */
class SequencerPage(private val act: Activity, private val seq: Sequencer) {

    var onGoController: (() -> Unit)? = null
    var onLogo: (() -> Unit)? = null
    var onLink: (() -> Unit)? = null
    /** Écoute d'une note du piano roll (canal, note, appuyé/relâché). */
    var onPreview: ((ch: Int, note: Int, on: Boolean) -> Unit)? = null
    /** MIDI IN : renvoi d'une note vers une machine (canal, note, vélocité ; 0 = relâchée). */
    var onThru: ((ch: Int, note: Int, vel: Int) -> Unit)? = null
    /** Une entrée MIDI (clavier maître) est-elle choisie ? */
    var hasInput: () -> Boolean = { false }
    /** L'entrée est l'appareil LINK (clavier branché sur la machine) : la machine joue déjà la note, pas de THRU. */
    var inputIsLink: () -> Boolean = { false }

    private var current = 0
    private var follow = true
    lateinit var header: HeaderBar
        private set
    private lateinit var tabs: TrackTabsView
    private lateinit var grid: StepGridView
    private lateinit var pageLabel: TextView
    private lateinit var btnFollow: TdrButton
    private lateinit var btnPiano: TdrButton
    private lateinit var rollCol: LinearLayout
    private lateinit var roll: PianoRollView
    private lateinit var btnHold: TdrButton
    private lateinit var btnOctUp: TdrButton
    private lateinit var btnOctDown: TdrButton
    private var previewCh = 1
    private val paramBtns = ArrayList<TdrButton>()
    private lateinit var stCh: Stepper
    private lateinit var stLen: Stepper
    private lateinit var stDiv: Stepper
    private lateinit var btnSeq: TdrButton
    private enum class Pick { NONE, START, END, BOTH_START, BOTH_END, SOLO, SEL_START, SEL_END, PASTE_INSERT, PASTE_REPLACE }
    private enum class Op { COPY, CUT, CUT_SHORTEN, CUT_FILL, DELETE }
    private var op = Op.COPY
    private var selStart = -1
    private lateinit var btnEdit: TdrButton
    private lateinit var btnRec: TdrButton
    private var recArmed = false
    /** Notes tenues au clavier : note → (pas, début, piste). */
    private class Held(val step: Int, val t0: Long, val track: Int)
    private val held = HashMap<Int, Held>()
    private val thruCh = HashMap<Int, Int>()
    private var chordStep = -1
    private var chordTime = 0L

    /** Historique pour ANNULER (piste, page A/B, contenu). */
    private class Snap(val track: Int, val page: Int, val steps: Array<Step>, val length: Int, val start: Int, val solo: Int,
                       val div: Int, val transpose: Int, val dir: Int)
    private val undo = ArrayDeque<Snap>()
    private var pick = Pick.NONE
    private lateinit var stTr: Stepper
    private lateinit var stTempo: Stepper
    private lateinit var btnA: TdrButton
    private lateinit var btnB: TdrButton
    private lateinit var btnMute: TdrButton
    private var muteMode = false
    private var muteTemp = false

    private fun setMuteMode(on: Boolean, temp: Boolean) {
        muteMode = on
        muteTemp = on && temp
        btnMute.active = muteMode
        btnMute.text = when {
            !muteMode -> "MUTE"
            muteTemp -> tr("MUTE ▸ TEMPORAIRE", "MUTE ▸ TEMPORARY")
            else -> tr("MUTE ▸ PISTES", "MUTE ▸ TRACKS")
        }
        tabs.invalidate(); grid.invalidate()
    }
    private lateinit var btnPlay: TdrButton
    private lateinit var btnKill: TdrButton
    private val ui = Handler(Looper.getMainLooper())
    private val disarm = Runnable { btnKill.active = false; btnKill.text = "KILL" }
    private val lastPos = IntArray(TRACKS) { -1 }
    private val flash = BooleanArray(TRACKS)
    private var loadingTrack = false

    // derniers réglages RANDOM
    private var rRoot = 0
    private var rOct = 3
    private var rScale = 1
    private var rRange = 1
    private var rDensity = 70
    private var rVel = true
    private var rDur = false

    // derniers réglages AUTO
    private var aType = 0
    private var aRoot = 0
    private var aOct = AutoGen.defaultOctave[0]
    private var aMinor = true

    // derniers réglages EUCLIDE
    private var eSteps = 16
    private var ePulses = 5
    private var eRot = 0
    private var ePulses2 = 0
    private var eRot2 = 0
    private var eMode = 0
    private var eNote = 36
    private var eKeep = true

    val view: View = build()

    private val tr: SeqTrack get() = seq.tracks[current]

    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_SHORT).show()

    private fun build(): View {
        val c: Context = act
        val root = LinearLayout(c)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Tdr.BG)
        root.isFocusableInTouchMode = true

        header = HeaderBar(c, "02", "SEQUENCER")
        header.onLogo = { onLogo?.invoke() }
        header.onLink = { onLink?.invoke() }
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, c.dpi(34)))

        val mid = LinearLayout(c)
        mid.orientation = LinearLayout.HORIZONTAL
        root.addView(mid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- gauche : 16 pistes (2 x 8)
        tabs = TrackTabsView(c,
            // nom de la piste = nom du canal MIDI choisi (OPTIONS > NOMMER LES CANAUX MIDI)
            label = { Settings.channelNames[seq.tracks[it].channel - 1].ifBlank { "CH %02d".format(seq.tracks[it].channel) } },
            sub = { "%02d ${if (seq.tracks[it].page == 0) "A" else "B"}".format(it + 1) },
            isOn = { it == current },
            isDim = { seq.tracks[it].mute },
            hasContent = { seq.tracks[it].hasNotes() })
        tabs.flashing = { flash[it] }
        // mode MUTE : toucher une piste la coupe / la rallume ; sinon toucher = la sélectionner
        tabs.onTap = { if (muteMode) toggleMute(it) else selectTrack(it) }
        tabs.onLongPress = { toggleMute(it) }
        val tlp = LinearLayout.LayoutParams(c.dpi(150), ViewGroup.LayoutParams.MATCH_PARENT)
        tlp.leftMargin = c.dpi(6); tlp.topMargin = c.dpi(4); tlp.bottomMargin = c.dpi(2)
        mid.addView(tabs, tlp)

        // ---- piano roll (entre les pistes et la grille), masqué par défaut
        rollCol = LinearLayout(c)
        rollCol.orientation = LinearLayout.VERTICAL
        rollCol.setPadding(c.dpi(4), c.dpi(4), 0, c.dpi(2))
        rollCol.visibility = View.GONE
        mid.addView(rollCol, LinearLayout.LayoutParams(c.dpi(78), ViewGroup.LayoutParams.MATCH_PARENT))
        roll = PianoRollView(c)
        roll.onPreview = { n, on ->
            if (on) previewCh = tr.channel
            onPreview?.invoke(previewCh, n, on)
        }
        roll.onChange = { refreshRoll() }
        roll.playing = {
            val t = tr; val pos = t.pos
            if (seq.running && pos in 0 until MAX_STEPS && t.steps[pos].on) t.steps[pos].allNotes().map { it + t.transpose } else emptyList()
        }
        btnOctUp = TdrButton(c, "▲ OCT", Tdr.CYAN).onClick { roll.releaseAll(); roll.base += 12; refreshRoll() }
        btnOctDown = TdrButton(c, "▼ OCT", Tdr.CYAN).onClick { roll.releaseAll(); roll.base -= 12; refreshRoll() }
        btnHold = TdrButton(c, "HOLD", Tdr.ACCENT).onClick {
            roll.hold = !roll.hold
            if (!roll.hold && roll.selection.size > 1) roll.clear()
            refreshRoll()
        }
        rollCol.addView(btnOctUp, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, c.dpi(28)))
        val rlp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        rlp.topMargin = c.dpi(3); rlp.bottomMargin = c.dpi(3)
        rollCol.addView(roll, rlp)
        rollCol.addView(btnOctDown, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, c.dpi(28)))
        val hlp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, c.dpi(30))
        hlp.topMargin = c.dpi(3)
        rollCol.addView(btnHold, hlp)

        // ---- centre : grille + navigation de pages
        val center = LinearLayout(c)
        center.orientation = LinearLayout.VERTICAL
        center.setPadding(c.dpi(4), c.dpi(4), c.dpi(4), c.dpi(2))
        mid.addView(center, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        grid = StepGridView(c)
        grid.onEdited = { tabs.invalidate() }
        grid.onLongPress = { showStepExpression(it) }
        grid.stamp = { i -> if (recArmed && !seq.running) { grid.cursor = i; grid.invalidate(); true } else stampNotes(i) }
        center.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val nav = LinearLayout(c)
        nav.orientation = LinearLayout.HORIZONTAL
        nav.gravity = Gravity.CENTER_VERTICAL
        val nlp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, c.dpi(30))
        nlp.topMargin = c.dpi(3)
        center.addView(nav, nlp)
        val prev = TdrButton(c, "◀", Tdr.CYAN).onClick { follow = false; btnFollow.active = false; goPage(grid.viewPage - 1) }
        val next = TdrButton(c, "▶", Tdr.CYAN).onClick { follow = false; btnFollow.active = false; goPage(grid.viewPage + 1) }
        pageLabel = Tdr.label(c, "", 12f, Tdr.WHITE)
        pageLabel.gravity = Gravity.CENTER
        pageLabel.setSingleLine(true)
        pageLabel.ellipsize = android.text.TextUtils.TruncateAt.END
        btnFollow = TdrButton(c, tr("SUIVRE", "FOLLOW"), Tdr.CYAN).onClick { follow = !follow; btnFollow.active = follow }
        btnFollow.active = follow
        nav.addView(prev, LinearLayout.LayoutParams(c.dpi(48), ViewGroup.LayoutParams.MATCH_PARENT))
        nav.addView(pageLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        nav.addView(next, LinearLayout.LayoutParams(c.dpi(48), ViewGroup.LayoutParams.MATCH_PARENT))
        val flp = LinearLayout.LayoutParams(c.dpi(76), ViewGroup.LayoutParams.MATCH_PARENT)
        flp.leftMargin = c.dpi(6)
        nav.addView(btnFollow, flp)
        btnPiano = TdrButton(c, tr("CLAVIER", "KEYBOARD"), Tdr.CYAN).onClick { togglePiano() }
        val plp = LinearLayout.LayoutParams(c.dpi(68), ViewGroup.LayoutParams.MATCH_PARENT)
        plp.leftMargin = c.dpi(6)
        nav.addView(btnPiano, plp)

        // ---- droite : une seule colonne (PISTE puis GLOBAL)
        val scroll = ScrollView(c)
        scroll.isVerticalScrollBarEnabled = false
        val col = LinearLayout(c)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(c.dpi(4), c.dpi(2), c.dpi(10), c.dpi(4))
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        mid.addView(scroll, LinearLayout.LayoutParams(c.dpi(196), ViewGroup.LayoutParams.MATCH_PARENT))

        fun section(t: String) {
            val tv = Tdr.label(c, "▌ $t", 10f, Tdr.YELLOW)
            tv.setPadding(0, c.dpi(5), 0, c.dpi(1))
            col.addView(tv)
        }
        fun add(v: View, h: Int) {
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, c.dpi(h))
            lp.topMargin = c.dpi(3)
            col.addView(v, lp)
        }
        fun pair(a: View, b: View, h: Int = 32) {
            val row = LinearLayout(c)
            row.orientation = LinearLayout.HORIZONTAL
            val l1 = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            l1.rightMargin = c.dpi(5)
            row.addView(a, l1)
            row.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            add(row, h)
        }

        section(tr("PISTE", "TRACK"))

        stCh = Stepper(c, tr("CANAL MIDI", "MIDI CHANNEL"), 1, 16, tr.channel, fmt = { Settings.channelLabel(it) },
            onChange = { tr.channel = it; tr.releaseRequest = true; tabs.invalidate() }, compact = true)
        stLen = Stepper(c, tr("LONGUEUR (1–1024)", "LENGTH (1–1024)"), 1, MAX_STEPS, tr.length, editable = true,
            onChange = {
                tr.length = it
                if (tr.start > it - 1) tr.start = it - 1
                if (tr.solo > it - 1) tr.solo = -1
                refreshPageNav(); grid.invalidate(); tabs.invalidate()
            }, compact = true)
        stDiv = Stepper(c, "DIVISION", 0, Divs.labels.size - 1, tr.div, fmt = { Divs.labels[it] },
            onChange = { tr.div = it }, compact = true)
        stTr = Stepper(c, tr("TRANSPO (±1024)", "TRANSPOSE (±1024)"), -1024, 1024, tr.transpose, editable = true,
            onChange = { tr.transpose = it; grid.invalidate() }, compact = true)
        add(stCh, 40); add(stLen, 40); add(stDiv, 40); add(stTr, 40)
        btnA = TdrButton(c, "PAGE A", Tdr.CYAN).onClick { setAB(0) }
        btnB = TdrButton(c, "PAGE B", Tdr.CYAN).onClick { setAB(1) }
        pair(btnA, btnB, 34)

        btnSeq = TdrButton(c, tr("LECTURE", "PLAYBACK"), Tdr.YELLOW).onClick { if (pick != Pick.NONE) setPick(Pick.NONE) else showSeqDialog() }
        add(btnSeq, 32)
        btnEdit = TdrButton(c, "EDIT", Tdr.GREEN).onClick { if (pick != Pick.NONE) setPick(Pick.NONE) else showEdit() }
        btnRec = TdrButton(c, "● REC", Tdr.RED).onClick { toggleRec() }
        btnRec.setOnLongClickListener { showRecOptions(); true }
        pair(btnEdit, btnRec, 32)
        add(TdrButton(c, "GENERATE", Tdr.ORANGE).onClick { showAuto() }, 32)
        add(TdrButton(c, tr("EUCLIDIEN", "EUCLIDEAN"), Tdr.VIOLET).onClick { showEuclid() }, 32)
        add(TdrButton(c, "RANDOM", Tdr.MAGENTA).onClick { showRandom() }, 32)

        section("GLOBAL")
        stTempo = Stepper(c, "TEMPO", 30, 300, seq.bpm, fmt = { "$it BPM" }, onChange = { seq.bpm = it; header.invalidate() },
            accent = Tdr.CYAN, compact = true)
        add(stTempo, 40)
        add(Stepper(c, "SWING", 50, 75, seq.swing, fmt = { "$it%" }, onChange = { seq.swing = it },
            accent = Tdr.CYAN, compact = true), 40)
        btnKill = TdrButton(c, "KILL", Tdr.YELLOW)
        btnKill.hazard = true
        btnKill.onClick { onKill() }
        add(btnKill, 42)

        // ---- barre du bas
        val bar = LinearLayout(c)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setPadding(c.dpi(6), c.dpi(4), c.dpi(8), c.dpi(6))
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, c.dpi(56)))

        val modes = listOf(
            "NOTE" to StepParam.NOTE, "VEL" to StepParam.VEL,
            tr("DURÉE", "LENGTH") to StepParam.DUR, tr("ACCORD", "CHORD") to StepParam.CHORD,
            "COND" to StepParam.COND, "RATCH" to StepParam.RATCH
        )
        modes.forEachIndexed { idx, (name, prm) ->
            val b = TdrButton(c, name, Tdr.WHITE, "M-0${idx + 1}").onClick {
                grid.param = prm
                paramBtns.forEachIndexed { j, pb -> pb.active = j == idx }
            }
            b.active = idx == 0
            paramBtns.add(b)
        }
        btnPlay = TdrButton(c, "▶ PLAY", Tdr.GREEN, "T-01").onClick { seq.toggle(); refreshTransport() }
        // MUTE : appui = choisir les pistes à couper ; appui long = mode « temporaire » :
        // au second appui sur MUTE, toutes les pistes coupées reviennent.
        btnMute = TdrButton(c, "MUTE", Tdr.YELLOW, "M-ON").onClick {
            if (muteMode && muteTemp) seq.tracks.forEach { it.mute = false; it.releaseRequest = true }
            setMuteMode(!muteMode, false)
        }
        btnMute.setOnLongClickListener {
            if (muteMode && muteTemp) seq.tracks.forEach { it.mute = false; it.releaseRequest = true }
            setMuteMode(!muteMode, !muteMode)
            true
        }
        val btnCtrl = TdrButton(c, if (Tdr.field) "← CONTROLLER" else "◀◀ CONTROLLER", if (Tdr.field) Tdr.ACCENT else Tdr.YELLOW,
            if (Tdr.field) "" else "P-01").onClick { onGoController?.invoke() }
        btnCtrl.active = Tdr.field

        val all = paramBtns + listOf(btnMute, btnPlay, btnCtrl)
        all.forEachIndexed { idx, b ->
            val w = when (idx) { 6, 7 -> 1.2f; 8 -> 1.7f; else -> 1f }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, w)
            lp.rightMargin = c.dpi(if (idx == 5) 14 else 5)
            bar.addView(b, lp)
        }

        selectTrack(0)
        refreshTransport()
        return root
    }

    private fun hideKeyboard(v: View) {
        val imm = act.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    // ------------------------------------------------------------ PIANO ROLL
    private fun togglePiano() {
        val show = rollCol.visibility != View.VISIBLE
        rollCol.visibility = if (show) View.VISIBLE else View.GONE
        btnPiano.active = show
        if (!show) { roll.releaseAll(); roll.selection.clear() }
        refreshRoll()
    }

    private fun refreshRoll() {
        btnHold.active = roll.hold
        btnOctUp.isEnabled = roll.base + 12 <= 115
        btnOctDown.isEnabled = roll.base - 12 >= 0
        btnOctUp.invalidate(); btnOctDown.invalidate()
        roll.invalidate()
    }

    /**
     * Notes choisies dans le piano roll + toucher d'un pas = les notes sont posées sur ce pas.
     * Re-toucher un pas qui a déjà exactement ces notes le coupe.
     */
    private fun stampNotes(i: Int): Boolean {
        if (rollCol.visibility != View.VISIBLE || roll.selection.isEmpty()) return false
        val s = tr.steps[i]
        val wanted = roll.selection.map { it - tr.transpose }
        if (s.on && s.allNotes().toSet() == wanted.toSet()) { s.on = false; return true }
        s.setNotes(wanted)
        s.on = true
        return true
    }

    /** Tempo changé ailleurs (TAP BPM du Destroy Mode). */
    fun refreshTempo() = stTempo.update(seq.bpm, false)

    private fun toggleMute(i: Int) {
        val t = seq.tracks[i]
        t.mute = !t.mute
        tabs.invalidate()
    }

    private fun pages(): Int = (tr.length + PAGE_STEPS - 1) / PAGE_STEPS

    private fun goPage(p: Int) {
        grid.viewPage = p.coerceIn(0, pages() - 1)
        refreshPageNav()
    }

    private fun refreshPageNav() {
        if (grid.viewPage > pages() - 1) grid.viewPage = pages() - 1
        val first = grid.viewPage * PAGE_STEPS + 1
        val last = minOf((grid.viewPage + 1) * PAGE_STEPS, tr.length)
        pageLabel.text = tr("PAGE ${grid.viewPage + 1}/${pages()} · PAS $first–$last",
            "PAGE ${grid.viewPage + 1}/${pages()} · STEPS $first–$last")
    }

    private fun setAB(p: Int) {
        if (tr.page != p) { tr.page = p; tr.releaseRequest = true }
        btnA.active = tr.page == 0
        btnB.active = tr.page == 1
        grid.track = tr
        refreshPageNav()
        tabs.invalidate()
    }

    private fun selectTrack(t: Int) {
        current = t
        grid.track = tr
        grid.accent = Tdr.trackColor(t)
        grid.viewPage = 0
        stCh.update(tr.channel, false)
        stLen.update(tr.length, false)
        stDiv.update(tr.div, false)
        setPick(Pick.NONE)
        stTr.update(tr.transpose, false)
        btnA.active = tr.page == 0
        btnB.active = tr.page == 1
        ui.removeCallbacks(disarm); disarm.run()
        refreshPageNav()
        tabs.invalidate()
    }

    private fun refreshTrack() {
        val keep = grid.viewPage
        selectTrack(current)
        goPage(keep)
        grid.invalidate()
    }

    private fun refreshTransport() {
        if (seq.running) {
            btnPlay.text = "■ STOP"
            btnPlay.accent = Tdr.RED
            btnPlay.active = !Tdr.field
        } else {
            btnPlay.text = "▶ PLAY"
            btnPlay.accent = Tdr.GREEN
            btnPlay.active = false
        }
        header.running = seq.running
    }

    /** Appelé à chaque pas joué (thread principal). */
    fun onStep() {
        for (i in 0 until TRACKS) {
            val t = seq.tracks[i]
            val pos = t.pos
            flash[i] = pos >= 0 && pos != lastPos[i] && pos < MAX_STEPS && t.steps[pos].on && !t.mute
            lastPos[i] = pos
        }
        // page cachée : rien à redessiner (allège le téléphone pendant la lecture)
        if (!grid.isShown) { refreshTransport(); return }
        if (follow && seq.running && tr.pos >= 0) {
            val p = tr.pos / PAGE_STEPS
            if (p != grid.viewPage) goPage(p)
        }
        grid.invalidate()
        tabs.invalidate()
        if (rollCol.visibility == View.VISIBLE) roll.invalidate()
        refreshTransport()
    }

    // ------------------------------------------------------------ KILL (deux appuis)
    private fun onKill() {
        if (!btnKill.active) {
            btnKill.active = true
            btnKill.text = tr("CONFIRMER ?", "CONFIRM ?")
            ui.removeCallbacks(disarm)
            ui.postDelayed(disarm, 2500)
        } else {
            seq.kill(tr)
            ui.removeCallbacks(disarm); disarm.run()
            refreshTrack()
        }
    }

    // ------------------------------------------------------------ SEQ : sens, début, fin, solo
    private fun setPick(m: Pick) {
        pick = m
        btnSeq.text = when (m) {
            Pick.NONE -> if (tr.solo >= 0) tr("LECTURE · SOLO ", "PLAYBACK · SOLO ") + (tr.solo + 1) else tr("LECTURE", "PLAYBACK")
            Pick.START, Pick.BOTH_START -> tr("▸ TOUCHE LE DÉBUT", "▸ TAP THE START")
            Pick.END, Pick.BOTH_END -> tr("▸ TOUCHE LA FIN", "▸ TAP THE END")
            Pick.SOLO -> tr("▸ TOUCHE LE PAS SOLO", "▸ TAP THE SOLO STEP")
            else -> tr("LECTURE", "PLAYBACK")
        }
        val playbackPick = m in listOf(Pick.START, Pick.END, Pick.BOTH_START, Pick.BOTH_END, Pick.SOLO)
        btnSeq.accent = if (playbackPick) Tdr.ACCENT else Tdr.YELLOW
        btnSeq.active = playbackPick
        val editPick = m in listOf(Pick.SEL_START, Pick.SEL_END, Pick.PASTE_INSERT, Pick.PASTE_REPLACE)
        btnEdit.text = when (m) {
            Pick.SEL_START -> tr("▸ TOUCHE LE DÉBUT", "▸ TAP THE START")
            Pick.SEL_END -> tr("▸ TOUCHE LA FIN", "▸ TAP THE END")
            Pick.PASTE_INSERT, Pick.PASTE_REPLACE -> tr("▸ TOUCHE OÙ COLLER · FINI", "▸ TAP WHERE TO PASTE · DONE")
            else -> "EDIT"
        }
        btnEdit.accent = if (editPick) Tdr.ACCENT else Tdr.GREEN
        btnEdit.active = editPick
        if (!editPick || m == Pick.SEL_START) { grid.selFrom = -1; grid.selTo = -1 }
        grid.onPick = if (m == Pick.NONE) null else { i -> onPicked(i) }
        grid.invalidate()
    }

    private fun onPicked(i: Int) {
        when (pick) {
            Pick.START, Pick.BOTH_START -> {
                tr.start = i
                if (tr.length - 1 < i) tr.length = i + 1
                if (pick == Pick.BOTH_START) { setPick(Pick.BOTH_END); return }
            }
            Pick.END, Pick.BOTH_END -> {
                tr.length = i + 1
                if (tr.start > i) tr.start = i
            }
            Pick.SOLO -> tr.solo = i
            Pick.SEL_START -> {
                selStart = i
                grid.selFrom = i; grid.selTo = -1
                setPick(Pick.SEL_END); return
            }
            Pick.SEL_END -> {
                applyOp(minOf(selStart, i), maxOf(selStart, i))
                refreshTrack()
                // option : enchaîner directement sur COLLER (sauf après SUPPRIMER)
                val next = if (op == Op.DELETE) Pick.NONE else when (Settings.autoPaste) {
                    1 -> Pick.PASTE_INSERT; 2 -> Pick.PASTE_REPLACE; else -> Pick.NONE
                }
                setPick(next); return
            }
            Pick.PASTE_INSERT, Pick.PASTE_REPLACE -> {
                pasteAt(i, pick == Pick.PASTE_INSERT)
                val keep = pick
                refreshTrack()
                setPick(keep)                      // reste armé : on peut coller encore
                return
            }
            Pick.NONE -> {}
        }
        stLen.update(tr.length, false)
        refreshPageNav()
        tabs.invalidate()
        setPick(Pick.NONE)
    }

    // ------------------------------------------------------------ EDIT : copier, couper, coller, annuler
    private fun snapshot() {
        val t = tr
        undo.addLast(Snap(current, t.page, Array(MAX_STEPS) { Step().also { s -> s.copyFrom(t.steps[it]) } },
            t.length, t.start, t.solo, t.div, t.transpose, t.dir))
        while (undo.size > 20) undo.removeFirst()
    }

    private fun undoLast(): Boolean {
        val s = undo.removeLastOrNull() ?: return false
        val t = seq.tracks[s.track]
        val dst = t.patterns[s.page]
        for (i in 0 until MAX_STEPS) dst[i].copyFrom(s.steps[i])
        t.length = s.length; t.start = s.start; t.solo = s.solo
        t.div = s.div; t.transpose = s.transpose; t.dir = s.dir
        t.releaseRequest = true
        if (s.track != current) selectTrack(s.track)
        if (t.page != s.page) setAB(s.page)
        refreshTrack()
        return true
    }

    private fun copyRange(a: Int, b: Int): List<Step> = (a..b).map { Step().also { s -> s.copyFrom(tr.steps[it]) } }

    /** Applique l'opération choisie dans EDIT sur les pas a..b (inclus). */
    private fun applyOp(a: Int, b: Int) {
        val t = tr
        val st = t.steps
        val n = b - a + 1
        snapshot()
        when (op) {
            Op.COPY -> { seq.part = copyRange(a, b); undo.removeLastOrNull() }
            Op.CUT -> { seq.part = copyRange(a, b); for (i in a..b) st[i].reset() }
            Op.DELETE -> for (i in a..b) st[i].reset()
            Op.CUT_SHORTEN -> {
                seq.part = copyRange(a, b)
                for (i in a until MAX_STEPS) if (i + n < MAX_STEPS) st[i].copyFrom(st[i + n]) else st[i].reset()
                // le point de fin recule avec la partie déplacée
                val inside = (minOf(b, t.length - 1) - a + 1).coerceAtLeast(0)
                t.length = (t.length - inside).coerceAtLeast(1)
                if (t.start > b) t.start -= n else if (t.start >= a) t.start = a
                t.start = t.start.coerceIn(0, t.length - 1)
                if (t.solo in a..b) t.solo = -1 else if (t.solo > b) t.solo -= n
                stLen.update(t.length, false)
            }
            Op.CUT_FILL -> {
                seq.part = copyRange(a, b)
                // remplit avec la mesure (16 pas) qui précède la sélection, répétée
                val unit = minOf(16, a)
                for (k in 0 until n) {
                    if (unit == 0) st[a + k].reset() else st[a + k].copyFrom(st[a - unit + (k % unit)])
                }
            }
        }
        t.releaseRequest = true
        toast(when (op) {
            Op.COPY -> tr("$n pas copiés", "$n steps copied")
            Op.CUT -> tr("$n pas coupés", "$n steps cut")
            Op.CUT_SHORTEN -> tr("$n pas coupés, la suite est remontée", "$n steps cut, the rest moved back")
            Op.CUT_FILL -> tr("$n pas coupés et remplis", "$n steps cut and filled")
            Op.DELETE -> tr("$n pas supprimés", "$n steps deleted")
        })
    }

    /** Partie à coller : celle copiée avec EDIT, sinon la séquence entière copiée. */
    private fun pasteSource(): List<Step>? =
        seq.part ?: seq.clip?.let { c -> (0 until c.length).map { Step().also { s -> s.copyFrom(c.steps[it]) } } }

    private fun pasteAt(i: Int, insert: Boolean) {
        val src = pasteSource() ?: return
        val t = tr
        val st = t.steps
        val n = src.size
        snapshot()
        if (insert) {
            // décale ce qui était là après la partie collée
            for (k in MAX_STEPS - 1 downTo i + n) st[k].copyFrom(st[k - n])
            t.length = if (i < t.length) minOf(MAX_STEPS, t.length + n) else maxOf(t.length, minOf(MAX_STEPS, i + n))
            if (t.start >= i) t.start = minOf(t.start + n, t.length - 1)
            if (t.solo >= i) t.solo = -1
        } else {
            t.length = maxOf(t.length, minOf(MAX_STEPS, i + n))
        }
        for (k in 0 until n) if (i + k < MAX_STEPS) st[i + k].copyFrom(src[k])
        stLen.update(t.length, false)
        t.releaseRequest = true
    }

    private fun showEdit() {
        val c: Context = act
        val d = TdrDialog(c, tr("EDIT // PISTE ${current + 1}", "EDIT // TRACK ${current + 1}"), Tdr.GREEN)
        fun two(a: Pair<String, () -> Unit>, b: Pair<String, () -> Unit>?, enabledB: Boolean = true, acc: Int = Tdr.GREEN) {
            val row = LinearLayout(c)
            row.orientation = LinearLayout.HORIZONTAL
            val l1 = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f); l1.rightMargin = c.dpi(6)
            row.addView(TdrButton(c, a.first, acc).onClick { a.second() }, l1)
            if (b != null) {
                val bb = TdrButton(c, b.first, acc).onClick { b.second() }
                bb.isEnabled = enabledB
                row.addView(bb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            } else row.addView(View(c), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            d.row(row, 40)
        }
        fun select(o: Op) { op = o; d.dismiss(); setPick(Pick.SEL_START) }

        d.section(tr("SÉQUENCE ENTIÈRE", "WHOLE SEQUENCE"))
        two(tr("COPIER SÉQUENCE", "COPY SEQUENCE") to {
                seq.copy(tr); d.dismiss()
                toast(tr("Piste ${current + 1} copiée", "Track ${current + 1} copied"))
            },
            tr("COLLER SÉQUENCE", "PASTE SEQUENCE") to {
                snapshot()
                if (seq.paste(tr)) { refreshTrack(); toast(tr("Séquence collée", "Sequence pasted")) }
                else { undo.removeLastOrNull(); toast(tr("Rien à coller : copie d'abord une piste", "Nothing to paste: copy a track first")) }
                d.dismiss()
            }, seq.clip != null)

        d.section(tr("PARTIE", "PART"))
        d.note(tr("Choisis une action, puis touche le premier pas et le dernier pas de la partie dans la grille.",
            "Pick an action, then tap the first and the last step of the part in the grid."))
        two(tr("COPIER UNE PARTIE", "COPY A PART") to { select(Op.COPY) },
            tr("COUPER UNE PARTIE", "CUT A PART") to { select(Op.CUT) })
        two(tr("COUPER ET RACCOURCIR", "CUT AND SHORTEN") to { select(Op.CUT_SHORTEN) },
            tr("COUPER ET REMPLIR", "CUT AND FILL") to { select(Op.CUT_FILL) })
        two(tr("SUPPRIMER UNE PARTIE", "DELETE A PART") to { select(Op.DELETE) }, null)
        d.note(tr("Raccourcir : ce qui suit remonte et la fin de la séquence recule d'autant. Remplir : la partie est remplacée par la mesure (16 pas) qui la précède.",
            "Shorten: what follows moves back and the sequence end moves back too. Fill: the part is replaced by the bar (16 steps) just before it."))

        d.section(tr("COLLER", "PASTE"))
        val has = pasteSource() != null
        val what = seq.part?.let { tr("Partie en mémoire : ${it.size} pas.", "Part in memory: ${it.size} steps.") }
            ?: if (seq.clip != null) tr("En mémoire : la séquence copiée.", "In memory: the copied sequence.")
            else tr("Rien en mémoire : copie ou coupe d'abord.", "Nothing in memory: copy or cut first.")
        d.note(what + " " + tr("Touche ensuite un pas pour coller, autant de fois que tu veux. Appuie sur EDIT pour finir.",
            "Then tap a step to paste, as many times as you like. Press EDIT when done."))
        val row = LinearLayout(c)
        row.orientation = LinearLayout.HORIZONTAL
        val pIns = TdrButton(c, tr("COLLER ET DÉPLACER", "PASTE AND MOVE"), Tdr.GREEN).onClick { d.dismiss(); setPick(Pick.PASTE_INSERT) }
        val pRep = TdrButton(c, tr("COLLER ET REMPLACER", "PASTE AND REPLACE"), Tdr.GREEN).onClick { d.dismiss(); setPick(Pick.PASTE_REPLACE) }
        pIns.isEnabled = has; pRep.isEnabled = has
        val l1 = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f); l1.rightMargin = c.dpi(6)
        row.addView(pIns, l1)
        row.addView(pRep, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        d.row(row, 40)

        d.section(tr("APRÈS COPIER / COUPER", "AFTER COPY / CUT"))
        d.body.addView(choiceGrid(c, arrayOf(tr("RIEN", "NOTHING"), tr("COLLER ET DÉPLACER", "PASTE AND MOVE"), tr("COLLER ET REMPLACER", "PASTE AND REPLACE")),
            3, Settings.autoPaste, Tdr.GREEN) { Settings.autoPaste = it; Store.saveSettings(act) })
        d.note(tr("Une fois la partie copiée ou coupée, le mode coller choisi s'active tout seul : touche simplement où coller.",
            "Once the part is copied or cut, the chosen paste mode turns on by itself: just tap where to paste."))

        d.section(tr("ANNULER", "UNDO"))
        val bUndo = d.button(tr("ANNULER LA DERNIÈRE ACTION", "UNDO LAST ACTION"), Tdr.ACCENT) {
            d.dismiss()
            if (!undoLast()) toast(tr("Rien à annuler", "Nothing to undo"))
        }
        bUndo.isEnabled = undo.isNotEmpty()

        d.action(tr("FERMER", "CLOSE"), Tdr.DIM) { d.dismiss() }
        d.show()
    }

    // ------------------------------------------------------------ MIDI IN : enregistrement depuis un clavier maître
    private fun toggleRec() {
        if (!recArmed && !hasInput()) {
            toast(tr("Choisis d'abord un clavier dans LINK › MIDI IN", "First pick a keyboard in LINK › MIDI IN"))
            onLink?.invoke(); return
        }
        recArmed = !recArmed
        btnRec.active = recArmed
        btnRec.accent = if (recArmed) Tdr.ACCENT else Tdr.RED
        held.clear(); chordStep = -1
        if (recArmed) {
            snapshot()                                   // ANNULER efface tout l'enregistrement
            if (grid.cursor < 0) grid.cursor = tr.start.coerceIn(0, tr.length - 1)
            toast(if (seq.running) (if (Settings.recFree) tr("REC en direct · LIBRE : les notes gardent ton placement exact (appui long sur REC pour changer)", "Live REC · FREE: notes keep your exact timing (long-press REC to change)")
                    else tr("REC en direct · GRILLE : les notes s'accrochent au pas le plus proche (appui long sur REC pour changer)", "Live REC · GRID: notes snap to the nearest step (long-press REC to change)"))
                else tr("REC pas à pas : chaque note (ou accord) remplit la case puis avance. Touche une case pour déplacer le curseur.",
                    "Step REC: each note (or chord) fills the step then moves on. Tap a step to move the cursor."))
        } else grid.cursor = -1
        grid.invalidate()
    }

    // ------------------------------------------------------------ IMPORT D'UN FICHIER MIDI
    /** Fichier .mid choisi dans les options : on choisit la partie, la piste, le canal et le tempo. */
    fun showMidiImport(bytes: ByteArray) {
        val c: Context = act
        val f = try { MidiFile(bytes) } catch (e: Exception) { null }
        if (f == null || f.parts.isEmpty()) {
            toast(tr("Fichier MIDI illisible ou sans notes", "Unreadable MIDI file or no notes")); return
        }
        val d = TdrDialog(c, tr("IMPORT // FICHIER MIDI", "IMPORT // MIDI FILE"), Tdr.CYAN)
        d.section(tr("1 · PARTIE DU FICHIER", "1 · PART OF THE FILE"))
        var part = 0
        val labels = f.parts.map { pt ->
            val nm = pt.name.ifBlank { tr("PISTE ", "TRACK ") + (pt.track + 1) }
            "${nm.uppercase()} · CH %02d · ${pt.notes.size} NOTES".format(pt.channel)
        }.toTypedArray()
        d.body.addView(choiceGrid(c, labels, 1, 0, Tdr.CYAN) { part = it })

        d.section(tr("2 · DESTINATION", "2 · DESTINATION"))
        var target = current
        val stCanal = Stepper(c, tr("CANAL MIDI", "MIDI CHANNEL"), 1, 16, seq.tracks[current].channel,
            fmt = { Settings.channelLabel(it) }, onChange = {})
        val stTrack = Stepper(c, tr("PISTE DU SÉQUENCEUR", "SEQUENCER TRACK"), 1, TRACKS, current + 1, onChange = {
            target = it - 1; stCanal.update(seq.tracks[target].channel, false)
        })
        d.row(stTrack, 40)
        d.row(stCanal, 40)
        d.note(tr("La piste choisie est remplacée (page A ou B en cours). ANNULER dans EDIT revient en arrière.",
            "The chosen track is replaced (current page A or B). UNDO in EDIT takes you back."))

        d.section(tr("3 · TEMPO ET PLACEMENT", "3 · TEMPO AND TIMING"))
        var useTempo = false
        val tempoTxt = f.bpm?.let { tr("UTILISER LE TEMPO DU FICHIER ($it BPM)", "USE THE FILE TEMPO ($it BPM)") }
            ?: tr("PAS DE TEMPO DANS CE FICHIER", "NO TEMPO IN THIS FILE")
        val bTempo = TdrButton(c, tempoTxt, Tdr.CYAN)
        bTempo.isEnabled = f.bpm != null
        bTempo.onClick { useTempo = !useTempo; bTempo.active = useTempo }
        d.row(bTempo, 38)
        var free = false
        d.body.addView(choiceGrid(c, arrayOf(tr("ACCROCHÉ À LA GRILLE", "SNAPPED TO GRID"), tr("PLACEMENT LIBRE", "FREE TIMING")), 2, 0, Tdr.CYAN) { free = it == 1 })
        d.note(tr("1 pas = 1 double croche. Les notes jouées ensemble deviennent un accord. PLACEMENT LIBRE garde le groove du fichier (notes un peu avant / après le temps).",
            "1 step = one 16th note. Notes played together become a chord. FREE TIMING keeps the file's groove (notes slightly ahead / behind the beat)."))

        d.action(tr("ANNULER", "CANCEL"), Tdr.DIM) { d.dismiss() }
        d.action(tr("IMPORTER", "IMPORT"), primary = true) {
            if (target != current) selectTrack(target)
            snapshot()
            val t = seq.tracks[target]
            t.channel = stCanal.value
            t.div = Divs.D16
            t.start = 0; t.solo = -1
            val (len, dropped) = MidiFile.toSteps(f.parts[part], f.ppq, free, t.steps, t.transpose)
            t.length = len
            t.releaseRequest = true
            if (useTempo) f.bpm?.let { seq.bpm = it.coerceIn(20, 300); refreshTempo() }
            refreshTrack()
            header.invalidate()
            toast(tr("Importé : $len pas", "Imported: $len steps") +
                if (dropped > 0) tr(" ($dropped notes au-delà de 1024 pas ignorées)", " ($dropped notes beyond 1024 steps skipped)") else "")
            d.dismiss()
        }
        d.show()
    }

    /** Appui long sur REC : jeu libre ou accroché à la grille. */
    private fun showRecOptions() {
        val c: Context = act
        val d = TdrDialog(c, tr("REC // OPTIONS", "REC // OPTIONS"), Tdr.RED)
        d.section(tr("PLACEMENT DES NOTES EN DIRECT", "LIVE NOTE PLACEMENT"))
        d.body.addView(choiceGrid(c, arrayOf(tr("GRILLE", "GRID"), tr("LIBRE", "FREE")), 2, if (Settings.recFree) 1 else 0, Tdr.ACCENT) {
            Settings.recFree = it == 1; Store.saveSettings(act)
        })
        d.note(tr("GRILLE : chaque note s'accroche au pas le plus proche. LIBRE : la note garde ton placement exact, un peu avant ou après le temps, comme un vrai jeu. Le pas à pas (séquenceur à l'arrêt) remplit toujours les cases une par une.",
            "GRID: each note snaps to the nearest step. FREE: the note keeps your exact timing, slightly ahead or behind the beat, like real playing. Step entry (sequencer stopped) always fills the steps one by one."))
        d.action(tr("FERMER", "CLOSE"), Tdr.DIM) { d.dismiss() }
        d.show()
    }

    /** Note reçue du clavier maître (thread principal). */
    fun onMidiIn(ch: Int, note: Int, vel: Int) {
        if (Settings.inChannel != 0 && ch != Settings.inChannel) return
        val t = tr
        // renvoi vers la machine de la piste, pour entendre ce qu'on joue
        if (Settings.inThru && !inputIsLink()) {
            if (vel > 0) { thruCh[note] = t.channel; onThru?.invoke(t.channel, note, vel) }
            else onThru?.invoke(thruCh.remove(note) ?: t.channel, note, 0)
        }
        if (!recArmed) return
        val n = (note - t.transpose).coerceIn(0, 127)
        val now = System.nanoTime()
        if (vel > 0) {
            val idx: Int
            var micro = 0
            if (seq.running && t.pos >= 0 && Settings.recFree) {
                // direct LIBRE : pas en cours + décalage exact dans le pas
                idx = t.pos
                if (t.stepNanos > 0) micro = ((now - t.posTime) * 100 / t.stepNanos).toInt().coerceIn(0, 95)
            } else if (seq.running && t.pos >= 0) {
                // direct GRILLE : pas le plus proche (le suivant si on est dans la 2e moitié du pas)
                val late = t.stepNanos > 0 && now - t.posTime > t.stepNanos / 2
                var i = t.pos
                if (late) { i = t.pos + 1; if (i >= t.length) i = t.start.coerceIn(0, t.length - 1) }
                idx = i
                if (idx != t.pos) t.skipOnce = idx      // déjà entendu en direct : pas de doublon au passage
            } else {
                if (grid.cursor < 0) grid.cursor = t.start.coerceIn(0, t.length - 1)
                idx = grid.cursor
            }
            val st = t.steps[idx]
            // accord : notes arrivées ensemble (ou tenues ensemble en pas à pas) = même case
            val sameChord = idx == chordStep && (held.isNotEmpty() || now - chordTime < 60_000_000L)
            if (sameChord && st.on) st.setNotes(st.allNotes() + n)
            else {
                st.reset(); st.on = true; st.setNotes(listOf(n)); st.dur = Durs.DEFAULT
                st.micro = micro
            }
            st.vel = maxOf(if (sameChord) st.vel else 1, vel.coerceIn(1, 127))
            chordStep = idx; chordTime = now
            held[note] = Held(idx, now, current)
        } else {
            val h = held.remove(note) ?: return
            if (seq.running && t.stepNanos > 0 && h.track == current) {
                // durée réelle de la note, en % d'un pas
                val pct = ((now - h.t0) * 100 / t.stepNanos).toInt().coerceAtLeast(10)
                val st = t.steps[h.step]
                val d = Durs.nearest(pct)
                if (Durs.pct[d] > Durs.pct[st.dur.coerceIn(0, Durs.LAST)] || held.values.none { it.step == h.step }) st.dur = d
            }
            if (!seq.running && held.isEmpty()) {
                // pas à pas : accord terminé → case suivante
                var nx = grid.cursor + 1
                if (nx >= t.length) nx = t.start.coerceIn(0, t.length - 1)
                grid.cursor = nx
                if (nx / PAGE_STEPS != grid.viewPage) goPage(nx / PAGE_STEPS)
            }
        }
        grid.invalidate()
    }

    private fun showSeqDialog() {
        val c: Context = act
        val d = TdrDialog(c, tr("LECTURE // PISTE ${current + 1}", "PLAYBACK // TRACK ${current + 1}"))
        d.section(tr("SENS DE LECTURE", "PLAY DIRECTION"))
        d.body.addView(choiceGrid(c, Dirs.labels(), 4, tr.dir, Tdr.ACCENT) { tr.dir = it })

        d.section(tr("BOUCLE", "LOOP"))
        d.note(tr("Début : pas ${tr.start + 1} · Fin : pas ${tr.length}. Choisis, puis touche la case voulue dans la grille.",
            "Start: step ${tr.start + 1} · End: step ${tr.length}. Choose, then tap the step in the grid."))
        val row = LinearLayout(c)
        row.orientation = LinearLayout.HORIZONTAL
        listOf(tr("DÉBUT", "START") to Pick.START, tr("FIN", "END") to Pick.END, tr("DÉBUT + FIN", "START + END") to Pick.BOTH_START)
            .forEachIndexed { k, (label, m) ->
                val b = TdrButton(c, label, Tdr.YELLOW).onClick { d.dismiss(); setPick(m) }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                if (k < 2) lp.rightMargin = c.dpi(6)
                row.addView(b, lp)
            }
        d.row(row, 40)
        d.button(tr("BOUCLE ENTIÈRE (DU PAS 1)", "WHOLE LOOP (FROM STEP 1)"), Tdr.YELLOW) {
            tr.start = 0; grid.invalidate(); d.dismiss()
        }

        d.section("SOLO")
        d.note(tr("Seul le pas choisi joue ; les autres se taisent, le rythme continue.",
            "Only the chosen step plays; the others go silent, the timing keeps running."))
        val row2 = LinearLayout(c)
        row2.orientation = LinearLayout.HORIZONTAL
        val bSolo = TdrButton(c, tr("CHOISIR LE PAS", "PICK THE STEP"), Tdr.YELLOW).onClick { d.dismiss(); setPick(Pick.SOLO) }
        val bOff = TdrButton(c, tr("SOLO OFF", "SOLO OFF"), Tdr.YELLOW).onClick { tr.solo = -1; setPick(Pick.NONE); d.dismiss() }
        bOff.isEnabled = tr.solo >= 0
        val l1 = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f); l1.rightMargin = c.dpi(6)
        row2.addView(bSolo, l1)
        row2.addView(bOff, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        d.row(row2, 40)

        d.action(tr("FERMER", "CLOSE"), Tdr.DIM) { d.dismiss() }
        d.show()
    }

    // ------------------------------------------------------------ MODE AVANCÉ D'UN PAS (appui long)
    private fun showStepExpression(i: Int) {
        val c: Context = act
        val st = tr.steps[i]
        val d = TdrDialog(c, tr("PAS ${i + 1} · EXPRESSION", "STEP ${i + 1} · EXPRESSION"))
        d.note(tr("Envoyé juste avant la note de ce pas. Un réglage éteint n'envoie rien.",
            "Sent right before this step's note. A switched-off setting sends nothing."))

        // chaque réglage : un interrupteur + une valeur
        fun line(label: String, on: Boolean, lo: Int, hi: Int, v: Int, fmt: (Int) -> String): Pair<TdrButton, Stepper> {
            d.section(label)
            val row = LinearLayout(c)
            row.orientation = LinearLayout.HORIZONTAL
            val b = TdrButton(c, if (on) "ON" else "OFF", Tdr.YELLOW)
            b.active = on
            val stp = Stepper(c, "", lo, hi, v, fmt = fmt)
            b.onClick { b.active = !b.active; b.text = if (b.active) "ON" else "OFF" }
            row.addView(b, LinearLayout.LayoutParams(c.dpi(64), ViewGroup.LayoutParams.MATCH_PARENT))
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.leftMargin = c.dpi(8)
            row.addView(stp, lp)
            d.row(row, 40)
            return b to stp
        }
        val pan = line("PANORAMIQUE (CC10)", st.pan >= 0, 0, 127, if (st.pan >= 0) st.pan else 64) {
            when { it < 64 -> "L ${64 - it}"; it > 64 -> "R ${it - 64}"; else -> "C" }
        }
        val mod = line("MODULATION (CC1)", st.mod >= 0, 0, 127, if (st.mod >= 0) st.mod else 0) { "$it" }
        val bendInit = if (st.bend >= 0) ((st.bend - 8192) * 100.0 / 8192).toInt() else 0
        val bend = line("PITCH BEND", st.bend >= 0, -100, 100, bendInit) { if (it > 0) "+$it%" else "$it%" }

        d.section(tr("ARTICULATION", "ARTICULATION"))
        val row = LinearLayout(c)
        row.orientation = LinearLayout.HORIZONTAL
        val bAcc = TdrButton(c, "ACCENT", Tdr.YELLOW)
        bAcc.active = st.accent
        bAcc.onClick { bAcc.active = !bAcc.active }
        val bSl = TdrButton(c, "SLIDE", Tdr.YELLOW)
        bSl.active = st.slide
        bSl.onClick { bSl.active = !bSl.active }
        val l1 = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f); l1.rightMargin = c.dpi(6)
        row.addView(bAcc, l1)
        row.addView(bSl, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        d.row(row, 40)
        d.note(tr("ACCENT : vélocité au maximum. SLIDE : la note se lie à la suivante (legato + portamento CC65) — idéal pour l'acid.",
            "ACCENT: full velocity. SLIDE: the note ties into the next one (legato + portamento CC65) — great for acid."))
        val isLast = i == tr.length - 1
        val bTie = TdrButton(c, if (isLast) tr("LIER À LA PREMIÈRE NOTE ↻", "TIE TO THE FIRST NOTE ↻") else tr("LIER À LA NOTE SUIVANTE", "TIE TO THE NEXT NOTE"), Tdr.YELLOW)
        bTie.active = st.tie
        bTie.onClick { bTie.active = !bTie.active }
        d.row(bTie, 40)
        d.note(tr("LIER : la note tient jusqu'au pas suivant sans coupure ; si c'est la même note, elle n'est pas rejouée. Sur le dernier pas, la liaison se fait avec la première note de la boucle : plus de saut de son au retour au début.",
            "TIE: the note holds until the next step with no gap; if it's the same note, it isn't replayed. On the last step, it ties to the first note of the loop: no more jump in the sound when it starts over."))

        d.action(tr("EFFACER", "CLEAR"), Tdr.DIM) {
            st.pan = -1; st.mod = -1; st.bend = -1; st.accent = false; st.slide = false; st.tie = false
            grid.invalidate(); d.dismiss()
        }
        d.action(tr("ANNULER", "CANCEL"), Tdr.DIM) { d.dismiss() }
        d.action(tr("VALIDER", "OK"), primary = true) {
            st.pan = if (pan.first.active) pan.second.value else -1
            st.mod = if (mod.first.active) mod.second.value else -1
            st.bend = if (bend.first.active) (8192 + bend.second.value * 8191 / 100).coerceIn(0, 16383) else -1
            st.accent = bAcc.active
            st.slide = bSl.active
            st.tie = bTie.active
            st.on = true
            tr.releaseRequest = true
            grid.invalidate(); tabs.invalidate()
            d.dismiss()
        }
        d.show()
    }

    // ------------------------------------------------------------ EUCLIDIEN
    private fun showEuclid() {
        val c: Context = act
        val d = TdrDialog(c, tr("EUCLIDIEN // PISTE ${current + 1}", "EUCLIDEAN // TRACK ${current + 1}"), Tdr.VIOLET)
        eSteps = minOf(tr.length, 64)
        val preview = Tdr.label(c, "", 13f, Tdr.VIOLET, Tdr.mono)
        fun update() {
            val n = eSteps
            fun layer(k: Int, r: Int) = BooleanArray(n) { i ->
                val kk = k.coerceAtMost(n); kk > 0 && (Math.floorMod(i - r, n) * kk) % n < kk
            }
            val a = layer(ePulses, eRot); val b = layer(ePulses2, eRot2)
            preview.text = buildString {
                for (i in 0 until n) {
                    val hit = when (eMode) { 1 -> a[i] || b[i]; 2 -> a[i] xor b[i]; 3 -> a[i] && b[i]; 4 -> a[i] && !b[i]; else -> a[i] }
                    append(if (hit) "●" else "·")
                    if (i % 16 == 15) append("\n") else if (i % 4 == 3) append(" ")
                }
            }
        }
        d.note(tr("Répartit au mieux un nombre de notes sur un nombre de pas, comme le mode euclidien des Elektron.",
            "Spreads a number of hits as evenly as possible over a number of steps, like Elektron's euclidean mode."))
        d.section(tr("COUCHE 1", "LAYER 1"))
        d.row(Stepper(c, tr("PAS", "STEPS"), 1, 64, eSteps, onChange = { eSteps = it; update() }, accent = Tdr.VIOLET))
        d.row(Stepper(c, tr("NOTES (PULSES)", "PULSES"), 0, 64, ePulses, onChange = { ePulses = it; update() }, accent = Tdr.VIOLET))
        d.row(Stepper(c, tr("ROTATION", "ROTATION"), 0, 63, eRot, onChange = { eRot = it; update() }, accent = Tdr.VIOLET))
        d.section(tr("COUCHE 2 (OPTIONNELLE)", "LAYER 2 (OPTIONAL)"))
        d.row(Stepper(c, tr("NOTES (PULSES)", "PULSES"), 0, 64, ePulses2, onChange = { ePulses2 = it; update() }, accent = Tdr.VIOLET))
        d.row(Stepper(c, "ROTATION", 0, 63, eRot2, onChange = { eRot2 = it; update() }, accent = Tdr.VIOLET))
        d.body.addView(choiceGrid(c, arrayOf("—", tr("OU", "OR"), "XOR", tr("ET", "AND"), tr("MOINS", "MINUS")), 5, eMode, Tdr.VIOLET) {
            eMode = it; update()
        })
        d.section("NOTE")
        d.row(Stepper(c, tr("NOTE DES NOUVEAUX PAS", "NOTE FOR NEW STEPS"), 0, 127, eNote, fmt = { Tdr.noteName(it) },
            onChange = { eNote = it }, accent = Tdr.VIOLET))
        val bKeep = TdrButton(c, tr("GARDER LES NOTES EXISTANTES", "KEEP EXISTING NOTES"), Tdr.VIOLET)
        bKeep.active = eKeep
        bKeep.onClick { eKeep = !eKeep; bKeep.active = eKeep }
        d.row(bKeep)
        d.section(tr("APERÇU", "PREVIEW"))
        d.body.addView(preview)
        update()
        d.action(tr("FERMER", "CLOSE"), Tdr.DIM) { d.dismiss() }
        d.action(tr("GÉNÉRER", "GENERATE"), primary = true) {
            seq.euclid(tr, eSteps, ePulses, eRot, ePulses2, eRot2, eMode, eNote, eKeep)
            refreshTrack()
            d.dismiss()
        }
        d.show()
    }

    // ------------------------------------------------------------ RANDOM
    private fun showRandom() {
        val c: Context = act
        val d = TdrDialog(c, "RANDOM // TRACK ${current + 1}", Tdr.MAGENTA)

        d.section(tr("1 · NOTE FONDAMENTALE", "1 · ROOT NOTE"))
        d.body.addView(choiceGrid(c, Tdr.ROOTS, 6, rRoot, Tdr.MAGENTA) { rRoot = it })
        d.row(Stepper(c, "OCTAVE", 0, 7, rOct, onChange = { rOct = it }, accent = Tdr.MAGENTA))

        d.section(tr("2 · GAMME", "2 · SCALE"))
        d.body.addView(choiceGrid(c, Array(Scales.names.size) { Scales.name(it) }, 4, rScale, Tdr.MAGENTA) { rScale = it })

        d.section(tr("3 · RÉGLAGES", "3 · SETTINGS"))
        d.row(Stepper(c, tr("ÉTENDUE (OCTAVES)", "RANGE (OCTAVES)"), 1, 3, rRange, onChange = { rRange = it }, accent = Tdr.MAGENTA))
        d.row(Stepper(c, tr("DENSITÉ DES PAS", "STEP DENSITY"), 10, 100, rDensity, step = 5, fmt = { "$it%" },
            onChange = { rDensity = it }, accent = Tdr.MAGENTA))
        val bVel = TdrButton(c, tr("VÉLOCITÉ ALÉATOIRE", "RANDOM VELOCITY"), Tdr.MAGENTA)
        bVel.active = rVel
        bVel.onClick { rVel = !rVel; bVel.active = rVel }
        d.row(bVel)
        val bDur = TdrButton(c, tr("DURÉE ALÉATOIRE", "RANDOM LENGTH"), Tdr.MAGENTA)
        bDur.active = rDur
        bDur.onClick { rDur = !rDur; bDur.active = rDur }
        d.row(bDur)
        d.note(tr("Remplit toute la longueur de la piste. Rouvre RANDOM pour un nouveau tirage, même en lecture.",
            "Fills the whole track length. Open RANDOM again for a new roll, even while playing."))

        d.action(tr("FERMER", "CLOSE"), Tdr.DIM) { d.dismiss() }
        d.action(tr("GÉNÉRER", "GENERATE"), primary = true) {
            seq.randomize(tr, rRoot, rOct, rScale, rRange, rDensity, rVel, rDur)
            grid.invalidate(); tabs.invalidate()
            d.dismiss()
        }
        d.show()
    }

    // ------------------------------------------------------------ AUTO
    private fun showAuto() {
        val c: Context = act
        val d = TdrDialog(c, "GENERATE // TRACK ${current + 1}", Tdr.ORANGE)

        lateinit var octStep: Stepper
        lateinit var desc: TextView
        d.section(tr("1 · TYPE DE SÉQUENCE", "1 · SEQUENCE TYPE"))
        d.body.addView(choiceGrid(c, AutoGen.types, 4, aType, Tdr.ORANGE) {
            aType = it
            octStep.update(AutoGen.defaultOctave[it])
            desc.text = describe(it)
        })
        desc = d.note(describe(aType))

        d.section(tr("2 · FONDAMENTALE", "2 · ROOT NOTE"))
        d.body.addView(choiceGrid(c, Tdr.ROOTS, 6, aRoot, Tdr.ORANGE) { aRoot = it })
        octStep = Stepper(c, "OCTAVE", 0, 7, aOct, onChange = { aOct = it }, accent = Tdr.ORANGE)
        d.row(octStep)

        d.section(tr("3 · COULEUR", "3 · MOOD"))
        d.body.addView(choiceGrid(c, arrayOf(tr("MINEUR", "MINOR"), tr("MAJEUR", "MAJOR")), 2,
            if (aMinor) 0 else 1, Tdr.ORANGE) { aMinor = it == 0 })
        d.note(tr("GENERATE garde tes derniers choix : rouvre-le et GÉNÉRER pour une nouvelle variante. Il règle aussi la longueur et la division de la piste.",
            "GENERATE remembers your last choices: open it again and GENERATE for a new variation. It also sets the track length and division."))

        d.action(tr("FERMER", "CLOSE"), Tdr.DIM) { d.dismiss() }
        d.action(tr("GÉNÉRER", "GENERATE"), primary = true) {
            AutoGen.generate(tr, aType, aRoot, aOct, aMinor)
            refreshTrack()
            d.dismiss()
        }
        d.show()
    }

    private fun describe(t: Int): String = when (AutoGen.id(t)) {
        "FUNKY" -> tr("Basse house / disco / funk sur 2 mesures.", "House / disco / funk bass over 2 bars.")
        "TECHNO" -> tr("Basse techno roulante en contretemps.", "Rolling off-beat techno bass.")
        "EBM" -> tr("Basse EBM en doubles croches, octaves qui claquent.", "Driving EBM 16th-note bass with snapping octaves.")
        "TRANCE" -> tr("Basse galopante en tierces sur 4 mesures, comme dans la trance (croche + deux doubles, ou roulement en contretemps).",
            "Galloping bass in thirds over 4 bars, trance style (8th + two 16ths, or rolling off-beat).")
        "LEAD" -> tr("Mélodie en question / réponse, notes liées.", "Call-and-response melody with tied notes.")
        "ACID" -> tr("Ligne acid façon 303 : accents et slides (activer le portamento du synthé).",
            "303-style acid line: accents and slides (turn on the synth's portamento).")
        "PAD" -> tr("Accords longs et mouvants sur 4 mesures (synthé polyphonique).",
            "Long, moving chords over 4 bars (polyphonic synth).")
        "ATMOS" -> tr("Deux longs accords dissonants et sombres sur 4 mesures : secondes frottées, tritons, clusters (synthé polyphonique, son de pad).",
            "Two long, dark, dissonant chords over 4 bars: rubbing seconds, tritones, clusters (polyphonic synth, pad sound).")
        "DUB" -> tr("Accords mineurs ouverts (m7, m9, m11) plaqués en contretemps, suivis d'échos qui s'éteignent, esprit dub techno. Ajoute un vrai délai pour l'effet complet.",
            "Open minor chords (m7, m9, m11) stabbed off-beat, followed by fading echoes, dub techno style. Add a real delay for the full effect.")
        "DRONE" -> tr("Une note tenue en continu (∞).", "One continuously held note (∞).")
        "ARP" -> tr("Arpège qui suit une grille d'accords.", "Arpeggio following a chord progression.")
        "BERLIN" -> tr("Ostinato hypnotique façon école de Berlin.", "Hypnotic Berlin-school ostinato.")
        "NOIR" -> tr("Techno sombre et industrielle : basse lourde en doubles croches, notes répétées, accents en 3-3-2, seconde mineure et triton pour la tension. À jouer sur un son saturé.",
            "Dark, industrial techno: heavy repeated 16th-note bass, 3-3-2 accents, minor second and tritone for tension. Play it through a distorted sound.")
        "RIFF" -> tr("Riff rock / métal en power chords : chugs étouffés + accords plaqués (synthé polyphonique).",
            "Rock / metal power-chord riff: palm-muted chugs + chord stabs (polyphonic synth).")
        "DJENT" -> tr("Chugs graves syncopés, rafales et dissonances, esprit bandes-son métal industriel. Longueur parfois impaire.",
            "Low syncopated chugs, bursts and dissonances, industrial-metal soundtrack style. Sometimes odd length.")
        else -> tr("Solo de guitare / synthé : montées, descentes, trilles et notes tenues (pentatonique).",
            "Guitar / synth solo: runs, trills and held notes (pentatonic).")
    }

}
