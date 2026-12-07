package me.rerere.tavern.card

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 从 CHARX 里读出的东西：卡、头像，以及 `data.assets` 里引用的所有压缩包内文件（路径已规整）。 */
class CharxContents(
    val card: CharacterCard,
    /** 头像图片的字节与小写扩展名（没有图标资源时为 null）。 */
    val avatar: ByteArray?,
    val avatarExt: String?,
    /** 压缩包内路径 → 文件内容，只含被 `assets` 引用的文件（图标也在里面）。 */
    val assets: Map<String, ByteArray>,
    val sourceFormat: String,
)

/** 流式读取 CHARX 的结果：被引用的包内资源已逐个经回调落盘，不在堆上保留 Map<String, ByteArray>。 */
class StreamedCharxContents(
    val card: CharacterCard,
    val avatar: ByteArray?,
    val avatarExt: String?,
    val assetCount: Int,
    val sourceFormat: String,
)

/**
 * CHARX：一个 zip，根目录有 `card.json`（V2 或 V3 的卡），`data.assets` 里 `uri` 写成 `embeded://路径`
 * （RisuAI 的拼写，`embedded://` 和 `__asset:` 也认）的项指向包内文件；`type=icon` 且名为 `main` 的是头像。
 * 照 `ST:src/charx.js`；读的时候限制条目数和解压大小，路径里有 `..` 的条目忽略。
 */
