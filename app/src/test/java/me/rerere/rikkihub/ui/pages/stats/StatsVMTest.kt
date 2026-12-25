package me.rerere.rikkihub.ui.pages.stats

import android.database.sqlite.SQLiteFullException
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.providers.devin.DevinChatApi
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.QuotaTracker
import me.rerere.rikkihub.data.ai.UsageProviderKind
import me.rerere.rikkihub.data.ai.UsageRange
import me.rerere.rikkihub.data.ai.UsageStatsService
import me.rerere.rikkihub.data.ai.UsageTestDAO
import me.rerere.rikkihub.data.antigravity.AntigravityAccount
import me.rerere.rikkihub.data.antigravity.AntigravityAccountRepository
import me.rerere.rikkihub.data.codex.CodexAccountRepository
import me.rerere.rikkihub.data.codex.CodexAccountState
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.dao.UsageDayCount
import me.rerere.rikkihub.data.db.dao.UsageGroupRow
import me.rerere.rikkihub.data.db.dao.UsageRecordDAO
import me.rerere.rikkihub.data.devin.DevinAccount
import me.rerere.rikkihub.data.devin.DevinAccountRepository
import me.rerere.rikkihub.data.devin.DevinAccountState
import me.rerere.rikkihub.data.devin.DevinAccountStore
import me.rerere.rikkihub.data.mutation.MutationRuntime
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 报表、活动概览、远端额度分别失败，互不牵连，也不受完成先后影响。 */
@OptIn(ExperimentalCoroutinesApi::class)
class StatsVMTest {
    private enum class Quota { OK, IDENTITY_ONLY, DOWN }

