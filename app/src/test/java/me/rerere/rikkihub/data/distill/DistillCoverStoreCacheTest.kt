package me.rerere.rikkihub.data.distill

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DistillCoverStoreCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun validPngBytes(): ByteArray = ByteArrayOutputStream().use { out ->
        ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", out)
        out.toByteArray()
    }

    @Test
    fun `resolveCoverFile caches lookups and invalidates on explicit clear and sweepOrphans`() = runBlocking {
        val coverDir = File(tempFolder.root, "distill_covers")
        var now = 1_000L
        val store = DistillCoverStore(
            coverDir = coverDir,
            nowMillis = { now },
            handoffTtlMillis = 100L,
            imageValidator = { true },
        )

        val kept = store.saveCoverFromBytes(validPngBytes())
        val orphan = store.saveCoverFromBytes(validPngBytes())

        // Both covers are cached immediately on publish.
        assertEquals(kept.file.canonicalFile, store.resolveCoverFile(kept.coverId))
        assertEquals(orphan.file.canonicalFile, store.resolveCoverFile(orphan.coverId))

        // Delete a temporary external file behind the cache's back to prove resolveCoverFile hits cache.
        val externallyRemoved = store.saveCoverFromBytes(validPngBytes())
        assertTrue(externallyRemoved.file.delete())
        assertNotNull("Expected cached File before invalidation", store.resolveCoverFile(externallyRemoved.coverId))

        // Explicit invalidation forces a fresh disk check and observes the deletion.
        store.invalidateCoverCache(externallyRemoved.coverId)
        assertNull(store.resolveCoverFile(externallyRemoved.coverId))

        // Advance past handoff TTL and sweep unreferenced covers: orphan cache entry must be invalidated.
        now += 200L
        val deletedCount = store.sweepOrphans(collectReferencedCoverIds = { setOf(kept.coverId) })
        assertEquals(1, deletedCount)
        assertNull("Swept orphan cover must be invalidated from cache", store.resolveCoverFile(orphan.coverId))
        assertEquals(kept.file.canonicalFile, store.resolveCoverFile(kept.coverId))
    }

    @Test
    fun `readCoverBytes and resolveReadableCover self-invalidate stale cached entries`() = runBlocking {
        val coverDir = File(tempFolder.root, "distill_covers")
        val store = DistillCoverStore(
            coverDir = coverDir,
            imageValidator = { true },
        )

        val cover = store.saveCoverFromBytes(validPngBytes())
        assertNotNull(store.resolveCoverFile(cover.coverId))
        assertTrue(cover.file.delete())

        // Reading detects missing underlying file and clears the stale cache entry.
        assertNull(store.readCoverBytes(cover.coverId))
        assertNull(store.resolveCoverFile(cover.coverId))

        val cover2 = store.saveCoverFromBytes(validPngBytes())
        assertNotNull(store.resolveCoverFile(cover2.coverId))
        assertTrue(cover2.file.delete())
        assertNull(store.resolveReadableCover(cover2.coverId))
        assertNull(store.resolveCoverFile(cover2.coverId))
    }

    @Test
    fun `resolveCoverFile keeps resolveChildWithin path traversal and symlink security checks`() = runBlocking {
        val coverDir = File(tempFolder.root, "distill_covers").apply { mkdirs() }
        val outsideFile = File(tempFolder.root, "secret.png").apply { writeBytes(validPngBytes()) }
        val store = DistillCoverStore(
            coverDir = coverDir,
            imageValidator = { true },
        )

        assertNull(store.resolveCoverFile(null))
        assertNull(store.resolveCoverFile(""))
        assertNull(store.resolveCoverFile("../secret.png"))
        assertNull(store.resolveCoverFile("not-a-valid-uuid.png"))

        // Symlink inside coverDir pointing outside must still be rejected by resolveChildWithin.
        val symlinkCoverId = "11111111-2222-3333-4444-555555555555.png"
        val symlinkPath = File(coverDir, symlinkCoverId).toPath()
        Files.createSymbolicLink(symlinkPath, outsideFile.toPath())
        assertNull("Symlink alias escaping coverDir must be rejected", store.resolveCoverFile(symlinkCoverId))
    }
}
