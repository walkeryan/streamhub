package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.model.browseFacetParameters
import com.streamhub.tv.core.data.model.browseParameters
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/*
 * A library's sort and filters, as the web app's Browse screen keeps them (web-app/src/screens/Browse.tsx):
 * the same choices, the same saved shape in the same place (hub profile prefs `browseFilters.v1.{section}`),
 * so a choice made on the TV is there in a browser for the same person, and the other way round.
 */

/** The four ways a library sorts, each with its natural direction and the words for either direction. */
enum class LibrarySort(val key: String, val label: String, val natural: SortOrder, private val asc: String, private val desc: String) {
    Added("added", "Recently added", SortOrder.Desc, "Oldest first", "Newest first"),
    Title("title", "Title", SortOrder.Asc, "A to Z", "Z to A"),
    Release("release", "Release date", SortOrder.Desc, "Oldest first", "Newest first"),
    Rating("rating", "Rating", SortOrder.Desc, "Lowest first", "Highest first");

    fun direction(o: SortOrder) = if (o == SortOrder.Asc) asc else desc

    companion object {
        val Default = Added
        /** A saved `year` (an older choice) reads as Release date, as on the web. */
        fun of(key: String?): LibrarySort? = if (key == "year") Release else entries.firstOrNull { it.key == key }
    }
}

enum class SortOrder(val key: String) { Asc("asc"), Desc("desc") }

/** A library's view: its shelves, all of it as a grid, or its genres and collections as tiles. */
enum class LibraryTab(val label: String) { Recommended("Recommended"), Browse("Browse"), Categories("Categories") }

/**
 * What is saved per section and profile. [order] null is the sort's natural direction (the web's `''`);
 * [language] is `mine`, `all`, `eng` or a language code; empty strings are "any".
 */
data class LibraryFilters(
    val source: String = "",
    val sort: LibrarySort = LibrarySort.Default,
    val order: SortOrder? = null,
    val language: String = "all",
    val category: String = "",
    val genre: String = "",
) {
    val effectiveOrder: SortOrder get() = order ?: sort.natural

    fun toJson(): JsonObject = buildJsonObject {
        put("source", JsonPrimitive(source))
        put("sort", JsonPrimitive(sort.key))
        put("order", JsonPrimitive(order?.key ?: ""))
        put("language", JsonPrimitive(language))
        put("category", JsonPrimitive(category))
        put("genre", JsonPrimitive(genre))
    }

    companion object {
        /** The defaults the web app uses: newest added first, every source, the person's languages if they set any. */
        fun defaults(profileLanguages: List<String>) = LibraryFilters(language = if (profileLanguages.isNotEmpty()) "mine" else "all")

        /**
         * A saved value, checked as the web app checks it (zod): every field a string of at most 256,
         * a known sort; an unknown direction is the natural one. Anything else is not a saved value (null).
         */
        fun fromJson(raw: JsonElement?): LibraryFilters? {
            val o = raw as? JsonObject ?: return null
            fun str(k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.length <= 256 }
            val sort = LibrarySort.of(str("sort")) ?: return null
            return LibraryFilters(
                source = str("source") ?: return null,
                sort = sort,
                order = when (str("order")) { "asc" -> SortOrder.Asc; "desc" -> SortOrder.Desc; else -> null },
                language = str("language") ?: return null,
                category = str("category") ?: return null,
                genre = str("genre") ?: return null,
            )
        }
    }
}

/** The profile prefs key a section's filters are saved under (the web app's namespace). */
fun libraryPrefKey(section: String) = "browseFilters.v1.$section"

/** Something narrower than the whole library is asked for: the grid shows rather than the shelves. */
fun LibraryFilters.isFiltered(defaults: LibraryFilters): Boolean =
    source.isNotEmpty() || category.isNotEmpty() || genre.isNotEmpty() || sort != defaults.sort || order != null || language != defaults.language

/** A new sort starts in its own natural direction (the default sort keeps an explicit one, so it counts as chosen). */
fun LibraryFilters.withSort(s: LibrarySort, defaults: LibraryFilters): LibraryFilters =
    copy(sort = s, order = if (s == defaults.sort) s.natural else null)

/** The natural direction of a sort other than the default is stored as "natural", as on the web. */
fun LibraryFilters.withOrder(o: SortOrder, defaults: LibraryFilters): LibraryFilters =
    copy(order = if (sort != defaults.sort && o == sort.natural) null else o)

/**
 * The listing's exact query, as the web app sends it: [language] resolved (`mine` is the profile's
 * languages joined, else `all`; a catalog with one language drops a choice that would hide it).
 */
data class LibraryQuery(
    val sourceId: String? = null,
    val language: String? = null,
    val sort: String = LibrarySort.Default.key,
    val order: String? = null,
    val category: String? = null,
    val genre: String? = null,
    val includeAdult: Boolean = false,
) {
    /** GET /browse/{section}; [page] null for /browse/{section}/jumps. */
    fun listing(page: Int?): Map<String, String> =
        browseParameters(sourceId, genre, sort, page, language, category, order = order, includeAdult = includeAdult)

    /** GET /browse/{section}/categories (the scope only). */
    fun categories(): Map<String, String> = browseFacetParameters(sourceId, language, includeAdult = includeAdult)

    /** GET /browse/{section}/genres: narrowed by the category in force. */
    fun genres(): Map<String, String> = browseFacetParameters(sourceId, language, category, includeAdult = includeAdult)
}

