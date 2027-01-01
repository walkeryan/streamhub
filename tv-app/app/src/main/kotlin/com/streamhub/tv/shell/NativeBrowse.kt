package com.streamhub.tv.shell

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.auth.SessionStore
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import com.streamhub.tv.core.data.model.Favorite
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.repo.ChannelListCache
import com.streamhub.tv.core.data.repo.MeRepository
import com.streamhub.tv.core.data.repo.PlaybackCoordinator
import com.streamhub.tv.core.data.repo.MeState
import com.streamhub.tv.feature.browse.BrowseAccess
import com.streamhub.tv.feature.browse.BrowsePeople
import com.streamhub.tv.feature.browse.BrowseRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private val Context.shellPrefs: DataStore<Preferences> by preferencesDataStore("shell_prefs")

/**
 * Native browsing is on for every TV, new installs and existing ones alike, unless the person turned
 * it off themselves in TV settings.
 *
 * Up to 1.7 the setting was stored the first time it was read (off for an install that already had a
 * server), so a stored value alone does not say whether anyone chose it. From 1.8 a choice made in TV
 * settings is marked as one ([explicit]); only that is respected, everything else browses natively.
 */
fun nativeBrowseOn(stored: Boolean?, explicit: Boolean): Boolean = if (explicit && stored != null) stored else true

/**
 * Whether phones may control this TV for a person. On unless that person turned it off here: a phone
 * still has to be allowed on the TV the first time it connects. Up to 1.13.0 the value was stored off
 * the first time it was read, so a stored value alone is no choice; from 1.13.1 a change made in
 * "Phone control" is marked as one ([explicit]) and only that is respected.
 */
fun phoneControlOn(stored: Boolean?, explicit: Boolean): Boolean = if (explicit && stored != null) stored else true

/** The shell's own settings: native browsing, and per person whether phones may control this TV. */
@Singleton
class ShellPrefs @Inject constructor(@ApplicationContext private val context: Context) {
    private val nativeKey = booleanPreferencesKey("native_browse")
    /** Set when the person changes native browsing in TV settings (1.8 on). */
    private val nativeChosenKey = booleanPreferencesKey("native_browse_chosen")
    private fun phoneKey(profile: String) = booleanPreferencesKey("phone_control.$profile")
    /** Set when the person changes phone control on this TV (1.13.1 on). */
    private fun phoneChosenKey(profile: String) = booleanPreferencesKey("phone_control_chosen.$profile")

    /** Native browsing on or off (see [nativeBrowseOn]). */
    val nativeBrowse: Flow<Boolean> = context.shellPrefs.data
        .map { nativeBrowseOn(it[nativeKey], it[nativeChosenKey] == true) }
        .distinctUntilChanged()

    /** The person's own choice, from TV settings. */
    suspend fun setNativeBrowse(on: Boolean) { context.shellPrefs.edit { it[nativeKey] = on; it[nativeChosenKey] = true } }

    /** Phone control for [profile] on this TV (see [phoneControlOn]). */
    fun phoneControl(profile: String): Flow<Boolean> = context.shellPrefs.data.map { phoneControlOn(it[phoneKey(profile)], it[phoneChosenKey(profile)] == true) }
    /** The person's own choice, from "Phone control". */
    suspend fun setPhoneControl(profile: String, on: Boolean) { context.shellPrefs.edit { it[phoneKey(profile)] = on; it[phoneChosenKey(profile)] = true } }
}

/**
 * What follows when the stored session names someone else (a switch in the web app, on the native
 * "Who's watching?", or a sign-in as another person): browsing starts again for them ([people]) and
 * what the app kept for the person before goes. A switch made on the native "Who's watching?" did
 * the second part already (UserSwitchRepository); a switch made in the web app did not, so their
 * Home, their channel list and what they were allowed to do stayed until something asked again.
 */
class PersonChange(
    private val people: BrowsePeople,
    /** Drops what was read for the person before. Runs at once, before the next frame is drawn. */
    private val forgetBrowsing: () -> Unit,
    /** What may take a moment: the player of the person before is stopped, /auth/me is read again. */
    private val after: () -> Unit,
) {
    /** [person] (server and person) is in the stored session now. True when that is someone else than before. */
    fun watching(person: String?): Boolean {
        if (!people.show(person)) return false
        forgetBrowsing()
        after()
        return true
    }
}

