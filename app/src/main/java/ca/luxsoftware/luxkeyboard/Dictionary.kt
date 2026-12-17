package ca.luxsoftware.luxkeyboard

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.Executors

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

/**
 * Optional keyboard background photo (his own image, picked in Settings and
 * copied into app-private storage — it never leaves the phone). No file =
 * the plain solid Lux look.
 */
object KeyboardBg {
    private const val NAME = "keyboard_bg.jpg"

    fun file(ctx: Context): File = File(ctx.filesDir, NAME)

    fun exists(ctx: Context): Boolean = file(ctx).exists()

    fun clear(ctx: Context) {
        val f = file(ctx)
        if (f.exists()) f.delete()
    }
}

/**
 * Built-in English word list (frequency ordered) used for completions.
 * Loaded off the UI thread, then indexed by prefix so a keystroke never
 * scans the whole list: completions only walk the one small bucket that
 * shares the typed prefix.
 */
class BuiltInDictionary(private val context: Context) {
    @Volatile
    private var byTwo: Map<String, List<String>> = emptyMap()

    @Volatile
    private var byOne: Map<String, List<String>> = emptyMap()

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
                // Buckets preserve frequency order: the source list is
                // frequency ordered and we append in order.
                val two = HashMap<String, MutableList<String>>()
                val one = HashMap<String, MutableList<String>>()
                for (w in list) {
                    one.getOrPut(w.substring(0, 1)) { ArrayList() }.add(w)
                    if (w.length >= 2) {
                        two.getOrPut(w.substring(0, 2)) { ArrayList() }.add(w)
                    }
                }
                byOne = one
                byTwo = two
                loaded = true
            } catch (e: Exception) {
                // No list, no completions — learned words still work.
            }
        }.start()
    }

    /** Completions for [prefix], most frequent first, skipping anything in [exclude]. */
    fun completions(prefix: String, limit: Int, exclude: Set<String>): List<String> {
        if (!loaded || prefix.isEmpty() || limit <= 0) return emptyList()
        val bucket: List<String> = if (prefix.length >= 2) {
            byTwo[prefix.substring(0, 2)] ?: return emptyList()
        } else {
            byOne[prefix] ?: return emptyList()
        }
        val out = ArrayList<String>(limit)
        for (w in bucket) {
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
 *
 * v1.1: the on-disk format is byte-for-byte the v1.0 format (same file, same
 * "words" key, same word=count;word=count string) so an update keeps every
 * learned word. What changed is WHEN work happens: saves are serialized from
 * a snapshot on a background thread (coalesced), and the frequency-sorted
 * word list is cached instead of re-sorted on every keystroke.
 */
class LearnedWords(context: Context) {
    private val prefs = context.getSharedPreferences("luxkb_learned", Context.MODE_PRIVATE)
    private val counts = HashMap<String, Int>()

    private val saveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "luxkb-learned-save").apply { isDaemon = true }
    }
    private var savePending = false
    private var mutationVersion = 0L

    @Volatile
    private var sortedCache: List<String>? = null

    // First-letter buckets over the sorted list (v1.3): matches() scans
    // one bucket instead of walking the whole dictionary per refresh.
    @Volatile
    private var byFirstCache: Map<Char, List<String>>? = null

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

    /** Same serialization as v1.0 — do not change without a migration. */
    private fun serialize(snapshot: Map<String, Int>): String {
        val sb = StringBuilder()
        for ((w, c) in snapshot) {
            if (sb.isNotEmpty()) sb.append(';')
            sb.append(w).append('=').append(c)
        }
        return sb.toString()
    }

    private fun save() {
        val versionAtSchedule: Long
        synchronized(counts) {
            mutationVersion++
            if (savePending) return
            savePending = true
            versionAtSchedule = mutationVersion
        }
        saveExecutor.execute {
            val snapshot: Map<String, Int>
            synchronized(counts) {
                snapshot = HashMap(counts)
            }
            prefs.edit().putString("words", serialize(snapshot)).apply()
            synchronized(counts) {
                savePending = false
                // A mutation landed while we were writing: write again so
                // nothing learned is lost.
                if (mutationVersion != versionAtSchedule) save()
            }
        }
    }

    private fun sortedWords(): List<String> {
        sortedCache?.let { return it }
        val sorted = synchronized(counts) {
            counts.entries.sortedByDescending { it.value }.map { it.key }
        }
        sortedCache = sorted
        // groupBy preserves the frequency order inside each bucket.
        byFirstCache = sorted.groupBy { it[0] }
        return sorted
    }

    fun learn(word: String) {
        synchronized(counts) {
            counts[word] = (counts[word] ?: 0) + 1
        }
        sortedCache = null
        byFirstCache = null
        save()
    }

    fun unlearn(word: String) {
        synchronized(counts) {
            val c = (counts[word] ?: 0) - 1
            if (c <= 0) counts.remove(word) else counts[word] = c
        }
        sortedCache = null
        byFirstCache = null
        save()
    }

    fun matches(prefix: String, limit: Int): List<String> {
        if (limit <= 0 || prefix.isEmpty()) return emptyList()
        val all = sortedWords()
        val bucket = byFirstCache?.get(prefix[0]) ?: all
        val out = ArrayList<String>(limit)
        for (w in bucket) {
            if (w.length > prefix.length && w.startsWith(prefix)) {
                out.add(w)
                if (out.size >= limit) break
            }
        }
        return out
    }

    fun top(limit: Int): List<String> = sortedWords().take(limit)

    fun all(): List<Pair<String, Int>> = synchronized(counts) {
        counts.entries.map { it.key to it.value }.sortedByDescending { it.second }
    }

    fun clear() {
        synchronized(counts) { counts.clear() }
        sortedCache = null
        byFirstCache = null
        save()
    }
}

/**
 * Recent clipboard texts the keyboard has seen (plus whatever is on the
 * clipboard when the clipboard page opens). On-device only, newest first,
 * capped at 10. Text only — images and rich clips are ignored.
 */
class ClipboardStore(context: Context) {
    private val prefs = context.getSharedPreferences("luxkb_clips", Context.MODE_PRIVATE)

    fun get(): List<String> {
        val raw = prefs.getString("clips", "") ?: ""
        if (raw.isEmpty()) return emptyList()
        return raw.split('\u001F').filter { it.isNotEmpty() }
    }

    fun add(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val list = get().toMutableList()
        list.remove(trimmed)
        list.add(0, trimmed)
        prefs.edit().putString("clips", list.take(10).joinToString("\u001F")).apply()
    }
}
