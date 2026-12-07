package me.rerere.tavern.card

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CharxTest {
    private val card = CardSupport.parse("v3-clockwork-orchard.json")
    private val icon = PngCards.placeholder("icon", 8, 8)
    private val background = PngCards.placeholder("bg", 8, 8)

    private fun zip(entries: Map<String, ByteArray>, prefix: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(prefix)
        ZipOutputStream(out).use { z ->
            for ((name, data) in entries) { z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() }
        }
        return out.toByteArray()
    }

    @Test
    fun readsTheCardTheMainIconAndTheReferencedAssets() {
        val bytes = zip(mapOf(
            "card.json" to CardSupport.text("v3-clockwork-orchard.json").toByteArray(),
            "assets/icon/images/main.png" to icon,
            "assets/background/images/orchard.png" to background,
            "unreferenced.txt" to "x".toByteArray(),
        ))
        val c = Charx.read(bytes)
        assertEquals("Tobias Rennick", c.card.name)
        assertArrayEquals(icon, c.avatar)
        assertEquals("png", c.avatarExt)
        assertEquals(setOf("assets/icon/images/main.png", "assets/background/images/orchard.png"), c.assets.keys)
    }

    @Test
    fun writeThenReadKeepsTheCardAndAddsTheAvatarAsTheMainIcon() {
        val plain = card.withData("assets", null)
        val bytes = Charx.write(plain, icon, "png", mapOf("assets/misc/notes.txt" to "hi".toByteArray()))
        val back = Charx.read(bytes)
        assertEquals(plain.name, back.card.name)
        assertArrayEquals(icon, back.avatar)
        val asset = back.card.assets.single()
        assertEquals("icon", (asset["type"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("embeded://assets/icon/images/main.png", (asset["uri"] as kotlinx.serialization.json.JsonPrimitive).content)
        // a second round does not stack another icon
        val again = Charx.read(Charx.write(back.card, back.avatar, back.avatarExt, back.assets))
        assertEquals(1, again.card.assets.size)
    }

    @Test
    fun alternateUriSpellingsAndWindowsSeparatorsAreUnderstood() {
        val c = card.withData("assets", kotlinx.serialization.json.JsonArray(listOf(
            asset("icon", "embedded://assets\\icon\\main.PNG", "main", "PNG"),
            asset("background", "__asset:assets/bg/one.jpg", "one", "jpg"),
        )))
        val bytes = zip(mapOf(
            "card.json" to CardCodec.encodeV3(c).toString().toByteArray(),
            "assets/icon/main.PNG" to icon,
            "assets/bg/one.jpg" to background,
        ))
        val read = Charx.read(bytes)
        assertArrayEquals(icon, read.avatar)
        assertEquals("png", read.avatarExt)
        assertTrue("assets/bg/one.jpg" in read.assets)
    }

    @Test
    fun selfExtractingPrefixIsSkipped() {
        val bytes = zip(mapOf("card.json" to CardSupport.text("v3-clockwork-orchard.json").toByteArray()), prefix = "MZ-fake-exe".toByteArray())
        assertEquals("Tobias Rennick", CardFiles.read(bytes).card.name)
    }

    @Test
    fun pathsThatEscapeTheArchiveAreIgnored() {
        val c = card.withData("assets", kotlinx.serialization.json.JsonArray(listOf(asset("icon", "embeded://../../etc/passwd", "main", "png"))))
        val bytes = zip(mapOf("card.json" to CardCodec.encodeV3(c).toString().toByteArray(), "../../etc/passwd" to "root".toByteArray()))
        val read = Charx.read(bytes)
        assertNull(read.avatar)
        assertTrue(read.assets.isEmpty())
    }

    @Test
    fun missingCardJsonAndPlainBytesAreRejected() {
        try { Charx.read(zip(mapOf("other.txt" to "x".toByteArray()))); fail() } catch (e: CardFormatException) { assertTrue(e.message!!.contains("card.json")) }
        try { Charx.read("not a zip".toByteArray()); fail() } catch (_: CardFormatException) {}
    }

    @Test
    fun theFileFacadeRecognisesAllThreeContainersByContent() {
        val png = CardFiles.read(CardFiles.toPng(card, icon))
        assertEquals("png", png.container)
        assertNotNull(png.avatar)
        val json = CardFiles.read(CardFiles.toJson(card))
        assertEquals("json", json.container)
        assertNull(json.avatar)
        val charx = CardFiles.read(CardFiles.toCharx(card.withData("assets", null), icon, "png", emptyMap()))
        assertEquals("charx", charx.container)
        assertEquals(card.name, charx.card.name)
        try { CardFiles.read(ByteArray(0)); fail() } catch (_: CardFormatException) {}
    }

    @Test
    fun streamingWriteToAndReadFileRoundTripAndKeepCallerStreamOpen() {
        val plain = card.withData("assets", kotlinx.serialization.json.JsonArray(listOf(
            asset("background", "embeded://assets/bg/orchard.png", "orchard", "png"),
        )))
        var closed = false
        val buffer = object : ByteArrayOutputStream() {
            override fun close() {
                closed = true
                super.close()
            }
        }
        Charx.writeTo(
            output = buffer,
            card = plain,
            avatarStream = { icon.inputStream() },
            avatarExt = "png",
            assetPaths = setOf("assets/bg/orchard.png"),
            openAsset = { path -> if (path == "assets/bg/orchard.png") background.inputStream() else null },
        )
        org.junit.Assert.assertFalse("writeTo must not close caller output stream", closed)

        val sfxFile = java.io.File.createTempFile("charx-stream", ".charx")
        try {
            val prefix = "MZ-sfx-stub".toByteArray()
            sfxFile.writeBytes(prefix + buffer.toByteArray())
            val extracted = LinkedHashMap<String, ByteArray>()
            val unpacked = Charx.readFile(sfxFile, sfxOffset = prefix.size) { path, input ->
                extracted[path] = input.readBytes()
            }
            assertEquals(plain.name, unpacked.card.name)
            assertArrayEquals(icon, unpacked.avatar)
            assertEquals("png", unpacked.avatarExt)
            assertEquals(2, unpacked.assetCount)
            assertArrayEquals(icon, extracted["assets/icon/images/main.png"])
            assertArrayEquals(background, extracted["assets/bg/orchard.png"])
        } finally {
            sfxFile.delete()
        }
    }

    @Test
    fun writeToAndReadIgnoreReservedCardJsonAssetAndKeepStreamOpen() {
        val tricky = card.withData("assets", kotlinx.serialization.json.JsonArray(listOf(
            asset("misc", "embeded://card.json", "self", "json"),
            asset("misc", "embeded://CARD.JSON", "upper", "json"),
            asset("background", "embeded://assets/bg/orchard.png", "orchard", "png"),
            asset("misc", "embeded://assets/icon/images/main.png", "not-an-icon", "png"),
        )))
        val upperBytes = "upper-case-asset".toByteArray()
        val nonIconMainBytes = "non-icon-main".toByteArray()
        var closed = false
        val buffer = object : ByteArrayOutputStream() {
            override fun close() {
                closed = true
                super.close()
            }
        }
        Charx.writeTo(
            output = buffer,
            card = tricky,
            avatarStream = { icon.inputStream() },
            avatarExt = "png",
            assetPaths = setOf("card.json", "./card.json", "CARD.JSON", "assets/bg/orchard.png", "assets/icon/images/main.png"),
            openAsset = { path ->
                when (path) {
                    "assets/bg/orchard.png" -> background.inputStream()
                    "CARD.JSON" -> upperBytes.inputStream()
                    "assets/icon/images/main.png" -> nonIconMainBytes.inputStream()
                    else -> "rogue".toByteArray().inputStream()
                }
            },
        )
        org.junit.Assert.assertFalse("writeTo must not close caller output stream", closed)

        val bytes = buffer.toByteArray()
        val memRead = Charx.read(bytes)
        org.junit.Assert.assertFalse("read must not expose card.json as asset", "card.json" in memRead.assets)
        assertArrayEquals(upperBytes, memRead.assets["CARD.JSON"])
        assertArrayEquals(nonIconMainBytes, memRead.assets["assets/icon/images/main.png"])
        assertArrayEquals(icon, memRead.avatar)
        assertArrayEquals(icon, memRead.assets["assets/icon/images/main-1.png"])
        assertArrayEquals(background, memRead.assets["assets/bg/orchard.png"])

        val tempFile = java.io.File.createTempFile("charx-reserved", ".charx")
        try {
            tempFile.writeBytes(bytes)
            val extracted = LinkedHashMap<String, ByteArray>()
            val streamed = Charx.readFile(tempFile) { path, input ->
                extracted[path] = input.readBytes()
            }
            org.junit.Assert.assertFalse("readFile must not extract card.json as asset", "card.json" in extracted)
            assertEquals(4, streamed.assetCount)
            assertArrayEquals(upperBytes, extracted["CARD.JSON"])
            assertArrayEquals(nonIconMainBytes, extracted["assets/icon/images/main.png"])
            assertArrayEquals(icon, extracted["assets/icon/images/main-1.png"])
            assertArrayEquals(background, extracted["assets/bg/orchard.png"])
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun exactCardJsonWinsOverAliasRootIconExtResolvesAndFailedWriteKeepsCallerStreamOpen() {
        val rootIconCard = card.withData("assets", kotlinx.serialization.json.JsonArray(listOf(
            kotlinx.serialization.json.JsonObject(mapOf(
                "type" to kotlinx.serialization.json.JsonPrimitive("icon"),
                "uri" to kotlinx.serialization.json.JsonPrimitive("embeded://icon.png"),
                "name" to kotlinx.serialization.json.JsonPrimitive("main"),
            )),
        )))
        val exactCardJson = CardCodec.encodeV3(rootIconCard).toString().toByteArray()
        val bogusCardJson = CardCodec.encodeV3(CharacterCard.blank("Wrong Alias")).toString().toByteArray()
        val archiveBytes = zip(linkedMapOf(
            "card.json" to exactCardJson,
            "./card.json" to bogusCardJson,
            "icon.png" to icon,
        ))
        val mem = Charx.read(archiveBytes)
        assertEquals(card.name, mem.card.name)
        assertArrayEquals(icon, mem.avatar)
        assertEquals("png", mem.avatarExt)

        val tempFile = java.io.File.createTempFile("charx-alias", ".charx")
        try {
            tempFile.writeBytes(archiveBytes)
            val streamed = Charx.readFile(tempFile)
            assertEquals(card.name, streamed.card.name)
            assertArrayEquals(icon, streamed.avatar)
            assertEquals("png", streamed.avatarExt)
        } finally {
            tempFile.delete()
        }

        var closed = false
        val failingOut = object : java.io.OutputStream() {
            override fun write(b: Int) { throw java.io.IOException("disk full") }
            override fun write(b: ByteArray, off: Int, len: Int) { throw java.io.IOException("disk full") }
            override fun close() { closed = true }
        }
        try {
            Charx.writeTo(
                output = failingOut,
                card = card,
                avatarStream = null,
                avatarExt = null,
                assetPaths = emptySet(),
                openAsset = { null },
            )
            fail("Expected IOException")
        } catch (_: java.io.IOException) {
            // expected
        }
        org.junit.Assert.assertFalse("writeTo failure must not close caller output stream", closed)
    }

    private fun asset(type: String, uri: String, name: String, ext: String) = kotlinx.serialization.json.JsonObject(mapOf(
        "type" to kotlinx.serialization.json.JsonPrimitive(type), "uri" to kotlinx.serialization.json.JsonPrimitive(uri),
        "name" to kotlinx.serialization.json.JsonPrimitive(name), "ext" to kotlinx.serialization.json.JsonPrimitive(ext),
    ))
}
