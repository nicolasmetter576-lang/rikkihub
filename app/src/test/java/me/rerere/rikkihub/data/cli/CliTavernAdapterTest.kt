package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.tavern.ActiveCharacter
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TurnPreparation
import me.rerere.rikkihub.data.ai.tavern.TurnRequest
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.AuthorsNoteDefaults
import me.rerere.rikkihub.data.model.CharacterRecord
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.data.model.TavernSettings
import me.rerere.rikkihub.data.model.withEntryAdded
import me.rerere.tavern.card.CharacterCard
import me.rerere.tavern.core.GenerationType
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.core.TavernRandom
import me.rerere.tavern.prompt.InjectionPosition
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.worldinfo.WorldInfoEntry
import me.rerere.tavern.worldinfo.WorldInfoPosition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class CliTavernAdapterTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val runtime = TavernRuntime()
    private val preparation = TurnPreparation(runtime)

    @After
    fun tearDown() = runtime.close()

    private val model = Model(modelId = "agy-virtual", displayName = "agy-virtual", contextLength = 200_000)

    private fun testLorebook(
        id: Uuid = Uuid.random(),
        dragonContent: String = "Dragons guard the obsidian spire.",
    ) = Lorebook(
        id = id,
        name = "Realm Lore",
        enabled = true,
        entries = listOf(
            WorldInfoEntry(
                uid = 1,
                comment = "Constant Realm Rule",
                content = "Magic always extracts a price.",
                constant = true,
                position = WorldInfoPosition.BEFORE,
                order = 10,
            ),
            WorldInfoEntry(
                uid = 2,
                key = listOf("dragon"),
                comment = "Dragon Lore",
                content = dragonContent,
                constant = false,
                position = WorldInfoPosition.AFTER,
                order = 20,
                sticky = 2,
            ),
            WorldInfoEntry(
                uid = 3,
                key = listOf("relic"),
                comment = "Relic Lore",
                content = "The sun relic shatters illusions.",
                constant = false,
                position = WorldInfoPosition.AT_DEPTH,
                depth = 2,
                order = 30,
            ),
        ),
    )

    @Test
    fun `constant WorldInfo enters stable layer while triggered WorldInfo enters dynamic layer without changing agentProfileHash`() = runBlocking {
        val book = testLorebook()
        val character = ActiveCharacter(
            record = CharacterRecord(
                id = Uuid.random(),
                createdAt = java.time.Instant.EPOCH,
                updatedAt = java.time.Instant.EPOCH,
                card = CharacterCard(
                    spec = "chara_card_v2",
                    specVersion = "2.0",
                    data = buildJsonObject {
                        put("name", "Lyra")
                        put("description", "Lyra is an archivist of starlight.")
                        put("personality", "Calm and observant.")
                        put("scenario", "Moonlit library.")
                        put("mes_example", "<START>\n{{user}}: Hi\n{{char}}: Welcome to the archive.")
                        putJsonObject("extensions") {
                            putJsonObject("depth_prompt") {
                                put("prompt", "Stay strictly in character as Lyra.")
                                put("depth", 4)
                                put("role", "system")
                            }
                        }
                    },
                ),
            ),
            books = emptyList(),
            regexAllowed = false,
        )
        val assistant = Assistant(
            name = "Narrator",
            tavernMode = true,
            promptPreset = AssistantPresets.withSystemPrompt("Write vivid prose for {{char}} and {{user}}."),
            lorebookIds = setOf(book.id),
        )
        val settings = Settings(
            assistants = listOf(assistant),
            assistantId = assistant.id,
            lorebooks = listOf(book),
            tavern = TavernSettings(
                personaDescription = "A wandering chronicler.",
            ),
        )
        val store = AgyProfileStore(tempFolder.newFolder("profiles"))
        val cid = Uuid.random()
        val cliSession = ConversationCliSession(agentId = CliAgent.AGY, profileMode = AgyProfileMode.NATIVE_ALIGNED, usesSharedWorkspace = true)

        // Turn 1: no keyword -> only constant WorldInfo + character card + persona in Stable Layer; Dynamic Layer is null.
        val t1Messages = listOf(
            UIMessage.assistant("Greetings, Traveler. The library doors creak open."),
            UIMessage.user("Hello Lyra."),
        )
        val turn1 = preparation.prepare(
            TurnRequest(
                assistant = assistant, settings = settings, model = model, conversationId = cid,
                metadata = JsonObject(emptyMap()), conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(), customSystemPrompt = null, messages = t1Messages,
                generationType = GenerationType.NORMAL, dryRun = false, userName = "Traveler",
                charName = character.name, character = character, random = TavernRandom { 0.0 },
            ),
        )
        val stable1 = CliTavernAdapter.buildStablePrompt(turn1, rikkihubAppendix = "<rikkihub_tools/>")
        val dyn1 = CliTavernAdapter.buildDynamicLayer(turn1, emptyMap(), userMessageCount = 1)
        assertTrue(stable1.contains("Lyra is an archivist of starlight."))
        assertTrue(stable1.contains("Calm and observant."))
        assertTrue(stable1.contains("Moonlit library."))
        assertTrue(stable1.contains("A wandering chronicler."))
        assertTrue(stable1.contains("Stay strictly in character as Lyra."))
        assertTrue(stable1.contains("Magic always extracts a price."))
        assertFalse("Triggered dragon lore must not enter stable layer", stable1.contains("Dragons guard"))
        assertNull(dyn1.blockText)

        val hash1 = store.prepareProfile(
            conversationId = cid, cliSession = cliSession, workspace = null, hostFilesDir = null,
            filesScope = null, assistant = assistant, guardConfig = AgyGuardConfig(),
            stableSystemPrompt = stable1, usesSharedWorkspace = true, writeToDisk = false,
        ).agentProfileHash

        // Turn 2: keyword "dragon" triggers non-constant WorldInfo -> Dynamic Layer gets it, Stable Layer & agentProfileHash STAY IDENTICAL!
        val t2Messages = t1Messages + listOf(
            UIMessage.assistant("What brings you tonight?"),
            UIMessage.user("Tell me about the dragon!"),
        )
        val turn2 = preparation.prepare(
            TurnRequest(
                assistant = assistant, settings = settings, model = model, conversationId = cid,
                metadata = turn1.newConversationState().toMetadata(), conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(), customSystemPrompt = null, messages = t2Messages,
                generationType = GenerationType.NORMAL, dryRun = false, userName = "Traveler",
                charName = character.name, character = character, random = TavernRandom { 0.0 },
            ),
        )
        val stable2 = CliTavernAdapter.buildStablePrompt(turn2, rikkihubAppendix = "<rikkihub_tools/>")
        val dyn2 = CliTavernAdapter.buildDynamicLayer(turn2, emptyMap(), userMessageCount = 2)
        val hash2 = store.prepareProfile(
            conversationId = cid, cliSession = cliSession, workspace = null, hostFilesDir = null,
            filesScope = null, assistant = assistant, guardConfig = AgyGuardConfig(),
            stableSystemPrompt = stable2, usesSharedWorkspace = true, writeToDisk = false,
        ).agentProfileHash

        assertEquals("agentProfileHash must stay invariant across keyword WorldInfo triggers", hash1, hash2)
        assertNotNull(dyn2.blockText)
        assertTrue(dyn2.blockText!!.contains("<context_injection>"))
        assertTrue(dyn2.blockText!!.contains("Dragons guard the obsidian spire."))
        assertFalse("Constant WorldInfo must not be duplicated into dynamic layer", dyn2.blockText!!.contains("Magic always extracts a price."))
        assertEquals(1, dyn2.newlyInjectedWorldInfoHashes.size)

        // Turn 3: both "dragon" (sticky/repeated) and "relic" (new) active -> dragon is deduplicated, ONLY relic is injected!
        val sessionDedup = LinkedHashMap(dyn2.newlyInjectedWorldInfoHashes)
        val t3Messages = t2Messages + listOf(
            UIMessage.assistant("The dragon slumbers above."),
            UIMessage.user("Does the relic work against the dragon?"),
        )
        val turn3 = preparation.prepare(
            TurnRequest(
                assistant = assistant, settings = settings, model = model, conversationId = cid,
                metadata = turn2.newConversationState().toMetadata(), conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(), customSystemPrompt = null, messages = t3Messages,
                generationType = GenerationType.NORMAL, dryRun = false, userName = "Traveler",
                charName = character.name, character = character, random = TavernRandom { 0.0 },
            ),
        )
        val stable3 = CliTavernAdapter.buildStablePrompt(turn3, rikkihubAppendix = "<rikkihub_tools/>")
        val hash3 = store.prepareProfile(
            conversationId = cid, cliSession = cliSession, workspace = null, hostFilesDir = null,
            filesScope = null, assistant = assistant, guardConfig = AgyGuardConfig(),
            stableSystemPrompt = stable3, usesSharedWorkspace = true, writeToDisk = false,
        ).agentProfileHash
        assertEquals("agentProfileHash must still stay invariant on Turn 3", hash1, hash3)

        val dyn3 = CliTavernAdapter.buildDynamicLayer(turn3, sessionDedup, userMessageCount = 3)
        assertNotNull(dyn3.blockText)
        assertFalse("Already-injected dragon lore must be deduplicated in same ACP session", dyn3.blockText!!.contains("Dragons guard"))
        assertTrue("Newly triggered relic lore must be injected", dyn3.blockText!!.contains("The sun relic shatters illusions."))

        // Edited dragon lore content -> hash changes -> re-injected even in same session!
        val editedBook = testLorebook(id = book.id, dragonContent = "Dragons now awaken at dawn.")
        val turn4 = preparation.prepare(
            TurnRequest(
                assistant = assistant,
                settings = settings.copy(lorebooks = listOf(editedBook)),
                model = model, conversationId = cid,
                metadata = turn3.newConversationState().toMetadata(), conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(), customSystemPrompt = null, messages = t3Messages,
                generationType = GenerationType.NORMAL, dryRun = false, userName = "Traveler",
                charName = character.name, character = character, random = TavernRandom { 0.0 },
            ),
        )
        sessionDedup.putAll(dyn3.newlyInjectedWorldInfoHashes)
        val dyn4 = CliTavernAdapter.buildDynamicLayer(turn4, sessionDedup, userMessageCount = 3)
        assertNotNull(dyn4.blockText)
        assertTrue("Edited entry content must be re-injected", dyn4.blockText!!.contains("Dragons now awaken at dawn."))

        // Fresh ACP session (empty dedup map) -> re-injects all active triggered entries cleanly!
        val dynFresh = CliTavernAdapter.buildDynamicLayer(turn4, emptyMap(), userMessageCount = 3)
        assertTrue(dynFresh.blockText!!.contains("Dragons now awaken at dawn."))
        assertTrue(dynFresh.blockText!!.contains("The sun relic shatters illusions."))
    }

    @Test
    fun `authorsNote interval and ABSOLUTE entries land in dynamic layer while dryRun preview keeps timed state clean`() = runBlocking {
        val book = testLorebook()
        val preset = AssistantPresets.withSystemPrompt("System base.")
            .withEntryAdded(
                PromptEntry(
                    identifier = "abs_depth_rule",
                    name = "Depth Rule",
                    role = PromptRole.SYSTEM,
                    content = "Keep dialogue brisk at depth 1.",
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = 1,
                    enabled = true,
                ),
            )
        val assistant = Assistant(name = "Bot", tavernMode = true, promptPreset = preset, lorebookIds = setOf(book.id))
        val settings = Settings(
            assistants = listOf(assistant),
            assistantId = assistant.id,
            lorebooks = listOf(book),
            tavern = TavernSettings(
                authorsNote = AuthorsNoteDefaults(prompt = "Tone: gothic mystery.", interval = 2),
            ),
        )
        val msgs = listOf(UIMessage.user("Tell me about the dragon."))

        // dryRun = true must NOT advance sticky/timedEffects!
        val dryTurn = preparation.prepare(
            TurnRequest(
                assistant = assistant, settings = settings, model = model, conversationId = null,
                metadata = JsonObject(emptyMap()), conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(), customSystemPrompt = null, messages = msgs,
                dryRun = true, userName = "User", charName = "Bot", random = TavernRandom { 0.0 },
            ),
        )
        assertTrue("dryRun must not persist timed effects", dryTurn.newConversationState().timedEffects.sticky.isEmpty())

        val realTurn = preparation.prepare(
            TurnRequest(
                assistant = assistant, settings = settings, model = model, conversationId = null,
                metadata = JsonObject(emptyMap()), conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(), customSystemPrompt = null, messages = msgs,
                dryRun = false, userName = "User", charName = "Bot", random = TavernRandom { 0.0 },
            ),
        )
        assertFalse("real turn must record sticky timer", realTurn.newConversationState().timedEffects.sticky.isEmpty())

        val stable = CliTavernAdapter.buildStablePrompt(realTurn)
        assertFalse("ABSOLUTE entry must not leak into stable layer", stable.contains("Keep dialogue brisk"))
        assertFalse("Authors note must not leak into stable layer", stable.contains("Tone: gothic mystery."))

        // userMessageCount = 1 with interval = 2 -> authorsNote skipped, ABSOLUTE entry included
        val dynOdd = CliTavernAdapter.buildDynamicLayer(realTurn, emptyMap(), userMessageCount = 1)
        assertTrue(dynOdd.blockText!!.contains("Keep dialogue brisk at depth 1."))
        assertFalse(dynOdd.blockText!!.contains("Tone: gothic mystery."))

        // userMessageCount = 2 with interval = 2 -> authorsNote included!
        val dynEven = CliTavernAdapter.buildDynamicLayer(realTurn, emptyMap(), userMessageCount = 2)
        assertTrue(dynEven.blockText!!.contains("<authors_note>\nTone: gothic mystery.\n</authors_note>"))
        assertTrue(dynEven.blockText!!.contains("Keep dialogue brisk at depth 1."))
    }
}