/** Native browsing's link to the rest of the app: the setting, who is browsing, My List, phone control. */
@HiltViewModel
class NativeBrowseViewModel @Inject constructor(
    private val prefs: ShellPrefs,
    private val sessions: SessionStore,
    private val me: MeRepository,
    private val api: StreamHubApi,
    private val browse: BrowseRepository,
    private val channels: ChannelListCache,
    private val playback: PlaybackCoordinator,
) : ViewModel() {
    /** Null until the setting has been read. */
    val enabled: StateFlow<Boolean?> = prefs.nativeBrowse.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The profile browsing now; a change (a switch in the web app) re-reads every native screen. */
    val profileId: StateFlow<String?> = sessions.session.map { it.profile?.id }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val access: StateFlow<BrowseAccess> = combine(sessions.session, me.state) { s, m ->
        val p = s.profile
        val permissions = when (m) {
            is MeState.Known -> m.me.permissions.toSet()
            is MeState.Absent -> ALL.filter { m.can(it) }.toSet()
            else -> setOf("watch.live", "requests.create")
        }
        // limits.iptv false: the server does not let this person stream Live TV, so the guide never previews.
        val liveTv = (m as? MeState.Known)?.me?.limits?.get("iptv")?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() } != false
        // limits.allow_unrated false: only what has a rating is shown, so a guide without ratings shows no channel.
        val ratedOnly = (m as? MeState.Known)?.me?.limits?.get("allow_unrated")?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() } == false
        BrowseAccess(
            name = p?.name ?: "Profile", avatar = p?.avatar, permissions = permissions, admin = p?.isAdmin == true, shared = m.sharedDevice, liveTv = liveTv,
            owner = (m as? MeState.Known)?.me?.role?.id == "owner", ratedOnly = ratedOnly,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BrowseAccess("Profile"))

    /** Phone control for the current person: null until it has been read (no one signed in, or just switched). */
    val phoneControl = MutableStateFlow<Boolean?>(null)

    /**
     * Whose native browsing is on screen, with its screens and view models. Kept here, so it also
     * survives the activity being made again (the hidden web page was restarted).
     */
    val people = BrowsePeople()

    init {
        viewModelScope.launch {
            sessions.session.map { s -> s.profile?.id?.let { "${s.serverUrl}|$it" } }.distinctUntilChanged().collect { person ->
                // Someone else is watching: browsing starts again for them, and nothing read for the person before is shown.
                personChange.watching(person)
            }
        }
        viewModelScope.launch { profileId.collect { id -> if (id != null) runCatching { me.refresh() } } }
        viewModelScope.launch {
            profileId.collect { id -> phoneControl.value = id?.let { prefs.phoneControl(it).first() } }
        }
    }

    fun setEnabled(on: Boolean) = viewModelScope.launch { prefs.setNativeBrowse(on) }

    fun setPhoneControl(on: Boolean) {
        val id = profileId.value ?: return
        phoneControl.value = on
        viewModelScope.launch { prefs.setPhoneControl(id, on) }
    }

    fun invalidateProgress() = browse.invalidateProgress()

    private val personChange = PersonChange(
        people,
        forgetBrowsing = { browse.forgetPerson(); channels.clear(); me.clear() },
        // A read of /auth/me that was on its way when it was cleared is thrown away (MeRepository), so one is asked now.
        after = { viewModelScope.launch { runCatching { playback.releaseForPersonBefore() }; runCatching { me.refresh() } } },
    )

    override fun onCleared() = people.close()

    fun toggleFavorite(tile: Tile, add: Boolean) {
        viewModelScope.launch {
            try { if (add) api.addFavorite(Favorite(tile.kind, tile.id)) else api.removeFavorite(tile.kind, tile.id) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    private companion object {
        val ALL = listOf("watch.live", "requests.create", "recordings.view", "sources.manage", "users.manage", "system.manage")
    }
}
