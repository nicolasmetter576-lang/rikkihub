package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlin.uuid.Uuid

class AntigravityCliQueue(private val capacity: Int = 2) {
    enum class Stage { WAITING, STARTING, RUNNING }
    @kotlinx.serialization.Serializable
    data class State(
        val id: Uuid, val owner: String?, val background: Boolean, val stage: Stage,
        val sinceNanos: Long = System.nanoTime(),
    )
    private class Task(val job: Job, var state: State) {
        val ready = CompletableDeferred<Unit>()
    }

    private val tasks = mutableListOf<Task>()
    private val current = MutableStateFlow<List<State>>(emptyList())
    val states = current.asStateFlow()

    @Synchronized
    private fun dispatch() {
        val free = capacity - tasks.count { it.ready.isCompleted }
        tasks.filter { !it.ready.isCompleted && it.job.isActive }.sortedBy { it.state.background }.take(free).forEach {
            it.state = it.state.copy(stage = Stage.STARTING, sinceNanos = System.nanoTime())
            it.ready.complete(Unit)
        }
        current.value = tasks.map { it.state }
    }

    fun preempt(id: Uuid) {
        val victim = synchronized(this) {
            if (tasks.none { it.state.id == id && !it.state.background && !it.ready.isCompleted }) return
            tasks.firstOrNull { it.state.background && it.ready.isCompleted && it.job.isActive }
        }
        victim?.job?.cancel()
    }

    internal suspend fun <T> run(owner: String?, background: Boolean, block: suspend (() -> Unit) -> T): T = coroutineScope {
        val task = Task(coroutineContext.job, State(Uuid.random(), owner, background, Stage.WAITING))
        try {
            synchronized(this@AntigravityCliQueue) {
                tasks += task
                dispatch()
            }
            task.ready.await()
            ensureActive()
            block {
                synchronized(this@AntigravityCliQueue) {
                    task.state = task.state.copy(stage = Stage.RUNNING, sinceNanos = System.nanoTime())
                    current.value = tasks.map { it.state }
                }
            }
        } finally {
            synchronized(this@AntigravityCliQueue) {
                tasks.remove(task)
                dispatch()
            }
        }
    }
}
