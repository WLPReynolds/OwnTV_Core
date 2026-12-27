package tv.own.owntv.core.tuner

import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import android.util.Log
import androidx.core.content.ContextCompat
import tv.own.owntv.core.R

/**
 * The television's own tuner, through the Android TV framework (TvInputManager + TvProvider).
 *
 * Measured on the Philips 50PUS9005 (Android TV 12): the satellite input is
 * `com.mediatek.tvinput/.dtv.TunerInputService/HW0` with ~580 channels; HW9 is the analogue tuner.
 * The channel table is readable by an ordinary app only with the runtime permission
 * [READ_TV_LISTINGS] — without it a query returns no rows and no error. TvProvider throws
 * SecurityException for any `selection` from a non-system app, so every query here passes
 * `selection = null` and filters in Kotlin.
 */
object TvTuner {
    private const val TAG = "TvTuner"

    const val READ_TV_LISTINGS = "android.permission.READ_TV_LISTINGS"

    /** A tuner input the TV offers, with how many channels it has (0 when the permission is missing). */
    data class Input(val id: String, val label: String, val channelCount: Int)

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, READ_TV_LISTINGS) == PackageManager.PERMISSION_GRANTED

    /** Whether this device has a built-in tuner at all (any TYPE_TUNER input). Needs no permission. */
    fun hasTuner(context: Context): Boolean = tunerInputIds(context).isNotEmpty()

    /** Whether this device has the tuner input [inputId] (a satellite playlist's `url`). Needs no permission. */
    fun hasInput(context: Context, inputId: String): Boolean = tunerInputIds(context).any { it.first == inputId }

    private fun tunerInputIds(context: Context): List<Pair<String, String>> = runCatching {
        val manager = context.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager ?: return emptyList()
        manager.tvInputList
            .filter { it.type == TvInputInfo.TYPE_TUNER }
            .map { it.id to (it.loadLabel(context)?.toString()?.takeIf { l -> l.isNotBlank() } ?: it.id) }
    }.onFailure { Log.w(TAG, "tuner inputs unavailable: ${it.message}") }.getOrDefault(emptyList())

    /** Every tuner input with its channel count, most channels first (satellite HW0 before analogue HW9). */
    fun tunerInputs(context: Context): List<Input> =
        tunerInputIds(context).map { (id, label) -> Input(id, label, countChannels(context, id)) }
            .sortedByDescending { it.channelCount }
            .also { list -> Log.i(TAG, "tuner inputs: " + list.joinToString { "${it.id}=${it.channelCount}" }) }

    /** The input to use: the tuner with the most channels, or null when no tuner has any. */
    fun bestInput(context: Context): Input? = tunerInputs(context).firstOrNull { it.channelCount > 0 }

    private fun countChannels(context: Context, inputId: String): Int = runCatching {
        context.contentResolver.query(
            TvContract.buildChannelsUriForInput(inputId),
            arrayOf(TvContract.Channels._ID, TvContract.Channels.COLUMN_INPUT_ID),
            null, null, null,
        )?.use { c ->
            val input = c.getColumnIndex(TvContract.Channels.COLUMN_INPUT_ID)
            var n = 0
            while (c.moveToNext()) if (input < 0 || c.getString(input) == inputId) n++
            n
        } ?: 0
    }.onFailure { Log.w(TAG, "channel count for $inputId failed: ${it.message}") }.getOrDefault(0)

    /** Why the channel list could not be read — the message is shown to the user as it is. */
    class Unavailable(message: String) : Exception(message)

    /**
     * Every row the provider returns for [inputId]. Throws [Unavailable] with a sentence for the user
     * when the permission is missing or the list is empty.
     */
    fun readChannels(context: Context, inputId: String): List<TunerChannelRow> {
        if (!hasPermission(context)) {
            throw Unavailable(context.getString(R.string.fork_tuner_error_permission))
        }
        val rows = ArrayList<TunerChannelRow>()
        context.contentResolver.query(TvContract.buildChannelsUriForInput(inputId), null, null, null, null)?.use { c ->
            val col = Columns(c)
            while (c.moveToNext()) rows += col.read(c)
        }
        if (rows.isEmpty()) {
            throw Unavailable(context.getString(R.string.fork_tuner_error_no_channels))
        }
        // The description marks a pay channel ("Scrambled;0"). The whole-list query may leave it out
        // (one channel's own row has it): read it from each channel's row when the list gave none.
        if (rows.none { it.inputId == inputId && !it.description.isNullOrEmpty() }) {
            return rows.map { row ->
                if (row.inputId != inputId) row
                else row.copy(description = runCatching { describe(context, row.id) }.getOrNull())
            }
        }
        return rows
    }

    /** One channel's description, read from its own row. */
    private fun describe(context: Context, id: Long): String? =
        context.contentResolver.query(
            android.net.Uri.parse(TunerChannelMapping.channelUri(id)), null, null, null, null,
        )?.use { c ->
            val i = c.getColumnIndex(TvContract.Channels.COLUMN_DESCRIPTION)
            if (i >= 0 && c.moveToFirst() && !c.isNull(i)) c.getString(i) else null
        }

    /** Column indexes looked up once; -1 for a column this TV's provider does not have. */
    private class Columns(c: Cursor) {
        val id = c.getColumnIndex(TvContract.Channels._ID)
        val input = c.getColumnIndex(TvContract.Channels.COLUMN_INPUT_ID)
        val name = c.getColumnIndex(TvContract.Channels.COLUMN_DISPLAY_NAME)
        val number = c.getColumnIndex(TvContract.Channels.COLUMN_DISPLAY_NUMBER)
        val onid = c.getColumnIndex(TvContract.Channels.COLUMN_ORIGINAL_NETWORK_ID)
        val tsid = c.getColumnIndex(TvContract.Channels.COLUMN_TRANSPORT_STREAM_ID)
        val sid = c.getColumnIndex(TvContract.Channels.COLUMN_SERVICE_ID)
        val serviceType = c.getColumnIndex(TvContract.Channels.COLUMN_SERVICE_TYPE)
        val browsable = c.getColumnIndex(TvContract.Channels.COLUMN_BROWSABLE)

        // By name: the constant is newer than this module's minSdk, and older providers lack the column.
        val scrambled = c.getColumnIndex("scrambled")
        val description = c.getColumnIndex(TvContract.Channels.COLUMN_DESCRIPTION)

        fun read(c: Cursor) = TunerChannelRow(
            id = c.getLong(id),
            inputId = str(c, input),
            displayName = str(c, name),
            displayNumber = str(c, number),
            originalNetworkId = int(c, onid),
            transportStreamId = int(c, tsid),
            serviceId = int(c, sid),
            serviceType = str(c, serviceType),
            // A provider without the column lists every channel as browsable.
            browsable = int(c, browsable)?.let { it != 0 } ?: true,
            scrambled = int(c, scrambled)?.let { it != 0 },
            description = str(c, description),
        )

        private fun str(c: Cursor, i: Int): String? = if (i < 0 || c.isNull(i)) null else c.getString(i)
        private fun int(c: Cursor, i: Int): Int? = if (i < 0 || c.isNull(i)) null else c.getInt(i)
    }
}
