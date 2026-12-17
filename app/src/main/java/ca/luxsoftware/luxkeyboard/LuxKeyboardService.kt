package ca.luxsoftware.luxkeyboard

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.StateSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * LuxKeyboard: big comfy keys, Mal's colours, and a dictionary that learns
 * HIS words. Suggestions are offered, never forced. 100% offline.
 */
class LuxKeyboardService : InputMethodService() {

    // Colours: near-black purple board, dark purple keys, red glitch accent, cream legends.
    private val colBoard = Color.rgb(13, 5, 24)
    private val colKey = Color.rgb(46, 22, 86)
    private val colKeyPressed = Color.rgb(179, 18, 46)
    private val colKeySpecial = Color.rgb(29, 11, 56)
    private val colText = Color.rgb(247, 240, 255)
    private val colDim = Color.rgb(178, 157, 217)
    private val colAccent = Color.rgb(229, 56, 59)

    private enum class Page { LETTERS, SYMBOLS, KAOMOJI }
    private enum class Shift { OFF, ONE, LOCK }

    private lateinit var builtIn: BuiltInDictionary
    private lateinit var learned: LearnedWords
    private lateinit var kaomojiRecents: KaomojiRecents

    private var root: LinearLayout? = null
    private var pageContainer: LinearLayout? = null
    private var suggestionButtons: List<Button> = emptyList()
    private var letterButtons: MutableList<Button> = mutableListOf()
    private var shiftButton: Button? = null
    private var recentsRow: LinearLayout? = null

    private var page = Page.LETTERS
    private var shift = Shift.OFF
    private var builtKeySize = -1
    private var noLearn = false

    private var lastSpaceMs = 0L
    private var lastShiftTapMs = 0L
    private var pendingLearnWord: String? = null
    private var pendingBackspaces = 0

    private val repeatHandler = Handler(Looper.getMainLooper())
    private var deleteRepeater: Runnable? = null

    // ---------- lifecycle ----------

    override fun onCreate() {
        super.onCreate()
        builtIn = BuiltInDictionary(this)
        builtIn.loadAsync()
        learned = LearnedWords(this)
        kaomojiRecents = KaomojiRecents(this)
    }

    override fun onCreateInputView(): View {
        builtKeySize = Prefs.keySize(this)
        val view = buildKeyboard()
        root = view
        return view
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        // Rebuild if the key-size setting changed while we were away.
        if (Prefs.keySize(this) != builtKeySize) {
            builtKeySize = Prefs.keySize(this)
            val view = buildKeyboard()
            root = view
            setInputView(view)
        }
        // Never learn from password or PIN fields.
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        val clazz = info.inputType and InputType.TYPE_MASK_CLASS
        noLearn = variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            (clazz == InputType.TYPE_CLASS_NUMBER &&
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        // Number and phone fields get the symbols page (it has the digit row).
        page = if (clazz == InputType.TYPE_CLASS_NUMBER || clazz == InputType.TYPE_CLASS_PHONE) {
            Page.SYMBOLS
        } else {
            Page.LETTERS
        }
        showPage(page)
        shift = Shift.OFF
        maybeAutoShift()
        refreshShiftLabels()
        updateSuggestions()
    }

    override fun onFinishInput() {
        super.onFinishInput()
        learnCurrentWord()
        stopDeleteRepeat()
    }

    // ---------- view building ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun keyHeightDp(): Int = if (builtKeySize == 1) 64 else 54

    private fun keyBackground(normal: Int): StateListDrawable {
        val pressed = GradientDrawable().apply {
            setColor(colKeyPressed)
            cornerRadius = dp(9).toFloat()
        }
        val normalD = GradientDrawable().apply {
            setColor(normal)
            cornerRadius = dp(9).toFloat()
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(StateSet.WILD_CARD, normalD)
        }
    }

    private fun makeKey(
        label: String,
        weight: Float,
        special: Boolean = false,
        textSizeSp: Float = 20f,
        onClick: (View) -> Unit
    ): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.textSize = textSizeSp
        b.setTextColor(colText)
        b.setPadding(0, 0, 0, 0)
        b.background = keyBackground(if (special) colKeySpecial else colKey)
        val lp = LinearLayout.LayoutParams(0, dp(keyHeightDp()), weight)
        lp.setMargins(dp(3), dp(4), dp(3), dp(4))
        b.layoutParams = lp
        b.setOnClickListener { v ->
            feedback(v)
            onClick(v)
        }
        return b
    }

