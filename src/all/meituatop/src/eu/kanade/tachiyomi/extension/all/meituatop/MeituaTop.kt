package eu.kanade.tachiyomi.extension.all.meituatop

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.select.Evaluator
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Uses MACCMS http://www.maccms.la/
@Source
abstract class MeituaTop : KeiSource() {

    override val supportsLatest = false

    override suspend fun getPopularMangaList(page: Int): MangasPage =
        parseMangaPage(client.get("$baseUrl/arttype/0b-$page.html", Fetch.DOCUMENT).asJsoup())

    private fun parseMangaPage(document: Document): MangasPage {
        val mangas = document.selectFirst(Evaluator.Class("thumbnail-group"))!!.children().map {
            val image = it.selectFirst(Evaluator.Tag("img"))!!
            val info = it.selectFirst(Evaluator.Tag("p"))!!.ownText().split(" - ")
            SManga(
                url = it.selectFirst(Evaluator.Tag("a"))!!.attr("href"),
                title = image.attr("alt"),
                thumbnailUrl = image.attr("src"),
                genres = listOfNotNull(info.getOrNull(0)),
                description = info.getOrNull(1),
                status = SManga.Status.COMPLETED,
                initialized = true,
            )
        }
        val pageLinks = document.select(Evaluator.Class("page_link"))
        if (pageLinks.isEmpty()) return MangasPage(mangas, false)
        val lastPage = pageLinks[3].attr("href")
        val hasNextPage = document.location().pageNumber() != lastPage.pageNumber()
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage = throw UnsupportedOperationException()

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = if (query.isNotEmpty()) {
            "$baseUrl/artsearch/-------.html".toHttpUrl().newBuilder()
                .addQueryParameter("wd", query)
                .addQueryParameter("page", page.toString())
                .build()
                .toString()
        } else {
            val filter = filters.filterIsInstance<RegionFilter>().firstOrNull()
                ?: return getPopularMangaList(page)
            "$baseUrl/arttype/${21 + filter.state}b-$page.html"
        }
        return parseMangaPage(client.get(url, Fetch.DOCUMENT).asJsoup())
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val chapter = SChapter(
            url = manga.url,
            name = "Gallery",
            dateUpload = DATE_FORMAT.tryParseDate(manga.description?.trim(), ZONE),
            chapterNumber = -2f,
        )
        return SMangaUpdate(manga, listOf(chapter))
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        val images = document.selectFirst(Evaluator.Class("ttnr"))!!.select(Evaluator.Tag("img"))
            .map { it.attr("src") }.distinct()
        return images.mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
    }

    override fun getFilterList(data: JsonElement?) = FilterList(
        Filter.Header("Category (ignored for text search)"),
        RegionFilter(),
    )

    private class RegionFilter :
        Filter.Select<String>(
            "Region",
            arrayOf("All", "国产美女", "韩国美女", "台湾美女", "日本美女", "欧美美女", "泰国美女"),
        )

    private fun String.pageNumber() = numberRegex.findAll(this).last().value.toInt()

    companion object {
        private val numberRegex = Regex("""\d+""")
        private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    }
}
