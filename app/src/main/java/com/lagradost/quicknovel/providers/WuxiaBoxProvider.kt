package com.lagradost.quicknovel.providers


import android.util.Log
import com.lagradost.quicknovel.ChapterData
import com.lagradost.quicknovel.CommonActivity.showToast
import com.lagradost.quicknovel.ErrorLoadingException
import com.lagradost.quicknovel.HeadMainPageResponse
import com.lagradost.quicknovel.LibraryHelper
import com.lagradost.quicknovel.LoadResponse
import com.lagradost.quicknovel.MainAPI
import com.lagradost.quicknovel.R
import com.lagradost.quicknovel.SearchResponse
import com.lagradost.quicknovel.fixUrl
import com.lagradost.quicknovel.fixUrlNull
import com.lagradost.quicknovel.newChapterData
import com.lagradost.quicknovel.newSearchResponse
import com.lagradost.quicknovel.newStreamResponse
import com.lagradost.quicknovel.providers.WebnovelFanficAPI.Companion.MOBILE_USER_AGENT
import com.lagradost.quicknovel.setStatus
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.nodes.Document

object WuxiaBoxProvider : WuxiaBoxAPI()

open class WuxiaBoxAPI : MainAPI() {
    override val name = "WuxiaBox"
    override val mainUrl = "https://www.wuxiabox.com"
    override val iconId = R.drawable.icon_wuxiabox
    override val usesCloudFlareKiller = true

    override var isChapterCountFilterNeeded=true
    var lastLoadedPage=0
    val minBooksNeeded=11
    val maxPagesToFetch=10
    val seenUrls = HashSet<String>()
    override val hasMainPage = true

    override val mainCategories = listOf(
        "All" to "all",
        "Completed" to "Completed",
        "Ongoing" to "Ongoing"
    )
    override val tags = listOf(
        "All" to "all",
        "Fan-Fic" to "fan-fiction",
        "Faloo" to "faloo",
        "Action" to "action",
        "Adventure" to "adventure",
        "Comedy" to "comedy",
        "CRomance" to "contemporary-romance",
        "Drama" to "drama",
        "Eastern Fantasy" to "eastern-fantasy",
        "Fantasy" to "fantasy",
        "Fantasy Romance" to "fantasy-romance",
        "Gender Bender" to "gender-bender",
        "Harem" to "harem",
        "Historical" to "historical",
        "Horror" to "horror",
        "Josei" to "josei",
        "Lolicon" to "lolicon",
        "Magical Realism" to "magical-realism",
        "Martial Arts" to "martial-arts",
        "Mecha" to "mecha",
        "Mystery" to "mystery",
        "Psychological" to "psychological",
        "Romance" to "romance",
        "School Life" to "school-life",
        "Sci-fi" to "sci-fi",
        "Seinen" to "seinen",
        "Shoujo" to "shoujo",
        "Shounen" to "shounen",
        "Shounen Ai" to "shounen-ai",
        "Slice of Life" to "slice-of-life",
        "Sports" to "sports",
        "Supernatural" to "supernatural",
        "Tragedy" to "tragedy",
        "Video Games" to "video-games",
        "Wuxia" to "wuxia",
        "Xianxia" to "xianxia",
        "Xuanhuan" to "xuanhuan",
        "Yaoi" to "yaoi",
        "Two-D" to "two-dimensional",
        "Erciyuan" to "erciyuan",
        "Game" to "game",
        "Military" to "military",
        "Urban Life" to "urban-life",
        "Yuri" to "yuri",
        "Chinese" to "chinese",
        "Japanese" to "japanese",
        "Hentai" to "hentai",
        "Isekai" to "isekai",
        "Magic" to "magic",
        "Shoujo Ai" to "shoujo-ai",
        "Urban" to "urban",
        "VR" to "virtual-reality",
        "Wuxia Xianxia" to "wuxia_xianxia",
        "Official" to "official_circles",
        "Sci-fi" to "science_fiction",
        "Thriller" to "suspense_thriller",
        "Travel Through Time" to "travel_through_time"
    )

    override val orderBys = listOf("New" to "newstime", "Popular" to "onclick", "Updates" to "lastdotime")

    override fun FABFilterApplied() {
        lastLoadedPage=0
        seenUrls.clear()
    }
    override fun ResetFiltersandPage() {
        FABFilterApplied()
        ChapterFilter= LibraryHelper.ChapterCountFilter.ALL
    }

    override suspend fun loadMainPage(
        page: Int,
        mainCategory: String?,
        orderBy: String?,
        tag: String?
    ): HeadMainPageResponse
    {
        var p=page
        if(page>0){
            p=page-1
        }
        val collectedResults = mutableListOf<SearchResponse>()
        var currentPage = if (p <= lastLoadedPage) lastLoadedPage else p
        var pagesFetched = 0 // optional safety cap

        suspend fun fetchPage(pp: Int): Pair<List<SearchResponse>, Boolean> {
            val url = "$mainUrl/list/${tag}/${mainCategory}-${orderBy}-${pp}.html"
            val document = app.get(url, timeout = 60).document

            val rawItems = document.select("li.novel-item")
            val isLast = rawItems.isNotEmpty()

            val filtered_list=rawItems.mapNotNull { select ->
                val a = select.selectFirst("a[title]") ?: return@mapNotNull null
                val title =
                    a.attr("title").takeIf { it.trim().isNotEmpty() }
                        ?: a.selectFirst("h4.novel-title")
                            ?.text() ?: return@mapNotNull null

                val href = a.attr("href")
                val chapterCount = select.selectFirst(".novel-stats:has(i.material-icons:contains(book))")
                    ?.text()
                    ?.replace("book", "")
                    ?.trim()
                    ?.substringBefore(" ")

                if (!LibraryHelper.isChapterCountInRange(ChapterFilter, chapterCount.toString())) {
                    return@mapNotNull null
                }

                // Skip duplicates across loads
                if (!seenUrls.add(href)) {
                    return@mapNotNull null
                }

                newSearchResponse(
                    name = title,
                    url = href
                ) {
                    posterUrl = fixUrlNull(select.selectFirst("img")?.let {
                        it.attr("data-src").ifBlank { it.attr("src") }
                    })
                    totalChapterCount = chapterCount
                }
            }


            lastLoadedPage = pp
            return Pair(filtered_list, isLast)
        }
        while (collectedResults.size < minBooksNeeded && pagesFetched < maxPagesToFetch) {
            val (pageResults, hadRawItems) = fetchPage(currentPage)

            // If there were no raw items on this page, it's the end — break
            if (!hadRawItems) break

            // Add whatever passed the filters (could be empty) and continue to next page if needed
            if (pageResults.isNotEmpty()) {
                collectedResults.addAll(pageResults)
            }

            // Prepare for next iteration
            currentPage++
            pagesFetched++
        }
        val url = "$mainUrl/list/${tag}/${mainCategory}-${orderBy}-${lastLoadedPage}.html"
        return HeadMainPageResponse(url, collectedResults)
    }

