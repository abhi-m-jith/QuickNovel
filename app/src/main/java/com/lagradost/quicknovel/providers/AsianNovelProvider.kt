package com.lagradost.quicknovel.providers

import android.net.Uri
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.quicknovel.ErrorLoadingException
import com.lagradost.quicknovel.HeadMainPageResponse
import com.lagradost.quicknovel.LoadResponse
import com.lagradost.quicknovel.MainAPI
import com.lagradost.quicknovel.R
import com.lagradost.quicknovel.ReleaseStatus
import com.lagradost.quicknovel.SearchResponse
import com.lagradost.quicknovel.UserReview
import com.lagradost.quicknovel.fixUrl
import com.lagradost.quicknovel.fixUrlNull
import com.lagradost.quicknovel.newChapterData
import com.lagradost.quicknovel.newReview
import com.lagradost.quicknovel.newSearchResponse
import com.lagradost.quicknovel.newStreamResponse
import com.lagradost.quicknovel.setStatus
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

object AsianNovelProvider : MainAPI() {
    override val name = "Asian Novel"
    override val mainUrl = "https://www.asianovel.net"
    override val iconId = R.drawable.icon_asianovel
    override val lang = "en"
    override val hasMainPage = true
    override val hasReviews = true
    override val usesCloudFlareKiller = true

    override val rateLimitTime = 3000L

    override val orderBys = listOf(
        "Recently Updated" to "updated",
        "Newest" to "newest",
        "Most Liked" to "likes",
        "Title A-Z" to "title"
    )

    override val tags = listOf(
        "All" to "",
        "Action" to "action",
        "Adult" to "adult",
        "Adventure" to "adventure",
        "BL" to "boylove",
        "Comedy" to "comedy",
        "Drama" to "drama",
        "Ecchi" to "ecchi",
        "Fantasy" to "fantasy",
        "Gender Bender" to "gender-bender",
        "GL & Lesbian" to "girllove",
        "Harem" to "harem",
        "Historical" to "historical",
        "Horror" to "horror",
        "Josei" to "josei",
        "Martial Arts" to "martial-arts",
        "Mature" to "mature",
        "Mecha" to "mecha",
        "Mystery" to "mystery",
        "Post-Editing" to "post-editing",
        "Psychological" to "psychological",
        "Romance" to "romance",
        "School Life" to "school-life",
        "Sci-fi" to "sci-fi",
        "Seinen" to "seinen",
        "Shoujo Ai" to "shoujo-ai",
        "Shounen" to "shounen",
        "Shounen Ai" to "shounen-ai",
        "Slice of Life" to "slice-of-life",
        "Smut" to "smut",
        "Sports" to "sports",
        "Supernatural" to "supernatural",
        "Tragedy" to "tragedy",
        "Wuxia" to "wuxia",
        "Xianxia" to "xianxia",
        "Yaoi" to "yaoi",
        "Yuri" to "yuri"
    )

    private fun String.fixApostrophes(): String = replace("#*#", "'")

    private fun Document.cards(): List<SearchResponse> {
        val newCards = select("article.fcv3-card").mapNotNull { card ->
            val href = card.selectFirst("a.fcv3-card__link")?.attr("href") ?: return@mapNotNull null
            val img = card.selectFirst("img")
            val title = img?.attr("alt")?.trim()?.ifBlank { null }
                ?: card.selectFirst(".fcv3-card__title")?.text()?.replace("#*#", "'")?.trim()
                ?: return@mapNotNull null
            val fullUrl = fixUrl(href)
            val poster = fixUrlNull(img?.attr("src")?.takeUnless { it.startsWith("data:") })
            newSearchResponse(title, fullUrl) {
                this.posterUrl = poster
            }
        }
        if (newCards.isNotEmpty()) return newCards

        return select("li.card, section > ul > li").mapNotNull { card ->
            val href = card.selectFirst("a")?.attr("href") ?: return@mapNotNull null
            val title = card.selectFirst("h3")?.text()?.trim() ?: return@mapNotNull null
            newSearchResponse(title, fixUrl(href)) {
                this.posterUrl = fixUrlNull(card.selectFirst("img")?.attr("src"))
            }
        }
    }

    override suspend fun loadMainPage(
        page: Int,
        mainCategory: String?,
        orderBy: String?,
        tag: String?
    ): HeadMainPageResponse {
        val range = if (page == 1) {
            1..2
        } else {
            val actualPage = page + 1
            actualPage..actualPage
        }
        var url = ""
        val novels = mutableListOf<SearchResponse>()
        range.forEach { r ->
            url = if (tag.isNullOrEmpty())
                "$mainUrl/stories/page/$r/?order=desc&orderby=$orderBy"
            else "$mainUrl/genre/xuanhuan/page/$r/"
            val res = app.get(url).text

            val document = Jsoup.parse(res)

            val novelss = document.select(
                ".fcv3-listing__grid article.fcv3-card"
            )

            novels.addAll(novelss.mapNotNull { novel->
                val link = novel.selectFirst("a.fcv3-card__link")
                    ?: return@mapNotNull null

                val title = novel.selectFirst(".fcv3-card__title")
                    ?.text()
                    ?: link.attr("aria-label")

                val novelUrl = link.absUrl("href")

                val image = novel.selectFirst("img.wp-post-image")
                    ?.absUrl("src")

                val stats = novel.select(".fcv3-card__stats > span")
                val chapterCount = stats.getOrNull(1)?.text()

                newSearchResponse(title, novelUrl) {
                    posterUrl = image?:"https://www.royalroad.com/dist/img/nocover-new-min.png"
                    totalChapterCount = chapterCount
                }
            })
        }

        return HeadMainPageResponse(url, novels)
    }

