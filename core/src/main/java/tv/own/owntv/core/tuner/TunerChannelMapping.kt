package tv.own.owntv.core.tuner

/**
 * One row of the television's channel table (`content://android.media.tv/channel`), as read by
 * [TvTuner.readChannels]. Plain data so the mapping below can be unit-tested without a TV.
 */
data class TunerChannelRow(
    /** The provider's `_id`. Changes after a rescan, so it is never used as the channel's identity. */
    val id: Long,
    val inputId: String?,
    val displayName: String?,
    val displayNumber: String?,
    val originalNetworkId: Int?,
    val transportStreamId: Int?,
    val serviceId: Int?,
    /** `SERVICE_TYPE_AUDIO_VIDEO`, `SERVICE_TYPE_AUDIO` or `SERVICE_TYPE_OTHER`. */
    val serviceType: String?,
    val browsable: Boolean,
    /** The `scrambled` column: null when the TV does not fill it. */
    val scrambled: Boolean?,
    /**
     * The `description` column. This TV's input (MediaTek) writes `Scrambled;0` there for a pay
     * channel and `;0` for a free one, while leaving `scrambled` at 0 for both.
     */
    val description: String? = null,
)

/** What a [TunerChannelRow] becomes in the app's channel list. */
data class TunerChannel(
    /** Stable across rescans: `dvb:<onid>.<tsid>.<sid>`, or `num:<number>|<name>` when the DVB ids are missing. */
    val remoteId: String,
    val name: String,
    val number: Int?,
    val streamUrl: String,
    val category: TunerCategory,
    val sortOrder: Int,
)

/**
 * The categories a satellite playlist gets. [OTHER] is hidden by default (numeric names and data
 * services). Their names are string resources, given by the syncer.
 */
enum class TunerCategory(val remoteId: String) {
    TV("tv"),
    RADIO("radio"),
    OTHER("other"),

    /** Pay channels the TV marks scrambled (no viewing card in the TV): hidden by default. */
    ENCRYPTED("encrypted"),
}

/** How many rows were left out, and why — logged after every satellite sync. */
data class TunerMappingReport(
    val read: Int,
    val notBrowsable: Int,
    val scrambled: Int,
    val nameless: Int,
    val otherInput: Int,
    /** Rows keyed by DVB ids; the rest fell back to number + name. */
    val dvbKeyed: Int,
    /** How many rows the TV gave a `scrambled` value for (0 = the TV does not fill the column). */
    val scrambledKnown: Int,
    /** Channels the TV's description marks scrambled (put in the hidden Encrypted category). */
    val encrypted: Int = 0,
    /** Kept channels the TV gave any description for. */
    val described: Int = 0,
)

object TunerChannelMapping {

    /** The start of a channel key built from DVB ids (see [dvbKey]). */
    const val DVB_PREFIX = "dvb:"

    const val SERVICE_TYPE_AUDIO = "SERVICE_TYPE_AUDIO"
    const val SERVICE_TYPE_OTHER = "SERVICE_TYPE_OTHER"
    const val SCRAMBLED_MARK = "Scrambled"

    /** The provider's channel address, which `TvView.tune` takes. */
    fun channelUri(id: Long): String = "content://android.media.tv/channel/$id"

