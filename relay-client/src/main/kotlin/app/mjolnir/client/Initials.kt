package app.mjolnir.client

/**
 * "Home Test" → "HT", "Devilz Reapz" → "DR", "Office-PC" → "OP": the first letters of the first two words. A one-word name gives
 * [oneWord] letters: a server's icon "W" (Work), a person's avatar "AN" (Andrea), as on the layout artboards; "BigPc" → "BP"
 * (a capital inside one word starts its second part). Both apps' rails and avatars use it.
 */
fun initials(name: String, oneWord: Int = 2): String {
    val words = name.trim().split(Regex("[\\s_-]+")).filter { w -> w.any { it.isLetterOrDigit() } }
    if (words.size == 1) {
        val word = words[0].filter { it.isLetterOrDigit() }
        val inner = word.drop(1).firstOrNull { it.isUpperCase() }
        return (if (inner != null && oneWord > 1) "${word.first()}$inner" else word.take(oneWord)).uppercase().ifEmpty { "?" }
    }
    return words.take(2).mapNotNull { w -> w.firstOrNull { it.isLetterOrDigit() } }.joinToString("").uppercase().ifEmpty { "?" }
}
