package com.lagradost.quicknovel.mvvm

import android.content.Context

object CommonWords {
    @Volatile private var words: Set<String>? = null

    fun get(context: Context): Set<String> =
        words ?: synchronized(this) {
            words ?: read(context).also { words = it }
        }

    private fun read(context: Context): Set<String> {
        val id = context.resources.getIdentifier("english_words", "raw", context.packageName)
        check(id != 0) { "Missing res/raw/english_words.txt" }
        return context.resources.openRawResource(id).bufferedReader().useLines { lines ->
            lines.map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        }
    }

    /** Also catches plurals and simple inflections: rocks, fighting, lighter... */
    fun isCommon(word: String, set: Set<String>): Boolean {
        if (word in set) return true
        for ((suffix, replacement) in SUFFIXES) {
            if (word.endsWith(suffix) && word.length - suffix.length >= 3 &&
                (word.dropLast(suffix.length) + replacement) in set
            ) return true
        }
        return false
    }

    private val SUFFIXES = listOf(
        "s" to "", "es" to "", "ies" to "y", "ed" to "", "d" to "",
        "ing" to "", "ing" to "e", "er" to "", "ers" to "", "ly" to ""
    )
}