    private fun getRelated(document: Document): List<SearchResponse> {
        return document.select("div.yarpp-related > div > a, div.yarpp > div > a").mapNotNull { element ->
            val title = element.attr("title").ifBlank { element.text() }.fixApostrophes()
            val href = element.attr("href")
            if (title.isBlank() || href.isBlank()) return@mapNotNull null
            newSearchResponse(
                name = title,
                url = fixUrl(href)
            ) {
                posterUrl = fixUrlNull(
                    element.selectFirst("img")?.attr("src")?:"https://www.royalroad.com/dist/img/nocover-new-min.png"
                )
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val res = app.get(url).text.cleanRawHtml()
        val document = Jsoup.parseBodyFragment(res)
        val postId = document.selectFirst("link[rel=shortlink]")?.attr("href")?.substringAfter("p=")
            ?: document.selectFirst("div#fictioneer-story-data")?.attr("data-post-id")
            ?: ""

        val rawTitle = document.selectFirst("h1.story__identity-title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Title not found")
        val title = rawTitle.fixApostrophes()

        val chapters = document.select("div.chapter-group > ol > li").mapNotNull { li ->
            val a = li.selectFirst("a.chapter-group__list-item-link")
                ?: return@mapNotNull null
            newChapterData(a.text(), a.attr("href"))
        }


        return newStreamResponse(title, url, chapters) {
            this.posterUrl = document.selectFirst("img.wp-post-image")?.attr("src")?:"https://www.royalroad.com/dist/img/nocover-new-min.png"
            this.synopsis = document.selectFirst("section.story__summary")?.html()
            this.author = document.selectFirst("div.story__identity-meta > a.author")?.text()
            this.tags = document.select("div#edit-genre > a").map { it.text() }

            val statusText = document.selectFirst("span.story__status")?.text()?.trim()?.lowercase().orEmpty()
            if ("oneshot" in statusText) {
                this.status = ReleaseStatus.Completed
            } else {
                this.setStatus(statusText)
            }
            this.related = getRelated(document)
            this.reviewData = postId
            this.status = when {
                document.selectFirst(".story__status._completed") != null -> ReleaseStatus.Completed
                document.selectFirst(".story__status._paused") != null -> ReleaseStatus.Paused
                document.selectFirst(".story__status._dropped") != null -> ReleaseStatus.Dropped
                document.selectFirst(".story__status._stubbed") != null -> ReleaseStatus.Stubbed
                else -> ReleaseStatus.Ongoing
            }
        }
    }

    override suspend fun loadHtml(url: String): String? {
        val document = app.get(url).document
        document.select("script, style, svg, iframe, noscript").remove()
        val content = document.selectFirst("section#chapter-content > div")
            ?: document.selectFirst("section#chapter-content")
            ?: return null
        return content.html()
    }

    override suspend fun search(query: String,page: Int): List<SearchResponse> {
        val url = "$mainUrl/page/$page/?s=${Uri.encode(query.trim()).replace("%20", "+")}"
        val res = app.get(url).text.cleanRawHtml()
        val document = Jsoup.parse(res)

        val result = document.select(
            ".fcv3-listing__grid > article.fcv3-card"
        ).mapNotNull { card ->

            val href = card.selectFirst("a.fcv3-card__link")
                ?.attr("href")
                ?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null

            val title = card.selectFirst(".fcv3-card__title")
                ?.text()
                ?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null

            val chapterCount = card.select(
                ".fcv3-card__stats > span"
            ).getOrNull(1)?.text()

            newSearchResponse(title, href) {
                posterUrl = card.selectFirst("img")?.absUrl("src")?:"https://www.royalroad.com/dist/img/nocover-new-min.png"
                this.totalChapterCount = chapterCount
            }
        }
        return result
    }

    override suspend fun loadReviews(url: String, page: Int, data: String?): List<UserReview> {
        val postId = data ?: return emptyList()
        val apiUrl =
            "$mainUrl/wp-json/fictioneer/v1/get_story_comments?nonce=50aeb0e8c2&post_id=$postId&page=$page"
        val res = app.get(apiUrl).parsed<CommentResponse>().data.html ?: return emptyList()
        val document = Jsoup.parseBodyFragment(res)
        val reviews = document.select("li.fictioneer-comment").mapNotNull { element ->
            val body = element.selectFirst(".fictioneer-comment__body")?.html() ?: return@mapNotNull null

            newReview(body) {
                username = element.selectFirst(".fictioneer-comment__author")?.text()
                date = element.selectFirst(".fictioneer-comment__date")?.text()
            }
        }
        return reviews
    }

    data class CommentResponse(
        @JsonProperty("data") val data: CommentData,
        @JsonProperty("success") val success: Boolean? = null
    )

    data class CommentData(
        @JsonProperty("html") val html: String?
    )
}