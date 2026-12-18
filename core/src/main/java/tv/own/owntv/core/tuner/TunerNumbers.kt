package tv.own.owntv.core.tuner

import android.content.Context

/**
 * The user's own channel numbers for a satellite playlist (BBC One = 1, BBC Two = 2 …), by the
 * channel's stable `remoteId`, so they survive a rescan in the TV's menu. Applied at every sync by
 * [TunerChannelMapping.applyOwnNumbers], which also orders the playlist by them.
 */
class TunerNumbers(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(sourceId: Long): Map<String, Int> =
        prefs.getStringSet(key(sourceId), emptySet()).orEmpty().mapNotNull { entry ->
            val cut = entry.lastIndexOf(SEP)
            if (cut <= 0) null else entry.substring(cut + 1).toIntOrNull()?.let { entry.substring(0, cut) to it }
        }.toMap()

    /** Give [remoteId] [number], or its TV number back when null. A number held by another channel moves here. */
    fun set(sourceId: Long, remoteId: String, number: Int?) {
        val next = get(sourceId).filter { (id, n) -> id != remoteId && n != number }.toMutableMap()
        if (number != null && number > 0) next[remoteId] = number
        prefs.edit().putStringSet(key(sourceId), next.map { (id, n) -> "$id$SEP$n" }.toSet()).apply()
    }

    private fun key(sourceId: Long) = "own_numbers_$sourceId"

    private companion object {
        const val PREFS = "fork_tuner_numbers"
        const val SEP = '='
    }
}
