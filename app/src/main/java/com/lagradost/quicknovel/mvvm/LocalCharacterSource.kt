package com.lagradost.quicknovel.mvvm

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken

/**
 * Characters that come from JSON files bundled in res/raw instead of AniList.
 *
 * Files (lowercase names are REQUIRED by Android):
 *   res/raw/marvel.json   {"MARVEL":[{"name":"Peter Parker","imageUrl":"https://..."}, ...]}
 *   res/raw/dc.json       {"DC":[ ... ]}
 *   res/raw/got.json      {"GOT":[ ... ]}   (extra fields like pageId / wikiUrl are fine)
 * An optional "aliases": ["Iron Man"] on an entry adds extra match names.
 *
 * The JSON is streamed (marvel.json is ~9 MB, 41k entries) so it never sits in memory as one string.
 * Series ids are NEGATIVE so they never collide with AniList ids.
 */
data class LocalPreset(
    val id: Int,
    val title: String,
    /** File name in res/raw WITHOUT extension. */
    val rawName: String,
    /** Key of the array inside the JSON object. */
    val key: String,
    /**
     * Big wikis have one-word pages like "Peter" or "Bridget" for minor characters, which would
     * underline every such first name in a novel. Drops one-word entries that are common given names.
     */
    val dropGivenNames: Boolean
)

object LocalCharacterSource {

    /** Fandom image width in px. 0 = use the URL as-is. Full-size comic covers can be several MB. */
    private const val IMAGE_WIDTH = 0

    val presets = listOf(
        LocalPreset(-1, "Marvel", "marvel", "MARVEL", dropGivenNames = true),
        LocalPreset(-3, "DC", "dc", "DC", dropGivenNames = true),
        LocalPreset(-4, "Game of Thrones", "got", "GOT", dropGivenNames = false)
    )

    // The wiki titles are legal names; novels say the nickname. Only applied when the canonical
    // entry exists, so an unknown key is simply ignored.
    private val NICKNAMES = mapOf(
        "anthony stark" to listOf("Tony Stark"),
        "jonathan storm" to listOf("Johnny Storm"),
        "benjamin grimm" to listOf("Ben Grimm"),
        "clinton barton" to listOf("Clint Barton"),
        "matthew murdock" to listOf("Matt Murdock"),
        "nicholas fury" to listOf("Nick Fury"),
        "robert drake" to listOf("Bobby Drake"),
        "henry mccoy" to listOf("Hank McCoy")
    )

    /** Words too common to be a character on their own ("It", "Will", "Black", "Captain"...). */
    private val COMMON_WORDS = """
        it you them more other will don now one two three four five six seven eight nine ten
        black white red blue green grey gray dark light yellow orange purple pink silver gold golden
        boy girl man woman men women child baby kid king queen prince princess lord lady sir miss
        mrs mister doctor captain master professor agent officer general colonel major sergeant
        commander director chief detective inspector judge mayor senator president emperor empress
        knight father mother brother sister son daughter uncle aunt friend enemy stranger hero
        villain monster demon angel devil god goddess ghost spirit guard soldier sage elder
        death life love hope faith grace mercy rose star stone wolf bear lion tiger fire ice snow
        night day sun moon sky sea river mountain north south east west long short big little small
        great good new old high low first last next some any all none each every both many much few
        another such same own just only even still also then than that this these those with from
        into over under about after before again against between through during without within
        while where when which what who whom whose why how because since until though although
        however maybe perhaps always never often sometimes today tomorrow yesterday here there
        everyone someone anyone nobody everybody something nothing everything anything yes not nor
        but and for the can may must shall should would could might did does done have has had been
        being are was were his her him she they we us our your their mine yours hers ours theirs
        sorry please thanks welcome hello goodbye
    """.trimIndent().split(Regex("\\s+")).toSet()

