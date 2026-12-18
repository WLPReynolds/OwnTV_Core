package tv.own.owntv.core.sync

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import tv.own.owntv.core.R
import tv.own.owntv.core.customize.ChannelNameCleanup
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.parser.XtCategory
import tv.own.owntv.core.tuner.TunerCategory
import tv.own.owntv.core.tuner.TunerChannelMapping
import tv.own.owntv.core.tuner.TunerNumbers
import tv.own.owntv.core.tuner.TunerSyncNotes
import tv.own.owntv.core.tuner.TvTuner

/**
 * The TV's built-in tuner as a live-only playlist ([tv.own.owntv.core.model.SourceType.TUNER]).
 *
 * Modelled on [M3uSyncer]'s stable re-sync: each channel's `remoteId` is its DVB triplet
 * (`original_network_id.transport_stream_id.service_id`), so a rescan in the Philips menu — which
 * renumbers the provider's `_id`s — keeps the app's channel ids, and with them favourites and history.
 * The `_id` only lives in `streamUrl` (`content://android.media.tv/channel/<_id>`), which a re-sync
 * updates. About 580 small rows, so the whole list is read and written in one pass.
 */
internal class TunerSyncer(
    private val context: Context,
    private val support: SyncSupport,
) {
    suspend fun sync(s: SourceEntity, progress: SyncCounters, stats: SyncStatsCollector) {
        val ctx = currentCoroutineContext()
        progress.update(SyncPhase.LIVE, 0)
        val rows = TvTuner.readChannels(context, s.url)
        val (mapped, report) = TunerChannelMapping.map(s.url, rows)
        TunerSyncNotes(context).save(s.id, TunerSyncNotes.Note(report.encrypted, report.described, mapped.size))
        // The user's own numbers (Set number), over the TV's, and the order with them.
        val channels = TunerChannelMapping.applyOwnNumbers(mapped, TunerNumbers(context).get(s.id))
        Log.i(
            TAG,
            "tuner read sourceId=${s.id} input=${s.url} rows=${report.read} kept=${channels.size} " +
                "otherInput=${report.otherInput} notBrowsable=${report.notBrowsable} scrambled=${report.scrambled} " +
                "nameless=${report.nameless} dvbKeyed=${report.dvbKeyed} scrambledKnown=${report.scrambledKnown} encrypted=${report.encrypted} described=${report.described}",
        )
        if (channels.isEmpty()) {
            throw TvTuner.Unavailable(context.getString(R.string.fork_tuner_error_nothing_to_show))
        }
        ctx.ensureActive()

        // Categories: the three fixed ones that have channels, in a fixed order. "Other services"
        // (numeric names, data services) starts hidden the first time it appears.
        val used = channels.map { it.category }.toSet()
        val known = support.categoryRemoteIds(s.id, MediaType.LIVE)
        val hadOther = TunerCategory.OTHER.remoteId in known
        val hadEncrypted = TunerCategory.ENCRYPTED.remoteId in known
        val categories = support.refreshCategories(
            s,
            MediaType.LIVE,
            TunerCategory.entries.filter { it in used }.map { XtCategory(it.remoteId, context.getString(labelOf(it))) },
            stats,
        )
        if (!hadOther && TunerCategory.OTHER in used) {
            support.hideCategoryEverywhere(s.id, MediaType.LIVE, TunerCategory.OTHER.remoteId)
        }
        // Pay channels start hidden too; Customise shows them again if one turns out to be free.
        if (!hadEncrypted && TunerCategory.ENCRYPTED in used) {
            support.hideCategoryEverywhere(s.id, MediaType.LIVE, TunerCategory.ENCRYPTED.remoteId)
        }

        val entities = channels.map { ch ->
            ChannelNameCleanup.apply(
                s,
                ChannelEntity(
                    sourceId = s.id,
                    categoryId = categories.idsByRemoteId[ch.category.remoteId],
                    name = ch.name,
                    streamUrl = ch.streamUrl,
                    number = ch.number,
                    remoteId = ch.remoteId,
                    sortOrder = ch.sortOrder,
                ),
            )
        }
        ctx.ensureActive()
        val stored = support.channelAdapter.loadHashes(s.id)
            .let { list -> StoredRows(list.associateBy({ it.remoteId }, { StoredRow(it.id, it.contentHash, it.sortOrder) })) }
        val upsert = support.upsertStable(entities, CompletableDeferred(stored), support.channelAdapter)
        Log.i(
            TAG,
            "tuner upsert sourceId=${s.id} inserted=${upsert.inserted} updated=${upsert.updated} skipped=${upsert.skippedUnchanged}",
        )
        progress.update(SyncPhase.LIVE, entities.size)

        support.pruneRemoteIds(
            "Satellite",
            s.id,
            entities.mapNotNullTo(HashSet()) { it.remoteId },
            stats,
            support.channelAdapter.remoteIdsForSource,
            support.channelAdapter.deleteByRemoteIds,
        )
        support.pruneCategories(s.id, MediaType.LIVE, categories.seenRemoteIds, "Satellite", stats)
    }

    private fun labelOf(category: TunerCategory): Int = when (category) {
        TunerCategory.TV -> R.string.fork_tuner_category_tv
        TunerCategory.RADIO -> R.string.fork_tuner_category_radio
        TunerCategory.OTHER -> R.string.fork_tuner_category_other
        TunerCategory.ENCRYPTED -> R.string.fork_tuner_category_encrypted
    }

    private companion object {
        const val TAG = "TunerSyncer"
    }
}
