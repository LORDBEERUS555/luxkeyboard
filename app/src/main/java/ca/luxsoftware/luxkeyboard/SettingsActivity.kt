package ca.luxsoftware.luxkeyboard

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView

/**
 * LuxKeyboard setup + settings. Big buttons, tiny numbered steps.
 * Everything here is local: no account, no internet, nothing leaves the phone.
 */
class SettingsActivity : Activity() {

    private val colBg = Color.rgb(18, 8, 31)
    private val colText = Color.rgb(247, 240, 255)
    private val colDim = Color.rgb(178, 157, 217)
    private val colBtn = Color.rgb(46, 22, 86)

    private lateinit var learned: LearnedWords
    private var learnedListView: TextView? = null
    private var bgStateView: TextView? = null

    companion object {
        private const val REQ_PICK_BG = 42
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun bigButton(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.textSize = 18f
        b.setTextColor(colText)
        b.setBackgroundColor(colBtn)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(60)
        )
        lp.setMargins(dp(16), dp(6), dp(16), dp(6))
        b.layoutParams = lp
        b.setOnClickListener { onClick() }
        return b
    }

    private fun label(text: String, size: Float = 16f, color: Int = colText): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(color)
        t.setPadding(dp(16), dp(14), dp(16), dp(2))
        return t
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        learned = LearnedWords(this)

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setBackgroundColor(colBg)
        col.setPadding(0, dp(12), 0, dp(24))

        val title = label("LuxKeyboard", 26f)
        title.gravity = Gravity.CENTER
        col.addView(title)
        col.addView(label("Your keyboard. Your words. Nothing leaves this phone.", 14f, colDim))

        col.addView(label("Turn it on:"))
        col.addView(bigButton("1.  Turn LuxKeyboard ON") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        })
        col.addView(bigButton("2.  Make LuxKeyboard your keyboard") {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        })

        col.addView(label("Feel:"))
        val hapticsBox = CheckBox(this)
        hapticsBox.text = "Buzz a little when I tap a key"
        hapticsBox.textSize = 17f
        hapticsBox.setTextColor(colText)
        hapticsBox.isChecked = Prefs.haptics(this)
        hapticsBox.setPadding(dp(16), dp(6), dp(16), dp(6))
        hapticsBox.setOnCheckedChangeListener { _, checked -> Prefs.setHaptics(this, checked) }
        col.addView(hapticsBox)

        val soundBox = CheckBox(this)
        soundBox.text = "Click sound when I tap a key"
        soundBox.textSize = 17f
        soundBox.setTextColor(colText)
        soundBox.isChecked = Prefs.sound(this)
        soundBox.setPadding(dp(16), dp(6), dp(16), dp(6))
        soundBox.setOnCheckedChangeListener { _, checked -> Prefs.setSound(this, checked) }
        col.addView(soundBox)

        col.addView(label("Key size:"))
        val sizeGroup = RadioGroup(this)
        sizeGroup.orientation = RadioGroup.VERTICAL
        sizeGroup.setPadding(dp(16), dp(4), dp(16), dp(4))
        val normalBtn = RadioButton(this)
        normalBtn.text = "Normal keys"
        normalBtn.textSize = 17f
        normalBtn.setTextColor(colText)
        normalBtn.id = 1001
        val bigBtn = RadioButton(this)
        bigBtn.text = "Big comfy keys"
        bigBtn.textSize = 17f
        bigBtn.setTextColor(colText)
        bigBtn.id = 1002
        sizeGroup.addView(normalBtn)
        sizeGroup.addView(bigBtn)
        sizeGroup.check(if (Prefs.keySize(this) == 1) 1002 else 1001)
        sizeGroup.setOnCheckedChangeListener { _, checkedId ->
            Prefs.setKeySize(this, if (checkedId == 1002) 1 else 0)
        }
        col.addView(sizeGroup)

        col.addView(label("Background photo:"))
        val bgState = label("", 14f, colDim)
        bgStateView = bgState
        col.addView(bgState)
        refreshBgState()
        col.addView(bigButton("Pick a background photo") {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_BG)
        })
        col.addView(bigButton("Remove background photo") {
            KeyboardBg.clear(this)
            refreshBgState()
        })
        col.addView(
            label(
                "Your photo sits behind the keys and the keys go see-through " +
                    "over it — like your other keyboard. The photo is copied " +
                    "into the app on this phone only.",
                13f, colDim
            )
        )

        col.addView(label("Words LuxKeyboard has learned for you:"))
        val listView = TextView(this)
        listView.textSize = 15f
        listView.setTextColor(colDim)
        listView.setPadding(dp(16), dp(4), dp(16), dp(8))
        learnedListView = listView
        col.addView(listView)
        refreshLearnedList()

        col.addView(bigButton("Forget all learned words") {
            learned.clear()
            refreshLearnedList()
        })

        col.addView(
            label(
                "How learning works: when you finish a word with a space or a period, " +
                    "LuxKeyboard remembers it and offers it back next time. It never " +
                    "changes your words for you. Password boxes are never learned from.",
                13f, colDim
            )
        )

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(colBg)
        scroll.addView(col)
        setContentView(scroll)
    }

    @Deprecated("Still the simplest route for a single photo pick")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_BG || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                KeyboardBg.file(this).outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        } catch (e: Exception) {
            // A failed copy just leaves the old background (or none) in place.
        }
        refreshBgState()
    }

    private fun refreshBgState() {
        bgStateView?.text = if (KeyboardBg.exists(this)) {
            "Right now: your photo is the keyboard background."
        } else {
            "Right now: plain dark purple, no photo."
        }
    }

    private fun refreshLearnedList() {
        val all = learned.all()
        learnedListView?.text = if (all.isEmpty()) {
            "(none yet — type with LuxKeyboard and it learns)"
        } else {
            all.take(200).joinToString(", ") { (w, c) -> if (c > 1) "$w ×$c" else w }
        }
    }
}
