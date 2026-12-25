package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.model.CatalogFacet
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.ChannelList
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.LiveProgrammeEntry
import com.streamhub.tv.core.data.model.MatchupScore
import com.streamhub.tv.core.data.model.MatchupTeam
import com.streamhub.tv.core.data.model.NativeSportsFilters
import com.streamhub.tv.core.data.model.RecordRequest
import com.streamhub.tv.core.data.model.Recording
import com.streamhub.tv.core.data.model.RecordingChange
import com.streamhub.tv.core.data.model.RecordingPlan
import com.streamhub.tv.core.data.model.RecordingRule
import com.streamhub.tv.core.data.model.RecordingRuleCreate
import com.streamhub.tv.core.data.model.RecordingRulesResponse
import com.streamhub.tv.core.data.model.RecordingsResponse
import com.streamhub.tv.core.data.model.SportsChannel
import com.streamhub.tv.core.data.model.SportsChannelsPage
import com.streamhub.tv.core.data.model.SportsEvent
import com.streamhub.tv.core.data.model.SportsEventsPage
import com.streamhub.tv.core.data.model.SportsFeed
import com.streamhub.tv.core.data.model.SportsMatchup
import com.streamhub.tv.core.data.model.SportsRecording
import com.streamhub.tv.core.data.model.SportsRecordingsPage
import com.streamhub.tv.core.data.model.WinProbability
import kotlinx.serialization.json.JsonObject
import java.time.Instant

/** Fictional sports, recordings and rules for the Live TV, Sports and Recordings tests: no real teams, leagues or channels. */
object LiveFixtures {
    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()
    private const val H = 3_600_000L

    fun feed(n: Int, programme: String, start: Long? = null) =
        SportsFeed(programme, "ch:$n", Fixtures.channel(n).name, "src", "Home provider", "eng", true, 100 + n, if (n % 2 == 0) "HD" else null, start?.let(::iso))

    fun events(now: Long): List<SportsEvent> = listOf(
        SportsEvent(
            "e1", "Brookfield Badgers at Lakeview Kestrels", "American football", iso(now - H), iso(now + 2 * H), "live", liveEvidence = true,
            feeds = listOf(feed(3, "p:e1a", now - H), feed(9, "p:e1b", now - H)), away = "Brookfield Badgers", home = "Lakeview Kestrels",
            matchup = SportsMatchup(
                MatchupTeam("Brookfield Badgers", "Badgers", "#8a1c2b", rank = 12, record = "7-2"),
                MatchupTeam("Lakeview Kestrels", "Kestrels", "#1d4f91", record = "6-3", conferenceRecord = "4-1"),
                statusDetail = "3rd · 08:12", score = MatchupScore(21, 17), winProbability = WinProbability(58.0, 42.0, live = true),
            ),
        ),
        SportsEvent("e2", "Harbour City v Northfield Rovers", "Football", iso(now - H / 2), iso(now + H), "live", liveEvidence = false,
            feeds = listOf(feed(3, "p:e2")), home = "Harbour City", away = "Northfield Rovers"),
        SportsEvent("e3", "Summit Open: Round 2", "Golf", iso(now + 2 * H), iso(now + 6 * H), "upcoming", feeds = listOf(feed(9, "p:e3"))),
        SportsEvent(
            "e4", "Copper Valley Miners at Riverside Herons", "American football", iso(now + 4 * H), iso(now + 7 * H), "upcoming",
            feeds = listOf(feed(3, "p:e4", now + 4 * H)), away = "Copper Valley Miners", home = "Riverside Herons",
            matchup = SportsMatchup(
                MatchupTeam("Copper Valley Miners", "Miners", "#c77d1a"), MatchupTeam("Riverside Herons", "Herons", "#2e7d5b", rank = 4),
                winProbability = WinProbability(35.0, 65.0),
            ),
        ),
        SportsEvent("e5", "Midweek Boxing Night", "Combat sports", iso(now + 26 * H), iso(now + 29 * H), "upcoming", feeds = listOf(feed(9, "p:e5"))),
    )

    /** Replays, apart from the games: one on now, two to come (listed out of time order). */
    fun replays(now: Long): List<SportsEvent> = listOf(
        SportsEvent("r2", "Summit Open: Round 1 (Replay)", "Golf", iso(now + 5 * H), iso(now + 7 * H), "upcoming", replay = true, feeds = listOf(feed(9, "p:r2"))),
        SportsEvent("r1", "Lakeview Kestrels at Brookfield Badgers (Replay)", "American football", iso(now - H), iso(now + H), "live", replay = true,
            feeds = listOf(feed(9, "p:r1")), away = "Lakeview Kestrels", home = "Brookfield Badgers"),
        SportsEvent("r3", "Harbour City v Northfield Rovers (Replay)", "Football", iso(now + 3 * H), iso(now + 4 * H), "upcoming", replay = true,
            feeds = listOf(feed(3, "p:r3")), home = "Harbour City", away = "Northfield Rovers"),
    )

