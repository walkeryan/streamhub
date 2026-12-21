package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.ChannelList
import com.streamhub.tv.core.data.model.Favorite
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.LineupChange
import com.streamhub.tv.core.data.model.LiveProgrammeEntry
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.NativeSportsFilters
import com.streamhub.tv.core.data.model.RecordRequest
import com.streamhub.tv.core.data.model.Recording
import com.streamhub.tv.core.data.model.RecordingChange
import com.streamhub.tv.core.data.model.RecordingPlan
import com.streamhub.tv.core.data.model.RecordingRule
import com.streamhub.tv.core.data.model.RecordingRuleCreate
import com.streamhub.tv.core.data.model.RecordingRulesResponse
import com.streamhub.tv.core.data.model.RecordingsResponse
import com.streamhub.tv.core.data.model.SourceType
import com.streamhub.tv.core.data.model.SportsChannelsPage
import com.streamhub.tv.core.data.model.SportsEventsPage
import com.streamhub.tv.core.data.model.SportsRecordingsPage
import com.streamhub.tv.core.data.repo.ProfileFilterStore
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Live TV's Options as the web app keeps them (profile prefs `liveFilters.v1`): [language] is `mine`,
 * `all` or a code; [country] `US`, `all` or `und`; [group] a ChannelGroup id; [source] a source id.
 * Blank means none.
 */
data class SavedLive(
    val language: String = "mine",
    val country: String = "US",
    val group: String = "",
    val source: String = "",
    val favorites: Boolean = false,
)

/** The Sports screen's saved choices (profile prefs `sportsFilters.v1`): a language (`mine`, `all`, a code) and a sport. */
data class SavedSports(val language: String = "mine", val sport: String = "")

/** A source of live channels Options can narrow to. */
data class LiveSourceChoice(val id: String, val name: String)

/**
 * What Live TV's options, the channel lineup, Sports and Recordings read and change, over the hub
 * API; faked in tests. Separate from [BrowseSource] so the browsing screens each keep their own.
 */
interface LiveTvSource {
    // ---- Live TV ----
    suspend fun savedLive(): SavedLive = SavedLive()
    suspend fun saveLive(value: SavedLive) {}
    /** The profile's own languages (codes): "My languages". */
    suspend fun profileLanguages(): List<String> = emptyList()
    suspend fun channelLanguages(): List<LanguageCount> = emptyList()
    suspend fun liveSources(): List<LiveSourceChoice> = emptyList()
    /** Every group of the scope, children included, hidden ones left out. */
    suspend fun channelGroups(languages: List<String>?, country: String?, sourceId: String?): List<ChannelGroup> = emptyList()
    suspend fun setFavorite(channelId: String, favorite: Boolean) {}
    /** The lineup editor's visible channels: every language, in this profile's order. */
    suspend fun lineup(q: String, offset: Int, limit: Int): ChannelList = ChannelList()
    suspend fun hiddenChannels(): List<Channel> = emptyList()
    suspend fun changeLineup(channelId: String, action: String) {}
    suspend fun resetLineup() {}
    /** Start over / Resume for a programme on now; null where the server has neither. */
    suspend fun entry(channelId: String, start: String): LiveProgrammeEntry? = null

    // ---- Recordings ----
    suspend fun recordings(): RecordingsResponse = RecordingsResponse()
    suspend fun rules(): RecordingRulesResponse = RecordingRulesResponse()
    suspend fun previewRecording(req: RecordRequest): RecordingPlan = RecordingPlan()
    suspend fun schedule(req: RecordRequest): Recording = throw UnsupportedOperationException()
    suspend fun recordingPlan(id: String): RecordingPlan = RecordingPlan()
    suspend fun changeRecording(id: String, change: RecordingChange): Recording = throw UnsupportedOperationException()
    suspend fun deleteRecording(id: String) {}
    suspend fun createRule(rule: RecordingRuleCreate): RecordingRule = throw UnsupportedOperationException()
    suspend fun patchRule(id: String, patch: JsonObject): RecordingRule = throw UnsupportedOperationException()
    suspend fun deleteRule(id: String) {}

    // ---- Sports ----
    suspend fun savedSports(): SavedSports = SavedSports()
    suspend fun saveSports(value: SavedSports) {}
    /** GET /sports/events for [days] days from [date], days being this TV's own. */
    suspend fun sportsEvents(filters: NativeSportsFilters, date: String, days: Int, offset: Int, limit: Int): SportsEventsPage = SportsEventsPage()
    suspend fun sportsChannels(language: String?, q: String?, limit: Int): SportsChannelsPage = SportsChannelsPage()
    suspend fun sportsLibrary(filters: NativeSportsFilters, offset: Int, limit: Int): SportsRecordingsPage = SportsRecordingsPage()
}

/** Nothing to show: the screens draw empty (previews, and tests that do not need it). */
object NoLiveTv : LiveTvSource

