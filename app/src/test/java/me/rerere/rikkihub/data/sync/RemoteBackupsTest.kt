package me.rerere.rikkihub.data.sync

import me.rerere.rikkihub.data.datastore.WebDavConfig
import me.rerere.rikkihub.data.sync.s3.S3Config
import me.rerere.rikkihub.data.sync.s3.S3Exception
import me.rerere.rikkihub.data.sync.webdav.WebDavException
import me.rerere.rikkihub.data.sync.webdav.WebDavResourceInfo
import me.rerere.rikkihub.data.sync.webdav.backupLocation
import me.rerere.rikkihub.data.sync.webdav.backupName
import me.rerere.rikkihub.data.sync.webdav.isConfigured
import me.rerere.rikkihub.data.sync.webdav.remote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RemoteBackupsTest {
    @Test
    fun `location keeps host port and folder but never credentials or parameters`() {
        listOf(
            "https://user:pa55@dav.example.com/dav/x?token=abc#top" to "dav.example.com/dav/x",
            "https://dav.example.com:8443/备份/a%20b/" to "dav.example.com:8443/备份/a b",
            "http://dav.example.com:80/%E5%A4%87%E4%BB%BD" to "dav.example.com/备份",
            "http://127.0.0.1:9000" to "127.0.0.1:9000",
            "https://a//dav/" to "a/dav",
            "dav.example.com/dav" to "",
            "" to "",
        ).forEach { (url, expected) -> assertEquals(url, expected, remoteLocation(url)) }
    }

    @Test
    fun `webdav location joins the address and the folder like a request does`() {
        val config = WebDavConfig(url = "https://user:pa55@dav.example.com/dav/", password = "secret", path = "/备份/")
        assertEquals("dav.example.com/dav/备份", config.backupLocation)
        assertEquals("dav.example.com/dav", config.copy(path = "").backupLocation)
        assertTrue(config.isConfigured)
        assertFalse(WebDavConfig().isConfigured)
    }

    @Test
    fun `s3 location matches the address that is actually requested`() {
        val config = S3Config(endpoint = "https://s3.example.com", bucket = "photos", pathStyle = true)
        assertEquals("s3.example.com/photos", config.backupLocation)
        assertEquals("photos.s3.example.com", config.copy(pathStyle = false).backupLocation)
        assertEquals(
            "photos.s3.example.com",
            config.copy(endpoint = "https://photos.s3.example.com", pathStyle = false).backupLocation,
        )
        assertEquals("minio.local:9000/photos", config.copy(endpoint = "minio.local:9000").backupLocation)
        assertEquals(
            "s3.example.com/photos",
            config.copy(endpoint = "https://user:pa55@s3.example.com").backupLocation,
        )
        assertTrue(config.isConfigured)
        assertFalse(config.copy(bucket = "").isConfigured)
        assertFalse(config.copy(endpoint = "").isConfigured)
    }

    @Test
    fun `only the choice of what to back up leaves the place unchanged`() {
        val dav = WebDavConfig(url = "https://a", username = "u", password = "p", path = "x")
        assertEquals(dav.remote(), dav.copy(items = listOf(WebDavConfig.BackupItem.DATABASE)).remote())
        listOf(dav.copy(url = "https://b"), dav.copy(username = "v"), dav.copy(password = "q"), dav.copy(path = "y"))
            .forEach { assertNotEquals(dav.remote(), it.remote()) }
        val s3 = S3Config(endpoint = "https://a", accessKeyId = "u", secretAccessKey = "p", bucket = "x")
        assertEquals(s3.remote(), s3.copy(items = emptyList()).remote())
        listOf(
            s3.copy(endpoint = "https://b"), s3.copy(accessKeyId = "v"), s3.copy(secretAccessKey = "q"),
            s3.copy(bucket = "y"), s3.copy(region = "eu"), s3.copy(pathStyle = false),
        ).forEach { assertNotEquals(s3.remote(), it.remote()) }
    }

    @Test
    fun `error reasons drop the address`() {
        listOf(
            "Socket timeout has expired [url=https://user:pa55@dav.example.com/dav/x?token=abc, socket_timeout=unknown] ms"
                to "Socket timeout has expired",
            "Fail to parse url: http://user:pa55@127.0.0.1:99999/dav?token=abc" to "Fail to parse",
            "Failed to delete: 403 Forbidden" to "Failed to delete: 403 Forbidden",
        ).forEach { (message, expected) -> assertEquals(expected, IOException(message).remoteReason()) }
        assertEquals("IOException", IOException().remoteReason())
    }

    @Test
    fun `a deletion is unconfirmed only when nobody can tell`() {
        assertTrue(IOException("closed").isDeletionUnconfirmed)
        assertEquals(null, IOException("closed").remoteStatus)
        listOf(202, 207, 502, 504, 520, 524).forEach {
            assertTrue("$it", WebDavException("", it, "").isDeletionUnconfirmed)
            assertTrue("$it", S3Exception("", "", it).isDeletionUnconfirmed)
        }
        listOf(401, 403, 404, 423, 500, 503, 525).forEach {
            assertFalse("$it", WebDavException("", it, "").isDeletionUnconfirmed)
            assertFalse("$it", S3Exception("", "", it).isDeletionUnconfirmed)
        }
    }

    @Test
    fun `webdav names come from the address when it has one`() {
        fun name(href: String, displayName: String) = WebDavResourceInfo(href, displayName, 0, "", null, false).backupName()
        assertEquals("backup_x.zip", name("/dav/backup_x.zip", "Renamed"))
        assertEquals("backup_x.zip", name("https://h:1/dav/backup%5Fx.zip?a=b/c#d", "backup_y.zip"))
        assertEquals("backup_x.rkbackup", name("/dav/backup_x.rkbackup//", "backup_y.zip"))
        // 残片保留了改名前后的显示名，也不能当成正式备份
        assertEquals("backup_x.zip.partial", name("/dav/backup_x.zip.partial", "backup_x.zip"))
        assertEquals("backup_x.zip", name("/dav/backup_x.zip", "backup_x.zip.partial"))
        // 地址里没有文件名，或者解不了码
        assertEquals("backup_x.zip", name("/files/9917", "backup_x.zip"))
        assertEquals("backup_x.zip", name("/files/%zz", "backup_x.zip"))
    }
}
