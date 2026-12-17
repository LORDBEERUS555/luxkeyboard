package ca.luxsoftware.luxkeyboard

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.util.StateSet
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * LuxKeyboard: big comfy keys, Mal's colours, and a dictionary that learns
 * HIS words. Suggestions are offered, never forced. 100% offline.
 *
 * v1.1 feel pass: keys commit on finger-DOWN (v1.0 waited for finger-up via
 * click listeners), suggestions read a local mirror of the current word
 * instead of an IPC round-trip per keystroke, suggestion refreshes are
 * debounced, and prefs are cached instead of re-read per tap.
 *
 * v1.2 reachability pass: the board now pads itself by the navigation-bar
 * inset and grows a "space strip" under the bottom row, so the spacebar
 * sits fully above the system gesture strip with an extended hit area
 * (down into the strip, sideways into the inner edges of , and .). Touch
 * handling tracks each stroke: a stroke that turns into an upward swipe
 * undoes the character its first tap committed, and kaomoji faces insert
 * only on a clean tap (down + up, minimal travel) so scrolling the panel
 * never inserts anything.
 *
 * v1.3 feel pass (Mal: normal keys still felt delayed): the touch->commit
 * path was re-traced end to end. Feedback (haptics/sound — both service
 * IPC) no longer runs BEFORE the commit; the letter commits first, then
 * the key-preview popup, then the buzz. Shift relabels reuse cached
 * label objects instead of rebuilding 26 spanned labels per case flip.
 * Learning reads the local mirror instead of an editor round-trip before
 * every boundary key. Learned-word matching scans one first-letter
 * bucket instead of the whole dictionary. And the missing piece of the
 * feel itself: Gboard-style key-preview popups — the letter balloons
 * above the key the instant it is touched.
 *
 * v1.3 also adds: an Undo key in the toolbar (restores the last deleted
 * chunk; the delete buffer is memory-only, capped, cleared on every new
 * input session, and never captures password fields) and a spacebar
 * trackpad (hold the spacebar, slide to walk the cursor; the space the
 * hold started with is taken back, and releasing ends the mode).
 *
 * v1.4 gap pass (Mal, on v1.3: "I keep missing some of the letters
 * because there's gaps"): the keys are DRAWN as separate rounded tiles
 * with dark gaps between them, and a button's touch area used to be
 * exactly its drawn tile — a thumb landing in a gap, or in the dead
 * corners beside the indented A-row, typed nothing. The letters and
 * symbols pages now live in a TiledKeyContainer whose TOUCH areas tile
 * the whole board seamlessly (each key's hit rect grows to the midpoint
 * of the gap on every side; edge keys grow to the board's edges) while
 * the drawn tiles keep their gaps and rounded corners. The container
 * forwards each pointer its own event stream, translated into the hit
 * key's local coordinates, so the stroke tracking, popups, long-press
 * hints, space annex and trackpad all behave exactly as before — a gap
 * tap simply IS a tap on the nearest key.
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

    /**
     * Per-letter-key data. Both case labels are built ONCE (v1.3):
     * refreshShiftLabels used to rebuild 26 spanned labels on every case
     * flip — after the first letter of every sentence, among others.
     */
    private data class KeyTag(
        val main: Char,
        val hint: Char?,
        val lowerLabel: CharSequence,
        val upperLabel: CharSequence
    )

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

    // Navigation-bar inset (px), learned from the window insets the system
    // dispatches to the board. Zero until the first dispatch — and zero is
    // also correct when the IME window already sits above the nav bar.
    // The bottom "space strip" row lives in the inset zone under the keys.
    private var navInsetPx = 0
    private var stripRow: LinearLayout? = null
    private var stripLeft: View? = null
    private var stripRight: View? = null

    private var lastSpaceMs = 0L
    private var spaceTapConverted = false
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

    // Key-preview popup (v1.3): one shared popup, re-anchored per key.
    // previewOwner is the key the popup currently belongs to, so a second
    // finger's key can steal it and the first key's UP won't kill it.
    private var previewPopup: PopupWindow? = null
    private var previewTextView: TextView? = null
    private var previewOwner: View? = null

    // The case (upper/lower) last applied to the letter labels, so
    // refreshShiftLabels can skip 26 setText calls when nothing flipped.
    private var labelsUpperApplied: Boolean? = null

    // Undo (v1.3): a memory-only stack of recently deleted chunks.
    // A "run" is a burst of backspaces; the chunk is accumulated from a
    // snapshot of the text before the cursor (one editor read per run,
    // plus one per 64 chars on long holds) instead of a read per tap.
    // Never written to disk, cleared on every new input session, and
    // never captured in password/PIN fields (noLearn).
    private val undoStack = ArrayDeque<String>()
    private var delRunText = StringBuilder()
    private var delRunSnapshot = ""
    private var delRunActive = false
    private var lastDeleteMs = 0L

    // Spacebar trackpad (v1.3): hold the spacebar and slide to move the
    // cursor. trackpadBaseCursor < 0 means extracted text was unavailable
    // and cursor moves fall back to DPAD key events.
    private var spaceButton: Button? = null
    private var trackpadActive = false
    private var trackpadBaseCursor = -1
    private var trackpadTextLen = 0
    private var trackpadApplied = 0
    private var trackpadFrac = 0f
    private var trackpadAnchorX = 0f
    private var trackpadLastX = 0f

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

    /**
     * Touch->commit timing instrumentation (v1.3). Ships OFF: with
     * [ENABLED] false every hook is a single boolean check on the hot
     * path. Flip it on in a debug build to log, per keystroke, the time
     * from ACTION_DOWN receipt to commitText returning and to the next
     * drawn frame, plus any feedback()/suggestion pass that takes 2 ms
     * or more. (Timing is measured on-device — a keyboard's feel cannot
     * be benchmarked from CI.)
     */
    private object Perf {
        const val ENABLED = false
        private var downAt = 0L

        fun down() {
            if (!ENABLED) return
            downAt = SystemClock.uptimeMillis()
        }

        fun committed() {
            if (!ENABLED) return
            Log.d("LuxKB-Perf", "down->commit ${SystemClock.uptimeMillis() - downAt} ms")
        }

        fun frame() {
            if (!ENABLED) return
            val t = downAt
            Choreographer.getInstance().postFrameCallback {
                Log.d("LuxKB-Perf", "down->frame ${SystemClock.uptimeMillis() - t} ms")
            }
        }

        fun timed(tag: String, block: () -> Unit) {
            if (!ENABLED) {
                block()
                return
            }
            val t = SystemClock.uptimeMillis()
            block()
            val d = SystemClock.uptimeMillis() - t
            if (d >= 2) Log.d("LuxKB-Perf", "$tag took $d ms")
        }
    }

    // ---------- gapless touch tiling (v1.4) ----------

    /**
     * One key's tiled hit area: [hit] is in TiledKeyContainer coords;
     * [left]/[top] are the key's own top-left in the same coords, used
     * to translate forwarded events into the key's local space.
     */
    private data class KeyTile(val view: View, val hit: RectF, val left: Int, val top: Int)

    /**
     * Root of the letters and symbols pages: a vertical stack of key
     * rows whose TOUCH areas tile the whole board with no gaps, even
     * though the keys are still DRAWN as separate rounded tiles with
     * dark gaps between them. The look stays; the gaps just can't eat
     * taps any more.
     *
     * How: this container never lets its rows see a raw event. It keeps
     * each gesture for itself, works out which key each pointer belongs
     * to from the tiled hit rects (every key's rect grows to the
     * midpoint of the gap on all four sides; edge keys grow to the
     * board's left/right edges, so the dead corners beside the indented
     * A-row and at the Z-row ends belong to A/L and Shift/Delete), and
     * forwards each pointer its own single-pointer event stream —
     * DOWN/MOVE/UP/CANCEL translated into the key's local coordinates —
     * into the key's existing dispatchTouchEvent. Every behaviour built
     * on those listeners rides along untouched: v1.2 stroke tracking +
     * swipe-cancel, v1.3 popups (anchored to the key actually hit, since
     * the key itself is a normally laid-out view), long-press hints, the
     * , / . space annex (its onDownAt gets true key-local x, slightly
     * out of range for gap taps — which is exactly how a gap tap beside
     * the spacebar still reads as "inner edge = space"), and the
     * spacebar trackpad (its anchor/slide coords are key-local and
     * self-consistent within the forwarded stream).
     *
     * The gesture-strip guard the keys apply via rawY is applied here
     * instead, in real screen coords (getLocationOnScreen + local y),
     * because forwarded events are re-based to key-local. The strip row
     * under the board is not in this container and keeps its own
     * unguarded handling, as before.
     *
     * The kaomoji and clipboard pages do NOT come through here: their
     * scroll-safe tap keys and click rows keep the stock dispatch.
     */
    private inner class TiledKeyContainer(context: Context) : LinearLayout(context) {
        private var tiles: List<KeyTile> = emptyList()
        private val owners = HashMap<Int, KeyTile>()
        private var streamOwned = false

        init {
            orientation = VERTICAL
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
            )
        }

        /** (Re)build the tiled hit rects from the laid-out keys. */
        private fun buildTiles() {
            val found = ArrayList<KeyTile>()
            val bands = ArrayList<View>()
            for (i in 0 until childCount) bands.add(getChildAt(i))
            for (bi in bands.indices) {
                val band = bands[bi]
                val tileTop = if (bi == 0) 0f else
                    (bands[bi - 1].bottom + band.top) / 2f
                val tileBottom = if (bi == bands.size - 1) height.toFloat() else
                    (band.bottom + bands[bi + 1].top) / 2f
                val keys = ArrayList<Pair<View, IntArray>>()
                collectKeys(band, keys)
                keys.sortBy { it.second[0] }
                for (ki in keys.indices) {
                    val (view, pos) = keys[ki]
                    val left = pos[0]
                    val top = pos[1]
                    val right = pos[2]
                    val tileLeft = if (ki == 0) 0f else
                        (keys[ki - 1].second[2] + left) / 2f
                    val tileRight = if (ki == keys.size - 1) width.toFloat() else
                        (right + keys[ki + 1].second[0]) / 2f
                    found.add(KeyTile(view, RectF(tileLeft, tileTop, tileRight, tileBottom), left, top))
                }
            }
            tiles = found
        }

        /** All descendant Buttons of [v]; each entry is the button plus
         *  its [left, top, right] in container coordinates. */
        private fun collectKeys(v: View, out: ArrayList<Pair<View, IntArray>>) {
            if (v is Button) {
                var l = 0
                var t = 0
                var cur: View? = v
                while (cur != null && cur !== this) {
                    l += cur.left
                    t += cur.top
                    cur = cur.parent as? View
                }
                out.add(v to intArrayOf(l, t, l + v.width))
                return
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) collectKeys(v.getChildAt(i), out)
            }
        }

        private fun tileAt(x: Float, y: Float): KeyTile? {
            val cx = x.coerceIn(0f, maxOf(0f, width - 1f))
            val cy = y.coerceIn(0f, maxOf(0f, height - 1f))
            return tiles.firstOrNull { it.hit.contains(cx, cy) }
        }

        /**
         * True when the touch begins inside the system gesture strip —
         * the same guard the keys apply via rawY, done here in screen
         * coords because forwarded events are re-based to key-local.
         */
        private fun inGestureStrip(y: Float): Boolean {
            if (navInsetPx <= 0) return false
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            return loc[1] + y >= resources.displayMetrics.heightPixels - navInsetPx
        }

        private fun forward(tile: KeyTile, action: Int, x: Float, y: Float, src: MotionEvent) {
            val e = MotionEvent.obtain(
                src.downTime, src.eventTime, action,
                x - tile.left, y - tile.top, src.metaState
            )
            try {
                tile.view.dispatchTouchEvent(e)
            } catch (ex: Exception) {
                // A key removed mid-gesture (a page switch on another
                // finger's tap) must never take the board down with it.
            } finally {
                e.recycle()
            }
        }

        /**
         * Assign one going-down pointer to its key and forward the DOWN.
         * Returns false only when no tile claims the point (the caller
         * then falls back to stock dispatch); a pointer swallowed by the
         * gesture-strip guard, or dropped because its key is already
         * busy with another finger, still counts as handled.
         */
        private fun assignPointer(ev: MotionEvent, index: Int): Boolean {
            val id = ev.getPointerId(index)
            val x = ev.getX(index)
            val y = ev.getY(index)
            if (inGestureStrip(y)) return true
            val tile = tileAt(x, y) ?: return false
            if (owners.values.any { it.view === tile.view }) return true
            owners[id] = tile
            forward(tile, MotionEvent.ACTION_DOWN, x, y, ev)
            return true
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    owners.clear()
                    streamOwned = false
                    if (width == 0 || height == 0) return super.dispatchTouchEvent(ev)
                    buildTiles()
                    if (tiles.isEmpty()) return super.dispatchTouchEvent(ev)
                    if (!assignPointer(ev, 0)) return super.dispatchTouchEvent(ev)
                    streamOwned = true
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (!streamOwned) return super.dispatchTouchEvent(ev)
                    assignPointer(ev, ev.actionIndex)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!streamOwned) return super.dispatchTouchEvent(ev)
                    // Snapshot: a forwarded MOVE can in principle switch
                    // pages and mutate the map under us.
                    for ((id, tile) in owners.entries.toList()) {
                        val idx = ev.findPointerIndex(id)
                        if (idx >= 0) {
                            forward(tile, MotionEvent.ACTION_MOVE, ev.getX(idx), ev.getY(idx), ev)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (!streamOwned) return super.dispatchTouchEvent(ev)
                    val idx = ev.actionIndex
                    val tile = owners.remove(ev.getPointerId(idx))
                    if (tile != null) {
                        forward(tile, MotionEvent.ACTION_UP, ev.getX(idx), ev.getY(idx), ev)
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!streamOwned) return super.dispatchTouchEvent(ev)
                    val snapshot = owners.entries.toList()
                    owners.clear()
                    streamOwned = false
                    for ((id, tile) in snapshot) {
                        val idx = ev.findPointerIndex(id)
                        if (idx >= 0) {
                            forward(tile, MotionEvent.ACTION_UP, ev.getX(idx), ev.getY(idx), ev)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (!streamOwned) return super.dispatchTouchEvent(ev)
                    val snapshot = owners.values.toList()
                    owners.clear()
                    streamOwned = false
                    for (tile in snapshot) {
                        forward(tile, MotionEvent.ACTION_CANCEL, 0f, 0f, ev)
                    }
                    return true
                }
                else -> return super.dispatchTouchEvent(ev)
            }
        }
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
        // Re-ask for the window insets so the nav-bar padding tracks the
        // current nav setup (gesture vs 3-button can change while we live).
        root?.requestApplyInsets()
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
        endDeleteRun()
        stopDeleteRepeat()
        dismissKeyPreview()
        exitTrackpad()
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
        // The undo buffer never outlives its input session.
        undoStack.clear()
        delRunText = StringBuilder()
        delRunSnapshot = ""
        delRunActive = false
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
     * A typing key: commits on finger-DOWN (not up), and an optional
     * long-press action that fires while the finger is still down (used
     * for the printed hint symbols).
     *
     * v1.3 ordering inside ACTION_DOWN is deliberate: pressed state, then
     * the COMMIT, then the preview popup, then feedback. v1.0–v1.2 ran
     * feedback() first, so every letter waited behind the vibrator/audio
     * service calls before its commitText even started.
     *
     * v1.2 stroke tracking: the listener follows the stroke. If it turns
     * into an upward swipe (travel past the threshold, or a fast upward
     * flick), the commit from the initial tap is undone via [onCancel] and
     * nothing further is committed for that stroke — a home-gesture swipe
     * or a thumb flick no longer "clicks for him". A touch that begins
     * inside the system gesture strip (rawY within the nav inset of the
     * screen bottom) never commits at all, unless [guardStrip] is off
     * (the space strip under the board opts out: it IS the spacebar's
     * downward hit extension, and its own swipe tracking undoes strays).
     * The preview popup follows the same stroke lifecycle: a cancelled
     * stroke takes its popup with it.
     *
     * [onDownAt], when given, replaces [onDown] and receives the touch
     * position inside the key (used by , and . so their inner edge can act
     * as extra spacebar). [preview], when given, is the text ballooned
     * above the key while it is touched; [previewAlt] replaces it when
     * the long-press fires (the hint symbol the letter is becoming).
     */
    private fun makeKey(
        label: CharSequence,
        weight: Float,
        special: Boolean = false,
        textSizeSp: Float = 20f,
        heightDp: Int = keyHeightDp(),
        onDown: (() -> Unit)? = null,
        onDownAt: ((x: Float, width: Float) -> Unit)? = null,
        onLongPress: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null,
        guardStrip: Boolean = true,
        preview: (() -> String)? = null,
        previewAlt: (() -> String)? = null
    ): Button {
        val b = baseButton(label, weight, special, textSizeSp, heightDp)
        val swipeUpPx = dp(26).toFloat()
        val flickUpPx = dp(12).toFloat()
        val slopPx = dp(10).toFloat()
        var longFired = false
        var pendingLong: Runnable? = null
        var pointerId = -1
        var downX = 0f
        var downY = 0f
        var downAtMs = 0L
        var swipeCancelled = false
        fun cancelLong() {
            pendingLong?.let { uiHandler.removeCallbacks(it) }
            pendingLong = null
        }
        b.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // A touch born in the system gesture strip belongs to
                    // the system (home/back gestures), not to a key.
                    if (guardStrip && navInsetPx > 0 &&
                        ev.rawY >= resources.displayMetrics.heightPixels - navInsetPx
                    ) {
                        return@setOnTouchListener true
                    }
                    pointerId = ev.getPointerId(0)
                    downX = ev.x
                    downY = ev.y
                    downAtMs = System.currentTimeMillis()
                    swipeCancelled = false
                    v.isPressed = true
                    longFired = false
                    Perf.down()
                    if (onLongPress != null) {
                        val r = Runnable {
                            longFired = true
                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            onLongPress()
                            if (previewAlt != null) updateKeyPreview(v, previewAlt())
                        }
                        pendingLong = r
                        uiHandler.postDelayed(r, 320)
                    }
                    // Commit FIRST (v1.3): the letter must not queue
                    // behind the popup window or the vibrator service.
                    if (onDownAt != null) {
                        onDownAt(ev.x, v.width.toFloat())
                    } else {
                        onDown?.invoke()
                    }
                    Perf.committed()
                    Perf.frame()
                    if (preview != null) showKeyPreview(v, preview())
                    Perf.timed("feedback") { feedback(v) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pointerId < 0 || swipeCancelled) return@setOnTouchListener true
                    val idx = ev.findPointerIndex(pointerId)
                    if (idx < 0) return@setOnTouchListener true
                    val dx = ev.getX(idx) - downX
                    val dy = ev.getY(idx) - downY
                    val travel = kotlin.math.hypot(dx, dy)
                    if (travel > slopPx) cancelLong()
                    val upTravel = -dy
                    val elapsed = System.currentTimeMillis() - downAtMs
                    val flick = upTravel > flickUpPx && elapsed in 1L..100L &&
                        upTravel / elapsed > 0.30f
                    if (upTravel > swipeUpPx || flick) {
                        swipeCancelled = true
                        cancelLong()
                        v.isPressed = false
                        dismissKeyPreview(v)
                        // Undo the first tap's commit — unless the
                        // long-press already replaced it deliberately.
                        if (!longFired) onCancel?.invoke()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelLong()
                    pointerId = -1
                    v.isPressed = false
                    dismissKeyPreview(v)
                    true
                }
                else -> false
            }
        }
        return b
    }

    // ---------- key preview popups (v1.3) ----------

    /**
     * Balloon [text] above [anchor], Gboard-style: the instant visual
     * answer that makes a keyboard feel snappy. One shared popup, moved
     * and re-labelled per key; a separate window, so it can rise above
     * the top row without being clipped by the board. Never shown for
     * password/PIN fields (noLearn), never touchable, and wrapped so a
     * dying window can never take typing down with it.
     */
    private fun showKeyPreview(anchor: View, text: String) {
        if (noLearn) return
        try {
            var popup = previewPopup
            if (popup == null) {
                val tv = TextView(this)
                tv.setTextColor(colText)
                tv.textSize = 28f
                tv.typeface = Typeface.DEFAULT_BOLD
                tv.gravity = Gravity.CENTER
                tv.background = GradientDrawable().apply {
                    setColor(Color.rgb(74, 36, 128))
                    setStroke(dp(1), colAccent)
                    cornerRadius = dp(10).toFloat()
                }
                tv.setPadding(dp(6), 0, dp(6), dp(2))
                popup = PopupWindow(tv)
                popup.isTouchable = false
                popup.isFocusable = false
                popup.isOutsideTouchable = false
                popup.isClippingEnabled = false
                popup.elevation = dp(6).toFloat()
                previewPopup = popup
                previewTextView = tv
            }
            previewTextView?.text = text
            val w = maxOf(anchor.width + dp(10), dp(48))
            val h = dp(58)
            val loc = IntArray(2)
            anchor.getLocationInWindow(loc)
            val x = loc[0] + anchor.width / 2 - w / 2
            val y = loc[1] - h - dp(6)
            previewOwner = anchor
            if (popup.isShowing) {
                popup.update(x, y, w, h)
            } else {
                popup.width = w
                popup.height = h
                popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
            }
        } catch (e: Exception) {
            // A preview is decoration; typing never depends on it.
        }
    }

    /** Re-label the showing popup (long-press turned the letter into its hint symbol). */
    private fun updateKeyPreview(anchor: View, text: String) {
        if (previewOwner !== anchor) return
        try {
            if (previewPopup?.isShowing == true) previewTextView?.text = text
        } catch (e: Exception) {
        }
    }

    /**
     * Dismiss the popup. With [owner] given, only dismisses if the popup
     * currently belongs to that key (a faster second finger may have
     * stolen it); with null, dismisses unconditionally.
     */
    private fun dismissKeyPreview(owner: View? = null) {
        if (owner != null && previewOwner !== owner) return
        previewOwner = null
        try {
            previewPopup?.dismiss()
        } catch (e: Exception) {
        }
    }

    /**
     * A tap-only key for scrollable panels (kaomoji): the action fires on
     * finger-UP, and only if the stroke stayed a clean tap — travel under
     * the slop the whole way. A stroke that travels is a scroll, never a
     * choice, so scrolling the panel can't insert the face it started on
     * or crossed. (The panel's ScrollView also intercepts travelling
     * strokes and cancels us; the slop check covers strokes the scroller
     * doesn't take, e.g. at the panel's edge.)
     */
    private fun makeTapKey(
        label: CharSequence,
        weight: Float,
        special: Boolean = false,
        textSizeSp: Float = 20f,
        heightDp: Int = keyHeightDp(),
        onTap: () -> Unit
    ): Button {
        val b = baseButton(label, weight, special, textSizeSp, heightDp)
        val slopPx = dp(14).toFloat()
        var pointerId = -1
        var downX = 0f
        var downY = 0f
        var travelled = false
        b.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pointerId = ev.getPointerId(0)
                    downX = ev.x
                    downY = ev.y
                    travelled = false
                    v.isPressed = true
                    feedback(v)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pointerId >= 0 && !travelled) {
                        val idx = ev.findPointerIndex(pointerId)
                        if (idx >= 0) {
                            val dx = ev.getX(idx) - downX
                            val dy = ev.getY(idx) - downY
                            if (kotlin.math.hypot(dx, dy) > slopPx) {
                                travelled = true
                                v.isPressed = false
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    pointerId = -1
                    if (!travelled) onTap()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    pointerId = -1
                    travelled = true
                    true
                }
                else -> false
            }
        }
        return b
    }

    private fun makeDeleteKey(weight: Float): Button {
        val b = baseButton("⌫", weight, special = true)
        val swipeUpPx = dp(26).toFloat()
        var pointerId = -1
        var downY = 0f
        b.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pointerId = ev.getPointerId(0)
                    downY = ev.y
                    v.isPressed = true
                    doBackspace()
                    feedback(v)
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
                MotionEvent.ACTION_MOVE -> {
                    // An upward swipe off the key stops the repeat — the
                    // stroke became a gesture, not a held delete.
                    if (pointerId >= 0) {
                        val idx = ev.findPointerIndex(pointerId)
                        if (idx >= 0 && downY - ev.getY(idx) > swipeUpPx) {
                            v.isPressed = false
                            stopDeleteRepeat()
                            pointerId = -1
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    pointerId = -1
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
        board.setPadding(dp(4), dp(6), dp(4), dp(4))

        // Toolbar row (Gboard-style, working functions only): undo,
        // clipboard, kaomoji, voice input, hide keyboard, settings.
        val toolbar = LinearLayout(this)
        toolbar.orientation = LinearLayout.HORIZONTAL
        toolbar.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
        )
        if (bgActive) toolbar.setBackgroundColor(Color.argb(130, 13, 5, 24))
        toolbar.addView(makeKey("↩", 1f, special = true, textSizeSp = 17f, heightDp = 36, onDown = { tapUndo() }))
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

        // Space strip: an invisible extension of the spacebar living in
        // the navigation-inset zone under the bottom row. Its middle
        // segment mirrors the bottom row's weights, so the spacebar's hit
        // area continues down to the very bottom of the board — low taps
        // that used to land on the system gesture strip now type a space.
        // It is a makeKey with no face and no gesture-strip guard; its
        // swipe tracking undoes the space if the stroke turns out to be
        // the home gesture.
        val spaceStrip = LinearLayout(this)
        spaceStrip.orientation = LinearLayout.HORIZONTAL
        spaceStrip.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(16)
        )
        val leftSpacer = View(this)
        leftSpacer.layoutParams = LinearLayout.LayoutParams(0, 1, 3.4f)
        val rightSpacer = View(this)
        rightSpacer.layoutParams = LinearLayout.LayoutParams(0, 1, 2.2f)
        val stripSpace = makeKey(
            "", 3.6f, special = true,
            onDown = { tapSpace() },
            onCancel = { undoSpace() },
            guardStrip = false
        )
        stripSpace.background = null
        val stripLp = stripSpace.layoutParams as LinearLayout.LayoutParams
        stripLp.height = LinearLayout.LayoutParams.MATCH_PARENT
        stripLp.setMargins(0, 0, 0, 0)
        spaceStrip.addView(leftSpacer)
        spaceStrip.addView(stripSpace)
        spaceStrip.addView(rightSpacer)
        board.addView(spaceStrip)
        stripRow = spaceStrip
        stripLeft = leftSpacer
        stripRight = rightSpacer
        updateStripHeight()

        // Learn the navigation-bar inset and pad the board by it: the
        // strip (and so the whole bottom row above it) grows by exactly
        // the gesture/3-button bar's height, on every nav setup. When the
        // IME window already sits above the bar, the inset arrives as 0
        // and the strip keeps its small default height.
        board.setOnApplyWindowInsetsListener { _, insets ->
            val bottom = if (android.os.Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            if (bottom != navInsetPx) {
                navInsetPx = bottom
                updateStripHeight()
            }
            insets
        }
        return board
    }

    /** Strip height = nav inset + a small lip (or a small default pre-insets). */
    private fun updateStripHeight() {
        val row = stripRow ?: return
        val lp = row.layoutParams as? LinearLayout.LayoutParams ?: return
        val h = if (navInsetPx > 0) navInsetPx + dp(6) else dp(16)
        if (lp.height != h) {
            lp.height = h
            row.layoutParams = lp
        }
    }

    /** Keep the strip's space segment aligned under the real spacebar. */
    private fun updateStripWeights() {
        val (l, r) = when (page) {
            Page.LETTERS, Page.SYMBOLS -> 3.4f to 2.2f
            Page.KAOMOJI, Page.CLIPBOARD -> 1.4f to 1.5f
        }
        (stripLeft?.layoutParams as? LinearLayout.LayoutParams)?.weight = l
        (stripRight?.layoutParams as? LinearLayout.LayoutParams)?.weight = r
        stripRow?.requestLayout()
    }

    private fun showPage(p: Page) {
        page = p
        dismissKeyPreview()
        exitTrackpad()
        val container = pageContainer ?: return
        container.removeAllViews()
        when (p) {
            // Letters and symbols type through the gapless tiled
            // container (v1.4); kaomoji and clipboard keep stock
            // dispatch for their scroll-safe tap keys and click rows.
            Page.LETTERS -> buildLettersPage(TiledKeyContainer(this).also { container.addView(it) })
            Page.SYMBOLS -> buildSymbolsPage(TiledKeyContainer(this).also { container.addView(it) })
            Page.KAOMOJI -> buildKaomojiPage(container)
            Page.CLIPBOARD -> buildClipboardPage(container)
        }
        updateStripWeights()
        // Fresh buttons are built with lowercase labels; force the next
        // refreshShiftLabels to re-apply the current case.
        labelsUpperApplied = null
        refreshShiftLabels()
        applySuggestions()
    }

    private fun letterKey(ch: Char): Button {
        val hint = LETTER_HINTS[ch]
        val hintStr = hint?.toString()
        val lower = hintLabel(ch.toString(), hint)
        val upper = hintLabel(ch.uppercaseChar().toString(), hint)
        val b = makeKey(
            lower, 1f,
            onDown = { commitLetter(ch) },
            onLongPress = if (hintStr != null) {
                { replaceLastWith(hintStr) }
            } else null,
            onCancel = { undoOneChar() },
            preview = { if (shift != Shift.OFF) ch.uppercaseChar().toString() else ch.toString() },
            previewAlt = hintStr?.let { s -> { s } }
        )
        b.tag = KeyTag(ch, hint, lower, upper)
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
                    onLongPress = { replaceLastWith(hint.toString()) },
                    onCancel = { undoOneChar() },
                    preview = { d.toString() },
                    previewAlt = { hint.toString() }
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
                separatorKey(",", leftNeighbor = true) { commitSeparator(it) },
                makeSpaceKey(3.6f),
                separatorKey(".", leftNeighbor = false) { commitSeparator(it) },
                makeKey("⏎", 1.4f, special = true, onDown = { tapEnter() })
            )
        )
    }

    /**
     * Comma / period with a spacebar annex: a tap landing on the inner
     * part of the key — the edge nearest the spacebar, where his missed
     * space taps actually land — types a space instead of punctuation.
     * The outer part still types the punctuation itself. A stroke that
     * turns into a swipe undoes whichever of the two the tap committed.
     */
    private fun separatorKey(
        sep: String,
        leftNeighbor: Boolean,
        commit: (String) -> Unit
    ): Button {
        var asSpace = false
        return makeKey(
            sep, 0.8f,
            onDownAt = { x, w ->
                asSpace = if (leftNeighbor) x > w * 0.6f else x < w * 0.4f
                if (asSpace) tapSpace() else commit(sep)
            },
            onCancel = { if (asSpace) undoSpace() else undoOneChar() }
        )
    }

    private fun buildSymbolsPage(container: LinearLayout) {
        val digits = "1234567890".map { ch ->
            makeKey(ch.toString(), 1f, onDown = { commitRaw(ch.toString()) }, onCancel = { undoOneChar() }, preview = { ch.toString() })
        }.toTypedArray()
        container.addView(rowOf(*digits))

        val symRow2 = "@#\$%&*+-()".map { ch ->
            makeKey(ch.toString(), 1f, onDown = { commitRaw(ch.toString()) }, onCancel = { undoOneChar() }, preview = { ch.toString() })
        }.toTypedArray()
        container.addView(rowOf(*symRow2))

        val row3 = ArrayList<View>()
        for (ch in listOf('!', '"', '\'', ':', ';', '/', '?')) {
            row3.add(makeKey(ch.toString(), 1f, onDown = { commitRaw(ch.toString()) }, onCancel = { undoOneChar() }, preview = { ch.toString() }))
        }
        row3.add(makeDeleteKey(1.5f))
        container.addView(rowOf(*row3.toTypedArray()))

        container.addView(
            rowOf(
                makeKey("ABC", 1.4f, special = true, textSizeSp = 16f, onDown = { showPage(Page.LETTERS) }),
                makeKey("(ᵔᴥᵔ)", 1.2f, special = true, textSizeSp = 15f, onDown = { showPage(Page.KAOMOJI) }),
                separatorKey(",", leftNeighbor = true) { commitRaw(it) },
                makeSpaceKey(3.6f),
                separatorKey(".", leftNeighbor = false) { commitRaw(it) },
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
                    rowFaces.add(makeTapKey(face, 1f, textSizeSp = 17f, onTap = { insertKaomoji(face) }))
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
                makeSpaceKey(3.6f),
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
            val b = makeTapKey(face, 0f, textSizeSp = 16f, onTap = { insertKaomoji(face) })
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
                makeSpaceKey(3.6f),
                makeDeleteKey(1.5f)
            )
        )
    }

    private fun insertClip(text: String) {
        endDeleteRun()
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
        endDeleteRun()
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
        endDeleteRun()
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

    /**
     * Swipe-cancel undo: remove exactly the one character a tap committed,
     * keeping the local mirror/tail in step. Used when a stroke that began
     * as a tap turns into an upward swipe — the tap never really happened.
     */
    private fun undoOneChar() {
        endDeleteRun()
        val ic = currentInputConnection ?: return
        ic.deleteSurroundingText(1, 0)
        mirrorDropLast()
        tailDropLast()
        scheduleSuggestions()
    }

    /** Undo a space tap, including the double-space ". " conversion. */
    private fun undoSpace() {
        endDeleteRun()
        if (!spaceTapConverted) {
            undoOneChar()
            return
        }
        val ic = currentInputConnection ?: return
        // The tap deleted a space and committed ". " — put the space back.
        ic.deleteSurroundingText(2, 0)
        tailDrop(2)
        ic.commitText(" ", 1)
        tailAppend(" ")
        mirrorClear()
        spaceTapConverted = false
        scheduleSuggestions()
    }

    /** Long-press on a hinted key: swap the just-typed character for the hint symbol. */
    private fun replaceLastWith(s: String) {
        endDeleteRun()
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
        endDeleteRun()
        val ic = currentInputConnection ?: return
        learnCurrentWord()
        ic.commitText(sep, 1)
        tailAppend(sep)
        mirrorClear()
        maybeAutoShift()
        scheduleSuggestions()
    }

    // ---------- spacebar trackpad (v1.3) ----------

    /**
     * The spacebar, with its own touch handling (it can't use makeKey:
     * it has a third mode). A tap is a space, committed on DOWN exactly
     * like v1.1/v1.2 — including the upward-swipe cancel that takes the
     * space back. But HOLD it (~300 ms, finger near-still) and it turns
     * into a trackpad: the space the tap committed is taken back, and
     * sliding the finger walks the text cursor a character at a time
     * until the finger lifts. While the trackpad is live the stroke
     * tracking below deliberately does NOT swipe-cancel — a held, slow
     * slide is not a fast upward swipe, and the two never fight.
     */
    private fun makeSpaceKey(weight: Float): Button {
        val b = baseButton("L U X", weight, special = true, textSizeSp = 14f)
        spaceButton = b
        val swipeUpPx = dp(26).toFloat()
        val flickUpPx = dp(12).toFloat()
        val slopPx = dp(10).toFloat()
        var pointerId = -1
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        var downAtMs = 0L
        var swipeCancelled = false
        var downCommitted = false
        var pendingHold: Runnable? = null
        fun cancelHold() {
            pendingHold?.let { uiHandler.removeCallbacks(it) }
            pendingHold = null
        }
        b.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Same gesture-strip guard as every other key.
                    if (navInsetPx > 0 &&
                        ev.rawY >= resources.displayMetrics.heightPixels - navInsetPx
                    ) {
                        return@setOnTouchListener true
                    }
                    pointerId = ev.getPointerId(0)
                    downX = ev.x
                    downY = ev.y
                    lastX = ev.x
                    downAtMs = System.currentTimeMillis()
                    swipeCancelled = false
                    v.isPressed = true
                    // Only undo later (trackpad entry / swipe cancel) if
                    // this DOWN really committed a space.
                    downCommitted = currentInputConnection != null
                    if (downCommitted) tapSpace()
                    feedback(v)
                    val r = Runnable { if (!swipeCancelled && downCommitted) enterTrackpad(lastX) }
                    pendingHold = r
                    uiHandler.postDelayed(r, 300)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pointerId < 0) return@setOnTouchListener true
                    val idx = ev.findPointerIndex(pointerId)
                    if (idx < 0) return@setOnTouchListener true
                    val x = ev.getX(idx)
                    val y = ev.getY(idx)
                    lastX = x
                    if (trackpadActive) {
                        trackpadMove(x)
                        return@setOnTouchListener true
                    }
                    if (swipeCancelled) return@setOnTouchListener true
                    val dx = x - downX
                    val dy = y - downY
                    if (kotlin.math.hypot(dx, dy) > slopPx) cancelHold()
                    val upTravel = -dy
                    val elapsed = System.currentTimeMillis() - downAtMs
                    val flick = upTravel > flickUpPx && elapsed in 1L..100L &&
                        upTravel / elapsed > 0.30f
                    if (upTravel > swipeUpPx || flick) {
                        swipeCancelled = true
                        cancelHold()
                        v.isPressed = false
                        if (downCommitted) undoSpace()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelHold()
                    exitTrackpad()
                    pointerId = -1
                    v.isPressed = false
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> true
                else -> false
            }
        }
        return b
    }

    /**
     * Enter trackpad mode: take back the space the initial tap committed,
     * snapshot the cursor position from the extracted text (one read per
     * activation), and show the mode on the spacebar itself.
     */
    private fun enterTrackpad(anchorX: Float) {
        if (trackpadActive) return
        undoSpace()
        trackpadActive = true
        trackpadAnchorX = anchorX
        val et = try {
            currentInputConnection?.getExtractedText(ExtractedTextRequest(), 0)
        } catch (e: Exception) {
            null
        }
        if (et?.text != null) {
            trackpadBaseCursor = et.selectionEnd
            trackpadTextLen = et.text.length
            trackpadApplied = et.selectionEnd
        } else {
            // No extracted text (some editors refuse): DPAD fallback.
            trackpadBaseCursor = -1
            trackpadApplied = 0
            trackpadFrac = 0f
            trackpadLastX = anchorX
        }
        spaceButton?.text = "◂ ▸"
        spaceButton?.setTextColor(colAccent)
        spaceButton?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    /** Slide -> cursor. Horizontal only: about one character per 14 dp. */
    private fun trackpadMove(x: Float) {
        val ic = currentInputConnection ?: return
        val pxPerChar = dp(14).toFloat()
        if (trackpadBaseCursor >= 0) {
            val want = (trackpadBaseCursor +
                ((x - trackpadAnchorX) / pxPerChar).roundToInt())
                .coerceIn(0, trackpadTextLen)
            if (want != trackpadApplied) {
                try {
                    ic.setSelection(want, want)
                } catch (e: Exception) {
                }
                trackpadApplied = want
            }
        } else {
            trackpadFrac += (x - trackpadLastX) / pxPerChar
            trackpadLastX = x
            var whole = trackpadFrac.toInt()
            if (whole != 0) {
                trackpadFrac -= whole
                val code = if (whole > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                if (whole < 0) whole = -whole
                try {
                    repeat(whole) {
                        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                    }
                } catch (e: Exception) {
                }
            }
        }
    }

    private fun exitTrackpad() {
        if (!trackpadActive) return
        trackpadActive = false
        spaceButton?.text = "L U X"
        spaceButton?.setTextColor(colText)
        // The cursor may now sit mid-text, where the mirror no longer
        // describes it. Mark both trackers unknown: suggestions and
        // learning fall back to editor reads until the next boundary.
        mirrorKnown = false
        tailKnown = false
    }

    private fun tapSpace() {
        endDeleteRun()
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
            spaceTapConverted = true
        } else {
            learnCurrentWord()
            ic.commitText(" ", 1)
            tailAppend(" ")
            mirrorClear()
            spaceTapConverted = false
        }
        lastSpaceMs = now
        maybeAutoShift()
        scheduleSuggestions()
    }

    private fun tapEnter() {
        endDeleteRun()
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

    // ---------- undo (v1.3) ----------

    /**
     * Record the character a backspace is about to delete. Runs BEFORE
     * the delete. The first backspace of a run snapshots the 64 chars
     * before the cursor (one editor read); the run then consumes that
     * snapshot locally — including hold-delete repeats — re-reading only
     * when the snapshot runs dry. A pause over ~1.5 s ends the run, so
     * undo restores in natural chunks. Never captures in password/PIN
     * fields (noLearn), and the buffer is memory-only.
     */
    private fun captureDeleteChar() {
        if (noLearn) return
        val now = System.currentTimeMillis()
        if (!delRunActive || now - lastDeleteMs > 1500) {
            endDeleteRun()
            delRunActive = true
            delRunSnapshot = readBeforeCursor(64)
        } else if (delRunSnapshot.isEmpty()) {
            delRunSnapshot = readBeforeCursor(64)
        }
        if (delRunSnapshot.isNotEmpty()) {
            val ch = delRunSnapshot[delRunSnapshot.length - 1]
            delRunSnapshot = delRunSnapshot.substring(0, delRunSnapshot.length - 1)
            if (delRunText.length < 1000) delRunText.insert(0, ch)
        }
        lastDeleteMs = now
    }

    private fun readBeforeCursor(n: Int): String {
        return try {
            currentInputConnection?.getTextBeforeCursor(n, 0)?.toString() ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    /** Close the current delete run and push its chunk onto the undo stack. */
    private fun endDeleteRun() {
        if (delRunText.isNotEmpty()) {
            undoStack.addLast(delRunText.toString())
            while (undoStack.size > 20) undoStack.removeFirst()
        }
        delRunText = StringBuilder()
        delRunSnapshot = ""
        delRunActive = false
    }

    /** Undo key: bring back the most recently deleted chunk at the cursor. */
    private fun tapUndo() {
        endDeleteRun()
        if (undoStack.isEmpty()) return
        val chunk = undoStack.removeLast()
        val ic = currentInputConnection ?: run {
            undoStack.addLast(chunk)
            return
        }
        ic.commitText(chunk, 1)
        tailAppend(chunk)
        mirrorClear()
        scheduleSuggestions()
    }

    private fun doBackspace() {
        val ic = currentInputConnection ?: return
        captureDeleteChar()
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
        // v1.3: only touch the 26 letter buttons when the case actually
        // flipped, and hand them the cached label objects — no spanned
        // label rebuilds on the typing path.
        if (labelsUpperApplied != upper) {
            labelsUpperApplied = upper
            for (b in letterButtons) {
                val tag = b.tag as? KeyTag ?: continue
                b.text = if (upper) tag.upperLabel else tag.lowerLabel
            }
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
        endDeleteRun()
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
        // v1.3: the mirror already holds the current word letter-for-
        // letter (it is what suggestions read), so learning no longer
        // pays an editor round-trip on every boundary key — the space or
        // punctuation that finishes a word used to wait behind a
        // getTextBeforeCursor IPC for this. Only when the mirror has
        // lost track (cursor moved by hand, text edited elsewhere) do
        // we fall back to the once-per-word editor read.
        val w = if (mirrorKnown) mirror.toString() else currentWordFromEditor()
        if (w.length >= 2 && w.any { it.isLetter() }) {
            val key = w.lowercase()
            learned.learn(key)
            pendingLearnWord = key
            pendingBackspaces = 0
        }
    }

    private fun tapSuggestion(word: String) {
        endDeleteRun()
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
        val r = Runnable { Perf.timed("suggestions") { applySuggestions() } }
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
