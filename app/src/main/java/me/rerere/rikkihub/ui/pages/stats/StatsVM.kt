package me.rerere.rikkihub.ui.pages.stats

import android.database.sqlite.SQLiteFullException
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.QuotaTracker
import me.rerere.rikkihub.data.ai.UsageProviderKind
import me.rerere.rikkihub.data.ai.UsageRange
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageStatsReport
import me.rerere.rikkihub.data.ai.UsageStatsService
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.SettingsWriteFailure
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.dao.UsageRecordDAO
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

private const val TAG = "StatsVM"

/** 热力图和累计数字，与所选区间无关 */
data class StatsOverview(
    val conversations: Int,
    val messages: Int,
    /** 每天的对话请求数（热力图） */
    val requestsPerDay: Map<LocalDate, Int>,
    val launchCount: Int,
    val loadedAt: Long,
)

/** 报表、活动概览、远端额度各记各的失败；失败时保留上次读到的内容。 */
data class AppStats(
    val isRefreshing: Boolean = false,
    val range: UsageRange = UsageRange.D30,
    val report: UsageStatsReport? = null,
    val reportLoadedAt: Long = 0,
    val reportFailed: Boolean = false,
    val overview: StatsOverview? = null,
    val overviewFailed: Boolean = false,
    /** 额度没能刷新的提供商 */
    val failedQuotas: Set<UsageProviderKind> = emptySet(),
) {
    /** 切换区间后，旧区间的报表不能当成新区间的显示 */
    val currentReport get() = report?.takeIf { it.range == range }
}

class StatsVM(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val usageRecordDAO: UsageRecordDAO,
    private val statsService: UsageStatsService,
    private val quotaTracker: QuotaTracker,
    private val settingsStore: SettingsStore,
) : ViewModel() {

    private val _stats = MutableStateFlow(AppStats())
    val stats = _stats.asStateFlow()
    private val _deleteErrors = Channel<Int>(Channel.BUFFERED)
    val deleteErrors: Flow<Int> = _deleteErrors.receiveAsFlow()
    private var reportJob: Job? = null
    private var overviewJob: Job? = null

    init {
        viewModelScope.launch {
            combine(
                // 读不到版本号时照常加载一次，由报表和概览各自标出失败
                usageRecordDAO.observeRevision().catch { emit(0) },
                settingsStore.settingsFlow.map { it.providers to it.mediaGenerationProviders }.distinctUntilChanged(),
            ) { _, _ -> Unit }.collect {
                loadReport()
                loadOverview()
            }
        }
        viewModelScope.launch {
            quotaTracker.failedRefreshes.collect { failed -> _stats.update { it.copy(failedQuotas = failed) } }
        }
        refreshQuotas()
    }

    fun refresh() {
        // 本机数据不等远端额度返回
        loadReport()
        loadOverview()
        refreshQuotas()
    }

    private fun refreshQuotas() {
        if (_stats.value.isRefreshing) return
        _stats.update { it.copy(isRefreshing = true) }
        viewModelScope.launch {
            try {
                quotaTracker.refreshAllIfStale()
            } finally {
                _stats.update { it.copy(isRefreshing = false) }
            }
            loadReport()
        }
    }

    fun setRange(range: UsageRange) {
        if (range == _stats.value.range) return
        _stats.update { it.copy(range = range, reportFailed = false) }
        loadReport()
    }

    fun delete(deletion: StatsDeletion) {
        viewModelScope.launch {
            try {
                val providers = settingsStore.settingsFlow.first { !it.init }.providers
                when (deletion) {
                    is StatsDeletion.Model -> statsService.deleteModelUsage(deletion.key)
                    is StatsDeletion.Provider -> statsService.deleteProviderUsage(providers, deletion.providerId)
                }
                // 用量表行数变化会触发重新加载；只删了额度读数、行数恰好不变时也刷新一次
                loadReport()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Failed to delete usage records", error)
                val message = if (isStorageFailure(error)) {
                    R.string.settings_write_storage_failed
                } else {
                    R.string.workspace_files_delete_failed
                }
                _deleteErrors.trySend(message)
            }
        }
    }

    private fun isStorageFailure(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { cause ->
            cause is IOException ||
                cause is SQLiteFullException ||
                cause.javaClass.simpleName == "SQLiteFullException" ||
                (cause is Exception && SettingsWriteFailure.of(cause) == SettingsWriteFailure.STORAGE)
        }

    private fun loadReport() {
        reportJob?.cancel()
        // 已有内容时，失败标记留到这次读成功再去掉
        _stats.update { it.copy(reportFailed = it.reportFailed && it.currentReport != null) }
        reportJob = viewModelScope.launch {
            try {
                val settings = settingsStore.settingsFlow.first { !it.init }
                val report = statsService.report(
                    _stats.value.range, settings.providers, mediaProviders = settings.mediaGenerationProviders,
                )
                _stats.update {
                    it.copy(report = report, reportLoadedAt = System.currentTimeMillis(), reportFailed = false)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Failed to load the usage report", error)
                _stats.update { it.copy(reportFailed = true) }
            }
        }
    }

    private fun loadOverview() {
        overviewJob?.cancel()
        _stats.update { it.copy(overviewFailed = it.overviewFailed && it.overview != null) }
        overviewJob = viewModelScope.launch {
            try {
                val overview = readOverview()
                _stats.update { it.copy(overview = overview, overviewFailed = false) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Failed to load the activity overview", error)
                _stats.update { it.copy(overviewFailed = true) }
            }
        }
    }

    private suspend fun readOverview(): StatsOverview {
        val today = LocalDate.now()
        val start = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY)).minusWeeks(52)
        val since = start.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val perDay = usageRecordDAO.getRequestCountPerDay(
            listOf(UsageSource.CHAT.name, UsageSource.CLI.name),
            since,
        )
            .mapNotNull { entry -> runCatching { LocalDate.parse(entry.day) to entry.count }.getOrNull() }
            .toMap()
        return StatsOverview(
            conversations = conversationDAO.countAll(),
            messages = messageNodeDAO.countAll(),
            requestsPerDay = perDay,
            launchCount = settingsStore.launchCountFlow.first(),
            loadedAt = System.currentTimeMillis(),
        )
    }
}