    /**
     * The channels of [inputId] the user should see, in number order.
     *
     * Left out: rows of another input (the provider also lists Philips' streaming channels and
     * preview rows), rows the TV marks not browsable (hidden in the Philips channel list), scrambled
     * (encrypted) channels when the TV says so, and rows with no name.
     */
    fun map(inputId: String, rows: List<TunerChannelRow>): Pair<List<TunerChannel>, TunerMappingReport> {
        var otherInput = 0
        var notBrowsable = 0
        var scrambled = 0
        var nameless = 0
        var dvbKeyed = 0
        val kept = ArrayList<TunerChannelRow>(rows.size)
        for (row in rows) {
            when {
                row.inputId != inputId -> otherInput++
                !row.browsable -> notBrowsable++
                row.scrambled == true -> scrambled++
                row.displayName.isNullOrBlank() -> nameless++
                else -> kept += row
            }
        }
        // Number order, as on the TV's own list; channels without a number after, by name.
        val ordered = kept.sortedWith(
            compareBy<TunerChannelRow>({ parseNumber(it.displayNumber) ?: Int.MAX_VALUE }, { it.displayName.orEmpty().lowercase() }),
        )
        val keyCounts = HashMap<String, Int>()
        val channels = ordered.mapIndexed { index, row ->
            val name = row.displayName!!.trim()
            val dvb = dvbKey(row)
            if (dvb != null) dvbKeyed++
            val base = dvb ?: "num:${row.displayNumber?.trim().orEmpty()}|$name"
            // A duplicate key (the same service listed twice) gets a stable #n suffix in list order.
            val seen = keyCounts.merge(base, 1, Int::plus)!!
            TunerChannel(
                remoteId = if (seen == 1) base else "$base#$seen",
                name = name,
                number = parseNumber(row.displayNumber),
                streamUrl = channelUri(row.id),
                category = if (isEncrypted(row)) TunerCategory.ENCRYPTED else categoryOf(row.serviceType, name),
                sortOrder = index,
            )
        }
        return channels to TunerMappingReport(
            read = rows.size,
            notBrowsable = notBrowsable,
            scrambled = scrambled,
            nameless = nameless,
            otherInput = otherInput,
            dvbKeyed = dvbKeyed,
            scrambledKnown = rows.count { it.inputId == inputId && it.scrambled != null },
            encrypted = channels.count { it.category == TunerCategory.ENCRYPTED },
            described = kept.count { !it.description.isNullOrEmpty() },
        )
    }

    /** Whether the TV's description marks the channel scrambled ("Scrambled;0"; a free one has ";0"). */
    fun isEncrypted(row: TunerChannelRow): Boolean =
        row.description?.substringBefore(';')?.trim().equals(SCRAMBLED_MARK, ignoreCase = true)

    /** `dvb:<onid>.<tsid>.<sid>` when the TV filled all three (a service id of 0 is not a real service). */
    fun dvbKey(row: TunerChannelRow): String? {
        val onid = row.originalNetworkId ?: return null
        val tsid = row.transportStreamId ?: return null
        val sid = row.serviceId?.takeIf { it > 0 } ?: return null
        return "dvb:$onid.$tsid.$sid"
    }

    fun categoryOf(serviceType: String?, name: String): TunerCategory = when {
        serviceType == SERVICE_TYPE_AUDIO -> TunerCategory.RADIO
        serviceType == SERVICE_TYPE_OTHER -> TunerCategory.OTHER
        // Rows named only by a number ("50265") are services with no name to show.
        name.all { it.isDigit() } -> TunerCategory.OTHER
        else -> TunerCategory.TV
    }


    /**
     * The user's own numbers ([own], by remoteId) over the TV's: an own-numbered channel takes its
     * number; any other channel keeps the TV's unless an own number already uses it (or it has none),
     * and then goes after the highest number. The list is ordered by the result, then by name.
     */
    fun applyOwnNumbers(channels: List<TunerChannel>, own: Map<String, Int>): List<TunerChannel> {
        if (own.isEmpty()) return channels
        val taken = own.values.toHashSet()
        var next = maxOf(channels.maxOfOrNull { it.number ?: 0 } ?: 0, taken.maxOrNull() ?: 0)
        return channels
            .map { ch ->
                val mine = own[ch.remoteId]
                when {
                    mine != null -> ch.copy(number = mine)
                    ch.number != null && ch.number !in taken -> ch
                    else -> ch.copy(number = ++next)
                }
            }
            .sortedWith(compareBy<TunerChannel> { it.number ?: Int.MAX_VALUE }.thenBy { it.name.lowercase() })
            .mapIndexed { i, ch -> ch.copy(sortOrder = i) }
    }

    /** "101" → 101. Anything else ("1-1", blank) has no whole-number position. */
    fun parseNumber(displayNumber: String?): Int? = displayNumber?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
}
