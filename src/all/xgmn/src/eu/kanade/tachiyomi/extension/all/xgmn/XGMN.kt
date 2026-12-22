package eu.kanade.tachiyomi.extension.all.xgmn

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
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.source.model.getUrlWithoutDomain
import keiyoushi.utils.asJsoup
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Source
abstract class XGMN : KeiSource() {

    private var redirectUrl: String? = null

    private val currentBaseUrl: String
        get() = redirectUrl ?: baseUrl

    override suspend fun getPopularMangaList(page: Int): MangasPage =
        parseMangaList(client.get("$currentBaseUrl/top.html", Fetch.DOCUMENT).asJsoup())

    override suspend fun getLatestMangaList(page: Int): MangasPage =
        parseMangaList(client.get("$currentBaseUrl/new.html", Fetch.DOCUMENT).asJsoup())

    private fun parseMangaList(doc: Document): MangasPage {
        redirectUrl = redirectUrl ?: doc.location().toHttpUrl().let { "${it.scheme}://${it.host}" }
        val cur = doc.selectFirst(".current")?.text()?.toIntOrNull()
        val mangas = doc.select(".related_box").map { box ->
            val link = box.selectFirst("a")!!
            SManga(
                url = getUrlWithoutDomain(link.absUrl("href")),
                title = link.attr("title"),
                thumbnailUrl = box.selectFirst("img")?.absUrl("src"),
            )
        }
        val total = doc.selectFirst(".pagination strong")?.text()?.toIntOrNull() ?: 0
        return MangasPage(mangas, cur != null && cur < total)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = currentBaseUrl.toHttpUrl().newBuilder()
        if (query.isNotBlank()) {
            url.addPathSegments("plus/search/index.asp")
                .addQueryParameter("keyword", query)
                .addQueryParameter("p", page.toString())
        } else {
            val activeFilters = filters.ifEmpty { getFilterList(null) }
            url.addPathSegments(activeFilters.first().toString())
            if (page > 1) url.addPathSegment("page_$page.html")
        }
        val doc = client.get(url.build(), Fetch.DOCUMENT).asJsoup()
        if (query.isNotBlank()) {
            redirectUrl = redirectUrl ?: doc.location().toHttpUrl().let { "${it.scheme}://${it.host}" }
            val current = doc.selectFirst(".current")!!.text().toInt()
            val mangas = doc.select(".node > p > a").map { link ->
                val relativeUrl = getUrlWithoutDomain(link.absUrl("href"))
                SManga(
                    url = relativeUrl,
                    title = link.text(),
                    thumbnailUrl = "$currentBaseUrl/uploadfile/pic/${ID_REGEX.find(relativeUrl)?.value}.jpg",
                )
            }
            return MangasPage(mangas, current < doc.select(".list .pagination a").size)
        }
        return parseMangaList(doc)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val doc = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        redirectUrl = redirectUrl ?: doc.location().toHttpUrl().let { "${it.scheme}://${it.host}" }

        val updatedManga = SManga(
            url = manga.url,
            title = manga.title,
            thumbnailUrl = manga.thumbnailUrl,
            author = doc.selectFirst(".item-2")?.text()?.substringAfter("模特："),
            updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE,
            status = SManga.Status.COMPLETED,
        )
        val chapter = SChapter(
            url = getUrlWithoutDomain(doc.selectFirst(".current")!!.absUrl("href")),
            name = doc.selectFirst(".article-title")!!.text(),
            chapterNumber = 1F,
            dateUpload = DATE_FORMAT.tryParseDate(
                doc.selectFirst(".item-1")?.text()?.substringAfter("更新：")?.trim(),
                ZONE,
            ),
        )
        return SMangaUpdate(updatedManga, listOf(chapter))
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val doc = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        val prefix = doc.selectFirst(".current")!!.absUrl("href").substringBeforeLast(".html")
        val total = PAGE_SIZE_REGEX.find(doc.selectFirst(".article-title")!!.text())!!.value.toInt()
        val size = doc.select(".article-content p > img").size
        return List(total) {
            Page(
                it,
                url = prefix + (it / size).let { v -> if (v == 0) "" else "_$v" } + ".html#${it % size + 1}",
            )
        }
    }

    override suspend fun getImageUrl(page: Page): String {
        val seq = page.url.toHttpUrl().fragment!!
        val url = client.get(page.url, Fetch.DOCUMENT).asJsoup()
            .selectXpath("//*[contains(@class,'article-content')]/p[@*[contains(.,'center')]]/img[position()=$seq]")
            .first() ?: throw Exception("没找到图片")
        return "$currentBaseUrl/${stripDomain(url.absUrl("src"))}"
    }

    override fun getFilterList(data: JsonElement?) = buildFilterList()

    private fun stripDomain(url: String): String {
        val prefix = listOf("http://", "https://").firstOrNull(url::startsWith)
        return url.substringAfter(prefix ?: "").substringAfter('/')
    }

    companion object {
        val ID_REGEX = Regex("\\d+(?=\\.html)")
        val PAGE_SIZE_REGEX = Regex("\\d+(?=P)")
        val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy.MM.dd")
        val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    }
}