    /** 三部分各自的结果和放行闸门 */
    private class Backend {
        @Volatile var requests: Long? = 1
        @Volatile var perDay: Int? = 1
        @Volatile var quota = Quota.OK
        @Volatile var reportGate = CompletableDeferred(Unit)
        @Volatile var overviewGate = CompletableDeferred(Unit)
        @Volatile var quotaGate = CountDownLatch(0)
        @Volatile var deleteFailure: Exception? = null
        @Volatile var deleteAttempted: CompletableDeferred<Unit>? = null
        var revision: Flow<Long> = MutableStateFlow(0L)
    }

    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val root: File = Files.createTempDirectory("stats-vm-").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val settings = SettingsStore.forTesting(
        PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(root, "settings.preferences_pb") }),
        MutationRuntime(File(root, "mutation"), File(root, "restore.marker")),
        scope,
    )
    private val models = mutableListOf<StatsVM>()

    @Before fun main() = Dispatchers.setMain(main)

    @After fun cleanup() = runBlocking {
        models.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
        scope.coroutineContext.job.cancelAndJoin()
        Dispatchers.resetMain()
        main.close()
        root.deleteRecursively()
        Unit
    }

    private suspend fun open(backend: Backend, antigravity: List<AntigravityAccount> = emptyList()): StatsVM {
        val dao = object : UsageRecordDAO by UsageTestDAO() {
            override fun observeRevision() = backend.revision
            override suspend fun getGroupedUsage(format: String, since: Long): List<UsageGroupRow> {
                backend.reportGate.await()
                val requests = backend.requests ?: throw IOException("report")
                return listOf(UsageGroupRow(null, null, null, "m", "CHAT", requests, 0, 0, 0, 0))
            }
            override suspend fun getRequestCountPerDay(sources: List<String>, since: Long): List<UsageDayCount> {
                backend.overviewGate.await()
                return listOf(UsageDayCount(LocalDate.now().toString(), backend.perDay ?: throw IOException("overview")))
            }
            override suspend fun deleteUsage(providerId: String?, modelId: String?) {
                val failure = backend.deleteFailure
                backend.deleteAttempted?.complete(Unit)
                failure?.let { throw it }
            }
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            backend.quotaGate.await(10, TimeUnit.SECONDS)
            val self = chain.request().url.encodedPath == "/v3/self"
            if (backend.quota == Quota.DOWN || backend.quota == Quota.IDENTITY_ONLY && !self) throw IOException("offline")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body((if (self) "{}".toByteArray() else byteArrayOf(0x0A, 0)).toResponseBody()).build()
        }.build()
        val tracker = QuotaTracker(
            dao = dao,
            scope = scope,
            devin = DevinAccountRepository(
                store = object : DevinAccountStore {
                    override fun read() = DevinAccountState(accounts = listOf(DevinAccount(id = "devin:a", sessionToken = "a")))
                    override fun write(state: DevinAccountState) = Unit
                },
                client = client,
                chatApi = DevinChatApi(client, "http://127.0.0.1:1"),
                json = Json,
            ),
            antigravity = antigravityAccounts(antigravity),
            codex = CodexAccountRepository(CodexAccountState(), client, Json) {},
            refreshIntervalMs = 0,
        )
        return withContext(Dispatchers.Main) {
            StatsVM(counting<ConversationDAO>(), counting<MessageNodeDAO>(), dao, UsageStatsService(dao), tracker, settings)
        }.also(models::add)
    }

    private inline fun <reified T> counting(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            if (method.name == "countAll") 5 else error("unexpected ${method.name}")
        } as T

    /** 账号仓库的凭据文件要用 Android Keystore，这里只需要它的账号列表 */
    private fun antigravityAccounts(accounts: List<AntigravityAccount>): AntigravityAccountRepository {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val repository = type.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, AntigravityAccountRepository::class.java) as AntigravityAccountRepository
        AntigravityAccountRepository::class.java.getDeclaredField("accounts").apply { isAccessible = true }
            .set(repository, MutableStateFlow(accounts))
        return repository
    }

    private fun sqliteFullException(): SQLiteFullException {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return type.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, SQLiteFullException::class.java) as SQLiteFullException
    }

    private suspend fun StatsVM.await(what: String, condition: (AppStats) -> Boolean): AppStats = try {
        withTimeout(10_000) { stats.first(condition) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("$what; last state: ${stats.value}", e)
    }

    private suspend fun StatsVM.act(action: StatsVM.() -> Unit) = withContext(Dispatchers.Main) { action() }

    private suspend fun StatsVM.awaitLoaded() = await("everything loads") {
        !it.isRefreshing && it.currentReport != null && it.overview != null &&
            !it.reportFailed && !it.overviewFailed && it.failedQuotas.isEmpty()
    }

    @Test fun `each failure marks only its own part in every completion order`() = runBlocking {
        val parts = listOf("report", "overview", "quota")
        val orders = parts.flatMap { a -> (parts - a).flatMap { b -> (parts - a - b).map { c -> listOf(a, b, c) } } }
        for (failing in parts) for (order in orders) {
            val backend = Backend().apply {
                if (failing == "report") requests = null
                if (failing == "overview") perDay = null
                if (failing == "quota") quota = Quota.DOWN
                reportGate = CompletableDeferred()
                overviewGate = CompletableDeferred()
                quotaGate = CountDownLatch(1)
            }
            val vm = open(backend)
            val case = "$failing fails, completing $order"
            for (part in order) when (part) {
                "report" -> {
                    backend.reportGate.complete(Unit)
                    vm.await("$case: report") { it.currentReport != null || it.reportFailed }
                }
                "overview" -> {
                    backend.overviewGate.complete(Unit)
                    vm.await("$case: overview") { it.overview != null || it.overviewFailed }
                }
                else -> {
                    backend.quotaGate.countDown()
                    vm.await("$case: quota") { !it.isRefreshing }
                }
            }
            repeat(2) {
                delay(30)
                vm.await(case) {
                    it.reportFailed == (failing == "report") && (it.currentReport == null) == (failing == "report") &&
                        it.overviewFailed == (failing == "overview") && (it.overview == null) == (failing == "overview") &&
                        it.failedQuotas == if (failing == "quota") setOf(UsageProviderKind.DEVIN) else emptySet<UsageProviderKind>()
                }
            }
        }
    }

    @Test fun `a failed update keeps what was already read until it succeeds again`() = runBlocking {
        val backend = Backend()
        val vm = open(backend)
        val loaded = vm.awaitLoaded()

        backend.requests = null
        backend.perDay = null
        vm.act { refresh() }
        val failed = vm.await("both marked") { it.reportFailed && it.overviewFailed && !it.isRefreshing }
        assertEquals(1L, failed.currentReport?.total?.requests)
        assertEquals(loaded.overview, failed.overview)
        assertEquals(5, failed.overview?.conversations)

        backend.requests = 2
        vm.act { refresh() }
        val recovered = vm.await("report recovers alone") { it.currentReport?.total?.requests == 2L && !it.isRefreshing }
        assertFalse(recovered.reportFailed)
        vm.await("overview still marked") { it.overviewFailed }

        backend.perDay = 3
        vm.act { refresh() }
        vm.await("overview recovers") { !it.overviewFailed && it.overview?.requestsPerDay?.values?.single() == 3 }
        Unit
    }

    @Test fun `switching the range never shows the other range's numbers`() = runBlocking {
        val backend = Backend().apply { requests = 30 }
        val vm = open(backend)
        assertEquals(UsageRange.D30, vm.awaitLoaded().currentReport?.range)

        backend.reportGate = CompletableDeferred()
        vm.act { setRange(UsageRange.D7) }
        assertNull("still loading", vm.stats.value.currentReport)
        assertFalse(vm.stats.value.reportFailed)

        backend.requests = null
        backend.reportGate.complete(Unit)
        val failed = vm.await("the new range fails") { it.reportFailed }
        assertEquals(UsageRange.D7, failed.range)
        assertNull("no borrowed numbers", failed.currentReport)
        assertTrue(failed.overview != null && !failed.overviewFailed)

        vm.act { setRange(UsageRange.D30) }
        assertEquals("going back shows what that range had", 30L, vm.stats.value.currentReport?.total?.requests)

        backend.requests = 7
        vm.act { setRange(UsageRange.D7) }
        assertEquals(7L, vm.await("the new range loads") { it.currentReport != null }.currentReport?.total?.requests)
    }

    @Test fun `retrying local data does not wait for a slow quota query`() = runBlocking {
        val backend = Backend().apply {
            requests = null
            quotaGate = CountDownLatch(1)
        }
        val vm = open(backend)
        vm.await("report fails") { it.reportFailed }
        backend.requests = 4
        vm.act { refresh() }
        val state = vm.await("report loads") { it.currentReport != null }
        assertTrue("the quota query is still out", state.isRefreshing)
        backend.quotaGate.countDown()
        vm.awaitLoaded()
        Unit
    }

    @Test fun `a quota query that brings back no reading counts as failed until one arrives`() = runBlocking {
        val backend = Backend().apply { quota = Quota.IDENTITY_ONLY }
        val vm = open(backend)
        vm.await("identity alone is not a reading") { it.failedQuotas == setOf(UsageProviderKind.DEVIN) }
        backend.quota = Quota.OK
        vm.await("the first query ends") { !it.isRefreshing }
        vm.act { refresh() }
        vm.awaitLoaded()
        Unit
    }

    @Test fun `only the provider that failed is named`() = runBlocking {
        // 替身仓库没有联网能力，查询必然失败；停用的账号不查也不算
        val account = AntigravityAccount(id = "antigravity:a", email = "a@example.com", accessToken = "", refreshToken = "", expiresAt = 0)
        val vm = open(Backend(), listOf(account))
        vm.await("Antigravity alone") { !it.isRefreshing && it.failedQuotas == setOf(UsageProviderKind.ANTIGRAVITY) }
        open(Backend(), listOf(account.copy(enabled = false))).awaitLoaded()
        Unit
    }

    @Test fun `an unreadable revision still loads the page`() = runBlocking {
        val vm = open(Backend().apply { revision = flow { throw IllegalStateException("disk") } })
        vm.awaitLoaded()
        Unit
    }

    @Test fun `deleting usage reports storage and general failures without crashing`() = runBlocking {
        val backend = Backend()
        val vm = open(backend)
        vm.awaitLoaded()

        backend.deleteFailure = sqliteFullException()
        vm.act { delete(StatsDeletion.Model(key = "name:m", name = "m")) }
        assertEquals(R.string.settings_write_storage_failed, withTimeout(10_000) { vm.deleteErrors.first() })

        backend.deleteFailure = IOException("ENOSPC")
        vm.act { delete(StatsDeletion.Model(key = "name:m", name = "m")) }
        assertEquals(R.string.settings_write_storage_failed, withTimeout(10_000) { vm.deleteErrors.first() })

        backend.deleteFailure = IllegalStateException("corrupt")
        vm.act { delete(StatsDeletion.Provider(providerId = null, name = "Unknown")) }
        assertEquals(R.string.workspace_files_delete_failed, withTimeout(10_000) { vm.deleteErrors.first() })

        backend.deleteFailure = null
        backend.requests = 9
        vm.act { delete(StatsDeletion.Model(key = "name:m", name = "m")) }
        vm.await("recovers after failed deletion") { it.currentReport?.total?.requests == 9L }
        Unit
    }

    @Test fun `cancelling a usage deletion does not emit an error`() = runBlocking {
        val backend = Backend()
        val vm = open(backend)
        vm.awaitLoaded()

        val cancelled = CompletableDeferred<Unit>()
        backend.deleteAttempted = cancelled
        backend.deleteFailure = CancellationException("cancelled")
        vm.act { delete(StatsDeletion.Model(key = "name:m", name = "m")) }
        withTimeout(10_000) { cancelled.await() }

        backend.deleteAttempted = null
        backend.deleteFailure = IOException("ENOSPC")
        vm.act { delete(StatsDeletion.Model(key = "name:m", name = "m")) }
        assertEquals(R.string.settings_write_storage_failed, withTimeout(10_000) { vm.deleteErrors.first() })
    }
}
