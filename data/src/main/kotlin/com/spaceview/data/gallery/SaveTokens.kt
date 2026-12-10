package com.spaceview.data.gallery

/** The row a save token points at: its id and its `created_at` (both must match, see [GalleryRepository.findSavedId]). */
data class SavedRef(val id: Long, val createdAt: Long)

/**
 * Save token → saved row (2026-12-01 audit item 9). The scan flow keeps a token in its saved state while a save runs;
 * [GalleryRepository.save] records the token with the new row inside the save's transaction. After a process death
 * the flow looks the token up and shows the saved item instead of offering Save again (a duplicate). Kept outside
 * Room so the database schema stays at version 3.
 */
interface SaveTokenStore {
    fun put(token: String, id: Long, createdAt: Long)
    fun get(token: String): SavedRef?
    fun clear()

    /** No tokens (tests and callers that do not need the lookup). */
    object None : SaveTokenStore {
        override fun put(token: String, id: Long, createdAt: Long) = Unit
        override fun get(token: String): SavedRef? = null
        override fun clear() = Unit
    }
}

/**
 * [SaveTokenStore] in a private SharedPreferences file (`shared_prefs/` is not backed up). Writes are synchronous
 * ([android.content.SharedPreferences.Editor.commit]) because the token must be on disk before the row commits.
 * Only the newest [keep] tokens are kept (a token matters only until its scan flow comes back).
 */
@android.annotation.SuppressLint("ApplySharedPref") // deliberate: the token must be durable before the row commits
class PrefsSaveTokenStore(private val prefs: android.content.SharedPreferences, private val keep: Int = MAX_TOKENS) : SaveTokenStore {
    @Synchronized
    override fun put(token: String, id: Long, createdAt: Long) {
        val editor = prefs.edit().putString(token, "$id:$createdAt")
        val old = prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { s -> parse(s) }?.let { k to it } }.filter { it.first != token }
        if (old.size >= keep) old.sortedBy { it.second.createdAt }.take(old.size - keep + 1).forEach { editor.remove(it.first) }
        editor.commit()
    }

    @Synchronized
    override fun get(token: String): SavedRef? = prefs.getString(token, null)?.let { parse(it) }

    @Synchronized
    override fun clear() {
        prefs.edit().clear().commit()
    }

    companion object {
        const val MAX_TOKENS = 32
        private const val FILE = "spaceview_save_tokens"

        fun create(context: android.content.Context): PrefsSaveTokenStore =
            PrefsSaveTokenStore(context.applicationContext.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE))

        /** "id:createdAt" → [SavedRef]; null for anything else. */
        internal fun parse(s: String): SavedRef? {
            val parts = s.split(':')
            if (parts.size != 2) return null
            val id = parts[0].toLongOrNull() ?: return null
            val createdAt = parts[1].toLongOrNull() ?: return null
            return SavedRef(id, createdAt)
        }
    }
}