    val networks = listOf(
        SportsChannel("ch:3", Fixtures.channel(3).name, 103, group = "Sport", quality = "HD"),
        SportsChannel("ch:9", Fixtures.channel(9).name, 109, group = "Sport"),
    )
    val library = listOf(
        SportsRecording("lib:src:777", "Harbour City season review", "src", "Home library", "Football", "2025-06-01"),
        SportsRecording("raw-title", "Unmatched highlights", "", "Elsewhere", "Golf"),
    )

    fun recordings(now: Long) = listOf(
        Recording("r1", channelId = "ch:2", channelName = Fixtures.channel(2).name, title = "Evening Edition", startsAt = iso(now + H), endsAt = iso(now + 2 * H), state = "scheduled", ruleId = "rule1"),
        Recording("r2", channelId = "ch:5", channelName = Fixtures.channel(5).name, title = "The Long Match", startsAt = iso(now - H / 2), endsAt = iso(now + H / 2), state = "recording", isSport = true),
        Recording("r3", channelId = "ch:4", channelName = Fixtures.channel(4).name, title = "Midweek Cinema", startsAt = iso(now - 30 * H), endsAt = iso(now - 28 * H), state = "done", sizeBytes = 2_400_000_000, hasFile = true),
        Recording("r4", channelId = "ch:6", channelName = Fixtures.channel(6).name, title = "Wild Coasts", startsAt = iso(now - 52 * H), endsAt = iso(now - 51 * H), state = "missed"),
        Recording("r5", channelId = "ch:1", channelName = Fixtures.channel(1).name, title = "Weather Watch", startsAt = iso(now + 3 * H), endsAt = iso(now + 4 * H), state = "scheduled", guideReview = true),
    )
    val rules = listOf(
        RecordingRule("rule1", kind = "series", match = "Evening Edition", channelId = "ch:2", channelName = Fixtures.channel(2).name, newOnly = true),
        RecordingRule("rule2", kind = "team", match = "Lakeview Kestrels", keep = 5),
        RecordingRule("rule3", kind = "keyword", match = "Open", enabled = false),
    )
}

/** Live TV's options, the lineup, Sports and Recordings, in memory; records what was asked. */
class FakeLiveTv(private val now: () -> Long = System::currentTimeMillis) : LiveTvSource {
    var saved = SavedLive(language = "mine")
    val savedLives = mutableListOf<SavedLive>()
    var mine = listOf("eng")
    var languages = listOf(LanguageCount("eng", "English", 40), LanguageCount("spa", "Spanish", 12), LanguageCount("fra", "French", 4))
    /** Groups by country asked: US only some of every region's. */
    var groupsUs = Fixtures.groups.take(3)
    var groupsAll = Fixtures.groups + ChannelGroup("g9", "src", "Regional", 4, false) + ChannelGroup("g10", "src", "North", 2, false, parent = "Regional", path = "Regional/North")
    val favorites = mutableListOf<Pair<String, Boolean>>()
    val lineupChanges = mutableListOf<Pair<String, String>>()
    var resets = 0
    var hidden = mutableListOf(Fixtures.channel(11))
    var entry: LiveProgrammeEntry? = LiveProgrammeEntry(bufferStart = Instant.ofEpochMilli(now() - 1_200_000).toString(), bufferResume = Instant.ofEpochMilli(now() - 300_000).toString())

    override suspend fun savedLive() = saved
    override suspend fun saveLive(value: SavedLive) { saved = value; savedLives += value }
    override suspend fun profileLanguages() = mine
    override suspend fun channelLanguages() = languages
    override suspend fun liveSources() = listOf(LiveSourceChoice("src", "Home provider"), LiveSourceChoice("src2", "Second provider"))
    override suspend fun channelGroups(languages: List<String>?, country: String?, sourceId: String?): List<ChannelGroup> = if (country == "US") groupsUs else groupsAll
    override suspend fun setFavorite(channelId: String, favorite: Boolean) { favorites += channelId to favorite }
    override suspend fun lineup(q: String, offset: Int, limit: Int): ChannelList {
        val all = (1..30).map { Fixtures.channel(it) }.filter { q.isBlank() || it.name.contains(q, true) }
        return ChannelList(channels = all.drop(offset).take(limit), total = all.size)
    }
    override suspend fun hiddenChannels(): List<Channel> = hidden
    override suspend fun changeLineup(channelId: String, action: String) { lineupChanges += channelId to action }
    override suspend fun resetLineup() { resets++ }
    override suspend fun entry(channelId: String, start: String) = entry

