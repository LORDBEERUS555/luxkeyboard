package ca.luxsoftware.luxkeyboard

import android.content.Context

/** Built-in tap-to-insert text faces, plus a local most-recently-used store. */
object Kaomoji {
    val ALL: List<String> = listOf(
        // The one that started it all + classics
        "\\(0u0)/",
        "¯\\_(ツ)_/¯",
        "(╯°□°)╯︵ ┻━┻",
        "┬─┬ノ( º _ ºノ)",
        "( ͡° ͜ʖ ͡°)",
        "(¬_¬)",
        "(¬‿¬)",
        "(ಥ﹏ಥ)",
        "(☞ﾟヮﾟ)☞",
        "☜(ﾟヮﾟ☜)",
        "(；一_一)",
        "(；￣Д￣)",
        "(•_•)",
        "( •_•)>⌐■-■",
        "(⌐■_■)",
        "t(-_-t)",
        // Cute
        "(ᵔᴥᵔ)",
        "ʕ•ᴥ•ʔ",
        "(◕‿◕)",
        "(≧◡≦)",
        "(●´ω｀●)",
        "(｡♥‿♥｡)",
        "(づ｡◕‿‿◕｡)づ",
        "(づ￣ ³￣)づ",
        "(=^･ω･^=)",
        "(•ө•)♡",
        "(◡ ‿ ◡ ✿)",
        "(´∀｀)♡",
        "(ﾉ◕ヮ◕)ﾉ*:･ﾟ✧",
        "(∪｡∪)｡｡｡zzZ",
        // Glitchy / menacing / deadpan
        "(ಠ_ಠ)",
        "(ಠ益ಠ)",
        "(≖_≖)",
        "(▼_▼)",
        "(ʘ_ʘ)",
        "(⊙_⊙)",
        "(☠‿☠)",
        "(҂⌣̀_⌣́)",
        "(‡▼益▼)",
        "(x_x)",
        "(=_=)",
        "(￣o￣) . z Z"
    )
}

/** Most-recently-used kaomoji, stored only on this phone. */
class KaomojiRecents(context: Context) {
    private val prefs = context.getSharedPreferences("luxkb_kaomoji", Context.MODE_PRIVATE)

    fun get(): List<String> {
        val raw = prefs.getString("recents", "") ?: ""
        if (raw.isEmpty()) return emptyList()
        return raw.split('\u001F').filter { it.isNotEmpty() }
    }

    fun add(face: String) {
        val list = get().toMutableList()
        list.remove(face)
        list.add(0, face)
        val trimmed = list.take(10)
        prefs.edit().putString("recents", trimmed.joinToString("\u001F")).apply()
    }
}