/** The language actually asked for: see [LibraryQuery]. [catalogLanguages] null while unknown. */
fun resolveLanguage(value: String, profileLanguages: List<String>, catalogLanguages: List<String>?): String {
    val language = if (value == "mine") profileLanguages.joinToString(",").ifEmpty { "all" } else value
    if (catalogLanguages == null || catalogLanguages.size > 1) return language
    val only = catalogLanguages.firstOrNull()
    return if (only != null && language != "all" && only !in language.split(',')) "all" else language
}

/**
 * [filters] as the query: a "See all" shelf's [linkedCategory] holds for that visit instead of the
 * saved category; [adult] adds adult titles (a session the hub has unlocked).
 */
fun libraryQuery(
    filters: LibraryFilters,
    profileLanguages: List<String>,
    catalogLanguages: List<String>?,
    linkedCategory: String? = null,
    adult: Boolean = false,
): LibraryQuery = LibraryQuery(
    sourceId = filters.source.ifEmpty { null },
    language = resolveLanguage(filters.language, profileLanguages, catalogLanguages),
    sort = filters.sort.key,
    order = filters.order?.key,
    category = (linkedCategory ?: filters.category).ifEmpty { null },
    genre = filters.genre.ifEmpty { null },
    includeAdult = adult,
)

/** One removable chip of the filters in force ("Genre: Drama"). */
data class ActiveFilter(val id: String, val text: String)

private val LANGUAGE_LABEL = mapOf("mine" to "My languages", "all" to "All languages", "eng" to "English")

fun languageLabel(code: String, names: Map<String, String> = emptyMap()) = LANGUAGE_LABEL[code] ?: names[code] ?: code

internal fun capital(s: String) = s.replaceFirstChar { it.titlecase() }

/** The chips of the filters in force, in the web app's order: category, genre, source, sort, language. */
fun activeFilters(
    f: LibraryFilters, defaults: LibraryFilters, category: String, sourceName: (String) -> String?, languageNames: Map<String, String> = emptyMap(),
): List<ActiveFilter> = buildList {
    if (category.isNotEmpty()) add(ActiveFilter("category", "Category: $category"))
    if (f.genre.isNotEmpty()) add(ActiveFilter("genre", "Genre: ${capital(f.genre)}"))
    if (f.source.isNotEmpty()) add(ActiveFilter("source", "Source: ${sourceName(f.source) ?: "One source"}"))
    if (f.sort != defaults.sort || f.order != null) {
        val dir = if (f.order != null && f.order != f.sort.natural) ", ${f.sort.direction(f.effectiveOrder).lowercase()}" else ""
        add(ActiveFilter("sort", "Sort: ${f.sort.label}$dir"))
    }
    if (f.language != defaults.language) add(ActiveFilter("language", "Language: ${languageLabel(f.language, languageNames)}"))
}

/** The filters without the chip [id]. */
fun LibraryFilters.without(id: String, defaults: LibraryFilters): LibraryFilters = when (id) {
    "category" -> copy(category = "")
    "genre" -> copy(genre = "")
    "source" -> copy(source = "", category = "")
    "sort" -> copy(sort = defaults.sort, order = null)
    "language" -> copy(language = defaults.language)
    else -> this
}

/**
 * At most [max] jump labels for the rail, evenly spread and always keeping the first and last (a long
 * run of years thins out, as the phone's rail does). Letters (27) fit as they are.
 */
fun <T> thin(items: List<T>, max: Int): List<T> {
    if (items.size <= max || max < 2) return items
    val step = (items.size - 1).toDouble() / (max - 1)
    return (0 until max).map { items[Math.round(it * step).toInt()] }.distinct()
}

// ---- Discover (Popular): the metadata provider's titles, as web-app/src/screens/Discover.tsx ----

enum class DiscoverSort(val key: String, val label: String) { Popular("popular", "Popular"), Rating("rating", "Top rated"), Newest("newest", "Newest") }

/**
 * What Discover saves per section and profile (`discoverFilters.v1.{section}`, the web's shape with its
 * `page` always 1). [year] empty is any year; [language] is `mine` or `all`.
 */
data class DiscoverFilters(val sort: DiscoverSort = DiscoverSort.Popular, val year: String = "", val language: String = "mine", val source: String = "") {
    fun toJson(): JsonObject = buildJsonObject {
        put("sort", JsonPrimitive(sort.key)); put("year", JsonPrimitive(year)); put("page", JsonPrimitive(1))
        put("source", JsonPrimitive(source)); put("language", JsonPrimitive(language))
    }

    val changed: Boolean get() = this != DiscoverFilters()

    /** GET /discover/{section}'s filters: `mine` is the profile's languages joined, else `all`. */
    fun query(profileLanguages: List<String>) = com.streamhub.tv.core.data.model.NativeDiscoveryFilters(
        source = source.ifEmpty { null },
        language = if (language == "mine") profileLanguages.joinToString(",").ifEmpty { "all" } else "all",
        year = year.toIntOrNull(),
        sort = sort.key,
    )

    companion object {
        fun fromJson(raw: JsonElement?): DiscoverFilters? {
            val o = raw as? JsonObject ?: return null
            fun str(k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val sort = DiscoverSort.entries.firstOrNull { it.key == str("sort") } ?: return null
            val year = str("year") ?: return null
            if (!Regex("""\d{0,4}""").matches(year)) return null
            val language = str("language")?.takeIf { it == "mine" || it == "all" } ?: return null
            val source = str("source")?.takeIf { it.length <= 256 } ?: return null
            return DiscoverFilters(sort, year, language, source)
        }

        /** Any year, then next year back to 1900, as the web's picker. */
        fun years(thisYear: Int): List<String> = listOf("") + (thisYear + 1 downTo 1900).map { it.toString() }
    }
}

fun discoverPrefKey(section: String) = "discoverFilters.v1.$section"