    // Recordings.
    var enabled = true
    var recordingList = LiveFixtures.recordings(now()).toMutableList()
    var ruleList = LiveFixtures.rules.toMutableList()
    var plan = RecordingPlan(sourceName = "Home provider", conflictCount = 0, connectionLimit = 2, freeBytes = 400L shl 30, reserveBytes = 20L shl 30, estimatedBytes = 6L shl 30)
    val scheduled = mutableListOf<RecordRequest>()
    val deleted = mutableListOf<String>()
    val created = mutableListOf<RecordingRuleCreate>()
    val patches = mutableListOf<Pair<String, JsonObject>>()
    val changes = mutableListOf<Pair<String, RecordingChange>>()
    var fail: Exception? = null

    override suspend fun recordings() = RecordingsResponse(enabled, true, recordingList)
    override suspend fun rules() = RecordingRulesResponse(enabled, true, ruleList)
    override suspend fun previewRecording(req: RecordRequest) = plan
    override suspend fun schedule(req: RecordRequest): Recording {
        fail?.let { throw it }
        scheduled += req
        return Recording("new", channelId = req.channelId.orEmpty(), title = "Scheduled", startsAt = req.start.orEmpty(), state = "scheduled")
    }
    override suspend fun recordingPlan(id: String) = plan
    override suspend fun changeRecording(id: String, change: RecordingChange): Recording { changes += id to change; return recordingList.first { it.id == id } }
    override suspend fun deleteRecording(id: String) { fail?.let { throw it }; deleted += id; recordingList.removeAll { it.id == id } }
    override suspend fun createRule(rule: RecordingRuleCreate): RecordingRule { created += rule; return RecordingRule("new-rule", kind = rule.kind, match = rule.match) }
    override suspend fun patchRule(id: String, patch: JsonObject): RecordingRule {
        patches += id to patch
        val i = ruleList.indexOfFirst { it.id == id }
        val enabled = (patch["enabled"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull()
        if (i >= 0 && enabled != null) ruleList[i] = ruleList[i].copy(enabled = enabled)
        return ruleList.getOrNull(i) ?: RecordingRule(id)
    }
    override suspend fun deleteRule(id: String) { deleted += id; ruleList.removeAll { it.id == id } }

    // Sports.
    var sports = SavedSports(language = "mine")
    val savedSports = mutableListOf<SavedSports>()
    val eventCalls = mutableListOf<Pair<NativeSportsFilters, String>>()
    /** Each events request's days, offset and limit, in step with [eventCalls]. */
    val eventPages = mutableListOf<Triple<Int, Int, Int>>()
    /** An older hub: it does not know `replays=false` and lists the replays among the games. */
    var oldHub = false
    override suspend fun savedSports() = sports
    override suspend fun saveSports(value: SavedSports) { sports = value; savedSports += value }
    override suspend fun sportsEvents(filters: NativeSportsFilters, date: String, days: Int, offset: Int, limit: Int): SportsEventsPage {
        eventCalls += filters to date
        eventPages += Triple(days, offset, limit)
        val t = now()
        val all = (LiveFixtures.events(t) + LiveFixtures.replays(t)).filter { oldHub || filters.replays || !it.replay }
        var list = all
        if (filters.status == "live") list = list.filter { isLive(it, t) }
        if (filters.status == "replay") list = list.filter { it.replay }
        filters.sport?.let { s -> list = list.filter { it.sport == s } }
        if (filters.query.isNotBlank()) list = list.filter { it.title.contains(filters.query, true) }
        val facets = all.groupBy { it.sport }.map { (k, v) -> CatalogFacet(k, v.size) }
        return SportsEventsPage(events = list.drop(offset).take(limit), total = list.size, sports = facets)
    }
    override suspend fun sportsChannels(language: String?, q: String?, limit: Int) = SportsChannelsPage(LiveFixtures.networks, LiveFixtures.networks.size)
    override suspend fun sportsLibrary(filters: NativeSportsFilters, offset: Int, limit: Int) = SportsRecordingsPage(LiveFixtures.library, LiveFixtures.library.size)
}