/** `liveFilters.v1` as the web app writes it; anything unreadable is the defaults. */
internal fun savedLiveOf(raw: JsonObject?): SavedLive {
    if (raw == null) return SavedLive()
    fun str(k: String, max: Int) = (raw[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.length <= max }
    val country = str("country", 8)?.takeIf { it in setOf("US", "all", "und") } ?: "US"
    return SavedLive(
        language = str("language", 256) ?: "mine",
        country = country,
        group = str("group", 512).orEmpty(),
        source = str("source", 256).orEmpty(),
        favorites = (raw["favorites"] as? JsonPrimitive)?.booleanOrNull ?: false,
    )
}

internal fun SavedLive.toJson(): JsonObject = buildJsonObject {
    put("language", language); put("country", country); put("group", group); put("source", source); put("favorites", favorites)
}

internal fun savedSportsOf(raw: JsonObject?): SavedSports {
    if (raw == null) return SavedSports()
    fun str(k: String) = (raw[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.length <= 256 }
    return SavedSports(language = str("language") ?: "mine", sport = str("sport").orEmpty())
}

internal fun SavedSports.toJson(): JsonObject = buildJsonObject { put("language", language); put("sport", sport) }

/**
 * A saved language as the server's `language` parameter: `mine` is the profile's own (all when it
 * has none), `all` and blank every language, else the codes. Null is never returned: the screens
 * always say which.
 */
fun languagesOf(saved: String, mine: List<String>): List<String> = when (saved) {
    "mine" -> mine
    "all", "" -> emptyList()
    else -> saved.split(',').map(String::trim).filter(String::isNotEmpty)
}

/** The same as one query value (`all` for every language). */
fun languageParam(saved: String, mine: List<String>): String = languagesOf(saved, mine).joinToString(",").ifEmpty { "all" }

@Singleton
class LiveTvRepository @Inject constructor(
    private val api: StreamHubApi,
    private val sessions: SessionStore,
    private val prefs: ProfileFilterStore,
) : LiveTvSource {
    private suspend fun profileId(): String? = sessions.current().profile?.id

    private suspend fun pref(key: String): JsonObject? {
        val id = profileId() ?: return null
        return prefs.read(id, key) as? JsonObject
    }

    override suspend fun savedLive(): SavedLive = savedLiveOf(pref("liveFilters.v1")).let {
        // A profile without languages of its own starts on every language, as the web app does.
        if (it.language == "mine" && profileLanguages().isEmpty() && pref("liveFilters.v1") == null) it.copy(language = "all") else it
    }
    override suspend fun saveLive(value: SavedLive) { profileId()?.let { prefs.write(it, "liveFilters.v1", value.toJson()) } }
    override suspend fun profileLanguages(): List<String> = sessions.current().profile?.languages.orEmpty()
    override suspend fun channelLanguages(): List<LanguageCount> = api.channelLanguages()
    override suspend fun liveSources(): List<LiveSourceChoice> =
        api.sources().filter { it.type == SourceType.M3U || it.type == SourceType.XTREAM }.map { LiveSourceChoice(it.id, it.name) }
    override suspend fun channelGroups(languages: List<String>?, country: String?, sourceId: String?): List<ChannelGroup> =
        api.channelGroups(languages, null, country).filter { !it.hidden && (sourceId == null || it.sourceId == sourceId) }
    override suspend fun setFavorite(channelId: String, favorite: Boolean) {
        if (favorite) api.addFavorite(Favorite(MediaKind.CHANNEL, channelId)) else api.removeFavorite(MediaKind.CHANNEL, channelId)
    }
    override suspend fun lineup(q: String, offset: Int, limit: Int): ChannelList =
        api.channels(languages = emptyList(), q = q.trim().take(200).ifBlank { null }, limit = limit, offset = offset)
    override suspend fun hiddenChannels(): List<Channel> = api.hiddenChannels()
    override suspend fun changeLineup(channelId: String, action: String) = api.changeLineup(LineupChange(channelId, action))
    override suspend fun resetLineup() = api.resetLineup()
    override suspend fun entry(channelId: String, start: String): LiveProgrammeEntry? = api.channelEntry(channelId, start)

    override suspend fun recordings(): RecordingsResponse = api.recordings()
    override suspend fun rules(): RecordingRulesResponse = api.recordingRules()
    override suspend fun previewRecording(req: RecordRequest): RecordingPlan = api.previewRecording(req)
    override suspend fun schedule(req: RecordRequest): Recording = api.record(req)
    override suspend fun recordingPlan(id: String): RecordingPlan = api.recordingPlan(id)
    override suspend fun changeRecording(id: String, change: RecordingChange): Recording = api.changeRecording(id, change)
    override suspend fun deleteRecording(id: String) = api.deleteRecording(id)
    override suspend fun createRule(rule: RecordingRuleCreate): RecordingRule = api.createRecordingRule(rule)
    override suspend fun patchRule(id: String, patch: JsonObject): RecordingRule = api.patchRecordingRule(id, patch)
    override suspend fun deleteRule(id: String) = api.deleteRecordingRule(id)

    override suspend fun savedSports(): SavedSports = savedSportsOf(pref("sportsFilters.v1")).let {
        if (pref("sportsFilters.v1") == null && profileLanguages().isEmpty()) it.copy(language = "eng") else it
    }
    override suspend fun saveSports(value: SavedSports) { profileId()?.let { prefs.write(it, "sportsFilters.v1", value.toJson()) } }
    override suspend fun sportsEvents(filters: NativeSportsFilters, date: String, days: Int, offset: Int, limit: Int): SportsEventsPage =
        api.sportsEvents(filters, date, days, TimeZone.getDefault().id, offset, limit)
    override suspend fun sportsChannels(language: String?, q: String?, limit: Int): SportsChannelsPage = api.sportsChannels(language, q, limit)
    override suspend fun sportsLibrary(filters: NativeSportsFilters, offset: Int, limit: Int): SportsRecordingsPage = api.sportsRecordings(filters, offset, limit)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class LiveTvModule {
    @Binds abstract fun liveTv(repo: LiveTvRepository): LiveTvSource
}
