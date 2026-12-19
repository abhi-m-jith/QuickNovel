package com.lagradost.quicknovel.providers

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.quicknovel.*
import com.lagradost.quicknovel.utils.CloudflareWebViewLoader
import com.lagradost.quicknovel.utils.WebViewPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.collections.set
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.log10
import kotlin.text.toIntOrNull

// FIX: thread-safe map (was a plain mutableMapOf used from several threads)
private val tagCache = ConcurrentHashMap<Int, Long>()

// Cache to store chapters per novelCode in-session
private val chapterListCache = LruCache<Int, List<ChapterData>>(20) // Cache up to 20 novels' chapters

private val novelLastUpdated = LruCache<Int, String>(50) // Cache last updated date per novelCode

// FIX: shared client with real timeouts for the reviews request
private val mvlHttpClient = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(8, TimeUnit.SECONDS)
    .callTimeout(10, TimeUnit.SECONDS)
    .build()

/** Cancellable version of execute(): cancelling the coroutine cancels the HTTP call */
private suspend fun Call.awaitMvlResponse(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}

fun parseJsonArray(response: String): List<Map<String, Any>> {
    val resultList = mutableListOf<Map<String, Any>>()
    val jsonArray = org.json.JSONArray(response)

    for (i in 0 until jsonArray.length()) {
        val jsonObject = jsonArray.getJSONObject(i)
        val map = mutableMapOf<String, Any>()
        val keys = jsonObject.keys()

        while (keys.hasNext()) {
            val key = keys.next()
            val value = jsonObject.get(key)
            map[key] = value
        }

        resultList.add(map)
    }

    return resultList
}

fun calculateTag(novelCode: Int): Long {
    return tagCache.getOrPut(novelCode) {
        // Existing calculation logic
        val base = 7L
        val modulus = 1999999997L
        var result = 1L
        var power = base
        var exp = novelCode.toLong()

        while (exp > 0) {
            if ((exp and 1L) == 1L) result = (result * power) % modulus
            power = (power * power) % modulus
            exp = exp shr 1
        }
        result
    }
}

class LruCache<K, V>(private val maxSize: Int) : LinkedHashMap<K, V>(maxSize, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
        return size > maxSize
    }
}

/** FIX: the cache and API store arrays as JSONArray, so a plain `as? List<*>` never matched */
private fun Any?.asStringList(): List<String> = when (this) {
    is List<*> -> filterIsInstance<String>()
    is JSONArray -> List(length()) { i -> optString(i) }
    is String -> split(",", "·", ";").map { it.trim() }
    else -> emptyList()
}

object MvlEmpyrProvider : MvlEmpyrAPI()

open class MvlEmpyrAPI : MainAPI(){
    override val name = "MVLEmpyr"
    override val mainUrl = "https://www.mvlempyr.com"
    override val hasMainPage = true
    override val hasReviews = true

    override val iconId = R.drawable.icon_mvlempyr
    override val iconBackgroundId = R.color.colorPrimaryDark

    private val apiUrl = "https://chap.heliosarchive.online/wp-json/wp/v2/mvl-novels?"
    private val chapterNamesApiUrl="https://chap.heliosarchive.online/wp-json/wp/v2/posts?"
    private val chapterApiURL = "https://www.mvlempyr.com/chapter/"

    private val commentsUrl="https://mvl-comments.mvlempyr.com/api/embed/comments"

    // FIX: written from a background coroutine and read from search threads
    @Volatile
    private var fullNovelList: List<Map<String, Any>> = emptyList()

    // FIX: stops a search and a main-page load from downloading the list twice
    private val loadMutex = Mutex()

    override val orderBys = listOf(
        "New" to "new",
        "Name (A-Z)" to "namea",
        "Name (Z-A)" to "namez",
        "Chapters Desc" to "chpd",
        "Chapters Asc" to "chpa",
        "Average Rating" to "rating",
        "Most Reviewed" to "reviews"
    )

