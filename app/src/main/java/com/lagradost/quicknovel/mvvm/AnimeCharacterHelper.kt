package com.lagradost.quicknovel.mvvm

import android.content.Context
import android.util.Log
import java.util.regex.Pattern

data class CharacterMatch(
    val name: String,
    val id: Int,
    val image: String,
    val start: Int,
    val end: Int
)

object AnimeCharacterHelper {

    @Volatile private var map: Map<String, AnimeCharacter> = emptyMap()
    @Volatile private var loadedKey: String? = null

    /** True when the book has a Pokémon series selected (enables the Pokédex for creatures). */
    @Volatile var usePokedex: Boolean = false
        private set

    // runs of 1-4 capitalised words, e.g. "Monkey D Luffy", "Professor Rowan", "Gojo"
    private val candidate =
        Pattern.compile("\\p{Lu}[\\p{L}'’-]*(?: \\p{Lu}[\\p{L}'’-]*){0,3}")

    private const val TAG = "AnimeCharacterHelper"

    /**
     * Call off the main thread (e.g. Dispatchers.IO) when the book opens.
     * strict = throw if a series can't be fetched (used when saving).
     */
    fun load(
        context: Context,
        bookKey: String,
        force: Boolean = false,
        strict: Boolean = false
    ) {
        if (!force && loadedKey == bookKey) {
            Log.d(TAG, "Already loaded for this book. Skipping.")
            return
        }
        val common = CommonWords.get(context)
        val cfg = CharacterStore.loadConfig(context, bookKey)

        val hasPokemon = cfg.series.any { it.isPokemon() }

        if (hasPokemon) PokedexHelper.load(context)
        usePokedex = hasPokemon

        // (character, comes from a local preset?)  <- must be pairs, not plain characters
        val all: List<Pair<AnimeCharacter, Boolean>> = cfg.series.flatMap { s ->
            val characters = if (strict) {
                CharacterStore.seriesCharacters(context, s)
            } else {
                runCatching { CharacterStore.seriesCharacters(context, s) }
                    .onFailure { Log.e(TAG, "Failed fetching series: $s", it) }
                    .getOrDefault(emptyList())
            }
            val local = LocalCharacterSource.isLocal(s)
            characters.map { it to local }
        }

        // how many different characters claim each one-word name (AniList only)
        val claims = HashMap<String, MutableSet<Int>>()
        all.forEach { (c, isLocal) ->
            if (isLocal) return@forEach
            expandedNames(c.names).forEach { name ->
                val key = name.trim().lowercase()
                if (' ' !in key) claims.getOrPut(key) { mutableSetOf() }.add(c.id)
            }
        }

        val m = HashMap<String, AnimeCharacter>()

        all.forEach { (c, isLocal) ->
            val fullKey = c.names.firstOrNull()?.trim()?.lowercase()
            expandedNames(c.names).forEach { name ->
                val key = name.trim().lowercase()
                if (!isLocal && ' ' !in key) {
                    // shared by several characters (Uchiha, Hokage): ambiguous
                    if ((claims[key]?.size ?: 0) > 1) return@forEach
                    // everyday word that isn't the character's whole name (Rock, Fox)
                    if (key != fullKey && CommonWords.isCommon(key, common)) return@forEach
                }
                if (m[key] == null) m[key] = c
            }
        }

        map = m
        loadedKey = bookKey
    }
    private val TITLE_PREFIXES = setOf(
        "professor", "doctor", "dr", "captain", "mr", "mrs",
        "miss", "lord", "lady", "sir", "king", "queen",
        "prince", "princess", "master", "sensei", "officer"
    )

    fun SeriesInfo.isPokemon(): Boolean {
        if (id == LocalCharacterSource.POKEDEX_ID) return true
        val t = title.lowercase()
        return "pokémon" in t || "pokemon" in t || "pocket monsters" in t
    }

    fun find(story: String): List<CharacterMatch> {
        val lookup = map

        if (lookup.isEmpty()) {
            Log.w(TAG, "find(): Lookup map is EMPTY!")
            return emptyList()
        }

        val results = mutableListOf<CharacterMatch>()
        val m = candidate.matcher(story)

        while (m.find()) {
            val candidateText = m.group()

            val words = candidateText.split(' ')
            val starts = ArrayList<Int>(words.size)

            var pos = m.start()
            words.forEach {
                starts.add(pos)
                pos += it.length + 1
            }

            var i = 0

            while (i < words.size) {
                var hit = false

                for (len in minOf(4, words.size - i) downTo 1) {
                    val phrase = words.subList(i, i + len).joinToString(" ")
                    val normalized = phrase.lowercase()
                    var c = lookup[normalized]
                    // Try removing a title prefix.
                    if (c == null) {
                        val firstSpace = normalized.indexOf(' ')

                        if (firstSpace > 0) {
                            val prefix = normalized.substring(0, firstSpace)
                            val remaining = normalized.substring(firstSpace + 1)

                            if (prefix in TITLE_PREFIXES) {

                                c = lookup[remaining]
                            }
                        }
                    }

                    if (c == null) {
                        continue
                    }

                    val match = CharacterMatch(
                        name = phrase,
                        id = c.id,
                        image = c.image,
                        start = starts[i],
                        end = starts[i + len - 1] + words[i + len - 1].length
                    )

                    results.add(match)
                    i += len
                    hit = true
                    break
                }

                if (!hit) {
                    i++
                }
            }
        }
        return results
    }
}
