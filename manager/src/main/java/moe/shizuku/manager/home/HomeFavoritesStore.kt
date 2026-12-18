package moe.shizuku.manager.home

import android.content.Context

/**
 * Persists user-pinned favorite Home cards (stored as stable card IDs) so favorite tools
 * stay 1-tap accessible at the top of Shizuku Xtra.
 */
object HomeFavoritesStore {

    private const val PREFS_NAME = "shizuku_home_favorites"
    private const val KEY_PINNED_IDS = "pinned_card_ids"

    fun getPinnedIds(context: Context): LinkedHashSet<Long> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PINNED_IDS, "").orEmpty()
        val out = LinkedHashSet<Long>()
        raw.split(',').forEach { token ->
            token.trim().toLongOrNull()?.let { out.add(it) }
        }
        return out
    }

    fun isPinned(context: Context, cardId: Long): Boolean = getPinnedIds(context).contains(cardId)

    /** Toggles pin state and returns true if now pinned, false if unpinned. */
    fun toggle(context: Context, cardId: Long): Boolean {
        val set = getPinnedIds(context)
        val pinned = if (set.contains(cardId)) {
            set.remove(cardId)
            false
        } else {
            set.add(cardId)
            true
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PINNED_IDS, set.joinToString(","))
            .apply()
        return pinned
    }

    fun clearAll(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}