    private fun makeDeleteKey(weight: Float): Button {
        val b = makeKey("⌫", weight, special = true) { }
        // Replace the plain click with press-and-hold repeating delete.
        b.setOnClickListener(null)
        b.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    feedback(v)
                    doBackspace()
                    val r = object : Runnable {
                        override fun run() {
                            doBackspace()
                            repeatHandler.postDelayed(this, 50)
                        }
                    }
                    deleteRepeater = r
                    repeatHandler.postDelayed(r, 400)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    stopDeleteRepeat()
                    true
                }
                else -> false
            }
        }
        return b
    }

    private fun stopDeleteRepeat() {
        deleteRepeater?.let { repeatHandler.removeCallbacks(it) }
        deleteRepeater = null
    }

    private fun rowOf(vararg keys: View): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        for (k in keys) row.addView(k)
        return row
    }

    private fun buildKeyboard(): LinearLayout {
        letterButtons = mutableListOf()
        val board = LinearLayout(this)
        board.orientation = LinearLayout.VERTICAL
        board.setBackgroundColor(colBoard)
        board.setPadding(dp(4), dp(6), dp(4), dp(8))

        // Suggestion strip: his learned words first, then built-in completions.
        val strip = LinearLayout(this)
        strip.orientation = LinearLayout.HORIZONTAL
        strip.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
        )
        val sBtns = ArrayList<Button>()
        for (i in 0 until 3) {
            val b = Button(this)
            b.isAllCaps = false
            b.textSize = 17f
            b.setTextColor(colDim)
            b.background = null
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            b.layoutParams = lp
            b.setOnClickListener { v ->
                feedback(v)
                val word = (v as Button).text.toString()
                if (word.isNotEmpty()) tapSuggestion(word)
            }
            sBtns.add(b)
            strip.addView(b)
        }
        suggestionButtons = sBtns
        board.addView(strip)

        // Thin red accent line under the strip — the glitch touch.
        val line = View(this)
        line.setBackgroundColor(colAccent)
        line.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2))
        board.addView(line)

        val container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL
        board.addView(container)
        pageContainer = container
        return board
    }

    private fun showPage(p: Page) {
        page = p
        val container = pageContainer ?: return
        container.removeAllViews()
        when (p) {
            Page.LETTERS -> buildLettersPage(container)
            Page.SYMBOLS -> buildSymbolsPage(container)
            Page.KAOMOJI -> buildKaomojiPage(container)
        }
        refreshShiftLabels()
        updateSuggestions()
    }

    private fun letterKey(ch: Char): Button {
        val b = makeKey(ch.toString(), 1f) { commitLetter(ch) }
        b.tag = ch
        letterButtons.add(b)
        return b
    }

    private fun buildLettersPage(container: LinearLayout) {
        val row1 = "qwertyuiop".map { letterKey(it) }.toTypedArray()
        container.addView(rowOf(*row1))

        val row2pad = LinearLayout(this)
        row2pad.orientation = LinearLayout.HORIZONTAL
        val leftSpacer = View(this)
        leftSpacer.layoutParams = LinearLayout.LayoutParams(0, 1, 0.5f)
        val rightSpacer = View(this)
        rightSpacer.layoutParams = LinearLayout.LayoutParams(0, 1, 0.5f)
        val row2keys = LinearLayout(this)
        row2keys.orientation = LinearLayout.HORIZONTAL
        row2keys.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 9f)
        for (ch in "asdfghjkl") row2keys.addView(letterKey(ch))
        row2pad.addView(leftSpacer)
        row2pad.addView(row2keys)
        row2pad.addView(rightSpacer)
        container.addView(row2pad)

        val shiftB = makeKey("⇧", 1.5f, special = true) { tapShift() }
        shiftButton = shiftB
        val row3 = ArrayList<View>()
        row3.add(shiftB)
        for (ch in "zxcvbnm") row3.add(letterKey(ch))
        row3.add(makeDeleteKey(1.5f))
        container.addView(rowOf(*row3.toTypedArray()))

        container.addView(
            rowOf(
                makeKey("?123", 1.4f, special = true, textSizeSp = 16f) { showPage(Page.SYMBOLS) },
                makeKey("(ᵔᴥᵔ)", 1.2f, special = true, textSizeSp = 15f) { showPage(Page.KAOMOJI) },
                makeKey(",", 0.8f) { commitSeparator(",") },
                makeKey("L U X", 3.6f, special = true, textSizeSp = 14f) { tapSpace() },
                makeKey(".", 0.8f) { commitSeparator(".") },
                makeKey("⏎", 1.4f, special = true) { tapEnter() }
            )
        )
    }

    private fun buildSymbolsPage(container: LinearLayout) {
        val digits = "1234567890".map { ch ->
            makeKey(ch.toString(), 1f) { v -> commitRaw(ch.toString()) }
        }.toTypedArray()
        container.addView(rowOf(*digits))

        val symRow2 = "@#\$%&*+-()".map { ch ->
            makeKey(ch.toString(), 1f) { commitRaw(ch.toString()) }
        }.toTypedArray()
        container.addView(rowOf(*symRow2))

        val row3 = ArrayList<View>()
        for (ch in listOf('!', '"', '\'', ':', ';', '/', '?')) {
            row3.add(makeKey(ch.toString(), 1f) { commitRaw(ch.toString()) })
        }
        row3.add(makeDeleteKey(1.5f))
        container.addView(rowOf(*row3.toTypedArray()))

        container.addView(
            rowOf(
                makeKey("ABC", 1.4f, special = true, textSizeSp = 16f) { showPage(Page.LETTERS) },
                makeKey("(ᵔᴥᵔ)", 1.2f, special = true, textSizeSp = 15f) { showPage(Page.KAOMOJI) },
                makeKey(",", 0.8f) { commitRaw(",") },
                makeKey("L U X", 3.6f, special = true, textSizeSp = 14f) { tapSpace() },
                makeKey(".", 0.8f) { commitRaw(".") },
                makeKey("⏎", 1.4f, special = true) { tapEnter() }
            )
        )
    }

    private fun buildKaomojiPage(container: LinearLayout) {
        // Recents row (his most-used faces), horizontally scrollable.
        val recentsLabel = TextView(this)
        recentsLabel.text = "RECENT"
        recentsLabel.setTextColor(colDim)
        recentsLabel.textSize = 12f
        recentsLabel.setPadding(dp(6), dp(4), 0, 0)
        container.addView(recentsLabel)

        val recentsScroll = HorizontalScrollView(this)
        recentsScroll.isHorizontalScrollBarEnabled = false
        recentsScroll.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(keyHeightDp() + 8)
        )
        val recents = LinearLayout(this)
        recents.orientation = LinearLayout.HORIZONTAL
        recentsRow = recents
        recentsScroll.addView(recents)
        container.addView(recentsScroll)
        refreshRecentsRow()

        // The full panel: two big faces per row, scrollable.
        val scroll = ScrollView(this)
        scroll.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(keyHeightDp() * 3 + 24)
        )
        val grid = LinearLayout(this)
        grid.orientation = LinearLayout.VERTICAL
        val faces = Kaomoji.ALL
        var i = 0
        while (i < faces.size) {
            val rowFaces = ArrayList<View>()
            for (j in 0 until 2) {
                if (i + j < faces.size) {
                    val face = faces[i + j]
                    rowFaces.add(makeKey(face, 1f, textSizeSp = 17f) { insertKaomoji(face) })
                }
            }
            grid.addView(rowOf(*rowFaces.toTypedArray()))
            i += 2
        }
        scroll.addView(grid)
        container.addView(scroll)

        container.addView(
            rowOf(
                makeKey("ABC", 1.4f, special = true, textSizeSp = 16f) { showPage(Page.LETTERS) },
                makeKey("L U X", 3.6f, special = true, textSizeSp = 14f) { tapSpace() },
                makeDeleteKey(1.5f)
            )
        )
    }

    private fun refreshRecentsRow() {
        val recents = recentsRow ?: return
        recents.removeAllViews()
        val list = kaomojiRecents.get()
        if (list.isEmpty()) {
            val t = TextView(this)
            t.text = "  faces you use will live here"
            t.setTextColor(colDim)
            t.textSize = 14f
            recents.addView(t)
            return
        }
        for (face in list) {
            val b = makeKey(face, 0f, textSizeSp = 16f) { insertKaomoji(face) }
            val lp = b.layoutParams as LinearLayout.LayoutParams
            lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
            b.minWidth = dp(64)
            b.setPadding(dp(10), 0, dp(10), 0)
            recents.addView(b)
        }
    }

    // ---------- typing ----------

    private fun feedback(v: View) {
        if (Prefs.haptics(this)) {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        if (Prefs.sound(this)) {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.playSoundEffect(AudioManager.FX_KEY_CLICK)
        }
    }

    private fun commitRaw(s: String) {
        val ic = currentInputConnection ?: return
        pendingLearnWord = null
        ic.commitText(s, 1)
        updateSuggestions()
    }

    private fun commitLetter(ch: Char) {
        val ic = currentInputConnection ?: return
        pendingLearnWord = null
        val out = if (shift != Shift.OFF) ch.uppercaseChar() else ch
        ic.commitText(out.toString(), 1)
        if (shift == Shift.ONE) {
            shift = Shift.OFF
            refreshShiftLabels()
        }
        updateSuggestions()
    }

    /** Space and sentence punctuation: the moment a finished word gets learned. */
    private fun commitSeparator(sep: String) {
        val ic = currentInputConnection ?: return
        learnCurrentWord()
        ic.commitText(sep, 1)
        maybeAutoShift()
        updateSuggestions()
    }

    private fun tapSpace() {
        val ic = currentInputConnection ?: return
        val now = System.currentTimeMillis()
        val before = ic.getTextBeforeCursor(2, 0)?.toString()
        if (before != null && before.length == 2 && before[1] == ' ' &&
            before[0].isLetterOrDigit() && now - lastSpaceMs < 400
        ) {
            // Double-tap space -> ". " like every keyboard he has ever used.
            ic.deleteSurroundingText(1, 0)
            ic.commitText(". ", 1)
            pendingLearnWord = null
        } else {
            learnCurrentWord()
            ic.commitText(" ", 1)
        }
        lastSpaceMs = now
        maybeAutoShift()
        updateSuggestions()
    }

    private fun tapEnter() {
        val ic = currentInputConnection ?: return
        learnCurrentWord()
        pendingLearnWord = null
        val info = currentInputEditorInfo
        val action = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val noEnterAction = (info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
        if (!noEnterAction && (action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_SEARCH ||
                action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_DONE ||
                action == EditorInfo.IME_ACTION_NEXT)
        ) {
            ic.performEditorAction(action)
        } else {
            ic.commitText("\n", 1)
        }
        updateSuggestions()
    }

    private fun doBackspace() {
        val ic = currentInputConnection ?: return
        ic.deleteSurroundingText(1, 0)
        // If he immediately deletes a word he just finished, all the way, un-learn it:
        // he didn't keep it, so it shouldn't come back as a suggestion.
        val pending = pendingLearnWord
        if (pending != null) {
            pendingBackspaces++
            if (pendingBackspaces >= pending.length + 1) {
                learned.unlearn(pending)
                pendingLearnWord = null
                pendingBackspaces = 0
            }
        }
        updateSuggestions()
    }

    private fun tapShift() {
        val now = System.currentTimeMillis()
        shift = when (shift) {
            Shift.OFF -> Shift.ONE
            Shift.ONE -> if (now - lastShiftTapMs < 300) Shift.LOCK else Shift.OFF
            Shift.LOCK -> Shift.OFF
        }
        lastShiftTapMs = now
        refreshShiftLabels()
        updateSuggestions()
    }

    private fun refreshShiftLabels() {
        val upper = shift != Shift.OFF
        for (b in letterButtons) {
            val ch = b.tag as? Char ?: continue
            b.text = (if (upper) ch.uppercaseChar() else ch).toString()
        }
        shiftButton?.text = if (shift == Shift.LOCK) "⇪" else "⇧"
        shiftButton?.setTextColor(if (shift == Shift.OFF) colText else colAccent)
    }

    private fun maybeAutoShift() {
        if (shift != Shift.OFF) return
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(8, 0)?.toString() ?: ""
        val t = before.trimEnd()
        if (t.isEmpty() || t.last() == '.' || t.last() == '!' || t.last() == '?') {
            shift = Shift.ONE
            refreshShiftLabels()
        }
    }

    private fun insertKaomoji(face: String) {
        val ic = currentInputConnection ?: return
        pendingLearnWord = null
        ic.commitText(face, 1)
        kaomojiRecents.add(face)
        refreshRecentsRow()
        updateSuggestions()
    }

    // ---------- words & suggestions ----------

    private fun currentWord(): String {
        val ic = currentInputConnection ?: return ""
        val before = ic.getTextBeforeCursor(64, 0)?.toString() ?: return ""
        var i = before.length
        while (i > 0 && (before[i - 1].isLetter() || before[i - 1] == '\'')) i--
        return before.substring(i)
    }

    private fun learnCurrentWord() {
        if (noLearn) return
        val w = currentWord()
        if (w.length >= 2 && w.any { it.isLetter() }) {
            val key = w.lowercase()
            learned.learn(key)
            pendingLearnWord = key
            pendingBackspaces = 0
        }
    }

    private fun tapSuggestion(word: String) {
        val ic = currentInputConnection ?: return
        val w = currentWord()
        if (w.isNotEmpty()) ic.deleteSurroundingText(w.length, 0)
        ic.commitText(word, 1)
        pendingLearnWord = null
        updateSuggestions()
    }

    private fun updateSuggestions() {
        if (suggestionButtons.isEmpty()) return
        if (noLearn) {
            for (b in suggestionButtons) {
                b.text = ""
                b.isEnabled = false
            }
            return
        }
        val word = currentWord()
        val suggestions: List<String> = if (word.isEmpty()) {
            learned.top(3)
        } else {
            val prefix = word.lowercase()
            val mine = learned.matches(prefix, 3)
            val rest = builtIn.completions(prefix, 3 - mine.size, (mine + word.lowercase()).toSet())
            val combined = (mine + rest).take(3)
            if (word[0].isUpperCase()) {
                combined.map { it.replaceFirstChar { c -> c.uppercase() } }
            } else {
                combined
            }
        }
        for (i in suggestionButtons.indices) {
            val b = suggestionButtons[i]
            val s = suggestions.getOrNull(i) ?: ""
            b.text = s
            b.isEnabled = s.isNotEmpty()
        }
    }
}
