package me.rerere.rikkihub.data.distill

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.service.DistillForegroundService
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

/**
 * Application-scoped service for the optional Model Habit Reference (模型习惯参照) module.
 *
 * Responsibilities:
 * - Independently generates multiple no-style, fresh-context, tool-free writing samples across
 *   fixed cross-genre prompts using the selected writing model & thinking effort.
 * - Computes deterministic local word/sentence statistics and runs one cross-topic induction
 *   request to summarize recurring default habits.
 * - Persists profiles per `(providerId, modelId, thinkingEffort)` inside existing `distill_config`
 *   JSON via transactional read-modify-write so unrelated distill settings are never overwritten.
 * - Supports instant reuse of existing profiles for the same model & effort and optional on/off
 *   toggling for distillation requests (never attached to writing or shared style files).
 */
class DistillHabitService(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val repository: DistillRepository,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val foregroundKeepAlive: (runId: String, acquire: Boolean) -> Unit = { runId, acquire ->
        if (acquire) DistillForegroundService.acquire(context, "habit:$runId")
        else DistillForegroundService.release(context, "habit:$runId")
    },
) {
    private val runMutex = Mutex()
    private val stopRequested = AtomicBoolean(false)

    @Volatile
    private var activeJob: Job? = null

    private val _runState = MutableStateFlow(DistillHabitRunState())
    val runState: StateFlow<DistillHabitRunState> = _runState.asStateFlow()

    fun observeSnapshot(): Flow<DistillHabitSnapshot> =
        combine(repository.observeConfig(), runState) { config, run ->
            DistillHabitSnapshot(
                config = config.habitReference,
                prompts = DistillHabitDefaults.PROMPTS,
                run = run,
                enabledHabitReference = config.enabledHabitReference,
            )
        }

    suspend fun getSnapshot(): DistillHabitSnapshot {
        val config = repository.getConfig()
        return DistillHabitSnapshot(
            config = config.habitReference,
            prompts = DistillHabitDefaults.PROMPTS,
            run = _runState.value,
            enabledHabitReference = config.enabledHabitReference,
        )
    }

    /**
     * Transactionally update habit-reference preferences inside `distill_config` without touching
     * unrelated config fields or other saved profiles.
     */
    suspend fun updateConfig(
        enabled: Boolean? = null,
        updateActiveProfileKey: Boolean = false,
        activeProfileKey: String? = null,
        updateSelectedWritingModel: Boolean = false,
        selectedWritingModel: DistillModelSelection? = null,
        samplesPerPrompt: Int? = null,
    ): DistillConfig = repository.updateConfig { current ->
        var habit = current.habitReference
        if (updateSelectedWritingModel) {
            habit = habit.copy(selectedWritingModel = selectedWritingModel)
        }
        if (samplesPerPrompt != null) {
            habit = habit.copy(
                samplesPerPrompt = DistillHabitDefaults.normalizeSamplesPerPrompt(samplesPerPrompt),
            )
        }
        if (updateActiveProfileKey) {
            val targetKey = activeProfileKey?.takeIf { it.isNotBlank() && it in habit.profiles }
            val targetProfile = targetKey?.let { habit.profiles[it] }
            habit = habit.copy(
                activeProfileKey = targetKey,
                selectedWritingModel = if (!updateSelectedWritingModel && targetProfile != null) {
                    targetProfile.model
                } else {
                    habit.selectedWritingModel
                },
                enabled = if (targetKey == null) false else habit.enabled,
            )
        }
        if (enabled != null) {
            if (!enabled) {
                habit = habit.copy(enabled = false)
            } else {
                val resolvedKey = habit.activeProfileKey?.takeIf { it in habit.profiles }
                    ?: DistillHabitProfileKey.resolve(
                        settings = settingsStore.settingsFlow.value,
                        selection = habit.selectedWritingModel,
                    )?.takeIf { it in habit.profiles }
                val usable = resolvedKey?.let { habit.profiles[it]?.hasUsableContent == true } == true
                if (usable) {
                    habit = habit.copy(enabled = true, activeProfileKey = resolvedKey)
                }
            }
        }
        current.copy(habitReference = habit)
    }

    /** Delete one saved profile by key; disables reference if it was active. */
    suspend fun deleteProfile(profileKey: String): DistillConfig {
        val trimmed = profileKey.trim()
        if (trimmed.isEmpty()) return repository.getConfig()
        return repository.updateConfig { current ->
            val habit = current.habitReference
            if (trimmed !in habit.profiles) return@updateConfig current
            val nextProfiles = LinkedHashMap(habit.profiles).apply { remove(trimmed) }
            val removedActive = habit.activeProfileKey == trimmed
            current.copy(
                habitReference = habit.copy(
                    profiles = nextProfiles,
                    activeProfileKey = if (removedActive) null else habit.activeProfileKey,
                    enabled = if (removedActive) false else habit.enabled,
                ),
            )
        }
    }

    /**
     * Start generating a habit reference for the selected writing model & thinking effort, or
     * reuse an existing saved profile for that exact slot when [DistillHabitGenerateRequest.forceRegenerate]
     * is false.
     */
    suspend fun startGeneration(request: DistillHabitGenerateRequest): DistillHabitStartResult =
        runMutex.withLock {
            if (_runState.value.status.isActive && activeJob?.isActive == true) {
                return@withLock DistillHabitStartResult.Rejected(
                    errorCode = ERROR_ALREADY_ACTIVE,
                    selectionSnapshot = _runState.value.model,
                )
            }

            val currentConfig = repository.getConfig()
            val settings = settingsStore.settingsFlow.value
            val requestedModel = request.writingModel ?: currentConfig.habitReference.selectedWritingModel
            val samplesPerPrompt = DistillHabitDefaults.normalizeSamplesPerPrompt(
                request.samplesPerPrompt ?: currentConfig.habitReference.samplesPerPrompt,
            )

            val writingResolution = DistillGeneration.resolveTarget(
                settings = settings,
                requestSelection = requestedModel,
            )
            val writingTarget = when (writingResolution) {
                is DistillModelResolution.Ready -> writingResolution.target
                is DistillModelResolution.Unavailable -> {
                    return@withLock DistillHabitStartResult.Rejected(
                        errorCode = writingResolution.errorCode,
                        selectionSnapshot = writingResolution.selectionSnapshot,
                    )
                }
            }

            val profileKey = DistillHabitProfileKey.fromSelection(writingTarget.selectionSnapshot)
            val existing = currentConfig.habitReference.profiles[profileKey]
            if (!request.forceRegenerate && existing != null && existing.hasUsableContent) {
                val updated = repository.updateConfig { current ->
                    current.copy(
                        habitReference = current.habitReference.copy(
                            activeProfileKey = profileKey,
                            selectedWritingModel = writingTarget.selectionSnapshot,
                            samplesPerPrompt = samplesPerPrompt,
                        ),
                    )
                }
                val snapshot = DistillHabitSnapshot(
                    config = updated.habitReference,
                    prompts = DistillHabitDefaults.PROMPTS,
                    run = _runState.value,
                    enabledHabitReference = updated.enabledHabitReference,
                )
                return@withLock DistillHabitStartResult.Reused(
                    profile = existing,
                    config = updated,
                    snapshot = snapshot,
                )
            }

            // Persist the selected writing model & sample count before launching.
            val updatedConfig = repository.updateConfig { current ->
                current.copy(
                    habitReference = current.habitReference.copy(
                        selectedWritingModel = writingTarget.selectionSnapshot,
                        samplesPerPrompt = samplesPerPrompt,
                    ),
                )
            }

            val runId = Uuid.random().toString()
            val now = clock()
            val prompts = DistillHabitDefaults.PROMPTS
            val totalSamples = prompts.size * samplesPerPrompt
            stopRequested.set(false)

            val initialRun = DistillHabitRunState(
                runId = runId,
                status = DistillHabitRunStatus.RUNNING,
                stage = DistillHabitRunStage.WRITING,
                profileKey = profileKey,
                model = writingTarget.selectionSnapshot,
                samplesPerPrompt = samplesPerPrompt,
                totalSamples = totalSamples,
                completedSamples = 0,
                failedSamples = 0,
                usage = DistillJobUsage(),
                startedAt = now,
                updatedAt = now,
            )
            _runState.value = initialRun

            val generation = repository.currentRestoreGeneration()
            activeJob = appScope.launch(Dispatchers.IO) {
                executeHabitRun(
                    runId = runId,
                    profileKey = profileKey,
                    writingTarget = writingTarget,
                    generation = generation,
                    prompts = prompts,
                    samplesPerPrompt = samplesPerPrompt,
                )
            }

            val snapshot = DistillHabitSnapshot(
                config = updatedConfig.habitReference,
                prompts = prompts,
                run = initialRun,
                enabledHabitReference = updatedConfig.enabledHabitReference,
            )
            DistillHabitStartResult.Started(run = initialRun, snapshot = snapshot)
        }

    /** Stop the currently running habit profiling task without overwriting existing saved profiles. */
    suspend fun stopGeneration(): DistillHabitSnapshot {
        runMutex.withLock {
            val current = _runState.value
            if (current.status.isActive) {
                stopRequested.set(true)
                _runState.value = current.copy(
                    status = DistillHabitRunStatus.STOPPING,
                    updatedAt = clock(),
                )
                activeJob?.cancel()
            }
        }
        return getSnapshot()
    }

    private suspend fun executeHabitRun(
        runId: String,
        profileKey: String,
        writingTarget: DistillResolvedTarget,
        generation: String,
        prompts: List<DistillHabitPrompt>,
        samplesPerPrompt: Int,
    ) {
        foregroundKeepAlive(runId, true)
        try {
            val concurrency = if (writingTarget.transport == DistillTransportMode.AGY_STREAM) 2 else 4
            val semaphore = Semaphore(concurrency)
            val progressLock = Mutex()
            var totalUsage = DistillJobUsage()
            var firstErrorCode: String? = null
            var firstErrorHttpStatus: Int? = null

            val specs = ArrayList<Pair<DistillHabitPrompt, Int>>(prompts.size * samplesPerPrompt)
            for (prompt in prompts) {
                for (index in 1..samplesPerPrompt) {
                    specs.add(prompt to index)
                }
            }

            val samples = coroutineScope {
                specs.map { (prompt, sampleIndex) ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            if (stopRequested.get() || repository.readRestoreGenerationOrNull() != generation) {
                                throw CancellationException("Habit run no longer active")
                            }
                            // Fresh independent context per sample: no system prompt, no style, no history, no tools.
                            val userMsg = UIMessage.user(prompt.prompt)
                            val outcome = DistillGeneration.executeMessages(
                                target = writingTarget.independentRequest(),
                                assembled = DistillGeneration.MessageInput(
                                    messages = listOf(userMsg),
                                    sourceMessageId = userMsg.id,
                                    sourceText = prompt.prompt,
                                ),
                                providerManager = providerManager,
                                usageRecorder = usageRecorder,
                            )
                            val succeeded = outcome.canAutoApplyFirstExtract &&
                                outcome.visibleText.isNotBlank()
                            progressLock.withLock {
                                totalUsage = mergeUsage(totalUsage, outcome.usage)
                                if (!succeeded && firstErrorCode == null) {
                                    firstErrorCode = outcome.errorCode ?: DistillErrorCodes.EMPTY_OUTPUT
                                    firstErrorHttpStatus = outcome.errorHttpStatus
                                }
                                _runState.update { state ->
                                    if (state.runId != runId) state
                                    else state.copy(
                                        completedSamples = state.completedSamples + if (succeeded) 1 else 0,
                                        failedSamples = state.failedSamples + if (succeeded) 0 else 1,
                                        usage = totalUsage,
                                        updatedAt = clock(),
                                    )
                                }
                            }
                            if (succeeded) {
                                DistillHabitSample(
                                    promptId = prompt.id,
                                    genre = prompt.genre,
                                    title = prompt.title,
                                    sampleIndex = sampleIndex,
                                    text = outcome.visibleText.trim(),
                                )
                            } else {
                                null
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            if (stopRequested.get() || repository.readRestoreGenerationOrNull() != generation) {
                markStopped(runId)
                return
            }

            val distinctPromptsCovered = samples.mapTo(HashSet()) { it.promptId }.size
            if (samples.size < 2 || (prompts.size >= 2 && distinctPromptsCovered < 2)) {
                markFailed(
                    runId = runId,
                    errorCode = firstErrorCode ?: DistillErrorCodes.EMPTY_OUTPUT,
                    httpStatus = firstErrorHttpStatus,
                    usage = totalUsage,
                )
                return
            }

            // Stage 2: Deterministic local word & sentence-pattern statistics.
            _runState.update { state ->
                if (state.runId != runId) state
                else state.copy(stage = DistillHabitRunStage.ANALYZING, updatedAt = clock())
            }
            val stats = withContext(Dispatchers.Default) {
                DistillHabitStatsAnalyzer.analyze(samples)
            }

            if (stopRequested.get() || repository.readRestoreGenerationOrNull() != generation) {
                markStopped(runId)
                return
            }

            // Stage 3: Single cross-topic induction request.
            _runState.update { state ->
                if (state.runId != runId) state
                else state.copy(stage = DistillHabitRunStage.SUMMARIZING, updatedAt = clock())
            }
            val inductionUserText = buildInductionUserPrompt(samples, stats)
            val systemMsg = UIMessage.system(DistillHabitDefaults.INDUCTION_SYSTEM_PROMPT)
            val userMsg = UIMessage.user(inductionUserText)
            val inductionOutcome = DistillGeneration.executeMessages(
                target = writingTarget,
                assembled = DistillGeneration.MessageInput(
                    messages = listOf(systemMsg, userMsg),
                    sourceMessageId = userMsg.id,
                    sourceText = inductionUserText,
                ),
                providerManager = providerManager,
                usageRecorder = usageRecorder,
            )
            totalUsage = mergeUsage(totalUsage, inductionOutcome.usage)

            if (stopRequested.get() || repository.readRestoreGenerationOrNull() != generation) {
                markStopped(runId)
                return
            }

            val summaryText = inductionOutcome.visibleText.trim()
            if (!inductionOutcome.canAutoApplyFirstExtract || summaryText.isBlank()) {
                markFailed(
                    runId = runId,
                    errorCode = inductionOutcome.errorCode ?: DistillErrorCodes.EMPTY_OUTPUT,
                    httpStatus = inductionOutcome.errorHttpStatus,
                    usage = totalUsage,
                )
                return
            }

            // Stage 4: Save profile atomically into distill_config without touching other settings.
            val now = clock()
            val profile = DistillHabitProfile(
                key = profileKey,
                model = writingTarget.selectionSnapshot,
                samplesPerPrompt = samplesPerPrompt,
                promptCount = distinctPromptsCovered,
                sampleCount = samples.size,
                summary = summaryText,
                stats = stats,
                summaryModel = writingTarget.selectionSnapshot,
                usage = totalUsage,
                createdAt = now,
                updatedAt = now,
            )

            repository.updateConfig { current ->
                if (stopRequested.get() || repository.readRestoreGenerationOrNull() != generation) {
                    throw CancellationException("Habit run no longer active")
                }
                val habit = current.habitReference
                val nextProfiles = LinkedHashMap(habit.profiles).apply {
                    val prior = get(profileKey)
                    put(
                        profileKey,
                        if (prior != null && prior.createdAt > 0L) profile.copy(createdAt = prior.createdAt)
                        else profile,
                    )
                }
                current.copy(
                    habitReference = habit.copy(
                        activeProfileKey = if (habit.selectedWritingModel == writingTarget.selectionSnapshot) {
                            profileKey
                        } else habit.activeProfileKey,
                        profiles = nextProfiles,
                    ),
                )
            }

            _runState.update { state ->
                if (state.runId != runId) state
                else state.copy(
                    status = DistillHabitRunStatus.COMPLETED,
                    stage = DistillHabitRunStage.DONE,
                    usage = totalUsage,
                    errorCode = null,
                    errorHttpStatus = null,
                    updatedAt = now,
                    finishedAt = now,
                )
            }
        } catch (_: CancellationException) {
            markStopped(runId)
        } catch (_: Exception) {
            markFailed(
                runId = runId,
                errorCode = DistillErrorCodes.UNKNOWN_ERROR,
                httpStatus = null,
                usage = _runState.value.usage,
            )
        } finally {
            foregroundKeepAlive(runId, false)
        }
    }

    private fun markStopped(runId: String) {
        val now = clock()
        _runState.update { state ->
            if (state.runId != runId) state
            else state.copy(
                status = DistillHabitRunStatus.STOPPED,
                errorCode = DistillErrorCodes.STOPPED_BY_USER,
                updatedAt = now,
                finishedAt = now,
            )
        }
    }

    private fun markFailed(
        runId: String,
        errorCode: String,
        httpStatus: Int?,
        usage: DistillJobUsage,
    ) {
        val now = clock()
        _runState.update { state ->
            if (state.runId != runId) state
            else state.copy(
                status = DistillHabitRunStatus.FAILED,
                usage = usage,
                errorCode = errorCode,
                errorHttpStatus = httpStatus,
                updatedAt = now,
                finishedAt = now,
            )
        }
    }

    private fun mergeUsage(acc: DistillJobUsage, next: DistillJobUsage): DistillJobUsage {
        if (acc.promptTokens == null && acc.completionTokens == null && acc.totalTokens == null && acc.state == DistillUsageState.UNKNOWN) {
            return next
        }
        return acc + next
    }

    private fun buildInductionUserPrompt(
        samples: List<DistillHabitSample>,
        stats: DistillHabitStats,
    ): String = buildString {
        if (stats.summaryText.isNotBlank()) {
            append("【本地统计参考】\n")
            append(stats.summaryText.trim())
            append("\n\n")
        }
        append("【各题独立生成样本】\n")
        val grouped = samples.groupBy { it.promptId }
        for (prompt in DistillHabitDefaults.PROMPTS) {
            val promptSamples = grouped[prompt.id].orEmpty()
            if (promptSamples.isEmpty()) continue
            append("\n## 题目：").append(prompt.title).append("（").append(prompt.genre).append("）\n")
            for (sample in promptSamples.sortedBy { it.sampleIndex }) {
                append("\n### 样本 ").append(sample.sampleIndex).append("\n")
                append(sample.text.trim()).append("\n")
            }
        }
    }

    companion object {
        const val ERROR_ALREADY_ACTIVE = "habit_job_already_active"
    }
}
