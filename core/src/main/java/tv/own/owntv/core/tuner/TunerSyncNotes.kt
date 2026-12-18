package tv.own.owntv.core.tuner

import android.content.Context

/**
 * What the last satellite sync found, for the playlist's Info line: how many channels went to the
 * hidden Encrypted category, and for how many the TV gave a description to judge by.
 */
class TunerSyncNotes(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class Note(val encrypted: Int, val described: Int, val channels: Int)

    fun save(sourceId: Long, note: Note) {
        prefs.edit()
            .putInt("enc_$sourceId", note.encrypted)
            .putInt("desc_$sourceId", note.described)
            .putInt("all_$sourceId", note.channels)
            .apply()
    }

    fun get(sourceId: Long): Note? =
        if (!prefs.contains("all_$sourceId")) null
        else Note(prefs.getInt("enc_$sourceId", 0), prefs.getInt("desc_$sourceId", 0), prefs.getInt("all_$sourceId", 0))

    private companion object {
        const val PREFS = "fork_tuner_sync"
    }
}
