package ca.luxsoftware.luxkeyboard

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader

/** Shared on-device settings for the keyboard and its settings screen. */
object Prefs {
    private const val FILE = "luxkb_prefs"

    fun haptics(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("haptics", true)

    fun setHaptics(ctx: Context, v: Boolean) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("haptics", v).apply()

    fun sound(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("sound", false)

    fun setSound(ctx: Context, v: Boolean) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("sound", v).apply()

    /** 0 = normal, 1 = big comfy. Big is the default: this keyboard is built for Mal. */
    fun keySize(ctx: Context): Int =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt("key_size", 1)

    fun setKeySize(ctx: Context, v: Int) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt("key_size", v).apply()
}

/** Built-in English word list (frequency ordered) used for completions. Loaded off the UI thread. */
class BuiltInDictionary(private val context: Context) {
    @Volatile
    private var words: List<String> = emptyList()

    @Volatile
    var loaded = false
        private set

    fun loadAsync() {
        if (loaded) return
        Thread {
            try {
                val list = ArrayList<String>(10000)
                context.assets.open("words.txt").use { stream ->
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).useLines { lines ->
                        lines.forEach {
                            val w = it.trim()
                            if (w.isNotEmpty()) list.add(w)
                        }
                    }
                }
                words = list
                loaded = true
            } catch (e: Exception) {
                // No list, no completions — learned words still work.
            }
        }.start()
    }

    /** Completions for [prefix], most frequent first, skipping anything in [exclude]. */
    fun completions(prefix: String, limit: Int, exclude: Set<String>): List<String> {
        if (!loaded || prefix.isEmpty() || limit <= 0) return emptyList()
        val out = ArrayList<String>()
        for (w in words) {
            if (w.length > prefix.length && w.startsWith(prefix) && w !in exclude) {
                out.add(w)
                if (out.size >= limit) break
            }
        }
        return out
    }
}

/**
 * Mal's personal dictionary. A word is learned when he types it and keeps it
 * (finishes it with a space or punctuation). Learned words are always offered
 * first in the suggestion strip and are NEVER used to auto-replace his typing.
 * Everything lives in SharedPreferences on this phone only.
 */
class LearnedWords(context: Context) {
    private val prefs = context.getSharedPreferences("luxkb_learned", Context.MODE_PRIVATE)
    private val counts = HashMap<String, Int>()

    init {
        load()
    }

    private fun load() {
        val raw = prefs.getString("words", "") ?: ""
        if (raw.isEmpty()) return
        for (part in raw.split(';')) {
            val eq = part.lastIndexOf('=')
            if (eq > 0) {
                val w = part.substring(0, eq)
                val c = part.substring(eq + 1).toIntOrNull() ?: 0
                if (w.isNotEmpty() && c > 0) counts[w] = c
            }
        }
    }

    private fun save() {
        val sb = StringBuilder()
        for ((w, c) in counts) {
            if (sb.isNotEmpty()) sb.append(';')
            sb.append(w).append('=').append(c)
        }
        prefs.edit().putString("words", sb.toString()).apply()
    }

    fun learn(word: String) {
        counts[word] = (counts[word] ?: 0) + 1
        save()
    }

    fun unlearn(word: String) {
        val c = (counts[word] ?: 0) - 1
        if (c <= 0) counts.remove(word) else counts[word] = c
        save()
    }

    fun matches(prefix: String, limit: Int): List<String> =
        counts.entries
            .filter { it.key.length > prefix.length && it.key.startsWith(prefix) }
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }

    fun top(limit: Int): List<String> =
        counts.entries.sortedByDescending { it.value }.take(limit).map { it.key }

    fun all(): List<Pair<String, Int>> =
        counts.entries.map { it.key to it.value }.sortedByDescending { it.second }

    fun clear() {
        counts.clear()
        save()
    }
}
