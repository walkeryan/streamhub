package com.streamhub.tv.core.data

import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.data.auth.normalizeServerUrl
import com.streamhub.tv.core.data.auth.serverUrlCandidates
import com.streamhub.tv.core.data.model.ChannelList
import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.core.data.model.RowLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContractTest {
    @Test fun decodesPagedChannelTotalWithoutTreatingItAsPageSize() {
        val page = StreamHubJson.decodeFromString(ChannelList.serializer(),
            """{"list_id":"filtered-page-2","channels":[],"total":52366,"offset":40,"limit":40}""")
        assertEquals(52366, page.total)
        assertEquals(40, page.offset)
        assertEquals(40, page.limit)
    }

    @Test fun legacyChannelListsKeepUnknownTotal() {
        val page = StreamHubJson.decodeFromString(ChannelList.serializer(), """{"list_id":"legacy","channels":[]}""")
        assertEquals(null, page.total)
        assertEquals(null, page.limit)
        assertEquals(0, page.offset)
    }

    @Test fun normalizesServerUrls() {
        assertEquals("http://192.168.1.10:8787", normalizeServerUrl("192.168.1.10"))
        assertEquals("http://192.168.1.10:8787", normalizeServerUrl("http://192.168.1.10:8787/"))
        assertEquals("http://tower:9000", normalizeServerUrl("tower:9000"))
        assertEquals("https://hub.example.com", normalizeServerUrl("https://hub.example.com/api/v1"))
        // A bare public domain is a hub behind a reverse proxy: https, no port; home-network names keep http:8787.
        assertEquals("https://streamhub.example.dev", normalizeServerUrl("streamhub.example.dev"))
        assertEquals("https://streamhub.example.dev", normalizeServerUrl(" streamhub.example.dev/ "))
        assertEquals("http://streamhub.example.dev:8787", normalizeServerUrl("streamhub.example.dev:8787"))
        assertEquals("http://tower:8787", normalizeServerUrl("tower"))
        assertEquals("http://nas.local:8787", normalizeServerUrl("nas.local"))
        assertEquals("http://hub.example.com", normalizeServerUrl("http://hub.example.com"))
        assertEquals("http://192.168.1.10:8787", normalizeServerUrl("http://192.168.1.10"))
        assertEquals(listOf("https://streamhub.example.dev", "http://streamhub.example.dev:8787"), serverUrlCandidates("streamhub.example.dev"))
        assertEquals(listOf("http://192.168.1.10:8787", "https://192.168.1.10"), serverUrlCandidates("192.168.1.10"))
        assertEquals(listOf("https://hub.example.com"), serverUrlCandidates("https://hub.example.com"))
        assertEquals(listOf("http://tower:9000"), serverUrlCandidates("tower:9000"))
    }

    @Test fun decodesHandoffDescriptor() {
        val d = StreamHubJson.decodeFromString(
            PlaybackDescriptor.serializer(),
            """{"id":"tmdb:movie:603","mode":"handoff","title":"The Matrix","unknown_future_field":1,
               "handoff":{"service_key":"netflix","android_package":"com.netflix.ninja",
               "android_uri":"https://www.netflix.com/title/20557937?source=30","android_extras":{},
               "web_url":"https://www.netflix.com/title/20557937","supports_title_link":true}}""",
        )
        assertEquals(PlaybackMode.HANDOFF, d.mode)
        assertEquals("com.netflix.ninja", d.handoff?.androidPackage)
    }

    @Test fun decodesLiveDescriptorWithChannelContext() {
        val d = StreamHubJson.decodeFromString(
            PlaybackDescriptor.serializer(),
            """{"id":"ch:src1:42","mode":"proxy","url":"http://h/api/v1/stream/abc","mime":"video/mp2t","live":true,
               "headers":{"User-Agent":"VLC"},"channel_context":{"list_id":"L1","index":4,"count":120}}""",
        )
        assertTrue(d.live)
        assertEquals(4, d.channelContext?.index)
        assertEquals("VLC", d.headers["User-Agent"])
    }

    @Test fun homeDefaultsLayout() {
        val h = StreamHubJson.decodeFromString(HomeResponse.serializer(), """{"rows":[{"id":"r","title":"T","tiles":[]}]}""")
        assertEquals(RowLayout.POSTER, h.rows.single().layout)
    }

    @Test fun playbackRequestIdentifiesClient() {
        val s = StreamHubJson.encodeToString(PlaybackRequest.serializer(), PlaybackRequest(id = "x"))
        assertTrue(s.contains("\"client\":\"android_tv\""))
    }

    @Test fun decodesServiceInfoRegistry() {
        val l = StreamHubJson.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(com.streamhub.tv.core.data.model.ServiceRegistryEntry.serializer()),
            """[{"service_key":"netflix","name":"Netflix","android_package":"com.netflix.ninja",
                "web_url":"https://www.netflix.com","supports_title_link":true,"tmdb_provider_ids":[8]}]""",
        )
        assertEquals("netflix", l.single().key)
        assertTrue(l.single().supportsTitleLink)
    }

    @Test fun decodesHomeLayout() {
        val l = StreamHubJson.decodeFromString(
            com.streamhub.tv.core.data.model.HomeLayout.serializer(),
            """{"rows":[{"id":"on_now","sort":1},{"id":"continue_watching","sort":0,"hidden":true}]}""",
        )
        assertEquals(2, l.rows.size)
        assertTrue(l.rows[1].hidden)
    }
}
