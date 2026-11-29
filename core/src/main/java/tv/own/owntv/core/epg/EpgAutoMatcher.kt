package tv.own.owntv.core.epg

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tv.own.owntv.core.CorePerf
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.matchName

/** A guide channel proposed for a channel the matcher was not confident enough to link on its own. */
data class AutoMatchSuggestion(
    val channel: ChannelEntity,
    val epgChannelId: String,
    val displayName: String?,
    val score: Double,
    /** False when the winning guide channel has no programmes stored — never auto-applied. */
    val hasProgrammes: Boolean,
)

/** What one auto-match run decided. Presentation is the app's; the decisions are not. */
data class AutoMatchOutcome(
    /** Confident hits, already checked to have programmes: item key → guide channel id. */
    val applied: List<Pair<String, String>>,
    /** Everything the user is asked about, best first. */
    val review: List<AutoMatchSuggestion>,
    /** False when there is no guide data at all — a different message from "nothing matched". */
    val hadCandidates: Boolean,
    /** A confident hit was held back because its guide channel carries no programmes. */
    val withheldForNoProgrammes: Int,
)

/**
 * Matching channels to guide channels by name, in one place.
 *
 * This existed three times — the television's bulk run, the television's single-channel run, and the
 * phone's bulk run — and the three had already drifted apart on which candidates they considered.
 * Presentation stays in each app; the decisions do not.
 *
 * Two of those decisions changed here, and both were previously dishonest:
 *
 * **"Needs a match" means no programmes, not an unknown id.** A channel whose `tvg-id` appears as an
 * empty `<channel>` entry in some feed was treated as already having a working guide, so it was
 * skipped on every run, for ever, while its guide row stayed blank.
 *
 * **A winner with no programmes is never applied silently.** A 0.95 name hit onto a guide channel
 * with nothing scheduled was counted as a success and reported as one, leaving the user with the same
 * empty row and a message saying it had been fixed. It now goes to review with its score, so the
 * choice is the user's.
 */
