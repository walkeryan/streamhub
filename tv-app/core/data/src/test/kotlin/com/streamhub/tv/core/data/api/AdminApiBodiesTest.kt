package com.streamhub.tv.core.data.api

import com.streamhub.tv.core.data.model.AdminUser
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** The admin bodies are the web's: explicit nulls where it sends them, fields left out where it leaves them out. */
class AdminApiBodiesTest {
    @Test fun aManagedUserWithoutASecretSendsPinNullAndNoKind() {
        val body = AdminApi.createUserBody("Mia", "fox", "kids", null, "pin")
        assertEquals(JsonNull, body["pin"])
        assertNull(body["kind"])
        assertEquals("""{"name":"Mia","avatar":"fox","role_id":"kids","pin":null}""", StreamHubJson.encodeToString(JsonObject.serializer(), body))
    }

    @Test fun anArrowPatternAlsoSaysArrows() {
        val body = AdminApi.createUserBody("Mia", null, "kids", "2468", "arrows")
        assertEquals(JsonPrimitive("arrows"), body["kind"])
        assertEquals(JsonPrimitive(true), body["arrows"])
        assertNull(body["avatar"])
    }

    @Test fun roleLimitsKeepTheirNulls() {
        val limits = AdminApi.limitsJson(null, "PG", null, true, false, 2)
        assertEquals("""{"max_streams":null,"rating_ceiling_movie":"PG","rating_ceiling_tv":null,"allow_unrated":true,"iptv":false,"max_iptv_streams":2}""",
            StreamHubJson.encodeToString(JsonObject.serializer(), limits))
        assertFalse("name" in AdminApi.roleBody(null, listOf("watch.library"), limits, true))
    }

    @Test fun anInviteForOnePersonCarriesTheirName() {
        assertEquals("""{"role_id":"friend","expires_in_hours":72,"max_uses":1,"name":"Robin"}""",
            StreamHubJson.encodeToString(JsonObject.serializer(), AdminApi.inviteBody("friend", 72, 1, "Robin")))
    }

    @Test fun aListAnswerDecodesIntoTheDetailClass() {
        val u = StreamHubJson.decodeFromString(AdminUser.serializer(), """{"id":"u1","kind":"google","display_name":"Alex","status":"active","created_at":"2026-01-01T00:00:00Z","now_playing":[{"id":"x","title":"T"}],"limit_overrides":{"max_streams":null}}""")
        assertEquals("Alex", u.displayName)
        assertEquals("T", u.nowPlaying.single().title)
        assertEquals(JsonNull, u.limitOverrides["max_streams"])
    }
}
