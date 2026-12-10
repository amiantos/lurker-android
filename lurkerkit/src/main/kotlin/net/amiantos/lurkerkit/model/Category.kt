// Copyright (c) 2026 Brad Root
// SPDX-License-Identifier: MPL-2.0

package net.amiantos.lurkerkit.model

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import net.amiantos.lurkerkit.support.splitOnSwiftWhitespace

/**
 * One buffer filed in a category: the same `{networkId, target, bufferId}` a favorite is, and
 * read the same way. `bufferId` is the identity and `target` a display hint that
 * `buffer-renamed` corrects.
 */
typealias CategoryEntry = FavoriteEntry

/**
 * A custom category (lurker#1531): a named, ordered group of buffers from any network, listed
 * under Favorites and above the networks. A buffer filed in one is listed there INSTEAD of
 * under its network, and has one home: a category, Favorites or Friends, or its network.
 *
 * The server owns all of it. `categories-changed` carries every category whole, in the connect
 * burst and after each change, and the store replaces what it held.
 */
data class BufferCategory(
    val id: Int,
    val name: String,
    /** Folded down to its header. A folded category still lists some rows: see [SidebarFold]. */
    val collapsed: Boolean = false,
    /** Its buffers, in the user's order. May be empty: an empty category keeps its header. */
    val buffers: List<CategoryEntry> = emptyList(),
) {
    companion object {
        /**
         * The longest name a category takes, in UTF-16 units as the server and the web count
         * them: an emoji is two.
         */
        const val nameMax = 64

        /** Whether the server will keep this name whole. */
        fun fits(name: String): Boolean = name.length <= nameMax

        /**
         * A name as the server will store it: trimmed, with each run of whitespace made one
         * space. Not cut to [nameMax]: a caller says so instead of shortening what was typed.
         */
        fun normalized(name: String): String = name.splitOnSwiftWhitespace().joinToString(" ")
    }
}

/** The two built-in sections above the categories, which fold as a category does. */
enum class SidebarSection(val rawValue: String) {
    Friends("friends"),
    Favorites("favorites"),
}

/**
 * What `categories-changed` says about the built-in sections' folds. Null is a frame that
 * didn't say (an older server, or a frame about something else), and leaves the fold as it is.
 */
data class SectionFolds(val friends: Boolean? = null, val favorites: Boolean? = null) {
    companion object {
        val unstated = SectionFolds()
    }
}

/**
 * One change to the user's categories, as the socket takes it. Every one is answered with
 * `categories-changed` to every device, refused or not, and that frame is the only reply.
 */
sealed interface CategoryWrite {
    /**
     * Make a category, last in the list. With `placing`, that buffer is filed in it in the
     * same step: the server mints the id, so the two can't be sent apart.
     */
    data class Create(val name: String, val placing: BufferKey? = null) : CategoryWrite

    data class Rename(val id: Int, val name: String) : CategoryWrite

    /** Its buffers go back under their networks. None is closed. */
    data class Delete(val id: Int) : CategoryWrite

    /** Every category exactly once, in the new order. Any other set writes nothing. */
    data class Reorder(val ids: List<Int>) : CategoryWrite

    /**
     * File a buffer last in a category, moving it out of any other. A null `categoryId` takes
     * it out of the one it is in.
     */
    data class Place(val key: BufferKey, val categoryId: Int?) : CategoryWrite

    /** Every buffer in that category exactly once, in the new order. */
    data class ReorderBuffers(val categoryId: Int, val bufferIds: List<Int>) : CategoryWrite

    /**
     * The socket message that asks for this change. `bufferId` is the id of the buffer being
     * placed, when the store has learned one: it rides beside the name, as the web sends it.
     */
    fun verb(bufferId: Int? = null): JsonObject = buildJsonObject {
        // A buffer is addressed by name, with its id beside it.
        fun address(key: BufferKey) {
            put("target", key.target)
            key.networkId?.let { put("networkId", it) }
            bufferId?.let { put("bufferId", it) }
        }
        when (val write = this@CategoryWrite) {
            is Create -> {
                write.placing?.let(::address)
                put("type", "create-category")
                put("name", write.name)
            }
            is Rename -> {
                put("type", "rename-category")
                put("id", write.id)
                put("name", write.name)
            }
            is Delete -> {
                put("type", "delete-category")
                put("id", write.id)
            }
            is Reorder -> {
                put("type", "reorder-categories")
                putJsonArray("ids") { write.ids.forEach { add(JsonPrimitive(it)) } }
            }
            is Place -> {
                address(write.key)
                put("type", "set-buffer-category")
                // An explicit null, which is what takes the buffer out: a missing field is no
                // command.
                put("categoryId", write.categoryId?.let { JsonPrimitive(it) } ?: JsonNull)
            }
            is ReorderBuffers -> {
                put("type", "reorder-category-buffers")
                put("categoryId", write.categoryId)
                putJsonArray("bufferIds") { write.bufferIds.forEach { add(JsonPrimitive(it)) } }
            }
        }
    }
}

/** The three fold messages, each its own verb on the wire. */
internal object FoldVerb {
    fun category(id: Int, collapsed: Boolean): JsonObject = buildJsonObject {
        put("type", "set-category-collapsed")
        put("id", id)
        put("collapsed", collapsed)
    }

    fun section(section: SidebarSection, collapsed: Boolean): JsonObject = buildJsonObject {
        put("type", "set-section-collapsed")
        put("section", section.rawValue)
        put("collapsed", collapsed)
    }

    fun network(id: Int, collapsed: Boolean): JsonObject = buildJsonObject {
        put("type", "set-network-collapsed")
        put("networkId", id)
        put("collapsed", collapsed)
    }
}

/**
 * What a folded group still lists (lurker#1432): the buffer you are in, and any with a
 * highlight or unread lines, which stay one tap away. The web's `utils/networkFold.ts`, and
 * one rule for a folded network, category, Friends and Favorites alike.
 */
object SidebarFold {
    /**
     * `unread` is by the list's own rule, mutes applied, so a folded group lists exactly the
     * rows an open one would colour.
     */
    fun listedWhenFolded(highlights: Int, unread: Boolean, active: Boolean): Boolean =
        highlights > 0 || unread || active
}
