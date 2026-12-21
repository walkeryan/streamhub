package com.streamhub.tv.core.data.repo

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.localPrefs: DataStore<Preferences> by androidx.datastore.preferences.preferencesDataStore("local_prefs")


/**
 * Device-local, per-profile UI preferences that the contract has no endpoint for:
 * home row order / hidden rows, recent searches, reduced motion, last channel.
 */
@Singleton
class LocalPrefs @Inject constructor(@ApplicationContext private val context: Context) {

    private fun key(profileId: String, name: String) = stringPreferencesKey("$profileId.$name")

    fun rowOrder(profileId: String): Flow<List<String>> =
        context.localPrefs.data.map { it[key(profileId, "row_order")]?.split('|')?.filter(String::isNotBlank).orEmpty() }

    fun hiddenRows(profileId: String): Flow<Set<String>> =
        context.localPrefs.data.map { it[key(profileId, "hidden_rows")]?.split('|')?.filter(String::isNotBlank)?.toSet().orEmpty() }

    suspend fun setRowOrder(profileId: String, ids: List<String>) {
        context.localPrefs.edit { it[key(profileId, "row_order")] = ids.joinToString("|") }
    }

    suspend fun setHiddenRows(profileId: String, ids: Set<String>) {
        context.localPrefs.edit { it[key(profileId, "hidden_rows")] = ids.joinToString("|") }
    }

    fun recentSearches(serverUrl: String, profileId: String): Flow<List<String>> {
        val scoped=recentSearchStorageKey(serverUrl,profileId) ?: return flowOf(emptyList())
        val key=stringPreferencesKey(scoped)
        return context.localPrefs.data.map { it[key]?.split('\u001F')?.filter(String::isNotBlank).orEmpty() }
    }

    suspend fun pushRecentSearch(serverUrl: String, profileId: String, q: String) {
        val scoped=recentSearchStorageKey(serverUrl,profileId) ?: return
        val key=stringPreferencesKey(scoped)
        context.localPrefs.edit {
            val cur=it[key]?.split('\u001F')?.filter(String::isNotBlank).orEmpty()
            it[key]=(listOf(q)+cur.filter{s->!s.equals(q,true)}).take(10).joinToString("\u001F")
        }
    }

    val reducedMotion: Flow<Boolean> = context.localPrefs.data.map { it[REDUCED_MOTION] ?: false }

    suspend fun setReducedMotion(on: Boolean) {
        context.localPrefs.edit { it[REDUCED_MOTION] = on }
    }

    /** Disclaimer acceptance cached locally so the gate shows before pairing (first run). */
    val disclaimerAcceptedVersion: Flow<String?> = context.localPrefs.data.map { it[DISCLAIMER] }

    suspend fun setDisclaimerAccepted(version: String) {
        context.localPrefs.edit { it[DISCLAIMER] = version }
    }

    /**
     * What GET /auth/me last said about `shared_device`; null before the first answer. Kept on the
     * device so a household TV opens straight on "Who's watching?" instead of flashing the last
     * person's Home while the server is asked again.
     */
    val sharedDevice: Flow<Boolean?> = context.localPrefs.data.map { it[SHARED_DEVICE] }

    suspend fun setSharedDevice(shared: Boolean) {
        context.localPrefs.edit { it[SHARED_DEVICE] = shared }
    }

    /**
     * The player's Quality choice as the player stores it ("auto", "original" or a size and rate); null
     * before one was made. One choice for the TV, not per profile: it is about this TV's connection.
     */
    val playerQuality: Flow<String?> = context.localPrefs.data.map { it[PLAYER_QUALITY] }

    suspend fun setPlayerQuality(value: String) {
        context.localPrefs.edit { it[PLAYER_QUALITY] = value }
    }

    /**
     * "Match frame rate": the player switches the screen to a refresh rate the picture's frame rate
     * divides into, so a 24 frames-a-second film does not judder on a 60 Hz screen. On unless turned
     * off. One choice for the TV, not per profile: it is about this screen.
     */
    val matchFrameRate: Flow<Boolean> = context.localPrefs.data.map { it[MATCH_FRAME_RATE] ?: true }

    suspend fun setMatchFrameRate(on: Boolean) {
        context.localPrefs.edit { it[MATCH_FRAME_RATE] = on }
    }

    /** "Match resolution": the screen is switched to the picture's size so the TV's own scaler fills it. Off unless turned on. */
    val matchResolution: Flow<Boolean> = context.localPrefs.data.map { it[MATCH_RESOLUTION] ?: false }

    suspend fun setMatchResolution(on: Boolean) {
        context.localPrefs.edit { it[MATCH_RESOLUTION] = on }
    }

    private companion object {
        val MATCH_FRAME_RATE = booleanPreferencesKey("match_frame_rate")
        val MATCH_RESOLUTION = booleanPreferencesKey("match_resolution")
        val PLAYER_QUALITY = stringPreferencesKey("player_quality")
        val SHARED_DEVICE = booleanPreferencesKey("shared_device")
        val REDUCED_MOTION = booleanPreferencesKey("reduced_motion")
        val DISCLAIMER = stringPreferencesKey("disclaimer_version")
    }
}
