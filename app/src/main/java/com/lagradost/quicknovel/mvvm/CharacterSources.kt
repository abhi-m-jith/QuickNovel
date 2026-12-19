package com.lagradost.quicknovel.mvvm

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class AnimeCharacter(
    val id: Int,
    val names: List<String>,
    val image: String,
    val series: String? = null
)

data class SeriesInfo(
    val id: Int,
    val title: String,
    val cover: String?,
    val format: String?
)



class BookCharacterConfig(
    val series: MutableList<SeriesInfo> = mutableListOf()
)

// org.json returns the string "null" for JSON nulls, so guard it
private fun JSONObject.str(k: String): String? =
    if (isNull(k)) null else getString(k).trim().ifEmpty { null }

private val TITLE_WORDS = setOf(
    "professor", "doctor", "dr", "captain", "mr", "mrs", "miss", "lord", "lady",
    "sir", "king", "queen", "prince", "princess", "master", "sensei", "officer",
    "chief", "general"
)

public fun expandedNames(names: List<String>): Set<String> = buildSet {
    names.forEach { name ->
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return@forEach

        add(cleanName)

        val words = cleanName.split(Regex("\\s+"))
        val first = words.first().lowercase()

        // Professor Samuel Oak -> Professor Oak
        // Doctor John Watson -> Doctor Watson
        if (words.size >= 3 && first in TITLE_WORDS) {
            add("${words.first()} ${words.last()}")
        }
    }
}

object AniListApi {
    private val client = OkHttpClient()

    /** Never matched on their own, otherwise every "Professor" in the text would be tagged. */


    private fun post(query: String, vars: JSONObject): JSONObject {
        val body = JSONObject().put("query", query).put("variables", vars)
            .toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("https://graphql.anilist.co").post(body).build()
        client.newCall(req).execute().use { r ->
            check(r.isSuccessful) { "AniList error ${r.code}" }   // 429 = rate limited (~90/min)
            return JSONObject(r.body!!.string()).getJSONObject("data")
        }
    }

    private fun JSONObject.fromAniList(series: String?): AnimeCharacter {
        val n = getJSONObject("name")
        val names = linkedSetOf<String>()

        fun addName(value: String?) {
            value?.takeIf { it.length >= 2 }?.let(names::add)
        }

        // Main and preferred names
        addName(n.str("full"))
        addName(n.str("userPreferred"))

        // First and last names
        listOf("first", "last").forEach { key ->
            n.str(key)
                ?.takeIf {
                    it.length >= 3 && it.lowercase() !in TITLE_WORDS
                }
                ?.let(names::add)
        }

        // Original-language name
        addName(n.str("native"))

        // Alternative names (can include English/localized names)
        listOf("alternative", "alternativeSpoiler").forEach { key ->
            val alternatives = n.optJSONArray(key) ?: return@forEach

            for (i in 0 until alternatives.length()) {
                val alt = alternatives.optString(i).takeIf { it != "null" }?.trim() ?: continue
                //addName(alternatives.optString(i).takeIf { it != "null" })
                if (' ' in alt) addName(alt)
            }
        }

        return AnimeCharacter(
            getInt("id"),
            names.toList(),
            getJSONObject("image").getString("large"),
            series
        )
    }

    fun searchSeries(q: String): List<SeriesInfo> {
        val d = post(
            "query(\$q:String){Page(perPage:20){media(search:\$q,sort:SEARCH_MATCH){" +
                    "id format title{romaji english} coverImage{medium}}}}",
            JSONObject().put("q", q)
        )
        val arr = d.getJSONObject("Page").getJSONArray("media")
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val t = o.getJSONObject("title")
            SeriesInfo(
                o.getInt("id"),
                t.str("english") ?: t.str("romaji") ?: "?",
                o.optJSONObject("coverImage")?.str("medium"),
                o.str("format")
            )
        }
    }

    /** Blocking. Main roles first, capped at maxPages * 50 characters. */
    fun seriesCharacters(s: SeriesInfo, maxPages: Int = 10): List<AnimeCharacter> {
        val out = mutableListOf<AnimeCharacter>()
        var page = 1
        while (page <= maxPages) {
            val d = post(
                "query(\$id:Int,\$p:Int){Media(id:\$id){characters(page:\$p,perPage:50,sort:[ROLE,FAVOURITES_DESC]){" +
                        "pageInfo{hasNextPage} nodes{" +
                        "id " +
                        "name{" +
                        "full first last middle native " +
                        "alternative alternativeSpoiler userPreferred" +
                        "} " +
                        "image{large}" +
                        "}}}}",
                JSONObject().put("id", s.id).put("p", page)
            )
            val ch = d.getJSONObject("Media").getJSONObject("characters")
            val nodes = ch.getJSONArray("nodes")
            for (i in 0 until nodes.length()) {
                out.add(nodes.getJSONObject(i).fromAniList(s.title))
            }
            if (!ch.getJSONObject("pageInfo").getBoolean("hasNextPage")) break
            page++
            Thread.sleep(700)   // stay well under the rate limit
        }
        return out
    }
}

object CharacterStore {
    private fun dir(c: Context) = File(c.filesDir, "characters").apply { mkdirs() }
    private fun bookFile(c: Context, key: String) = File(dir(c), "book_${key.hashCode()}.json")

    // "series2_" instead of "series_": older cached lists used the previous name rules,
    // so this forces a one-time refetch. Bump the number again if name rules change.
    private fun seriesFile(c: Context, id: Int) = File(dir(c), "series4_$id.json")

    private fun AnimeCharacter.toJson() = JSONObject()
        .put("id", id)
        .put("names", JSONArray(names))
        .put("image", image)
        .put("series", series)

    private fun JSONObject.toCharacter() = AnimeCharacter(
        getInt("id"),
        getJSONArray("names").let { a -> List(a.length()) { a.getString(it) } },
        getString("image"),
        str("series")
    )

    fun loadConfig(c: Context, key: String): BookCharacterConfig {
        val f = bookFile(c, key)
        if (!f.exists()) return BookCharacterConfig()
        return runCatching {
            val s = JSONObject(f.readText()).getJSONArray("series")
            BookCharacterConfig(MutableList(s.length()) { i ->
                s.getJSONObject(i).let {
                    SeriesInfo(it.getInt("id"), it.getString("title"), it.str("cover"), it.str("format"))
                }
            })
        }.getOrDefault(BookCharacterConfig())
    }

    fun saveConfig(c: Context, key: String, cfg: BookCharacterConfig) {
        val o = JSONObject().put("series", JSONArray(cfg.series.map {
            JSONObject()
                .put("id", it.id)
                .put("title", it.title)
                .put("cover", it.cover)
                .put("format", it.format)
        }))
        bookFile(c, key).writeText(o.toString())
    }

    /** Cached on disk after the first fetch. Blocking: call on Dispatchers.IO. */
    fun seriesCharacters(c: Context, s: SeriesInfo): List<AnimeCharacter> {
        if (LocalCharacterSource.isPokedex(s)) return emptyList()
        if (LocalCharacterSource.isLocal(s)) return LocalCharacterSource.load(c, s)

        val f = seriesFile(c, s.id)
        if (f.exists()) runCatching {
            val a = JSONArray(f.readText())
            return List(a.length()) { a.getJSONObject(it).toCharacter() }
        }
        val list = AniListApi.seriesCharacters(s)
        f.writeText(JSONArray(list.map { it.toJson() }).toString())
        return list
    }
}