    /** Common English given names, dropped as ONE-WORD entries when dropGivenNames is true. */
    private val GIVEN_NAMES = """
        james john robert michael william david richard joseph thomas charles christopher daniel
        matthew anthony mark donald steven paul andrew joshua kenneth kevin brian george timothy
        ronald edward jason jeffrey ryan jacob gary nicholas eric jonathan stephen larry justin
        scott brandon benjamin samuel gregory alexander patrick frank raymond jack dennis jerry
        tyler aaron jose adam nathan henry zachary douglas peter kyle noah ethan jeremy walter
        christian keith roger terry austin sean gerald carl harold dylan arthur lawrence jordan
        jesse bryan billy bruce gabriel joe logan alan juan albert willie elijah wayne randy
        vincent philip eugene russell bobby harry johnny howard martin victor oliver max leo lucas
        luke oscar simon felix hugo ian isaac louis tom tim tony jim bob bill steve mike dave dan
        sam ben matt nick charlie jake jay ray ted fred cecil ralph roy ernest earl clifford
        mary patricia jennifer linda elizabeth barbara susan jessica sarah karen lisa nancy betty
        margaret sandra ashley kimberly emily donna michelle carol amanda melissa deborah
        stephanie rebecca sharon laura cynthia kathleen amy angela shirley anna brenda pamela emma
        nicole helen samantha katherine christine debra rachel carolyn janet maria catherine
        heather diane olivia julie joyce victoria ruth virginia lauren kelly christina joan evelyn
        judith andrea hannah megan cheryl jacqueline martha madison teresa gloria sara janice ann
        kathryn abigail sophia frances jean alice judy julia amber denise doris marilyn danielle
        beverly isabella theresa diana natalie brittany charlotte marie kayla alexis lori jane ella
        lily chloe zoe mia ava amelia eva nora claire clara violet stella hazel ivy ruby daisy anne
        kate kitty jenny molly lucy sophie elena maya lena nina tina rita anita dora vera bridget
        annabelle yasmin eleanor emilia irene lydia miriam naomi paula robin tara wendy
        vanessa veronica monica sylvia
    """.trimIndent().split(Regex("\\s+")).toSet()

    /** Single-word aliases that are too common to attach to one character. */
    private val STOP = setOf(
        "will", "mark", "king", "lord", "lady", "jack", "dark", "blue", "grey", "gray",
        "rose", "hope", "grace", "star", "stone", "black", "white", "red", "green", "man",
        "woman", "boy", "girl", "doctor", "captain", "queen", "prince", "princess", "master"
    )

    /** Titles with these words are teams/places, so no single-word aliases ("Four"). */
    private val GROUP_WORDS = setOf(
        "four", "avengers", "x-men", "league", "society", "team", "guardians", "force",
        "corps", "squad", "legion", "titans", "house", "order", "brotherhood", "army",
        "guard", "council", "family", "company", "agency", "initiative", "alliance",
        "kingdom", "city", "planet", "world", "universe", "war", "battle"
    )

    /**
     * Same shape AnimeCharacterHelper's matcher can find: 1-4 capitalised words made of letters,
     * apostrophes and hyphens. Anything else ("Dr. Doom", "Gold Cloak 1", "Mother of Dragons")
     * can never match, so it is dropped here to save memory.
     */
    private val MATCHABLE =
        Regex("^\\p{Lu}[\\p{L}'’-]*(?: \\p{Lu}[\\p{L}'’-]*){0,3}$")
    private val TRAILING_PAREN = Regex("\\s*\\(([^)]*)\\)\\s*$")
    private val LOWER_WORD = Regex("^[a-z]+$")
    private val FANDOM_REV = Regex("/revision/latest(?=\\?|$)")

    fun isLocal(s: SeriesInfo) = s.id < 0

    fun seriesFor(ids: Set<Int>): List<SeriesInfo> =
        presets.filter { it.id in ids }.map { SeriesInfo(it.id, it.title, null, "Local list") }

    private class Raw(val id: Int, val name: String, val image: String, val aliases: List<String>)
    private val cache =
        java.util.concurrent.ConcurrentHashMap<Int, java.lang.ref.SoftReference<List<AnimeCharacter>>>()

    private class Entry(
        val id: Int,
        val name: String,
        val image: String,
        val extra: List<String>,
        val hadParen: Boolean
    )