object Charx {
    private const val CARD_JSON_PATH = "card.json"
    private const val MAX_ENTRIES = 4000
    private const val MAX_CARD_JSON = 32 * 1024 * 1024
    private const val MAX_TOTAL = 256L * 1024 * 1024
    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "gif", "apng", "avif", "bmp", "jfif")
    private val EMBEDDED_PREFIXES = listOf("embeded://", "embedded://", "__asset:")

    fun read(bytes: ByteArray): CharxContents {
        val start = findZipStart(bytes)
        val entries = LinkedHashMap<String, ByteArray>()
        var hasExactCardJson = false
        var total = 0L
        try {
            ZipInputStream(ByteArrayInputStream(bytes, start, bytes.size - start)).use { zip ->
                var count = 0
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (e.isDirectory) continue
                    if (++count > MAX_ENTRIES) throw CardFormatException("The CHARX archive has too many files")
                    val path = normalize(e.name) ?: continue
                    val data = readLimited(zip, if (path == CARD_JSON_PATH) MAX_CARD_JSON.toLong() else MAX_TOTAL - total)
                    total += data.size
                    if (total > MAX_TOTAL) throw CardFormatException("The CHARX archive is too large when unpacked")
                    if (path == CARD_JSON_PATH) {
                        val exact = e.name == CARD_JSON_PATH
                        if (!hasExactCardJson || exact) {
                            entries[CARD_JSON_PATH] = data
                            if (exact) hasExactCardJson = true
                        }
                    } else {
                        entries[path] = data
                    }
                }
            }
        } catch (e: java.util.zip.ZipException) {
            throw CardFormatException("The file is not a valid CHARX (zip) archive", e)
        }
        val cardBytes = entries[CARD_JSON_PATH] ?: throw CardFormatException("The CHARX archive has no card.json")
        val parsed = CardCodec.parse(String(cardBytes, Charsets.UTF_8))
        val referenced = LinkedHashMap<String, ByteArray>()
        val icons = ArrayList<Triple<String, ByteArray, String>>()
        for (asset in parsed.card.assets) {
            val path = embeddedPath(asset["uri"]) ?: continue
            if (path == CARD_JSON_PATH) continue
            val data = entries[path] ?: continue
            referenced[path] = data
            val type = (asset["type"] as? JsonPrimitive)?.contentOrNull?.lowercase()
            val ext = extensionOf(asset, path)
            if (type == "icon" && ext in IMAGE_EXTS) {
                icons += Triple((asset["name"] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: "", data, ext)
            }
        }
        val icon = icons.firstOrNull { it.first == "main" } ?: icons.firstOrNull()
        return CharxContents(parsed.card, icon?.second, icon?.third, referenced, parsed.sourceFormat)
    }

    /**
     * 按文件流式读取 CHARX（[sfxOffset] > 0 时先跳过前置自解压头拷出纯 ZIP 临时文件），
     * 校验条目上限与总解压大小上限，被引用的包内资源直接流式交给 [writeAsset] 落盘。
     */
    fun readFile(
        file: File,
        sfxOffset: Int = 0,
        writeAsset: (path: String, input: InputStream) -> Unit = { _, _ -> },
    ): StreamedCharxContents {
        var tempZip: File? = null
        try {
            val zipTarget = if (sfxOffset > 0) {
                val extracted = File.createTempFile("charx-sfx-", ".zip", file.parentFile)
                tempZip = extracted
                file.inputStream().use { inp ->
                    skipFully(inp, sfxOffset.toLong())
                    extracted.outputStream().buffered(STREAM_BUFFER_BYTES).use { out ->
                        copyStream(inp, out, ByteArray(STREAM_BUFFER_BYTES))
                    }
                }
                extracted
            } else file
            val zip = try {
                ZipFile(zipTarget)
            } catch (e: ZipException) {
                throw CardFormatException("The file is not a valid CHARX (zip) archive", e)
            }
            zip.use { archive ->
                val rawEntries = LinkedHashMap<String, ZipEntry>()
                var hasExactCardJson = false
                var count = 0
                val en = archive.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    if (e.isDirectory) continue
                    if (++count > MAX_ENTRIES) throw CardFormatException("The CHARX archive has too many files")
                    val path = normalize(e.name) ?: continue
                    if (path == CARD_JSON_PATH) {
                        val exact = e.name == CARD_JSON_PATH
                        if (!hasExactCardJson || exact) {
                            rawEntries[CARD_JSON_PATH] = e
                            if (exact) hasExactCardJson = true
                        }
                    } else {
                        rawEntries[path] = e
                    }
                }
                val cardEntry = rawEntries[CARD_JSON_PATH] ?: throw CardFormatException("The CHARX archive has no card.json")
                var total = 0L
                val cardBytes = try {
                    archive.getInputStream(cardEntry).use { readLimitedStream(it, MAX_CARD_JSON.toLong(), "A file in the CHARX archive is too large") }
                } catch (e: ZipException) {
                    throw CardFormatException("The file is not a valid CHARX (zip) archive", e)
                }
                total += cardBytes.size
                if (total > MAX_TOTAL) throw CardFormatException("The CHARX archive is too large when unpacked")
                val parsed = CardCodec.parse(String(cardBytes, Charsets.UTF_8))
                val referencedEntries = LinkedHashMap<String, ZipEntry>()
                val iconCandidates = ArrayList<Triple<String, String, String>>()
                for (asset in parsed.card.assets) {
                    val path = embeddedPath(asset["uri"]) ?: continue
                    if (path == CARD_JSON_PATH) continue
                    val entry = rawEntries[path] ?: continue
                    referencedEntries[path] = entry
                    val type = (asset["type"] as? JsonPrimitive)?.contentOrNull?.lowercase()
                    val ext = extensionOf(asset, path)
                    if (type == "icon" && ext in IMAGE_EXTS) {
                        val iconName = (asset["name"] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: ""
                        iconCandidates += Triple(iconName, path, ext)
                    }
                }
                val chosenIcon = iconCandidates.firstOrNull { it.first == "main" } ?: iconCandidates.firstOrNull()
                var avatarBytes: ByteArray? = null
                for ((path, entry) in referencedEntries) {
                    try {
                        if (path == chosenIcon?.second) {
                            val data = archive.getInputStream(entry).use {
                                readLimitedStream(it, MAX_TOTAL - total, "The CHARX archive is too large when unpacked")
                            }
                            total += data.size
                            if (total > MAX_TOTAL) throw CardFormatException("The CHARX archive is too large when unpacked")
                            avatarBytes = data
                            writeAsset(path, ByteArrayInputStream(data))
                        } else {
                            archive.getInputStream(entry).use { raw ->
                                val bounded = CharxCountingInputStream(raw) { n ->
                                    total += n
                                    if (total > MAX_TOTAL) throw CardFormatException("The CHARX archive is too large when unpacked")
                                }
                                writeAsset(path, bounded)
                            }
                        }
                    } catch (e: ZipException) {
                        throw CardFormatException("The file is not a valid CHARX (zip) archive", e)
                    }
                }
                return StreamedCharxContents(parsed.card, avatarBytes, chosenIcon?.third, referencedEntries.size, parsed.sourceFormat)
            }
        } finally {
            tempZip?.delete()
        }
    }

    /**
     * 写 CHARX。[assets] 是要带上的包内文件；没有 `icon` 资源而有 [avatar] 时，把头像加成 `main` 图标。
     */
    fun write(card: CharacterCard, avatar: ByteArray?, avatarExt: String?, assets: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        writeTo(
            output = out,
            card = card,
            avatarStream = avatar?.let { bytes -> { ByteArrayInputStream(bytes) } },
            avatarExt = avatarExt,
            assetPaths = assets.keys,
            openAsset = { path -> assets[path]?.let(::ByteArrayInputStream) },
        )
        return out.toByteArray()
    }

    /**
     * 流式写 CHARX 到 [output]（不关闭调用方传入的 [output]）。
     */
    fun writeTo(
        output: OutputStream,
        card: CharacterCard,
        avatarStream: (() -> InputStream)?,
        avatarExt: String?,
        assetPaths: Set<String>,
        openAsset: (String) -> InputStream?,
    ) {
        var cardOut = card
        val assetPathMap = LinkedHashMap<String, String>()
        for (rawPath in assetPaths) {
            val normalized = normalize(rawPath) ?: continue
            if (normalized == CARD_JSON_PATH) continue
            assetPathMap.putIfAbsent(normalized, rawPath)
        }
        val allPaths = LinkedHashSet<String>(assetPathMap.keys)
        var injectedAvatarPath: String? = null
        val hasIcon = card.assets.any { asset ->
            val type = (asset["type"] as? JsonPrimitive)?.contentOrNull?.lowercase()
            val path = embeddedPath(asset["uri"])
            type == "icon" && path != null && path in allPaths && extensionOf(asset, path) in IMAGE_EXTS
        }
        if (!hasIcon && avatarStream != null && avatarExt != null) {
            val basePath = "assets/icon/images/main.$avatarExt"
            val path = if (basePath !in allPaths) {
                basePath
            } else {
                generateSequence(1) { it + 1 }
                    .map { "assets/icon/images/main-$it.$avatarExt" }
                    .first { it !in allPaths }
            }
            injectedAvatarPath = path
            allPaths += path
            val entry = JsonObject(mapOf(
                "type" to JsonPrimitive("icon"),
                "uri" to JsonPrimitive("embeded://$path"),
                "name" to JsonPrimitive("main"),
                "ext" to JsonPrimitive(avatarExt),
            ))
            cardOut = cardOut.withData("assets", JsonArray(listOf<JsonElement>(entry) + card.assets))
        }
        val buffered = object : BufferedOutputStream(output, STREAM_BUFFER_BYTES) {
            override fun close() = flush()
        }
        ReleasingZipOutputStream(buffered).use { zip ->
            val copyBuf = ByteArray(STREAM_BUFFER_BYTES)
            zip.putNextEntry(ZipEntry(CARD_JSON_PATH))
            zip.write(CardCodec.encodeV3(cardOut).toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (path in allPaths) {
                val stream = (if (path == injectedAvatarPath) avatarStream?.invoke() else assetPathMap[path]?.let(openAsset))
                    ?: continue
                stream.use { input ->
                    zip.putNextEntry(ZipEntry(path))
                    copyStream(input, zip, copyBuf)
                    zip.closeEntry()
                }
            }
        }
    }

    fun embeddedPath(uri: JsonElement?): String? {
        val text = (uri as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = text.lowercase()
        for (p in EMBEDDED_PREFIXES) if (lower.startsWith(p)) return normalize(text.substring(p.length))
        return null
    }

    private fun extensionOf(asset: JsonObject, path: String): String {
        val fromMeta = (asset["ext"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.removePrefix(".")
        if (!fromMeta.isNullOrEmpty()) return fromMeta
        return path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    }

    /** 反斜杠换斜杠，去掉前导 `./` 和 `/`；含 `..` 或为空返回 null。 */
    private fun normalize(raw: String): String? {
        val parts = raw.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    /** 自解压 zip（前面带可执行代码）：从第一个本地文件头签名开始。 */
    private fun findZipStart(b: ByteArray): Int {
        for (i in 0..b.size - 4) {
            if (b[i] == 0x50.toByte() && b[i + 1] == 0x4B.toByte() && b[i + 2] == 0x03.toByte() && b[i + 3] == 0x04.toByte()) return i
        }
        throw CardFormatException("The file is not a CHARX (zip) archive")
    }

    private const val STREAM_BUFFER_BYTES = 64 * 1024

    private fun readLimited(zip: ZipInputStream, limit: Long): ByteArray =
        readLimitedStream(zip, limit, "A file in the CHARX archive is too large")

    private fun readLimitedStream(input: InputStream, limit: Long, errorMessage: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > limit) throw CardFormatException(errorMessage)
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        val buf = ByteArray(8 * 1024)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
                continue
            }
            val n = input.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
            if (n < 0) throw CardFormatException("The file is not a CHARX (zip) archive")
            remaining -= n
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream, buffer: ByteArray) {
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
        }
    }
}

private class CharxCountingInputStream(
    private val delegate: InputStream,
    private val onBytesRead: (Int) -> Unit,
) : InputStream() {
    override fun read(): Int {
        val b = delegate.read()
        if (b >= 0) onBytesRead(1)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) onBytesRead(n)
        return n
    }

    override fun close() = delegate.close()
}

/** 确保即使在写入失败导致 `finish()` 抛错时，原生 `Deflater` 也一定被 `end()` 释放。 */
private class ReleasingZipOutputStream(out: OutputStream) : ZipOutputStream(out) {
    override fun close() {
        try {
            super.close()
        } finally {
            def.end()
        }
    }
}
