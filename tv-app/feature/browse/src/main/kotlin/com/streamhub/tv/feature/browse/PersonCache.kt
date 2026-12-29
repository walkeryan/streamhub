package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.TitleDetail

/**
 * What native browsing keeps in memory so Home and a title page draw at once: the last Home and the
 * last titles read. It belongs to one person on one server. When someone else starts watching, all of
 * it is dropped, and an answer that was asked for the person before is not kept when it arrives late.
 */
internal class PersonCache(private val maxTitles: Int = 120) {
    private var person: String? = null
    private var epoch = 0
    private var home: HomeResponse? = null
    private val titles = object : LinkedHashMap<String, TitleDetail>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TitleDetail>) = size > maxTitles
    }

    /**
     * A request is about to be made for [key] (server and person). Returns the epoch to hand back with
     * the answer. When [key] is not who the cache was kept for, everything is dropped first and [dropped] runs.
     */
    @Synchronized fun enter(key: String, dropped: () -> Unit = {}): Int {
        if (person != key) { person = key; drop(); dropped() }
        return epoch
    }

    /** Someone else is watching now: nothing kept is shown again. */
    @Synchronized fun forget() { person = null; drop() }

    /** Progress changed: what is kept is read again, for the same person. */
    @Synchronized fun clear() { home = null; titles.clear() }

    /** A list changed (saved, rated, removed): Home is read again. */
    @Synchronized fun dropHome() { home = null }

    @Synchronized fun home(): HomeResponse? = home
    @Synchronized fun title(id: String): TitleDetail? = titles[id]

    /** Keeps an answer asked at [asked]; an answer asked before the person changed is thrown away. */
    @Synchronized fun putHome(asked: Int, value: HomeResponse) { if (asked == epoch) home = value }
    @Synchronized fun putTitle(asked: Int, value: TitleDetail, id: String = value.id) { if (asked == epoch) titles[id] = value }

    private fun drop() { epoch++; home = null; titles.clear() }
}
