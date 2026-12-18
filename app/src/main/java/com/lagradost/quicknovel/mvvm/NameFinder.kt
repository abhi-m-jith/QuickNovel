package com.lagradost.quicknovel.mvvm

/** Single entry point for the reader: Pokédex names (if enabled) + anime characters. */
object NameFinder {
    fun find(text: String): List<CharacterMatch> {
        val anime = AnimeCharacterHelper.find(text)
        if (!AnimeCharacterHelper.usePokedex) return anime

        val pokemon = PokedexHelper.findPokemon(text).map {
            CharacterMatch(
                name = it.name,
                id = it.id.toIntOrNull() ?: 0,
                image = PokedexHelper.getPokemonImage(it.id),
                start = it.start,
                end = it.end
            )
        }
        // Pokédex wins if both match the same text
        val rest = anime.filter { a -> pokemon.none { p -> a.start < p.end && p.start < a.end } }
        return (pokemon + rest).sortedBy { it.start }
    }
}