class EpgAutoMatcher(
    private val channelDao: ChannelDao,
    private val guideCandidates: GuideCandidates,
) {

    /**
     * Match every channel of [playlistIds] that has no working guide.
     *
     * Nothing is persisted here — the caller writes [AutoMatchOutcome.applied], because writing is
     * per-profile and the store is the app's to talk to.
     */
    suspend fun run(
        cust: SectionCustomizations,
        playlistIds: List<Long>,
        maxChannels: Int = MAX_CHANNELS,
        /** Narrows the run to the channels this accepts (the category being viewed); null means every channel. */
        only: ((ChannelEntity) -> Boolean)? = null,
        /** Told how far the scoring has got: (channels scored so far, channels to score). Called off the main thread. */
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): AutoMatchOutcome {
        val startedAt = SystemClock.elapsedRealtime()
        val candidates = guideCandidates.all()
        if (candidates.isEmpty()) {
            return AutoMatchOutcome(emptyList(), emptyList(), hadCandidates = false, withheldForNoProgrammes = 0)
        }
        // Only ids that actually have programmes count as "this channel already has a guide". An id
        // that exists but carries nothing is exactly the case that needs matching.
        val idsWithProgrammes = candidates.filter { it.hasProgrammes }
            .mapTo(HashSet()) { it.epgChannelId.trim().lowercase() }
        val hasProgrammesById = candidates.associate { it.epgChannelId to it.hasProgrammes }
        // Narrowed to a category: the cap applies to that category's channels, not to the first
        // [maxChannels] of the whole lineup. Capping first left a second playlist's channels out
        // entirely once the first passed the cap ("All playlists" with a 20,865-channel playlist first:
        // nothing of the other was ever scored, and the run reported everything as matched).
        val channels = if (only == null) {
            channelDao.allForSources(playlistIds, maxChannels)
        } else {
            buildList {
                var offset = 0
                while (size < maxChannels) {
                    val page = channelDao.allForSourcesPage(playlistIds, SCAN_PAGE, offset)
                    page.filterTo(this, only)
                    if (page.size < SCAN_PAGE) break
                    offset += SCAN_PAGE
                }
            }.take(maxChannels)
        }

        return withContext(Dispatchers.Default) {
            val prepared = prepareWithProgrammesFirst(candidates)
            // Narrow before scoring: the scan is channels × candidates, which is millions of
            // comparisons on a full lineup and minutes of spinner on TV silicon if it runs unfiltered.
            val unmatched = channels.filter { needsMatch(it, cust, idsWithProgrammes) }
            val names = unmatched.map { it.matchName }
            val best = if (onProgress == null) {
                EpgMatcher.bestEpgMatchBulk(names, prepared)
            } else {
                // In slices so progress can be reported between them. A slice is at least as big as the
                // scorer's own parallel threshold, so each one still spreads across the cores.
                val slice = maxOf(MIN_SLICE, names.size / PROGRESS_STEPS)
                val scored = ArrayList<EpgMatcher.Result?>(names.size)
                onProgress(0, names.size)
                for (part in names.chunked(slice)) {
                    scored.addAll(EpgMatcher.bestEpgMatchBulk(part, prepared))
                    onProgress(scored.size, names.size)
                }
                scored
            }

            val applied = mutableListOf<Pair<String, String>>()
            val review = mutableListOf<AutoMatchSuggestion>()
            var withheld = 0
            for ((channel, match) in unmatched.zip(best)) {
                if (match == null) continue
                val hasProgrammes = hasProgrammesById[match.epgChannelId] == true
                val confident = match.score >= EpgMatcher.AUTO_THRESHOLD
                when {
                    confident && hasProgrammes -> applied.add(CustomizeKeys.channel(channel) to match.epgChannelId)
                    // Confident, but the guide channel is empty. Applying it would report a success
                    // the user cannot see, so it is offered instead.
                    confident -> {
                        withheld++
                        review.add(match.toSuggestion(channel, hasProgrammes = false))
                    }
                    else -> review.add(match.toSuggestion(channel, hasProgrammes))
                }
            }
            CorePerf.log {
                "epg_automatch candidates=${candidates.size} withProgrammes=${idsWithProgrammes.size} " +
                    "channels=${channels.size} unmatched=${unmatched.size} " +
                    "applied=${applied.size} review=${review.size} withheld=$withheld " +
                    "totalMs=${SystemClock.elapsedRealtime() - startedAt}"
            }
            AutoMatchOutcome(
                applied = applied,
                review = review.sortedByDescending { it.score },
                hadCandidates = true,
                withheldForNoProgrammes = withheld,
            )
        }
    }

    /**
     * The best guide channel for one channel, for the long-press "Auto-match".
     *
     * Always a suggestion, never applied — a single deliberate action deserves to be confirmed, and
     * [AutoMatchSuggestion.hasProgrammes] tells the caller whether to warn that the guide is empty.
     */
    suspend fun one(channel: ChannelEntity): AutoMatchSuggestion? {
        val candidates = guideCandidates.all()
        if (candidates.isEmpty()) return null
        val hasProgrammesById = candidates.associate { it.epgChannelId to it.hasProgrammes }
        return withContext(Dispatchers.Default) {
            val best = EpgMatcher.bestEpgMatchPrepared(channel.matchName, prepareWithProgrammesFirst(candidates))
            best?.toSuggestion(channel, hasProgrammesById[best.epgChannelId] == true)
        }
    }

    /** Whether there is a guide behind this channel today — matched, or via its own tvg-id. */
    private fun needsMatch(
        channel: ChannelEntity,
        cust: SectionCustomizations,
        idsWithProgrammes: Set<String>,
    ): Boolean {
        val key = CustomizeKeys.channel(channel)
        if (key in cust.hiddenItems) return false
        // Through the resolver, so a match that survived a re-added playlist is not matched again.
        if (cust.epgMatchResolver.epgIdFor(channel) != null) return false
        val tvg = channel.epgChannelId?.trim()?.lowercase()
        return tvg.isNullOrEmpty() || tvg !in idsWithProgrammes
    }

    /**
     * Candidates that carry programmes go first. The scorer keeps the first of equal scores, and feeds
     * often list one channel twice under the same name — once empty — so an empty entry seen first
     * won the tie, was then withheld for having no programmes, and the channel stayed unmatched.
     */
    private fun prepareWithProgrammesFirst(candidates: List<GuideCandidate>) = EpgMatcher.prepare(
        candidates.sortedByDescending { it.hasProgrammes }.map { EpgMatcher.Candidate(it.epgChannelId, it.displayName) },
    )

    private fun EpgMatcher.Result.toSuggestion(channel: ChannelEntity, hasProgrammes: Boolean) =
        AutoMatchSuggestion(
            channel = channel,
            epgChannelId = epgChannelId,
            displayName = displayName,
            score = score,
            hasProgrammes = hasProgrammes,
        )

    private companion object {
        /** Upper bound on channels scanned in one run. Matches what both apps already used. */
        const val MAX_CHANNELS = 20_000
        /** Rows read per page when a run is narrowed to a category (only the matching ones are kept). */
        private const val SCAN_PAGE = 5_000

        /** Smallest slice scored between progress reports; the scorer only goes parallel from 400 names. */
        const val MIN_SLICE = 400

        /** Roughly how many progress updates a big run gives. */
        const val PROGRESS_STEPS = 40
    }
}