    /** Blocking (reads a raw resource). Call off the main thread. */
    fun load(context: Context, s: SeriesInfo): List<AnimeCharacter> {
        cache[s.id]?.get()?.let { return it }

        val p = presets.firstOrNull { it.id == s.id } ?: error("Unknown series ${s.title}")

        val resId = context.resources.getIdentifier(p.rawName, "raw", context.packageName)
        check(resId != 0) { "Missing res/raw/${p.rawName}.json (name must be lowercase)" }

        val raws = context.resources.openRawResource(resId).use { stream ->
            JsonReader(stream.bufferedReader()).use { readRoot(it, p.key) }
        }

        // 1) clean names, 2) unparenthesised pages win name collisions
        val entries = raws.mapNotNull { r -> toEntry(r, p) }
            .sortedBy { it.hadParen }                       // stable: keeps file order otherwise
        val seen = HashSet<String>()
        val unique = entries.filter { seen.add(it.name.lowercase()) }

        // How many different pages use each word. A first/last-name alias is only added when the
        // word belongs to exactly one page, so with 40k characters "Peter" never lands on a random one.
        val wordCount = HashMap<String, Int>()
        for (e in unique) for (w in e.name.split(' ')) {
            val k = w.lowercase()
            wordCount[k] = (wordCount[k] ?: 0) + 1
        }

        val out = ArrayList<AnimeCharacter>(unique.size)
        for (e in unique) {
            val names = linkedSetOf(e.name)
            names.addAll(e.extra)
            NICKNAMES[e.name.lowercase()]?.let(names::addAll)

            val words = e.name.split(' ')
            val looksLikeGroup =
                words.any { it.lowercase() in GROUP_WORDS } ||
                        words.first().equals("the", ignoreCase = true)
            if (words.size >= 2 && !looksLikeGroup) {
                for (w in listOf(words.first(), words.last())) {
                    val k = w.lowercase()
                    if (w.length >= 4 && k !in STOP && k !in COMMON_WORDS &&
                        !(p.dropGivenNames && k in GIVEN_NAMES) &&
                        wordCount[k] == 1
                    ) names.add(w)
                }
            }
            out.add(AnimeCharacter(e.id, names.toList(), scaled(e.image), s.title))
        }

        check(out.isNotEmpty()) { "No usable characters in ${p.rawName}.json" }
        return out
    }

    private fun toEntry(r: Raw, p: LocalPreset): Entry? {
        var n = r.name.trim()
        if (n.isEmpty() || r.image.isBlank()) return null
        if ('/' in n) return null            // subpages / variants: "Character Index/B", "X (Earth-1)/Sandbox"

        var hadParen = false
        TRAILING_PAREN.find(n)?.let { m ->
            // "Stark (wight)", "Blood (horse)": animal/undead pages that would steal the base name
            if (LOWER_WORD.matches(m.groupValues[1].trim())) return null
            n = n.removeRange(m.range).trim()
            hadParen = true
        }

        if (!MATCHABLE.matches(n)) return null
        val k = n.lowercase()
        if (!n.contains(' ')) {
            if (n.length < 3) return null
            if (k in COMMON_WORDS) return null
            if (p.dropGivenNames && k in GIVEN_NAMES) return null
        }
        return Entry(r.id, n, r.image.trim(), r.aliases, hadParen)
    }

    private fun scaled(url: String): String =
        if (IMAGE_WIDTH > 0) FANDOM_REV.replace(url, "/revision/latest/scale-to-width-down/$IMAGE_WIDTH")
        else url

    // ---- streaming JSON -------------------------------------------------------------------

    private fun readRoot(r: JsonReader, key: String): List<Raw> {
        if (r.peek() == JsonToken.BEGIN_ARRAY) return readArray(r)
        var found: List<Raw>? = null
        r.beginObject()
        while (r.hasNext()) {
            val k = r.nextName()
            when {
                r.peek() != JsonToken.BEGIN_ARRAY -> r.skipValue()
                k.equals(key, ignoreCase = true) -> found = readArray(r)
                found == null -> found = readArray(r)     // fallback: first array in the file
                else -> r.skipValue()
            }
        }
        r.endObject()
        return found ?: error("No array found in JSON (expected key \"$key\")")
    }

    private fun readArray(r: JsonReader): List<Raw> {
        val out = ArrayList<Raw>()
        r.beginArray()
        var index = 0
        while (r.hasNext()) {
            index++
            if (r.peek() == JsonToken.BEGIN_OBJECT) readEntry(r, index)?.let(out::add)
            else r.skipValue()
        }
        r.endArray()
        return out
    }

    private fun readEntry(r: JsonReader, index: Int): Raw? {
        var name = ""
        var image = ""
        var id = 0
        val aliases = mutableListOf<String>()
        r.beginObject()
        while (r.hasNext()) {
            val k = r.nextName()
            val t = r.peek()
            when {
                k == "name" && t == JsonToken.STRING -> name = r.nextString()
                (k == "imageUrl" || k == "image") && t == JsonToken.STRING -> image = r.nextString()
                (k == "pageId" || k == "id") && t == JsonToken.NUMBER -> id = r.nextLong().toInt()
                k == "aliases" && t == JsonToken.BEGIN_ARRAY -> {
                    r.beginArray()
                    while (r.hasNext()) {
                        if (r.peek() == JsonToken.STRING) {
                            r.nextString().trim().takeIf { it.length >= 2 }?.let(aliases::add)
                        } else r.skipValue()
                    }
                    r.endArray()
                }
                else -> r.skipValue()
            }
        }
        r.endObject()
        if (name.isBlank() || image.isBlank()) return null
        return Raw(if (id > 0) id else index, name, image, aliases)
    }
}