    override val tags = listOf(
        "All" to "all",
        "Action" to "action",
        "Adult" to "adult",
        "Adventure" to "adventure",
        "Comedy" to "comedy",
        "Drama" to "drama",
        "Ecchi" to "ecchi",
        "Fan-Fiction" to "fan-fiction",
        "Fantasy" to "fantasy",
        "Gender Bender" to "gender bender",
        "Harem" to "harem",
        "Historical" to "historical",
        "Horror" to "horror",
        "Josei" to "josei",
        "Martial Arts" to "martial arts",
        "Mature" to "mature",
        "Mecha" to "mecha",
        "Mystery" to "mystery",
        "Psychological" to "psychological",
        "Romance" to "romance",
        "School Life" to "school life",
        "Sci-fi" to "sci-fi",
        "Seinen" to "seinen",
        "Shoujo" to "shoujo",
        "Shounen" to "shounen",
        "Shounen Ai" to "shounen ai",
        "Slice of Life" to "slice of life",
        "Smut" to "smut",
        "Sports" to "sports",
        "Supernatural" to "supernatural",
        "Tragedy" to "tragedy",
        "Wuxia" to "wuxia",
        "Xianxia" to "xianxia",
        "Xuanhuan" to "xuanhuan",
        "Yaoi" to "yaoi",
        "Yuri" to "yuri"
    )
    override val mainCategories = listOf(
        "All" to "All",
        "Ongoing" to "Ongoing",
        "Completed" to "Completed",
        "Hiatus" to "Hiatus"
    )

    @Volatile
    private var isLoadingRemaining = false

    fun saveFullNovelListCache(list: List<Map<String, Any>>) {
        val jsonArray = JSONArray()
        for (item in list) {
            val jsonObject = JSONObject(item)
            jsonArray.put(jsonObject)
        }

        // FIX: write to a temp file and rename, so a reader never sees a half-written file
        val file = File(MainActivity.context.filesDir, "full_novel_list.json")
        val tmp = File(MainActivity.context.filesDir, "full_novel_list.json.tmp")
        tmp.writeText(jsonArray.toString())
        tmp.renameTo(file)
    }

