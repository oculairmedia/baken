package com.letta.mobile.architecture

/**
 * One class, interface or object declared in Kotlin source, with the simple names of its direct supertypes. An object
 * expression or an unnamed companion object has an empty [name].
 */
internal class KotlinDeclaration(val name: String, val isInterface: Boolean, val supertypes: List<String>) {
    fun extendsAny(types: Set<String>): Boolean = supertypes.any { it in types }
}

/**
 * The class, interface and object declarations in this Kotlin source, read from their headers alone. Comments, strings
 * and character literals are blanked first, so a keyword inside them declares nothing. Konsist's `parents()` is not
 * used: it resolves every supertype against a parse of the whole project, more than a test worker's heap holds.
 */
internal fun String.kotlinDeclarations(): List<KotlinDeclaration> {
    val code = replace(NON_CODE) { match -> match.value.replace(NOT_NEWLINE, " ") }
    return DECLARATION.findAll(code).map { declaration ->
        KotlinDeclaration(
            name = declaration.groupValues[2],
            isInterface = declaration.groupValues[1] == "interface",
            supertypes = code.supertypesAfter(declaration.range.last + 1).map { it.supertypeName() },
        )
    }.toList()
}

/** A raw string, a character literal, a string, a block comment or a line comment, whichever starts first. */
private val NON_CODE = Regex(""""{3}[\s\S]*?"{3}|'(?:\\u\p{XDigit}{4}|\\.|[^'\\\n])'|"(?:\\.|[^"\\\n])*"|/\*[\s\S]*?\*/|//[^\n]*""")
private val NOT_NEWLINE = Regex("""[^\n]""")
private val NON_SPACE = Regex("""\S""")

/** A declaration keyword and the name after it on the same line (empty for an object expression). */
private val DECLARATION = Regex("""(?<![\w:])(class|interface|object)\b[ \t]*(\w*)""")

/** The simple type name of one supertype entry: `a.B<T>(x)`, `B by d` and `B where T : C` are all `B`. */
private fun String.supertypeName(): String =
    substringBefore('(').substringBefore(" by ").substringBefore(" where ").substringBefore('<').trim().substringAfterLast('.')

/**
 * The supertype entries of the declaration header that starts at [from]. Type parameters, annotations and the primary
 * constructor are skipped. A header that reaches its body or the end of its statement first, or a line end not followed
 * by `:`, has none.
 */
private fun String.supertypesAfter(from: Int): List<String> {
    var at = from
    while (at < length) {
        when (this[at]) {
            '<', '(' -> at = closing(at)
            ':' -> return supertypeEntries(at + 1)
            '\n' -> if (NON_SPACE.find(this, at)?.value != ":") return emptyList()
            '{', '}', ';', '=', ')', ',' -> return emptyList()
        }
        at++
    }
    return emptyList()
}

/** The index of the bracket that closes the `<` or `(` at [open], or the end of the text. Inside `(`, `<` and `>` compare. */
private fun String.closing(open: Int): Int {
    val angles = this[open] == '<'
    var depth = 0
    for (at in open until length) {
        if (angles || this[at] !in "<>") depth += depthChange(at)
        if (depth == 0) return at
    }
    return length
}

/** The comma-separated entries from [start] to the body, the end of the statement, or a line end no comma continues. */
private fun String.supertypeEntries(start: Int): List<String> {
    val entries = mutableListOf(StringBuilder())
    var depth = 0
    for (at in start until length) {
        val char = this[at]
        if (depth == 0 && char.endsSupertypes(entries.last())) break
        depth += depthChange(at)
        if (depth == 0 && char == ',') entries += StringBuilder() else entries.last().append(char)
    }
    return entries.map { it.trim().toString() }.filter { it.isNotEmpty() }
}

/** How the character at [at] changes the bracket depth; the `>` of a function type's `->` does not. */
private fun String.depthChange(at: Int): Int = when (this[at]) {
    '(', '<' -> 1
    ')' -> -1
    '>' -> if (at > 0 && this[at - 1] == '-') 0 else -1
    else -> 0
}

private fun Char.endsSupertypes(current: CharSequence): Boolean = when (this) {
    '{', '}', ';', ')' -> true
    '\n' -> current.isNotBlank()
    else -> false
}
