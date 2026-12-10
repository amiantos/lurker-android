// Copyright (c) 2026 Brad Root
// SPDX-License-Identifier: MPL-2.0

package net.amiantos.lurkerkit.commands

import net.amiantos.lurkerkit.model.BufferCategory
import net.amiantos.lurkerkit.support.isSwiftWhitespace
import net.amiantos.lurkerkit.support.trimmingWhitespacesAndNewlines

/**
 * Argument parsing for `/category` (lurker#1531): make, rename, delete and order custom
 * categories, and file buffers in them.
 *
 * Ported from the web's `vue_client/src/lib/commands/category.ts`. Pure, like `RelayArgs`:
 * `CommandParser` resolves the names against the store.
 *
 * Arguments are quote-aware, so a name with a space is `"Side Projects"`. Where the grammar
 * leaves no doubt the quotes may be left off: `/category add Side Projects` names one category.
 */
object CategoryArgs {

    sealed interface Parsed {
        data object List : Parsed
        data class Add(val name: String) : Parsed
        data class Rename(val name: String, val to: String) : Parsed
        data class Remove(val name: String) : Parsed

        /** `position` counts from 1, the top. */
        data class Order(val name: String, val position: Int) : Parsed

        /**
         * The words after `move`, unquoted and in order. The last names the category and an
         * earlier one the buffer, but an unquoted two-word category looks the same as a buffer
         * and a category, so the caller, which knows the categories, tells them apart: see
         * [splitMove].
         */
        data class Move(val words: kotlin.collections.List<String>) : Parsed
        data class Unmove(val buffer: String?) : Parsed

        /** Unusable input, with what to print after `/category: `. Never reaches the wire. */
        data class Failure(val message: String) : Parsed
    }

    private val addVerbs: Set<String> = setOf("add", "new", "create")
    private val removeVerbs: Set<String> = setOf("remove", "rm", "del", "delete")

    internal const val usage = "usage: /category [list] · add <name> · rename <name> <new name> · remove <name> · " +
        "order <name> <position> · move [buffer] <name> · unmove [buffer]"

    fun parse(argLine: String): Parsed {
        val tokens = tokenize(argLine)
        val sub = tokens.firstOrNull() ?: ""
        val rest = tokens.drop(1)
        val verb = sub.lowercase()
        // A subcommand that takes one name takes the rest of the line as typed, apostrophes and
        // all (`add Mom's Stuff`), unless it opens with a quote.
        val raw = BufferCategory.normalized(argLine.trimmingWhitespacesAndNewlines().drop(sub.length))
        val quoted = raw.startsWith("\"") || raw.startsWith("'")
        val joined = if (quoted) rest.joinToString(" ").trimmingWhitespacesAndNewlines() else raw

        if (verb.isEmpty() || verb == "list" || verb == "ls") return Parsed.List

        if (addVerbs.contains(verb)) {
            return if (joined.isEmpty()) Parsed.Failure("usage: /category add <name>") else Parsed.Add(joined)
        }

        if (verb == "rename") {
            // Two names, so a space in either needs its quotes.
            val names = rest.map { it.trimmingWhitespacesAndNewlines() }
            if (names.size != 2 || names.any { it.isEmpty() }) {
                return Parsed.Failure("usage: /category rename <name> <new name> (quote a name with spaces)")
            }
            return Parsed.Rename(name = names[0], to = names[1])
        }

        if (removeVerbs.contains(verb)) {
            return if (joined.isEmpty()) Parsed.Failure("usage: /category remove <name>") else Parsed.Remove(joined)
        }

        if (verb == "order") {
            val words = raw.split(" ").filter { it.isNotEmpty() }
            val last = if (quoted) rest.lastOrNull() else words.lastOrNull()
            val name = if (quoted) {
                rest.dropLast(1).joinToString(" ").trimmingWhitespacesAndNewlines()
            } else {
                words.dropLast(1).joinToString(" ")
            }
            // Digits only: a sign is not part of a position.
            val position = last?.takeIf { it.isNotEmpty() && it.all { digit -> digit in '0'..'9' } }?.toIntOrNull()
            if (name.isEmpty() || position == null || position < 1) {
                return Parsed.Failure("usage: /category order <name> <position> (1 is the top)")
            }
            return Parsed.Order(name = name, position = position)
        }

        if (verb == "move") {
            val words = rest.map { it.trimmingWhitespacesAndNewlines() }.filter { it.isNotEmpty() }
            return if (words.isEmpty()) Parsed.Failure("usage: /category move [buffer] <name>") else Parsed.Move(words)
        }

        if (verb == "unmove") {
            if (rest.size > 1) return Parsed.Failure("usage: /category unmove [buffer]")
            val buffer = rest.firstOrNull()?.trimmingWhitespacesAndNewlines() ?: ""
            return Parsed.Unmove(buffer = buffer.ifEmpty { null })
        }

        return Parsed.Failure("unknown subcommand \"$sub\". $usage")
    }

    /**
     * Which of `/category move`'s words name the buffer and which the category. All of them
     * together, when that is a category: the buffer is the one the command was typed in.
     * Otherwise the first is the buffer and the rest the category. `isCategory` answers for a
     * name, without case.
     */
    fun splitMove(words: kotlin.collections.List<String>, isCategory: (String) -> Boolean): Pair<String?, String> {
        val all = words.joinToString(" ")
        if (words.size == 1 || isCategory(all)) return null to all
        return words[0] to words.drop(1).joinToString(" ")
    }

    /**
     * Split an argument line into tokens, honouring quotes and escapes: the web's
     * `tokenizeArgs`.
     *
     * - Runs of whitespace separate tokens.
     * - A `'` or `"` opens a quoted span. Whitespace inside it is kept, and the span joins the
     *   token around it.
     * - `\` takes the next character as it is.
     * - `""` is a real, empty token.
     * - An unterminated quote runs to the end of the line.
     *
     * Not `IgnoreArgs.tokenize`, which keeps a `(…)` group whole and reads no escapes.
     */
    internal fun tokenize(argLine: String): kotlin.collections.List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inToken = false
        var quote: Char? = null
        var index = 0
        while (index < argLine.length) {
            val character = argLine[index]
            index += 1
            if (character == '\\') {
                // A trailing backslash has nothing to escape and stands for itself.
                if (index < argLine.length) {
                    current.append(argLine[index])
                    index += 1
                } else {
                    current.append(character)
                }
                inToken = true
            } else if (quote != null) {
                if (character == quote) quote = null else current.append(character)
            } else if (character == '"' || character == '\'') {
                quote = character
                inToken = true
            } else if (character.isSwiftWhitespace()) {
                if (inToken) {
                    tokens.add(current.toString())
                    current.setLength(0)
                    inToken = false
                }
            } else {
                current.append(character)
                inToken = true
            }
        }
        if (inToken) tokens.add(current.toString())
        return tokens
    }
}