    private fun getRelated(document: Document): List<SearchResponse> {
        return document.select("div.section-body > ul.novel-list > li").mapNotNull { element ->
            val href = element.selectFirst("a")?.attr("href") ?: return@mapNotNull null
            val title = element.selectFirst("h5")?.text() ?: return@mapNotNull null
            val chapterCount = Regex("""Chapter\s+(\d+)""").find(element.select(".novel-stats").text())?.groupValues?.get(1)
            newSearchResponse(
                name = title,
                url = href
            ) {
                posterUrl = fixUrlNull(
                    element.selectFirst("img")?.attr("data-src")
                )
                totalChapterCount = chapterCount
            }
        }
    }

    override suspend fun load(url: String): LoadResponse?
    {
        val document = app.get(url).document


        val title = document.selectFirst("h1.novel-title")?.text()?: return null
        val author = document.selectFirst("div.author [itemprop=author]")?.text()
        val synopsis = document.selectFirst("meta[itemprop=description]")?.attr("content")
            ?: document.selectFirst("div.summary, div.desc, #intro")?.text()
            ?: ""

        val cover = document.selectFirst("div.fixed-img img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }

        val status = document.selectFirst("div.header-stats strong:matches(Ongoing|Completed)")?.text()


        // Extract bookId from the novel URL
        val bookId = url.substringAfterLast("/").substringBefore(".html")


        val chapters = mutableListOf<ChapterData>()

        var currentPage = 0
        while (true) {
            val chaptersPageUrl = "$mainUrl/e/extend/fy.php?page=$currentPage&wjm=$bookId&X-Requested-With=XMLHttpRequest&_=${System.currentTimeMillis()}"

            val doc = app.get(chaptersPageUrl).document
            val chapterElements = doc.select("ul.chapter-list li")

            if (chapterElements.isEmpty()) break

            val pageChapters = chapterElements.mapNotNull { li ->
                val link = li.selectFirst("a") ?: return@mapNotNull null
                val url = fixUrl(link.attr("href"))
                val title = link.selectFirst("strong.chapter-title")?.text()?.trim().orEmpty()
                newChapterData(name = title, url = url)
            }

            chapters.addAll(pageChapters)
            currentPage++
        }


        return newStreamResponse(title,fixUrl(url), chapters) {
            this.author = author
            this.posterUrl = fixUrlNull(cover)
            this.synopsis = synopsis
            setStatus(status)
            related = getRelated(document)
        }
    }

    override suspend fun loadHtml(url: String): String? {
        val fullUrl = fixUrl(url)
        val document = app.get(fullUrl, headers = cloudflareHeaders(waitSelector = "div.chapter-content")).document
        // Select the actual chapter text container
        val contentElement = document.selectFirst("div.chapter-content")?:return null

        // Remove ad placeholders/images
        contentElement.select("img[src*=disable-blocker.jpg], script, div[align=center]").forEach { it.remove() }

        // Get the HTML string for display
        return contentElement.html()
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val response = app.post(
            "$mainUrl/e/search/index.php",
            data = mapOf(
                "show" to "title",
                "tempid" to "1",
                "tbname" to "news",
                "keyboard" to query // your search keyword
            ),
            allowRedirects = true
        )
        // The server redirects with url result/?searchid=XXXXX
        val redirectValue = response.url

        // Regex to pull out the digits after searchid=
        val searchId = Regex("searchid=(\\d+)").find(redirectValue)?.groupValues?.get(1)

        val url = "$mainUrl/e/search/result/?searchid=$searchId"
        val document = app.get(url, headers = cloudflareHeaders(waitSelector = "li.novel-item")).document
        return document.select("li.novel-item").mapNotNull { element ->
                val node = element.selectFirst("a[title]") ?: return@mapNotNull null
                val href = fixUrl(node.attr("href"))
                val title = node.attr("title")
                    .ifBlank { element.selectFirst("h4.novel-title")?.text() }
                    ?: return@mapNotNull null

                val cover = element.selectFirst("img")?.let {
                    it.attr("data-src").ifBlank { it.attr("src") }
                }
                val chapterCount = element.selectFirst(".novel-stats:has(i.material-icons:contains(book))")
                    ?.text()
                    ?.replace("book", "")
                    ?.trim()
                    ?.substringBefore(" ")

                newSearchResponse(title, href) {
                    posterUrl = fixUrlNull(cover)
                    totalChapterCount=chapterCount
                }
        }
    }

}