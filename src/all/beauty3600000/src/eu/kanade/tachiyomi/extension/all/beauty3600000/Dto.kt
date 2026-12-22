package eu.kanade.tachiyomi.extension.all.beauty3600000

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.UpdateStrategy
import kotlinx.serialization.Serializable
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

@Serializable
class PostDto(
    val id: Int,
    val link: String,
    val title: RenderedDto,
    val content: RenderedDto,
    val date: String,
) {
    fun toSManga() = SManga(
        url = id.toString(),
        title = this@PostDto.title.rendered.decodeHtmlEntities()
            .takeIf { it.isNotBlank() }
            ?: throw Exception("Title is mandatory"),
        thumbnailUrl = Jsoup.parseBodyFragment(content.rendered).selectFirst("img")?.attr("src"),
        status = SManga.Status.COMPLETED,
        updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE,
    )

    fun toSChapter() = SChapter(
        url = id.toString(),
        name = "Gallery",
    )
}

@Serializable
class RenderedDto(
    val rendered: String,
)

private fun String.decodeHtmlEntities(): String = Parser.unescapeEntities(this, false)

@Serializable
class TermDto(
    val id: Int,
    val name: String,
    val slug: String,
)
