package ca.luxsoftware.luxkeyboard

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.StateSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * LuxKeyboard: big comfy keys, Mal's colours, and a dictionary that learns
 * HIS words. Suggestions are offered, never forced. 100% offline.
 *
 * v1.1 feel pass: keys commit on finger-DOWN (v1.0 waited for finger-up via
 * click listeners), suggestions read a local mirror of the current word
 * instead of an IPC round-trip per keystroke, suggestion refreshes are
 * debounced, and prefs are cached instead of re-read per tap.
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

    private enum class Page { LETTERS, SYMBOLS, KAOMOJI, CLIPBOARD }
    private enum class Shift { OFF, ONE, LOCK }

    private data class KeyTag(val main: Char, val hint: Char?)

    private lateinit var builtIn: BuiltInDictionary
    private lateinit var learned: LearnedWords
    private lateinit var kaomojiRecents: KaomojiRecents
    private lateinit var clipStore: ClipboardStore
    private var clipboardManager: ClipboardManager? = null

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

    // Cached prefs (refreshed when the keyboard opens — never read per tap).
    private var prefHaptics = true
    private var prefSound = false

    // Background photo state.
    private var bgActive = false
    private var bgBitmap: Bitmap? = null
    private var builtBgMtime = Long.MIN_VALUE

    private var lastSpaceMs = 0L
    private var lastShiftTapMs = 0L
    private var pendingLearnWord: String? = null
    private var pendingBackspaces = 0

    // Local mirror of the text we have committed. Suggestions read THIS —
    // no getTextBeforeCursor IPC on the per-keystroke path. It self-heals at
    // every word boundary; learning still reads the real text (once per word).
    private val mirror = StringBuilder()
    private var mirrorKnown = true
    private val tail = StringBuilder()
    private var tailKnown = true

    private val uiHandler = Handler(Looper.getMainLooper())
    private var deleteRepeater: Runnable? = null
    private var pendingSuggest: Runnable? = null

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        captureClip()
    }

    companion object {
        // Gboard-style long-press hints. Letters: the directive set, with the
        // two gaps filled from Gboard's own layout (F %, G &, H -, J +).
        private val LETTER_HINTS: Map<Char, Char> = mapOf(
            'a' to '@', 's' to '#', 'd' to '$', 'f' to '%', 'g' to '&',
            'h' to '-', 'j' to '+', 'k' to '(', 'l' to ')',
            'z' to '*', 'x' to '"', 'c' to '\'', 'v' to ':', 'b' to ';',
            'n' to '!', 'm' to '?'
        )
        // Symbols printed over the number row, 1..0 in order.
        private const val NUMBER_HINTS = "%\\|=[]<>{}"
    }

    // ---------- lifecycle ----------

    override fun onCreate() {
        super.onCreate()
        builtIn = BuiltInDictionary(this)
        builtIn.loadAsync()
        learned = LearnedWords(this)
        kaomojiRecents = KaomojiRecents(this)
        clipStore = ClipboardStore(this)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        try {
            clipboardManager?.addPrimaryClipChangedListener(clipListener)
        } catch (e: Exception) {
            // Clipboard history is a bonus; never let it break the keyboard.
        }
        refreshPrefs()
    }

    override fun onDestroy() {
        try {
            clipboardManager?.removePrimaryClipChangedListener(clipListener)
        } catch (e: Exception) {
        }
        super.onDestroy()
    }

    private fun refreshPrefs() {
        prefHaptics = Prefs.haptics(this)
        prefSound = Prefs.sound(this)
    }

    override fun onCreateInputView(): View {
        builtKeySize = Prefs.keySize(this)
        val view = buildKeyboard()
        root = view
        return view
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        refreshPrefs()
        // Rebuild if the key-size setting or the background photo changed
        // while we were away.
        val bgMtime = KeyboardBg.file(this).let { if (it.exists()) it.lastModified() else Long.MIN_VALUE }
        if (Prefs.keySize(this) != builtKeySize || bgMtime != builtBgMtime) {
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
        resetTextTracking()
        showPage(page)
        shift = Shift.OFF
        maybeAutoShift()
        refreshShiftLabels()
        applySuggestions()
    }

    override fun onFinishInput() {
        super.onFinishInput()
        learnCurrentWord()
        stopDeleteRepeat()
        pendingSuggest?.let { uiHandler.removeCallbacks(it) }
        pendingSuggest = null
    }

    // ---------- text tracking (local mirror, no IPC) ----------

    private fun resetTextTracking() {
        mirror.setLength(0)
        mirrorKnown = true
        tail.setLength(0)
        tailKnown = true
        pendingLearnWord = null
        pendingBackspaces = 0
    }

    private fun mirrorAppend(c: Char) {
        if (!mirrorKnown) {
            mirror.setLength(0)
            mirrorKnown = true
        }
        mirror.append(c)
    }

    private fun mirrorClear() {
        mirror.setLength(0)
        mirrorKnown = true
    }

    private fun mirrorDropLast() {
        if (mirrorKnown && mirror.isNotEmpty()) {
            mirror.deleteCharAt(mirror.length - 1)
        } else {
            mirrorKnown = false
        }
    }

    private fun tailAppend(s: String) {
        if (!tailKnown) {
            tail.setLength(0)
            tailKnown = true
        }
        tail.append(s)
        if (tail.length > 16) tail.delete(0, tail.length - 16)
    }

    private fun tailDropLast() {
        if (tailKnown && tail.isNotEmpty()) {
            tail.deleteCharAt(tail.length - 1)
        } else {
            tailKnown = false
        }
    }

    private fun tailDrop(n: Int) {
        if (!tailKnown) return
        val drop = minOf(n, tail.length)
        tail.delete(tail.length - drop, tail.length)
        if (drop < n) tailKnown = false
    }

    // ---------- view building ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun keyHeightDp(): Int = if (builtKeySize == 1) 64 else 54

    private fun keyColor(special: Boolean): Int {
        val base = if (special) colKeySpecial else colKey
        return if (bgActive) Color.argb(165, Color.red(base), Color.green(base), Color.blue(base)) else base
    }

    private fun pressedColor(): Int =
        if (bgActive) Color.argb(215, 179, 18, 46) else colKeyPressed

    private fun keyBackground(normal: Int): StateListDrawable {
        val pressed = GradientDrawable().apply {
            setColor(pressedColor())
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

    /** Main label with a small Gboard-style hint printed under it. */
    private fun hintLabel(main: String, hint: Char?): CharSequence {
        if (hint == null) return main
        val sb = SpannableStringBuilder(main)
        sb.append('\n')
        val start = sb.length
        sb.append(hint.toString())
        sb.setSpan(RelativeSizeSpan(0.52f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(ForegroundColorSpan(colDim), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    private fun baseButton(
        label: CharSequence,
        weight: Float,
        special: Boolean = false,
        textSizeSp: Float = 20f,
        heightDp: Int = keyHeightDp()
    ): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.textSize = textSizeSp
        b.setTextColor(colText)
        b.setPadding(0, 0, 0, 0)
        b.minWidth = 0
        b.minHeight = 0
        b.minimumWidth = 0
        b.minimumHeight = 0
        b.isFocusable = false
        b.isFocusableInTouchMode = false
        b.stateListAnimator = null
        if (bgActive) b.setShadowLayer(dp(2).toFloat(), 0f, 0f, Color.BLACK)
        b.background = keyBackground(keyColor(special))
        val lp = LinearLayout.LayoutParams(0, dp(heightDp), weight)
        lp.setMargins(dp(3), dp(4), dp(3), dp(4))
        b.layoutParams = lp
        return b
    }

    /**
     * A typing key: commits on finger-DOWN (not up), feedback instantly, and
     * an optional long-press action that fires while the finger is still
     * down (used for the printed hint symbols).
     */
    private fun makeKey(
        label: CharSequence,
        weight: Float,
        special: Boolean = false,
        textSizeSp: Float = 20f,
        heightDp: Int = keyHeightDp(),
        onDown: () -> Unit,
        onLongPress: (() -> Unit)? = null
    ): Button {
        val b = baseButton(label, weight, special, textSizeSp, heightDp)
        var longFired = false
        var pendingLong: Runnable? = null
        b.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    longFired = false
                    feedback(v)
                    if (onLongPress != null) {
                        val r = Runnable {
                            longFired = true
                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            onLongPress()
                        }
                        pendingLong = r
                        uiHandler.postDelayed(r, 320)
                    }
                    onDown()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    pendingLong?.let { uiHandler.removeCallbacks(it) }
                    pendingLong = null
                    v.isPressed = false
                    true
                }
                else -> false
            }
        }
        return b
    }

    private fun makeDeleteKey(weight: Float): Button {
        val b = baseButton("⌫", weight, special = true)
        b.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    feedback(v)
                    doBackspace()
                    val r = object : Runnable {
                        override fun run() {
                            doBackspace()
                            uiHandler.postDelayed(this, 50)
                        }
                    }
                    deleteRepeater = r
                    uiHandler.postDelayed(r, 400)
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
        deleteRepeater?.let { uiHandler.removeCallbacks(it) }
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

    private fun loadBackground() {
        val f = KeyboardBg.file(this)
        if (!f.exists()) {
            bgBitmap = null
            bgActive = false
            builtBgMtime = Long.MIN_VALUE
            return
        }
        builtBgMtime = f.lastModified()
        if (bgBitmap == null) {
            bgBitmap = try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                BitmapFactory.decodeFile(f.absolutePath, opts)
            } catch (e: Exception) {
                null
            }
        }
        bgActive = bgBitmap != null
    }

    private fun buildKeyboard(): LinearLayout {
        letterButtons = mutableListOf()
        loadBackground()
        val board = LinearLayout(this)
        board.orientation = LinearLayout.VERTICAL
        val bmp = bgBitmap
        if (bgActive && bmp != null) {
            board.background = BitmapDrawable(resources, bmp)
        } else {
            board.setBackgroundColor(colBoard)
        }
        board.setPadding(dp(4), dp(6), dp(4), dp(8))

        // Toolbar row (Gboard-style, working functions only): clipboard,
        // kaomoji, voice input, hide keyboard, settings.
        val toolbar = LinearLayout(this)
        toolbar.orientation = LinearLayout.HORIZONTAL
        toolbar.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
        )
        if (bgActive) toolbar.setBackgroundColor(Color.argb(130, 13, 5, 24))
        toolbar.addView(makeKey("📋", 1f, special = true, textSizeSp = 17f, heightDp = 36, onDown = { showPage(Page.CLIPBOARD) }))
        toolbar.addView(makeKey("(ᵔᴥᵔ)", 1f, special = true, textSizeSp = 14f, heightDp = 36, onDown = { showPage(Page.KAOMOJI) }))
        toolbar.addView(makeKey("🎤", 1f, special = true, textSizeSp = 17f, heightDp = 36, onDown = { tapVoice() }))
        toolbar.addView(makeKey("⌄", 1f, special = true, textSizeSp = 18f, heightDp = 36, onDown = { requestHideSelf(0) }))
        toolbar.addView(makeKey("⚙", 1f, special = true, textSizeSp = 17f, heightDp = 36, onDown = { openSettings() }))
        board.addView(toolbar)

        // Suggestion strip: his learned words first, then built-in completions.
        val strip = LinearLayout(this)
        strip.orientation = LinearLayout.HORIZONTAL
        strip.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
        )
        if (bgActive) strip.setBackgroundColor(Color.argb(130, 13, 5, 24))
        val sBtns = ArrayList<Button>()
        for (i in 0 until 3) {
            val b = Button(this)
            b.isAllCaps = false
            b.textSize = 17f
            b.setTextColor(colDim)
            b.background = null
            b.minWidth = 0
            b.minHeight = 0
            b.minimumWidth = 0
            b.minimumHeight = 0
            b.stateListAnimator = null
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
            Page.CLIPBOARD -> buildClipboardPage(container)
        }
        refreshShiftLabels()
        applySuggestions()
    }

    private fun letterKey(ch: Char): Button {
        val hint = LETTER_HINTS[ch]
        val b = makeKey(
            hintLabel(ch.toString(), hint), 1f,
            onDown = { commitLetter(ch) },
            onLongPress = if (hint != null) {
                { replaceLastWith(hint.toString()) }
            } else null
        )
        b.tag = KeyTag(ch, hint)
        letterButtons.add(b)
        return b
    }

    private fun numberRow(): LinearLayout {
        val keys = ArrayList<View>()
        val digits = "1234567890"
        for (i in digits.indices) {
            val d = digits[i]
            val hint = NUMBER_HINTS[i]
            keys.add(
                makeKey(
                    hintLabel(d.toString(), hint), 1f,
                    textSizeSp = 17f, heightDp = 48,
                    onDown = { commitRaw(d.toString()) },
                    onLongPress = { replaceLastWith(hint.toString()) }
                )
            )
        }
        return rowOf(*keys.toTypedArray())
    }

    private fun buildLettersPage(container: LinearLayout) {
        container.addView(numberRow())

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

        val shiftB = makeKey("⇧", 1.5f, special = true, onDown = { tapShift() })
        shiftButton = shiftB
        val row3 = ArrayList<View>()
        row3.add(shiftB)
        for (ch in "zxcvbnm") row3.add(letterKey(ch))
        row3.add(makeDeleteKey(1.5f))
        container.addView(rowOf(*row3.toTypedArray()))

        container.addView(
            rowOf(
                makeKey("?123", 1.4f, special = true, textSizeSp = 16f, onDown = { showPage(Page.SYMBOLS) }),
                makeKey("(ᵔᴥᵔ)", 1.2f, special = true, textSizeSp = 15f, onDown = { showPage(Page.KAOMOJI) }),
                makeKey(",", 0.8f, onDown = { commitSeparator(",") }),
                makeKey("L U X", 3.6f, special = true, textSizeSp = 14f, onDown = { tapSpace() }),
                makeKey(".", 0.8f, onDown = { commitSeparator(".") }),
                makeKey("⏎", 1.4f, special = true, onDown = { tapEnter() })
            )
        )
    }

    private fun buildSymbolsPage(container: LinearLayout) {
        val digits = "1234567890".map { ch ->
            makeKey(ch.toString(), 1f, onDown = { commitRaw(ch.toString()) })
        }.toTypedArray()
        container.addView(rowOf(*digits))

        val symRow2 = "@#\$%&*+-()".map { ch ->
            makeKey(ch.toString(), 1f, onDown = { commitRaw(ch.toString()) })
        }.toTypedArray()
        container.addView(rowOf(*symRow2))

        val row3 = ArrayList<View>()
        for (ch in listOf('!', '"', '\'', ':', ';', '/', '?')) {
            row3.add(makeKey(ch.toString(), 1f, onDown = { commitRaw(ch.toString()) }))
        }
        row3.add(makeDeleteKey(1.5f))
        container.addView(rowOf(*row3.toTypedArray()))

        container.addView(
            rowOf(
                makeKey("ABC", 1.4f, special = true, textSizeSp = 16f, onDown = { showPage(Page.LETTERS) }),
                makeKey("(ᵔᴥᵔ)", 1.2f, special = true, textSizeSp = 15f, onDown = { showPage(Page.KAOMOJI) }),
                makeKey(",", 0.8f, onDown = { commitRaw(",") }),
                makeKey("L U X", 3.6f, special = true, textSizeSp = 14f, onDown = { tapSpace() }),
                makeKey(".", 0.8f, onDown = { commitRaw(".") }),
                makeKey("⏎", 1.4f, special = true, onDown = { tapEnter() })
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
                    rowFaces.add(makeKey(face, 1f, textSizeSp = 17f, onDown = { insertKaomoji(face) }))
                }
            }
            grid.addView(rowOf(*rowFaces.toTypedArray()))
            i += 2
        }
        scroll.addView(grid)
        container.addView(scroll)

        container.addView(
            rowOf(
                makeKey("ABC", 1.4f, special = true, textSizeSp = 16f, onDown = { showPage(Page.LETTERS) }),
                makeKey("L U X", 3.6f, special = true, textSizeSp = 14f, onDown = { tapSpace() }),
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
            val b = makeKey(face, 0f, textSizeSp = 16f, onDown = { insertKaomoji(face) })
            val lp = b.layoutParams as LinearLayout.LayoutParams
            lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
            b.minWidth = dp(64)
            b.setPadding(dp(10), 0, dp(10), 0)
            recents.addView(b)
        }
    }

    // ---------- clipboard ----------

    private fun captureClip() {
        try {
            val cm = clipboardManager ?: return
            val clip = cm.primaryClip ?: return
            if (clip.itemCount == 0) return
            val text = clip.getItemAt(0).coerceToText(this)?.toString() ?: return
            if (text.isNotBlank()) clipStore.add(text)
        } catch (e: Exception) {
            // Android may withhold the clip; the page re-reads on open anyway.
        }
    }

    private fun buildClipboardPage(container: LinearLayout) {
        captureClip()
        val label = TextView(this)
        label.text = "CLIPBOARD — tap a clip to paste it"
        label.setTextColor(colDim)
        label.textSize = 12f
        label.setPadding(dp(6), dp(4), 0, dp(2))
        container.addView(label)

        val clips = clipStore.get()
        if (clips.isEmpty()) {
            val t = TextView(this)
            t.text = "  nothing copied yet — copy something and it will show up here"
            t.setTextColor(colDim)
            t.textSize = 14f
            t.setPadding(dp(6), dp(10), dp(6), dp(10))
            container.addView(t)
        } else {
            val scroll = ScrollView(this)
            scroll.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(keyHeightDp() * 3 + 24)
            )
            val listCol = LinearLayout(this)
            listCol.orientation = LinearLayout.VERTICAL
            for (clip in clips) {
                val b = baseButton(
                    clip.replace('\n', ' ').take(80), 1f,
                    textSizeSp = 15f, heightDp = 50
                )
                b.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                b.setPadding(dp(12), 0, dp(12), 0)
                b.setOnClickListener { v ->
                    feedback(v)
                    insertClip(clip)
                }
                listCol.addView(b)
            }
            scroll.addView(listCol)
            container.addView(scroll)
        }

        container.addView(
            rowOf(
                makeKey("ABC", 1.4f, special = true, textSizeSp = 16f, onDown = { showPage(Page.LETTERS) }),
                makeKey("L U X", 3.6f, special = true, textSizeSp = 14f, onDown = { tapSpace() }),
                makeDeleteKey(1.5f)
            )
        )
    }

    private fun insertClip(text: String) {
        val ic = currentInputConnection ?: return
        pendingLearnWord = null
        ic.commitText(text, 1)
        tailAppend(text)
        mirrorClear()
        scheduleSuggestions()
    }

    // ---------- toolbar actions ----------

    private fun tapVoice() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
            val voice = imm.enabledInputMethodList.firstOrNull {
                it.id.lowercase().contains("voice") ||
                    it.packageName.lowercase().contains("voicesearch")
            }
            if (voice != null) {
                @Suppress("DEPRECATION")
                switchInputMethod(voice.id)
            } else {
                imm.showInputMethodPicker()
            }
        } catch (e: Exception) {
            // Voice is a hop to the system voice keyboard; never crash over it.
        }
    }

    private fun openSettings() {
        try {
            val intent = Intent(this, SettingsActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
        }
    }

    // ---------- typing ----------

    private fun feedback(v: View) {
        if (prefHaptics) {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        if (prefSound) {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.playSoundEffect(AudioManager.FX_KEY_CLICK)
        }
    }

    private fun commitRaw(s: String) {
        val ic = currentInputConnection ?: return
        pendingLearnWord = null
        ic.commitText(s, 1)
        tailAppend(s)
        if (s.length == 1 && (s[0].isLetter() || s[0] == '\'')) {
            mirrorAppend(s[0])
        } else {
            mirrorClear()
        }
        scheduleSuggestions()
    }

    private fun commitLetter(ch: Char) {
        val ic = currentInputConnection ?: return
        pendingLearnWord = null
        val out = if (shift != Shift.OFF) ch.uppercaseChar() else ch
        ic.commitText(out.toString(), 1)
        mirrorAppend(out)
        tailAppend(out.toString())
        if (shift == Shift.ONE) {
            shift = Shift.OFF
            refreshShiftLabels()
        }
        scheduleSuggestions()
    }

    /** Long-press on a hinted key: swap the just-typed character for the hint symbol. */
    private fun replaceLastWith(s: String) {
        val ic = currentInputConnection ?: return
        pendingLearnWord = null
        ic.deleteSurroundingText(1, 0)
        mirrorDropLast()
        tailDropLast()
        ic.commitText(s, 1)
        tailAppend(s)
        if (s.length == 1 && (s[0].isLetter() || s[0] == '\'')) {
            mirrorAppend(s[0])
        } else {
            mirrorClear()
        }
        scheduleSuggestions()
    }

    /** Space and sentence punctuation: the moment a finished word gets learned. */
    private fun commitSeparator(sep: String) {
        val ic = currentInputConnection ?: return
        learnCurrentWord()
        ic.commitText(sep, 1)
        tailAppend(sep)
        mirrorClear()
        maybeAutoShift()
        scheduleSuggestions()
    }

    private fun tapSpace() {
        val ic = currentInputConnection ?: return
        val now = System.currentTimeMillis()
        val tailStr = if (tailKnown) tail.toString() else ""
        if (tailStr.length >= 2 && tailStr[tailStr.length - 1] == ' ' &&
            tailStr[tailStr.length - 2].isLetterOrDigit() && now - lastSpaceMs < 400
        ) {
            // Double-tap space -> ". " like every keyboard he has ever used.
            ic.deleteSurroundingText(1, 0)
            tailDropLast()
            ic.commitText(". ", 1)
            tailAppend(". ")
            mirrorClear()
            pendingLearnWord = null
        } else {
            learnCurrentWord()
            ic.commitText(" ", 1)
            tailAppend(" ")
            mirrorClear()
        }
        lastSpaceMs = now
        maybeAutoShift()
        scheduleSuggestions()
    }

    private fun tapEnter() {
        val ic = currentInputConnection ?: return
        learnCurrentWord()
        pendingLearnWord = null
        mirrorClear()
        val info = currentInputEditorInfo
        val action = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val noEnterAction = (info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
        if (!noEnterAction && (action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_SEARCH ||
                action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_DONE ||
                action == EditorInfo.IME_ACTION_NEXT)
        ) {
            ic.performEditorAction(action)
            tailAppend("\n")
        } else {
            ic.commitText("\n", 1)
            tailAppend("\n")
        }
        scheduleSuggestions()
    }

    private fun doBackspace() {
        val ic = currentInputConnection ?: return
        ic.deleteSurroundingText(1, 0)
        mirrorDropLast()
        tailDropLast()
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
        scheduleSuggestions()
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
        scheduleSuggestions()
    }

    private fun refreshShiftLabels() {
        val upper = shift != Shift.OFF
        for (b in letterButtons) {
            val tag = b.tag as? KeyTag ?: continue
            val shown = if (upper) tag.main.uppercaseChar() else tag.main
            b.text = hintLabel(shown.toString(), tag.hint)
        }
        shiftButton?.text = if (shift == Shift.LOCK) "⇪" else "⇧"
        shiftButton?.setTextColor(if (shift == Shift.OFF) colText else colAccent)
    }

    private fun maybeAutoShift() {
        if (shift != Shift.OFF) return
        if (!tailKnown) return
        val t = tail.toString().trimEnd()
        if (t.isEmpty() || t.last() == '.' || t.last() == '!' || t.last() == '?') {
            shift = Shift.ONE
            refreshShiftLabels()
        }
    }

    private fun insertKaomoji(face: String) {
        val ic = currentInputConnection ?: return
        pendingLearnWord = null
        ic.commitText(face, 1)
        tailAppend(face)
        mirrorClear()
        kaomojiRecents.add(face)
        refreshRecentsRow()
        scheduleSuggestions()
    }

    // ---------- words & suggestions ----------

    /** Real text read (IPC) — used ONLY at word boundaries for learning, never per keystroke. */
    private fun currentWordFromEditor(): String {
        val ic = currentInputConnection ?: return ""
        val before = ic.getTextBeforeCursor(64, 0)?.toString() ?: return ""
        var i = before.length
        while (i > 0 && (before[i - 1].isLetter() || before[i - 1] == '\'')) i--
        return before.substring(i)
    }

    private fun learnCurrentWord() {
        if (noLearn) return
        val w = currentWordFromEditor()
        if (w.length >= 2 && w.any { it.isLetter() }) {
            val key = w.lowercase()
            learned.learn(key)
            pendingLearnWord = key
            pendingBackspaces = 0
        }
    }

    private fun tapSuggestion(word: String) {
        val ic = currentInputConnection ?: return
        val w = if (mirrorKnown) mirror.toString() else currentWordFromEditor()
        if (w.isNotEmpty()) {
            ic.deleteSurroundingText(w.length, 0)
            tailDrop(w.length)
        }
        ic.commitText(word, 1)
        tailAppend(word)
        mirror.setLength(0)
        mirror.append(word)
        mirrorKnown = true
        pendingLearnWord = null
        scheduleSuggestions()
    }

    /** Debounced: a burst of fast typing coalesces into one strip update. */
    private fun scheduleSuggestions() {
        pendingSuggest?.let { uiHandler.removeCallbacks(it) }
        val r = Runnable { applySuggestions() }
        pendingSuggest = r
        uiHandler.postDelayed(r, 30)
    }

    private fun applySuggestions() {
        if (suggestionButtons.isEmpty()) return
        if (noLearn) {
            for (b in suggestionButtons) setSuggestion(b, "", false)
            return
        }
        val word = if (mirrorKnown) mirror.toString() else ""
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
            val s = suggestions.getOrNull(i) ?: ""
            setSuggestion(suggestionButtons[i], s, s.isNotEmpty())
        }
    }

    private fun setSuggestion(b: Button, text: String, enabled: Boolean) {
        // Only touch the view when something actually changed — setting text
        // on every keystroke was a layout pass per tap in v1.0.
        if (b.text.toString() != text) b.text = text
        if (b.isEnabled != enabled) b.isEnabled = enabled
    }
}
