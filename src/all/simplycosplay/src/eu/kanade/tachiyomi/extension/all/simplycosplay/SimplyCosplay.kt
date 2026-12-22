package eu.kanade.tachiyomi.extension.all.simplycosplay

import android.content.SharedPreferences
import android.util.Log
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParseDateTime
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class SimplyCosplay :
    KeiSource(),
    ConfigurableSource {

    private val apiUrl = "https://api.simply-porn.com/v2".toHttpUrl()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(::tokenIntercept)
        .rateLimit(2)

    override fun Headers.Builder.configureHeaders(): Headers.Builder = set("Referer", baseUrl)

    private val preference by getPreferencesLazy()

    private fun tokenIntercept(chain: Interceptor.Chain): Response {
        val request = chain.request()

        if (request.url.host != apiUrl.host) {
            return chain.proceed(request)
        }

        val url = request.url.newBuilder()
            .setQueryParameter("token", preference.getToken())
            .build()

        val response = chain.proceed(
            request.newBuilder()
                .url(url)
                .build(),
        )

        if (!response.isSuccessful && response.code == 403) {
            response.close()

            val newToken = fetchNewToken()
            preference.putToken(newToken)

            val newUrl = request.url.newBuilder()
                .setQueryParameter("token", newToken)
                .build()

            return chain.proceed(
                request.newBuilder()
                    .url(newUrl)
                    .build(),
            )
        }

        return response
    }

    private fun fetchNewToken(): String {
        val document = client.newCall(
            Request.Builder().url(baseUrl).headers(headers).build(),
        ).execute().asJsoup()

        val scriptUrl = document.selectFirst("script[src*=main]")
            ?.attr("abs:src")
            ?: throw IOException(TOKEN_EXCEPTION)

        val scriptContent = client.newCall(
            Request.Builder().url(scriptUrl).headers(headers).build(),
        ).execute().use { it.body.string() }.replace("'", "\"")

        return TokenRegex.find(scriptContent)?.groupValues?.get(1)
            ?: throw IOException(TOKEN_EXCEPTION)
    }

    private fun browseUrlBuilder(endPoint: String, sort: String, page: Int): HttpUrl.Builder = apiUrl.newBuilder().apply {
        addPathSegment(endPoint)
        addQueryParameter("sort", sort)
        addQueryParameter("limit", LIMIT.toString())
        addQueryParameter("page", page.toString())
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val url = browseUrlBuilder(preference.getDefaultBrowse(), "hot", page).build()
        return parseBrowsePage(client.get(url, Fetch.XHR))
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val url = browseUrlBuilder(preference.getDefaultBrowse(), "new", page).build()
        return parseBrowsePage(client.get(url, Fetch.XHR))
    }

    private suspend fun parseBrowsePage(response: Response): MangasPage {
        runCatching { fetchTags() }
        val result = response.parseAs<browseResponse>()
        val entries = result.data.map(BrowseItem::toSManga)
        return MangasPage(entries, result.data.size >= LIMIT)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host !in listOf("simply-cosplay.com", "www.simply-cosplay.com")) {
            return null
        }
        if (url.pathSegments.size < 3) {
            return null
        }
        val dbUrl = "/${url.pathSegments[0]}/new/${url.pathSegments[2]}"
        return client.get(mangaUrlBuilder(dbUrl).build(), Fetch.XHR)
            .parseAs<detailsResponse>().data.toSManga()
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.getSort() ?: "new"

        val url = browseUrlBuilder("search", sort, page).apply {
            if (query.isNotEmpty()) {
                addQueryParameter("query", query)
            }
            filters.forEach { filter ->
                when (filter) {
                    is TagFilter -> {
                        filter.getSelected().forEachIndexed { index, tag ->
                            addQueryParameter(
                                "filter[tag_names][$index]",
                                tag.name.replace(" ", "+"),
                            )
                        }
                    }

                    is TypeFilter -> {
                        val value = filter.getValue()
                        if (value.isNotEmpty()) {
                            addQueryParameter("filter[type][0]", value)
                        }
                    }

                    else -> {}
                }
            }
        }.build()

        return parseBrowsePage(client.get(url, Fetch.XHR))
    }

    private var tagList: List<String> = emptyList()
    private var tagsFetchAttempt = 0
    private var tagsFetchFailed = false

    private suspend fun fetchTags() {
        if (tagsFetchAttempt < 3 && (tagList.isEmpty() || tagsFetchFailed)) {
            val tags = runCatching {
                val url = apiUrl.newBuilder().addPathSegment("search").build()
                client.get(url, Fetch.XHR).parseAs<TagsResponse>().aggs.tag_names.buckets.map {
                    it.key.trim()
                }
            }

            tagsFetchFailed = tags.isFailure
            tagList = tags.getOrElse {
                Log.e("SimplyHentaiTags", it.stackTraceToString())
                emptyList()
            }
            tagsFetchAttempt++
        }
    }

    class Tag(name: String) : Filter.CheckBox(name)

    class TagFilter(title: String, tags: List<String>) : Filter.Group<Tag>(title, tags.map(::Tag)) {
        fun getSelected() = state.filter { it.state }
    }

    class TypeFilter(title: String, private val types: List<String>) : Filter.Select<String>(title, types.toTypedArray()) {
        fun getValue() = types[state].lowercase()
    }

    class SortFilter(title: String, private val sorts: List<String>) : Filter.Select<String>(title, sorts.toTypedArray()) {
        fun getSort() = sorts[state].lowercase()
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val filters: MutableList<Filter<*>> = mutableListOf(
            SortFilter("Sort", listOf("New", "Hot")),
            TypeFilter("Type", listOf("", "Image", "Gallery")),
        )

        if (tagList.isNotEmpty()) {
            filters += TagFilter("Tags", tagList)
        } else {
            filters += listOf(
                Filter.Separator(),
                Filter.Header("Press 'Reset' to attempt to show tags"),
            )
        }

        return FilterList(filters)
    }

    private fun mangaUrlBuilder(dbUrl: String): HttpUrl.Builder {
        val pathSegments = dbUrl.split("/")
        val type = pathSegments[1]
        val slug = pathSegments[3]

        return apiUrl.newBuilder().apply {
            addPathSegment(type)
            addPathSegments(slug)
        }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val details = if (fetchDetails) {
            client.get(mangaUrlBuilder(manga.url).build(), Fetch.XHR)
                .parseAs<detailsResponse>().data.toSManga()
        } else {
            manga
        }
        val chapterList = if (fetchChapters) {
            listOf(
                SChapter(
                    url = details.url,
                    name = details.url.split("/")[1].replaceFirstChar {
                        if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
                    },
                    dateUpload = dateFormat.tryParseDateTime(
                        details.description?.substringAfterLast("Date: ")?.trim(),
                        ZoneOffset.UTC,
                    ),
                ),
            )
        } else {
            chapters
        }
        return SMangaUpdate(details, chapterList)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val result = client.get(mangaUrlBuilder(chapter.url).build(), Fetch.XHR)
            .parseAs<pageResponse>()

        return result.data.images?.mapIndexedNotNull { index, image ->
            image.urls.url?.takeIf { it.isNotEmpty() }?.let { Page(index, imageUrl = it) }
        } ?: listOf(Page(0, imageUrl = result.data.preview.urls.url))
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = BROWSE_TYPE_PREF_KEY
            title = BROWSE_TYPE_TITLE
            entries = arrayOf("Gallery", "Image")
            entryValues = arrayOf("gallery", "image")
            summary = "%s"
            setDefaultValue("gallery")
        }.also(screen::addPreference)
    }

    private fun SharedPreferences.getDefaultBrowse() = getString(BROWSE_TYPE_PREF_KEY, "gallery")!!

    private fun SharedPreferences.getToken() = getString(DEFAULT_TOKEN_PREF, DEFAULT_FALLBACK_TOKEN) ?: DEFAULT_FALLBACK_TOKEN

    private fun SharedPreferences.putToken(token: String) = edit().putString(DEFAULT_TOKEN_PREF, token).commit()

    companion object {
        private const val LIMIT = 20
        private const val DEFAULT_TOKEN_PREF = "default_token_pref"
        private const val DEFAULT_FALLBACK_TOKEN = "01730876"
        private const val TOKEN_EXCEPTION = "Unable to fetch new Token"
        private val TokenRegex = Regex("""token\s*:\s*"([^"]+)""")

        private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.ENGLISH)

        private const val BROWSE_TYPE_PREF_KEY = "default_browse_type_key"
        private const val BROWSE_TYPE_TITLE = "Default Browse List"
    }
}
