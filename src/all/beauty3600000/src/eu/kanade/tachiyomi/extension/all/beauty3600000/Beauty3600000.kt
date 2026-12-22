package eu.kanade.tachiyomi.extension.all.beauty3600000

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
import keiyoushi.utils.firstInstance
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParseDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Beauty3600000 : KeiSource() {

    override val supportsLatest = false

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = connectTimeout(120.seconds)
        .readTimeout(120.seconds)
        .rateLimit(1, 30.seconds) { it.queryParameter("search") != null }
        .rateLimit(1)

    // ========================= Popular =========================

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val url = baseUrl.toHttpUrlOrNull()!!.newBuilder()
            .addPathSegments(API_BASE)
            .addPathSegment("posts")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("per_page", PER_PAGE.toString())
            .build()
        return parseMangasPage(client.get(url, Fetch.XHR))
    }

    // ========================= Latest =========================

    override suspend fun getLatestMangaList(page: Int): MangasPage = throw UnsupportedOperationException()

    // ========================= Search =========================

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrlOrNull()?.host) return null
        val id = url.queryParameter("p")?.trim()
        val slug = if (id == null) url.pathSegments.lastOrNull { it.isNotBlank() }?.removeSuffix(".html") else null
        val apiUrl = baseUrl.toHttpUrlOrNull()!!.newBuilder()
            .addPathSegments(API_BASE)
            .addPathSegment("posts")
            .apply {
                if (id != null) {
                    id.toIntOrNull()?.let { addQueryParameter("include", it.toString()) }
                        ?: addQueryParameter("slug", id.removeSurrounding("/"))
                } else if (slug != null) {
                    addQueryParameter("slug", slug)
                }
            }.build()
        return parseMangasPage(client.get(apiUrl, Fetch.XHR)).mangas.firstOrNull()
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val filterList = filters.ifEmpty { getFilterList(null) }
        val categoryFilter = filterList.firstInstance<CategoryFilter>()
        val tagFilter = filterList.firstInstance<TagFilter>()
        var tagSearch: Int? = null

        if (categoryFilter.state <= 0 && tagFilter.state <= 0) {
            if (query.isBlank()) {
                return getPopularMangaList(page)
            }

            val tags = runCatching { getTag(query.trim()) }.getOrNull()
            tagSearch = tags?.firstOrNull { it.name.equals(query.trim(), ignoreCase = true) }?.id
        }

        val url = baseUrl.toHttpUrlOrNull()!!.newBuilder()
            .addPathSegments(API_BASE)
            .addPathSegment("posts")
            .apply {
                addQueryParameter("page", page.toString())
                addQueryParameter("per_page", PER_PAGE.toString())

                if (query.isNotBlank() && tagSearch == null) {
                    addQueryParameter("search", query.trim())
                }

                when {
                    categoryFilter.state > 0 -> addQueryParameter("categories", categoryFilter.toUriPart())
                    tagFilter.state > 0 -> addQueryParameter("tags", tagFilter.toUriPart())
                    tagSearch != null -> addQueryParameter("tags", tagSearch.toString())
                }
            }.build()

        return parseMangasPage(client.get(url, Fetch.XHR))
    }

    // ========================= Filters =========================

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("NOTE: Only one filter will be applied!"),
        Filter.Separator(),
        CategoryFilter(),
        TagFilter(),
    )

    // ========================= Details & Chapters =========================

    private fun postApiUrl(manga: SManga): HttpUrl = baseUrl.toHttpUrlOrNull()!!.newBuilder().apply {
        addPathSegments(API_BASE)
        addPathSegment("posts")
        manga.url.toIntOrNull()?.let { addPathSegment(manga.url) }
            ?: addQueryParameter("slug", manga.url.removeSurrounding("/"))
    }.build()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val post = client.get(postApiUrl(manga), Fetch.XHR).toPost()
        val updatedManga = post.toSManga().apply {
            genres = listOf("categories", "tags").parallelCatchingFlatMap { term ->
                getTerms(post.id, term)
            }.map { it.name }
        }
        val chapter = post.toSChapter().apply {
            dateUpload = DATE_FORMAT.tryParseDateTime(post.date, ZoneOffset.UTC)
        }
        return SMangaUpdate(updatedManga, listOf(chapter))
    }

    private suspend fun getTerms(mangaId: Int, term: String): List<TermDto> {
        val url = baseUrl.toHttpUrlOrNull()!!.newBuilder()
            .addPathSegments(API_BASE)
            .addPathSegment(term)
            .addQueryParameter("post", mangaId.toString())
            .build()
        return client.get(url, Fetch.XHR).parseAs<List<TermDto>>()
    }

    private suspend fun getTag(slug: String): List<TermDto> {
        val url = baseUrl.toHttpUrlOrNull()!!.newBuilder()
            .addPathSegments(API_BASE)
            .addPathSegment("tags")
            .addQueryParameter("slug", slug)
            .build()
        return client.get(url, Fetch.XHR).parseAs<List<TermDto>>()
    }

    override val supportsRelatedMangas = true

    override suspend fun getRelatedMangaList(manga: SManga): List<SManga> {
        val mangaId = manga.url.toIntOrNull() ?: run {
            client.get(postApiUrl(manga), Fetch.XHR).toPost().id
        }
        val tags = getTerms(mangaId, "tags")
            .sortedBy { it.name.startsWith('[') }

        return tags.parallelCatchingFlatMap { tag ->
            val url = baseUrl.toHttpUrlOrNull()!!.newBuilder()
                .addPathSegments(API_BASE)
                .addPathSegment("posts")
                .apply {
                    addQueryParameter("page", "1")
                    addQueryParameter("per_page", PER_PAGE.toString())
                    addQueryParameter("tags", tag.id.toString())
                }.build()

            parseMangasPage(client.get(url, Fetch.XHR)).mangas
        }
    }

    override fun getMangaUrl(manga: SManga): String = manga.url.toIntOrNull()
        ?.let { "$baseUrl/?p=${manga.url}" }
        ?: "$baseUrl${manga.url}"

    private fun Response.toPost(): PostDto = use { response ->
        val slugParam = response.request.url.queryParameter("slug")
        if (slugParam != null) {
            val bodyStr = response.body.string()
            jsonArrayRegex.find(bodyStr)
                ?.value
                ?.parseAs<List<PostDto>>()
                ?.firstOrNull()
                ?: throw IllegalArgumentException("Post not found")
        } else {
            response.body.string().parseAs<PostDto>()
        }
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/?p=${chapter.url}"

    // ========================= Pages =========================

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val url = baseUrl.toHttpUrlOrNull()!!.newBuilder()
            .addPathSegments(API_BASE)
            .addPathSegment("posts")
            .addPathSegment(chapter.url)
            .build()
        val post = client.get(url, Fetch.XHR).parseAs<PostDto>()
        val document = Jsoup.parseBodyFragment(post.content.rendered)
        return document.select("img").mapIndexed { i, it ->
            Page(i, imageUrl = it.attr("src"))
        }
    }

    // ========================= Helpers =========================

    private fun parseMangasPage(response: Response): MangasPage = response.use { res ->
        val totalPages = res.header("X-WP-TotalPages")?.toIntOrNull() ?: 0
        val currentPage = res.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        val bodyStr = res.body.string()
        val posts = jsonArrayRegex.find(bodyStr)
            ?.value
            ?.parseAs<List<PostDto>>()
            ?: return@use MangasPage(emptyList(), false)
        MangasPage(posts.map { it.toSManga() }, currentPage < totalPages)
    }

    private suspend inline fun <A, B> Iterable<A>.parallelCatchingFlatMap(crossinline f: suspend (A) -> Iterable<B>): List<B> = withContext(Dispatchers.IO) {
        map {
            async {
                try {
                    f(it)
                } catch (e: Throwable) {
                    e.printStackTrace()
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    companion object {
        private const val API_BASE = "wp-json/wp/v2"
        private const val PER_PAGE = 100
        private val jsonArrayRegex by lazy { Regex("""\[.*]\s*$""") }
        private val DATE_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE_TIME
    }
}
