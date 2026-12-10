// Copyright (c) 2026 Brad Root
// SPDX-License-Identifier: MPL-2.0

package net.amiantos.lurkerkit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import net.amiantos.lurkerkit.client.ChannelSnapshot
import net.amiantos.lurkerkit.client.FrameParser
import net.amiantos.lurkerkit.client.NetworkSnapshot
import net.amiantos.lurkerkit.client.ServerFrame
import net.amiantos.lurkerkit.client.UploadLimits
import net.amiantos.lurkerkit.commands.CategoryArgs
import net.amiantos.lurkerkit.commands.CommandEffect
import net.amiantos.lurkerkit.commands.CommandParser
import net.amiantos.lurkerkit.commands.ParsedInput
import net.amiantos.lurkerkit.model.BufferCategory
import net.amiantos.lurkerkit.model.BufferKey
import net.amiantos.lurkerkit.model.CategoryEntry
import net.amiantos.lurkerkit.model.CategoryWrite
import net.amiantos.lurkerkit.model.ConnectionState
import net.amiantos.lurkerkit.model.FoldVerb
import net.amiantos.lurkerkit.model.SectionFolds
import net.amiantos.lurkerkit.model.SidebarFold
import net.amiantos.lurkerkit.model.SidebarSection
import net.amiantos.lurkerkit.session.ChatViewModel
import net.amiantos.lurkerkit.store.LurkerStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Custom categories and folding end to end (lurker#1531, lurker#1432): the frames in, the state
 * they build, the messages out, and the `/category` verb.
 */
class CategoriesTests {

    private fun entry(id: Int, target: String, net: Int = 2): CategoryEntry =
        CategoryEntry(networkId = net, target = target, bufferId = id)

    private val work = BufferCategory(
        id = 5, name = "Work", buffers = listOf(CategoryEntry(networkId = 1, target = "#ops", bufferId = 11)),
    )
    private val side = BufferCategory(id = 6, name = "Side Projects", collapsed = true)

    private fun categoriesChanged(text: String): ServerFrame.CategoriesChanged {
        val frame = FrameParser.parseWs(text)
        return frame as? ServerFrame.CategoriesChanged ?: fail("expected CategoriesChanged, got $frame")
    }

    // MARK: - Wire in

    @Test
    fun testCategoriesChangedParsesEveryCategoryInOrder() {
        val frame = categoriesChanged(
            """{"kind":"categories-changed","categories":[{"id":5,"name":"Work","collapsed":false,"buffers":[{"networkId":2,"target":"#ops","bufferId":41},{"networkId":3,"target":"bob","bufferId":7}]},{"id":9,"name":"Empty","collapsed":true,"buffers":[]}],"sections":{"friends":{"collapsed":true},"favorites":{"collapsed":false}}}""",
        )
        assertEquals(
            listOf(
                BufferCategory(id = 5, name = "Work", buffers = listOf(entry(41, "#ops"), entry(7, "bob", net = 3))),
                BufferCategory(id = 9, name = "Empty", collapsed = true),
            ),
            frame.categories,
        )
        assertEquals(SectionFolds(friends = true, favorites = false), frame.sections)
    }

    @Test
    fun testAFrameThatDoesNotStateASectionLeavesItUnstated() {
        // Absent is not "open": a default there would unfold a section the user folded.
        val bare = categoriesChanged("""{"kind":"categories-changed","categories":[]}""")
        assertTrue(bare.categories.isEmpty())
        assertEquals(SectionFolds.unstated, bare.sections)

        val half = categoriesChanged(
            """{"kind":"categories-changed","categories":[],"sections":{"favorites":{"collapsed":true},"friends":{}}}""",
        )
        assertEquals(SectionFolds(friends = null, favorites = true), half.sections)
    }

    @Test
    fun testACategoryWithoutAnIdIsNotKept() {
        val frame = categoriesChanged(
            """{"kind":"categories-changed","categories":[{"name":"Ghost","buffers":[]},{"id":2,"name":"Real","buffers":[]}]}""",
        )
        assertEquals(listOf("Real"), frame.categories.map { it.name })
    }

    @Test
    fun testARepeatedCategoryIdKeepsTheFirst() {
        val frame = categoriesChanged(
            """{"kind":"categories-changed","categories":[{"id":2,"name":"One","buffers":[]},{"id":2,"name":"Two","buffers":[]}]}""",
        )
        assertEquals(listOf("One"), frame.categories.map { it.name })
    }

    @Test
    fun testNetworkCollapsedChangedNeedsBothFields() {
        assertEquals(
            ServerFrame.NetworkCollapsedChanged(networkId = 4, collapsed = true),
            FrameParser.parseWs("""{"kind":"network-collapsed-changed","networkId":4,"collapsed":true}"""),
        )
        assertEquals(
            ServerFrame.Ignored, FrameParser.parseWs("""{"kind":"network-collapsed-changed","networkId":4}"""),
        )
        assertEquals(
            ServerFrame.Ignored, FrameParser.parseWs("""{"kind":"network-collapsed-changed","collapsed":true}"""),
        )
    }

    // MARK: - Store

    @Test
    fun testCategoriesChangedReplacesWholesaleAndMarksThemKnown() {
        val store = LurkerStore()
        assertFalse(store.state.categoriesKnown, "an older server never says")
        store.apply(ServerFrame.CategoriesChanged(listOf(work, side)))
        assertEquals(listOf("Work", "Side Projects"), store.state.categories.map { it.name })
        assertTrue(store.state.categoriesKnown)
        // A later frame replaces: a delete and a reorder are the same frame.
        store.apply(ServerFrame.CategoriesChanged(listOf(side)))
        assertEquals(listOf(side), store.state.categories)
        // An empty list is still the server speaking.
        store.apply(ServerFrame.CategoriesChanged(emptyList()))
        assertTrue(store.state.categories.isEmpty())
        assertTrue(store.state.categoriesKnown)
    }

    @Test
    fun testSectionFoldsFollowOnlyWhatAFrameStates() {
        val store = LurkerStore()
        store.apply(ServerFrame.CategoriesChanged(emptyList(), SectionFolds(friends = true, favorites = true)))
        assertEquals(setOf(SidebarSection.Friends, SidebarSection.Favorites), store.state.foldedSections)
        // Friends unstated: it stays folded while Favorites opens.
        store.apply(ServerFrame.CategoriesChanged(emptyList(), SectionFolds(friends = null, favorites = false)))
        assertEquals(setOf(SidebarSection.Friends), store.state.foldedSections)
        store.apply(ServerFrame.CategoriesChanged(emptyList()))
        assertEquals(setOf(SidebarSection.Friends), store.state.foldedSections)
    }

    @Test
    fun testCategoryLookups() {
        val store = LurkerStore()
        store.apply(ServerFrame.CategoriesChanged(listOf(work, side)))
        // Keyed as favorites are: the buffer key folds case.
        assertEquals(5, store.state.categoryOf(BufferKey(networkId = 1, target = "#OPS"))?.id)
        assertNull(store.state.categoryOf(BufferKey(networkId = 2, target = "#ops")), "another network's #ops")
        assertEquals(6, store.state.categoryNamed("  side   projects ")?.id)
        assertNull(store.state.categoryNamed("Side"))
    }

    @Test
    fun testACategoryEntryFollowsABufferRename() {
        val store = LurkerStore()
        store.apply(
            ServerFrame.CategoriesChanged(
                listOf(BufferCategory(id = 5, name = "People", buffers = listOf(entry(41, "zed"), entry(7, "#alpha")))),
            ),
        )
        store.apply(
            FrameParser.parseWs(
                """{"kind":"buffer-renamed","networkId":2,"from":"zed","to":"zed_","bufferId":41}""",
            ),
        )
        assertEquals(listOf("zed_", "#alpha"), store.state.categories[0].buffers.map { it.target })
        assertEquals(listOf(41, 7), store.state.categories[0].buffers.map { it.bufferId }, "identity untouched")
    }

    @Test
    fun testTheSnapshotStatesEachNetworksFoldAndAFrameReplacesIt() {
        val store = LurkerStore()
        val folded = FrameParser.parseWs(
            """{"kind":"snapshot","networks":[{"networkId":2,"state":"connected","nick":"me","channels":[],"collapsed":true},{"networkId":3,"state":"connected","nick":"me","channels":[]}]}""",
        )
        assertFalse(store.state.networkFoldKnown)
        store.apply(folded)
        assertEquals(setOf(2), store.state.foldedNetworks)
        assertTrue(store.state.networkFoldKnown)

        store.apply(ServerFrame.NetworkCollapsedChanged(networkId = 3, collapsed = true))
        store.apply(ServerFrame.NetworkCollapsedChanged(networkId = 2, collapsed = false))
        assertEquals(setOf(3), store.state.foldedNetworks)

        // Opened on another device while this one was away: the next snapshot says so.
        val opened = FrameParser.parseWs(
            """{"kind":"snapshot","networks":[{"networkId":3,"state":"connected","nick":"me","channels":[],"collapsed":false}]}""",
        )
        store.apply(opened)
        assertTrue(store.state.foldedNetworks.isEmpty())
    }

    @Test
    fun testAServerThatPredatesTheFoldSaysNothingAboutIt() {
        val store = LurkerStore()
        store.apply(
            FrameParser.parseWs(
                """{"kind":"snapshot","networks":[{"networkId":2,"state":"connected","nick":"me","channels":[]}]}""",
            ),
        )
        assertFalse(store.state.networkFoldKnown, "silence is not a statement that it's open")
        assertTrue(store.state.foldedNetworks.isEmpty())
    }

    // MARK: - The fold rule

    @Test
    fun testAFoldedGroupListsWhatIsNewAndWhereYouAre() {
        assertFalse(SidebarFold.listedWhenFolded(highlights = 0, unread = false, active = false))
        assertTrue(SidebarFold.listedWhenFolded(highlights = 0, unread = true, active = false))
        assertTrue(SidebarFold.listedWhenFolded(highlights = 0, unread = false, active = true))
        // A muted channel's plain unread is not `unread` here, but its highlight still lists it.
        assertTrue(SidebarFold.listedWhenFolded(highlights = 1, unread = false, active = false))
    }

    // MARK: - Wire out

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun testCategoryVerbs() {
        val ops = BufferKey(networkId = 1, target = "#ops")
        assertEquals(json("""{"type":"create-category","name":"Work"}"""), CategoryWrite.Create(name = "Work").verb())
        // Made and filed in one step, the buffer's id beside its name.
        assertEquals(
            json("""{"type":"create-category","name":"Work","networkId":1,"target":"#ops","bufferId":11}"""),
            CategoryWrite.Create(name = "Work", placing = ops).verb(bufferId = 11),
        )
        assertEquals(
            json("""{"type":"rename-category","id":5,"name":"Office"}"""),
            CategoryWrite.Rename(id = 5, name = "Office").verb(),
        )
        assertEquals(json("""{"type":"delete-category","id":5}"""), CategoryWrite.Delete(id = 5).verb())
        assertEquals(
            json("""{"type":"reorder-categories","ids":[6,5]}"""), CategoryWrite.Reorder(ids = listOf(6, 5)).verb(),
        )
        assertEquals(
            json("""{"type":"set-buffer-category","networkId":1,"target":"#ops","categoryId":5}"""),
            CategoryWrite.Place(ops, categoryId = 5).verb(),
        )
        assertEquals(
            json("""{"type":"reorder-category-buffers","categoryId":5,"bufferIds":[3,1]}"""),
            CategoryWrite.ReorderBuffers(categoryId = 5, bufferIds = listOf(3, 1)).verb(),
        )
    }

    @Test
    fun testFoldVerbs() {
        assertEquals(
            json("""{"type":"set-category-collapsed","id":5,"collapsed":true}"""),
            FoldVerb.category(id = 5, collapsed = true),
        )
        assertEquals(
            json("""{"type":"set-section-collapsed","section":"favorites","collapsed":false}"""),
            FoldVerb.section(SidebarSection.Favorites, collapsed = false),
        )
        assertEquals(
            json("""{"type":"set-network-collapsed","networkId":3,"collapsed":true}"""),
            FoldVerb.network(id = 3, collapsed = true),
        )
    }

    @Test
    fun testTakingABufferOutSendsAnExplicitNull() {
        // `categoryId` missing is no command at all; null is the one that takes it out.
        val verb = CategoryWrite.Place(BufferKey(networkId = 1, target = "#ops"), categoryId = null).verb()
        assertEquals(
            json("""{"categoryId":null,"networkId":1,"target":"#ops","type":"set-buffer-category"}"""), verb,
        )
        assertTrue(verb.toString().contains("\"categoryId\":null"), verb.toString())
    }

    // MARK: - Offline

    private fun bareViewModel(): ChatViewModel {
        val model = testViewModel()
        model.handle(ServerFrame.SocketOpen)
        model.handle(
            ServerFrame.Snapshot(
                listOf(
                    NetworkSnapshot(
                        id = 1, state = ConnectionState.Connected, nick = "me",
                        channels = listOf(ChannelSnapshot(name = "#ops", topic = null, members = emptyList())),
                    ),
                ),
                globalIgnores = emptyList(), uploadLimits = UploadLimits.unstated,
            ),
        )
        return model
    }

    private fun viewModel(): ChatViewModel =
        bareViewModel().also { it.handle(ServerFrame.CategoriesChanged(listOf(work, side))) }

    /**
     * No test has a socket, so every write here goes nowhere, and a fold that went nowhere must
     * not be drawn: the next snapshot would undo it.
     */
    @Test
    fun testAFoldThatWentNowhereMovesNothing() {
        val model = viewModel()
        assertFalse(model.setCategoryCollapsed(id = 5, collapsed = true))
        assertFalse(model.setSectionCollapsed(SidebarSection.Friends, collapsed = true))
        assertFalse(model.setNetworkCollapsed(networkId = 1, collapsed = true))
        assertFalse(model.writeCategory(CategoryWrite.Delete(id = 5)))
        assertEquals(listOf(work, side), model.state.categories)
        assertTrue(model.state.foldedSections.isEmpty())
        assertTrue(model.state.foldedNetworks.isEmpty())
    }

    // MARK: - /category arguments (the web's category.test.ts)

    private fun assertFailure(parsed: CategoryArgs.Parsed, message: String = "") {
        assertTrue(parsed is CategoryArgs.Parsed.Failure, "expected a failure, got $parsed $message")
    }

    @Test
    fun testListsWithNoArgumentsOrWhenAsked() {
        for (line in listOf("", "  ", "list", "ls", "\n")) {
            assertEquals(CategoryArgs.Parsed.List, CategoryArgs.parse(line), "\"$line\"")
        }
    }

    @Test
    fun testAddsACategoryTheNameQuotedOrNot() {
        assertEquals(CategoryArgs.Parsed.Add("Work"), CategoryArgs.parse("add Work"))
        assertEquals(CategoryArgs.Parsed.Add("Side Projects"), CategoryArgs.parse("add Side Projects"))
        assertEquals(CategoryArgs.Parsed.Add("Side Projects"), CategoryArgs.parse("""new "Side Projects""""))
        assertFailure(CategoryArgs.parse("add"))
        // Unquoted, the name is the line as typed: an apostrophe is a letter.
        assertEquals(CategoryArgs.Parsed.Add("Mom's Stuff"), CategoryArgs.parse("add  Mom's   Stuff"))
        assertEquals(CategoryArgs.Parsed.Remove("Mom's Stuff"), CategoryArgs.parse("remove Mom's Stuff"))
        assertEquals(CategoryArgs.Parsed.Order("Mom's Stuff", 2), CategoryArgs.parse("order Mom's Stuff 2"))
        assertEquals(
            CategoryArgs.Parsed.Order("Side Projects", 2), CategoryArgs.parse("""order "Side Projects" 2"""),
        )
    }

    @Test
    fun testRenamesWithASpaceInEitherNameQuoted() {
        assertEquals(CategoryArgs.Parsed.Rename("Work", "Office"), CategoryArgs.parse("rename Work Office"))
        assertEquals(
            CategoryArgs.Parsed.Rename("Side Projects", "Night Work"),
            CategoryArgs.parse("""rename "Side Projects" "Night Work""""),
        )
        // Three bare words: which two are one name?
        assertFailure(CategoryArgs.parse("rename Side Projects Work"))
        assertFailure(CategoryArgs.parse("rename Work"))
    }

    @Test
    fun testRemovesUnderItsAliases() {
        for (verb in listOf("remove", "rm", "del", "delete")) {
            assertEquals(CategoryArgs.Parsed.Remove("Side Projects"), CategoryArgs.parse("$verb Side Projects"))
        }
        assertFailure(CategoryArgs.parse("remove"))
    }

    @Test
    fun testOrdersACategoryToAPositionCountedFromOne() {
        assertEquals(CategoryArgs.Parsed.Order("Work", 1), CategoryArgs.parse("order Work 1"))
        assertEquals(CategoryArgs.Parsed.Order("Side Projects", 3), CategoryArgs.parse("order Side Projects 3"))
        for (bad in listOf(
            "order Work", "order Work 0", "order Work top", "order 2", "order Work 1.5", "order Work -1",
        )) {
            assertFailure(CategoryArgs.parse(bad), bad)
        }
    }

    @Test
    fun testHandsMoveItsWordsAndUnmoveItsBuffer() {
        assertEquals(CategoryArgs.Parsed.Move(listOf("Work")), CategoryArgs.parse("move Work"))
        assertEquals(
            CategoryArgs.Parsed.Move(listOf("#ops", "Side Projects")),
            CategoryArgs.parse("""move #ops "Side Projects""""),
        )
        assertFailure(CategoryArgs.parse("move"))
        assertEquals(CategoryArgs.Parsed.Unmove(null), CategoryArgs.parse("unmove"))
        assertEquals(CategoryArgs.Parsed.Unmove("#ops"), CategoryArgs.parse("unmove #ops"))
        assertFailure(CategoryArgs.parse("unmove #ops #dev"))
    }

    @Test
    fun testErrorsOnASubcommandItDoesNotHave() {
        assertFailure(CategoryArgs.parse("frobnicate Work"))
    }

    @Test
    fun testSplitMove() {
        fun known(vararg names: String): (String) -> Boolean =
            { name -> names.any { it.lowercase() == name.lowercase() } }
        fun split(words: List<String>, isCategory: (String) -> Boolean): List<String?> =
            CategoryArgs.splitMove(words, isCategory).toList()
        // One word is the category, for the current buffer. Unknown too: the caller says so.
        assertEquals(listOf(null, "Work"), split(listOf("Work"), known("Work")))
        assertEquals(listOf(null, "Nope"), split(listOf("Nope"), known()))
        // A buffer and a category.
        assertEquals(listOf("#ops", "Work"), split(listOf("#ops", "Work"), known("Work")))
        assertEquals(
            listOf("alice", "Side Projects"), split(listOf("alice", "Side", "Projects"), known("Side Projects")),
        )
        // The words together, when that is a category.
        assertEquals(
            listOf(null, "side projects"), split(listOf("side", "projects"), known("Side Projects", "projects")),
        )
    }

    @Test
    fun testTheTokenizerReadsQuotesAndEscapes() {
        assertEquals(listOf("a", "b c", "d"), CategoryArgs.tokenize("""a  "b c" d"""))
        assertEquals(listOf("-xa b"), CategoryArgs.tokenize("""-x"a b""""), "a span joins its token")
        assertEquals(listOf("a b", "\"c"), CategoryArgs.tokenize("""a\ b \"c"""))
        assertEquals(listOf("", "x"), CategoryArgs.tokenize("\"\" x"), "an empty quoted string is a token")
        assertEquals(listOf("never closed"), CategoryArgs.tokenize(""""never closed"""))
        assertEquals(emptyList(), CategoryArgs.tokenize("  "))
    }

    // MARK: - /category

    private fun run(
        input: String,
        networkId: Int? = 1,
        target: String = "#chan",
        categories: List<BufferCategory>? = null,
        open: Set<String> = setOf("#ops", "#chan"),
    ): List<CommandEffect> {
        val parsed = CommandParser.parse(
            input, networkId = networkId, target = target,
            categories = categories ?: listOf(work, side),
            hasBuffer = { open.contains(it.lowercase()) },
            formatted = { it.toString() },
        )
        return (parsed as? ParsedInput.Command)?.effects ?: fail("expected a command from $input")
    }

    private fun info(effects: List<CommandEffect>): String {
        val only = effects.singleOrNull() as? CommandEffect.Info ?: fail("expected one line of text, got $effects")
        return only.text
    }

    private fun category(write: CategoryWrite, receipt: String): List<CommandEffect> =
        listOf(CommandEffect.Category(write, receipt = receipt))

    @Test
    fun testListPrintsEveryCategoryAsOneBlock() {
        assertEquals("categories (2):\n  Work  — #ops\n  Side Projects (folded)", info(run("/category")))
        assertEquals("no categories yet. /category add <name>", info(run("/cat list", categories = emptyList())))
    }

    @Test
    fun testAddAsksForACategoryAndRefusesATakenName() {
        assertEquals(
            category(CategoryWrite.Create(name = "Night Work"), "added category Night Work."),
            run("/category add Night Work"),
        )
        assertEquals("/category: there is already a category named \"Work\".", info(run("/category add work")))
        assertEquals(
            "/category: a name is 64 characters at most.", info(run("/category add " + "a".repeat(65))),
        )
        // Counted as the server counts: an emoji is two.
        assertEquals(
            "/category: a name is 64 characters at most.", info(run("/category add " + "🎉".repeat(33))),
        )
        assertEquals(1, run("/category add " + "🎉".repeat(32)).size)
    }

    @Test
    fun testRenameTakesItsOwnNameInAnotherCaseButNotAnothers() {
        assertEquals(
            category(CategoryWrite.Rename(id = 5, name = "WORK"), "renamed Work to WORK."),
            run("/category rename work WORK"),
        )
        assertEquals(
            "/category: there is already a category named \"Side Projects\".",
            info(run("""/category rename Work "side projects"""")),
        )
        assertEquals("/category: no category named \"Nope\". /category list", info(run("/category rename Nope New")))
    }

    @Test
    fun testRemoveSaysWhereItsBuffersWent() {
        assertEquals(
            category(CategoryWrite.Delete(id = 5), "removed category Work. Its buffer is back under its network."),
            run("/category remove work"),
        )
        assertEquals(
            category(CategoryWrite.Delete(id = 6), "removed category Side Projects."),
            run("/category rm Side Projects"),
        )
    }

    @Test
    fun testOrderSendsTheWholeOrderAndClampsThePosition() {
        assertEquals(
            category(CategoryWrite.Reorder(ids = listOf(6, 5)), "moved Side Projects to position 1."),
            run("/category order Side Projects 1"),
        )
        assertEquals(
            category(CategoryWrite.Reorder(ids = listOf(6, 5)), "moved Work to position 2."),
            run("/category order Work 9"),
        )
    }

    @Test
    fun testMoveFilesTheCurrentBufferOrTheOneNamed() {
        val chan = BufferKey(networkId = 1, target = "#chan")
        assertEquals(
            category(CategoryWrite.Place(chan, categoryId = 6), "moved #chan to Side Projects."),
            run("/category move Side Projects"),
        )
        assertEquals(
            category(CategoryWrite.Place(chan, categoryId = 5), "moved #chan to Work."),
            run("/category move #chan work"),
        )
        assertEquals("/category: #ops is already in Work.", info(run("/category move #ops Work")))
        assertEquals(
            "/category: no open buffer named #nope on this network.", info(run("/category move #nope Work")),
        )
        assertEquals("/category: no category named \"Nope\". /category add Nope", info(run("/category move Nope")))
    }

    @Test
    fun testAServerBufferStaysWithItsNetwork() {
        assertEquals(
            "/category: a server buffer stays with its network. Name a channel or a DM.",
            info(run("/category move Work", target = ":server:1")),
        )
    }

    @Test
    fun testUnmoveTakesABufferOutOfItsCategory() {
        assertEquals(
            category(
                CategoryWrite.Place(BufferKey(networkId = 1, target = "#ops"), categoryId = null),
                "took #ops out of Work.",
            ),
            run("/category unmove #ops"),
        )
        assertEquals("/category: #chan is not in a category.", info(run("/category unmove")))
    }

    @Test
    fun testTheSystemBufferCanManageCategoriesButNotFileABuffer() {
        assertEquals(
            category(CategoryWrite.Create(name = "Later"), "added category Later."),
            run("/category add Later", networkId = null, target = ":system:"),
        )
        assertEquals(
            "/category: run this from a buffer on the network, not here.",
            info(run("/category move Work", networkId = null, target = ":system:")),
        )
    }

    @Test
    fun testBeforeTheCategoriesArriveNothingIsClaimedAboutThem() {
        fun effects(line: String): List<CommandEffect> {
            val parsed = CommandParser.parse(
                line, networkId = 1, target = "#chan", categories = null, formatted = { it.toString() },
            )
            return (parsed as? ParsedInput.Command)?.effects ?: fail("expected a command")
        }
        val said = info(effects("/category add Work"))
        assertTrue(said.startsWith("Your categories haven't arrived."), said)
        // A line that is wrong whatever the categories are still says so.
        assertTrue(info(effects("/category rename Work")).startsWith("/category: usage:"))
    }

    @Test
    fun testACommandThatWentNowhereWithholdsItsReceipt() {
        val model = viewModel()
        val ops = BufferKey(networkId = 1, target = "#ops")
        model.send(ops, text = "/category add Later")
        // The line `report` prints for a write that reached no socket, and not the receipt.
        assertEquals(
            "Not sent — you're not connected. Try again once you're back.",
            model.state.messages[ops.id]?.lastOrNull()?.text,
        )
    }

    @Test
    fun testAServerThatNeverSentCategoriesGetsNoReceipt() {
        val model = bareViewModel()
        model.handle(ServerFrame.BacklogComplete)
        val ops = BufferKey(networkId = 1, target = "#ops")
        model.send(ops, text = "/category add Later")
        val said = model.state.messages[ops.id]?.lastOrNull()?.text ?: ""
        assertTrue(said.startsWith("Your categories haven't arrived."), said)
    }
}