    fun loadFullNovelListCache(): List<Map<String, Any>> {
        val file = File(MainActivity.context.filesDir, "full_novel_list.json")
        if (!file.exists()) return emptyList()

        return try {
            val resultList = mutableListOf<Map<String, Any>>()
            val jsonArray = JSONArray(file.readText())

            for (i in 0 until jsonArray.length()) {
                val jsonObject = jsonArray.getJSONObject(i)
                val map = mutableMapOf<String, Any>()

                val keys = jsonObject.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    map[key] = jsonObject.get(key)
                }
                resultList.add(map)
            }

            resultList
        } catch (e: Exception) {
            // FIX: a corrupt cache file now falls back to a fresh download instead of crashing
            Log.e("MVLEmpyrProvider", "Failed to read novel cache", e)
            emptyList()
        }
    }

    fun isCacheValid(): Boolean {
        val file = File(MainActivity.context.filesDir, "full_novel_list.json")
        return file.exists() && (System.currentTimeMillis() - file.lastModified() < 24 * 60 * 60 * 1000L)
    }

    suspend fun ensureFullNovelListLoaded() {
        if (fullNovelList.isNotEmpty()) return

        loadMutex.withLock {
            // Another caller may have finished loading while we waited for the lock
            if (fullNovelList.isNotEmpty()) return

            if (isCacheValid()) {
                val cached = loadFullNovelListCache()
                if (cached.isNotEmpty()) {
                    fullNovelList = cached
                    return
                }
            }

            val response = app.get("${apiUrl}per_page=200", timeout = 60).body.string()

            val initialList = parseJsonArray(response)
            fullNovelList = initialList

            // FIX: do NOT save the partial 200-item list here. Saving it made the cache look
            // valid for 24h even if the full download below failed. Only the full list is cached.

            // Fetch remaining in the background
            fetchRemainingFullNovelListInBackground(initialList.size)
        }
    }

    suspend fun LoadAllNovelsNow()
    {
        if (isCacheValid()) {
            val cached = loadFullNovelListCache()
            if (cached.isNotEmpty()) {
                fullNovelList = cached
                return
            }
        }

        val totalUrl = "${apiUrl}per_page=15000"
        val response = app.get(totalUrl, timeout = 60).body.string()
        val fullList = parseJsonArray(response)
        fullNovelList = fullList
        saveFullNovelListCache(fullNovelList)
    }

    private fun fetchRemainingFullNovelListInBackground(alreadyFetched: Int) {
        if (isLoadingRemaining) return // prevent duplicate calls
        isLoadingRemaining = true

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val totalUrl = "${apiUrl}per_page=15000"
                val response = app.get(totalUrl, timeout = 60).body.string()
                val fullList = parseJsonArray(response)

                // Only update if we actually got more
                if (fullList.size > alreadyFetched) {
                    fullNovelList = fullList
                    saveFullNovelListCache(fullNovelList)
                    Log.d("MVLEmpyrProvider", "Novels Fully loaded")
                    // Optionally notify the UI (e.g., via LiveData or callback)
                }
            } catch (e: Exception) {
                Log.e("MVLEmpyrProvider", "Error fetching remaining novels", e)
            } finally {
                isLoadingRemaining = false
            }
        }
    }

    override var isChapterCountFilterNeeded = true

    // Enhanced sorting and filtering function with detailed logs
    fun sortAndFilterNovels(
        fullNovelList: List<Map<String, Any>>,
        orderBy: String?,
        status: String?,  // mainCategory is status
        genre: String?    // tag is actually genre
    ): List<Map<String, Any>> {

        //Log.d("NovelSortFilter", "---- sortAndFilterNovels START ----")
        //Log.d("NovelSortFilter", "Input list size: ${fullNovelList.size}")
        Log.d("NovelSortFilter", "Parameters -> orderBy=$orderBy, status=$status, genre=$genre")

        // First, filter based on status and genre
        val filteredList = fullNovelList.filter { novel ->
            var matches = true

            // Status filtering
            if (!status.isNullOrEmpty()&& !status.equals("All", ignoreCase = true)) {
                val novelStatus = novel["status"] as? String ?: ""
                val matchStatus = novelStatus.equals(status, ignoreCase = true)
                if (!matchStatus) {
                    matches = false
                }
                // Log.d("NovelSortFilter", "Status check: novel='${novel["name"]}' -> $novelStatus vs $status = $matchStatus")
            }

            // Genre filtering
            if (!genre.isNullOrEmpty() && !genre.equals("all", ignoreCase = true) && matches) {
                val genres = novel["genre"].asStringList()

                val matchGenre = genres.any { it.equals(genre, ignoreCase = true) }
                if (!matchGenre) {
                    matches = false
                }

                //Log.d("NovelSortFilter","Genre check: novel='${novel["name"]}' -> ${genres.joinToString()} vs $genre = $matchGenre")
            }

            matches
        }

        //Log.d("NovelSortFilter", "Filtered list size: ${filteredList.size}")

        // Then sort based on orderBy parameter
        val sortedList = when (orderBy) {
            "new" -> filteredList.sortedByDescending {
                it["createdOn"] as? String
            }
            "chpd" -> filteredList.sortedByDescending {
                (it["total-chapters"] as? Number)?.toInt() ?: 0
            }
            "chpa" -> filteredList.sortedBy {
                (it["total-chapters"] as? Number)?.toInt() ?: 0
            }
            "rating" -> filteredList.sortedByDescending { novel ->
                val rating = (novel["average-review"] as? Number)?.toDouble() ?: 0.0
                val reviews = (novel["total-reviews"] as? Number)?.toInt() ?: 0
                rating * log10(reviews + 1.0)
            }
            "reviews" -> filteredList.sortedByDescending {
                (it["total-reviews"] as? Number)?.toInt() ?: 0
            }
            "rank" -> filteredList.sortedBy {
                (it["rank"] as? Number)?.toInt() ?: Int.MAX_VALUE
            }
            "weekly_rank" -> filteredList.sortedBy {
                (it["weekly-rank"] as? Number)?.toInt() ?: Int.MAX_VALUE
            }
            "monthly_rank" -> filteredList.sortedBy {
                (it["monthly-rank"] as? Number)?.toInt() ?: Int.MAX_VALUE
            }
            "namea" -> filteredList.sortedBy {
                it["name"] as? String ?: ""
            }
            "namez" -> filteredList.sortedByDescending {
                it["name"] as? String ?: ""
            }
            else -> filteredList
        }

        //Log.d("NovelSortFilter", "Full list size: ${fullNovelList.size}  Sorted list size: ${sortedList.size}")


        return sortedList
    }

    override fun ResetFiltersandPage() {
        ChapterFilter=LibraryHelper.ChapterCountFilter.ALL
    }

    private val webViewLoader by lazy {
        CloudflareWebViewLoader(MainActivity.context, WebViewPool(MainActivity.context, maxSize = 4))
    }


    override suspend fun loadMainPage(
        page: Int,
        mainCategory: String?,
        orderBy: String?,
        tag: String?
    ): HeadMainPageResponse {
        val itemsPerPage = 30

        // Fetch only once when fullNovelList is empty
        ensureFullNovelListLoaded()



        // Use the enhanced sorting and filtering function
        val sortedItems = sortAndFilterNovels(fullNovelList, orderBy, mainCategory, tag)

        val myFilteredItems=sortedItems.mapNotNull { item->
            val chapterCount=item["total-chapters"].toString()
            if(!LibraryHelper.isChapterCountInRange(ChapterFilter,chapterCount))
            {
                return@mapNotNull null
            }
            else{
                item
            }
        }

        val pagedItems = myFilteredItems.drop((page - 1) * itemsPerPage).take(itemsPerPage)

        val items = pagedItems.mapNotNull { item ->

            val chapterCount=item["total-chapters"].toString()
            val name = item["name"] as? String ?: return@mapNotNull null
            val slug = item["slug"] as? String ?: return@mapNotNull null
            val novelCode = (item["novel-code"] as? Number)?.toInt() ?: return@mapNotNull null
            val coverUrl = "https://assets.mvlempyr.app/images/300/${novelCode}.webp"
            val link=fixUrlNull("/novel/$slug")?: return@mapNotNull null

            newSearchResponse(name, link) {
                posterUrl = coverUrl;
                totalChapterCount=chapterCount
            }
        }

        return HeadMainPageResponse(mainUrl, items)

    }

    override suspend fun search(query: String): List<SearchResponse> {
        //Log.d("MVLEmpyrProvider", "Searching for: $query")

        ensureFullNovelListLoaded()

        val queryLower = query.lowercase()

        val filteredItems = fullNovelList.filter { item ->
            val name = (item["name"] as? String)?.lowercase() ?: ""
            val author = (item["author-name"] as? String)?.lowercase() ?: ""
            // FIX: tags/genre are stored as JSONArray, so they were always empty before
            val tags = item["tags"].asStringList().joinToString(" ").lowercase()
            val genres = item["genre"].asStringList().joinToString(" ").lowercase()
            val synopsis = (item["synopsis-text"] as? String)?.lowercase() ?: ""
            val associatedNames = (item["associated-names"] as? String)?.lowercase() ?: ""

            name.contains(queryLower) ||
                    author.contains(queryLower) ||
                    tags.contains(queryLower) ||
                    genres.contains(queryLower) ||
                    synopsis.contains(queryLower) ||
                    associatedNames.contains(queryLower)
        }

        return filteredItems.mapNotNull { item ->
            val name = item["name"] as? String ?: return@mapNotNull null
            val slug = item["slug"] as? String ?: return@mapNotNull null
            val novelCode = (item["novel-code"] as? Number)?.toInt() ?: return@mapNotNull null
            val coverUrl = "https://assets.mvlempyr.app/images/300/${novelCode}.webp"
            val chapterCount=item["total-chapters"].toString()

            //Log.d("MVLEmpyrProvider", "Search Result: name=$name, slug=$slug")

            val url = fixUrlNull("/novel/$slug") ?: return@mapNotNull null

            newSearchResponse(name, url) {
                this.posterUrl = coverUrl
                this.latestChapter = chapterCount
                this.totalChapterCount=chapterCount
            }
        }
    }


    override suspend fun load(url: String): LoadResponse {
        isOpeningBook=true
        val slugRegex = Regex("/novel/([^/]+)")
        val slug = slugRegex.find(url)?.groupValues?.get(1) ?: throw ErrorLoadingException("Slug not found")

        // Fetch only once when fullNovelList is empty
        LoadAllNovelsNow();


        val novelData = fullNovelList.find { it["slug"] == slug } ?: throw ErrorLoadingException("Novel not found")

        val name = novelData["name"] as? String ?: throw ErrorLoadingException("Name not found")
        //Log.d("MVLEmpyrProvider", "Load Result: name=$name, slug=$slug")
        val author = novelData["author-name"] as? String
        val novelCode = (novelData["novel-code"] as? Number)?.toInt() ?: 0
        val poster = "https://assets.mvlempyr.app/images/300/${novelCode}.webp"
        val synopsisHtml = novelData["synopsis"] as? String
        val synopsisText = Jsoup.parse(synopsisHtml.toString()).text()
        val status = novelData["status"] as? String
        val totalChapters = (novelData["total-chapters"] as? Number)?.toInt() ?: 0
        val tag = calculateTag(novelCode)

        val ReviewCount=(novelData["total-reviews"] as? Number)?.toInt() ?: 0
        val Ratingscore=novelData["average-review"]?.toString()
        val genreList = (novelData["genre"] as? JSONArray)?.let { array ->
            (0 until array.length()).map { array.getString(it) }
        }

        //Log.d("MVLEmpyrProvider", "${novelData["genre"]}")
        //Log.d("MVLEmpyrProvider", "${totalChapters}")


        val chapters = mutableListOf<ChapterData>()

        var currentPage = 1
        val perPage = 500
        var fetchedAll = false

        while (!fetchedAll) {
            val chaptersApiUrl = chapterNamesApiUrl+"tags=$tag&per_page=$perPage&page=$currentPage"
            //Log.d("MVLEmpyrProvider", "Fetching chapters page $currentPage")
            val apiResponse = app.get(chaptersApiUrl).parsed<List<Map<String, Any>>>()

            if (apiResponse.isEmpty()) {
                fetchedAll = true
            } else {
                val pageChapters = apiResponse.mapNotNull { item ->
                    val acf = item["acf"] as? Map<*, *> ?: return@mapNotNull null
                    val chapterName = acf["ch_name"] as? String ?: return@mapNotNull null
                    val chapterUrl = item["link"] as? String ?: return@mapNotNull null

                    val chapterurlMatch = Regex("/chapter/(\\d+)-(\\d+)").find(chapterUrl)
                    if (chapterurlMatch != null) {
                        //val novelCode = chapterurlMatch.groupValues[1]
                        val chapterNumber = chapterurlMatch.groupValues[2]
                        val newchapterUrl = "${chapterApiURL}${novelCode}-${chapterNumber}"
                        newChapterData(chapterName, fixUrl(newchapterUrl))
                    }
                    else{
                        newChapterData(chapterName, fixUrl(chapterUrl))
                    }

                }

                chapters.addAll(pageChapters)

                // If fewer than perPage results were returned, it means this was the last page
                if (apiResponse.size < perPage) {
                    fetchedAll = true
                } else {
                    currentPage++
                }
            }
        }

        chapters.reverse() // Reverse to have chapter 1 first



        return newStreamResponse(name,fixUrl(url), chapters) {
            this.author = author
            this.posterUrl = poster
            this.synopsis = synopsisText
            this.score=Score.from5(Ratingscore)
            this.peopleVoted=ReviewCount
            this.tags=genreList
            reviewData=slug
            setStatus(status)
        }
    }

    override suspend fun loadHtml(url: String): String? {

        val fullUrl = fixUrl(url)
        //Log.d("MVLEmpyrProvider", "Loading Chapter HTML from URL: $fullUrl")
        val document = app.get(fullUrl).document
        val title = document.selectFirst("h2.chapter-name")?.text() ?: ""
        val contentElement = document.selectFirst("div#chapter") ?: return null

        return if (title.isEmpty())
            contentElement.html()
        else
            "<p>$title</p><br>${contentElement.html()}"
    }


    override suspend fun loadReviews(url: String, page: Int, data: String?): List<UserReview>
    {
        if (page > 1) return emptyList()
        val json = """
        {
            "host": "www.mvlempyr.com",
            "path": "/novel/$data"
        }
    """.trimIndent()

        val requestBody = json.toRequestBody(
            "application/json; charset=utf-8".toMediaType()
        )

        val request = Request.Builder()
            .url("https://mvl-comments.mvlempyr.com/api/embed/comments")
            .post(requestBody)
            .addHeader("Origin", "https://www.mvlempyr.io")
            .addHeader("Referer", "https://www.mvlempyr.io/")
            .build()

        // FIX: cancellable request with a timeout (was a blocking execute() on a new client)
        val (ok, code, infoBody) = mvlHttpClient.newCall(request).awaitMvlResponse().use { r ->
            Triple(r.isSuccessful, r.code, withContext(Dispatchers.IO) { r.body?.string() })
        }

        if (infoBody == null) throw ErrorLoadingException("Empty book info")
        if (!ok) throw ErrorLoadingException("Comments request failed: $code")

        val reviewInfo = JSONObject(infoBody)

        val commenters = reviewInfo.getJSONArray("commenters")
        val comments = reviewInfo.getJSONArray("comments")

        val sortedComments = (0 until comments.length())
            .map { comments.getJSONObject(it) }
            .sortedByDescending { it.optString("createdTime") }

        // Map commenter IDs to usernames
        val users = mutableMapOf<String, String>()
        val useravatars = mutableMapOf<String, Boolean>()

        for (i in 0 until commenters.length()) {
            val user = commenters.getJSONObject(i)
            users[user.getString("id")] = user.getString("name")
            useravatars[user.getString("id")]=user.getBoolean("hasAvatar")
        }

        val avatarAPIurl="https://mvl-comments.mvlempyr.com/api/users"
        val avatarFallbackAPIurl="https://avatar.shifaul.dev/username"

        val reviews = mutableListOf<UserReview>()

        for (comment in sortedComments) {

            if (comment.optBoolean("isDeleted") ||
                !comment.optBoolean("isApproved")
            ) continue

            val userId = comment.optString("userCreated")
            val username = users[userId] ?: "Unknown"

            val html = comment.optString("html")

            val showimage=useravatars[userId]== true

            val timestamp = comment.optString("createdTime")

            val dateStr = try {
                val date = SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                    Locale.US
                ).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(timestamp)!!

                val now = Date()
                val diff = now.time - date.time

                val minutes = diff / (1000 * 60)
                val hours = diff / (1000 * 60 * 60)
                val days = diff / (1000 * 60 * 60 * 24)

                when {
                    diff < 0 -> "just now"
                    minutes < 1 -> "just now"
                    minutes < 60 -> "$minutes minutes ago"
                    hours < 24 -> "$hours hours ago"
                    days == 1L -> "yesterday"
                    days < 7 -> "$days days ago"
                    days < 14 -> "last week"
                    days < 30 -> "${days / 7} weeks ago"
                    days < 60 -> "last month"
                    days < 365 -> "${days / 30} months ago"
                    days < 730 -> "last year"
                    else -> "${days / 365} years ago"
                }
            } catch (e: Exception) {
                null
            }


            val avatarImgUrl=if(showimage){"$avatarAPIurl/$userId/avatar?size=L"}else{"$avatarFallbackAPIurl?username=${username}&size=64&shape=square&format=png&uppercase=true&bold=true"}

            reviews.add(
                UserReview(
                    username = username,
                    review = html,
                    avatarUrl = fixUrlNull(avatarImgUrl),
                    date = dateStr
                )
            )
        }

        return reviews
    }
}