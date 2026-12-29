package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.contracts.BufferLeaseManager
import com.wameed.vision.core.contracts.DeadLetterOrIsolatedResultSink
import com.wameed.vision.core.contracts.LeaseToken
import com.wameed.vision.core.contracts.NativeWorkToken

/**
 * Thread-safe deterministic [TaskCoordinator] implementation.
 */
class DefaultTaskCoordinator(
    private val clock: Clock,
    private val scheduler: ResourceScheduler,
    private val contextStore: ContextStore,
    private val bufferLeaseManager: BufferLeaseManager,
    private val isolatedResultSink: DeadLetterOrIsolatedResultSink = InMemoryIsolatedResultSink(),
) : TaskCoordinator {

    private class MutableTaskEntry(
        val descriptor: CoordinatedTaskDescriptor,
        var state: TaskState,
        var lastTransitionMonotonicMs: Long,
    ) {
        var cancellationState: CancellationState = CancellationState.NONE
        val attachedNativeWork: MutableMap<OperationId, NativeWorkToken> = LinkedHashMap()
        var timedOut: Boolean = false
        var terminalError: DomainError? = null

        fun toRecord(): TaskRecord = TaskRecord(
            descriptor = descriptor,
            state = state,
            cancellationState = cancellationState,
            attachedNativeWorkIds = attachedNativeWork.keys.toSet(),
            lastTransitionMonotonicMs = lastTransitionMonotonicMs,
            terminalError = terminalError,
        )
    }

    private val lock = Any()
    private val tasks = LinkedHashMap<TaskId, MutableTaskEntry>()
    private val fencedTaskIds = HashSet<TaskId>()

    override fun submit(descriptor: CoordinatedTaskDescriptor): AppResult<TaskRecord> {
        val nowMs = clock.monotonicMillis()
        synchronized(lock) {
            pruneFinishedTasksLocked()
            if (descriptor.deadlineMonotonicMs != null && descriptor.deadlineMonotonicMs <= nowMs) {
                val err = taskDomainError(
                    code = "TASK_DEADLINE_ALREADY_EXPIRED",
                    category = ErrorCategory.TIMEOUT,
                    taskId = descriptor.taskId,
                    nowMs = nowMs,
                )
                tasks[descriptor.taskId] = MutableTaskEntry(descriptor, TaskState.TIMED_OUT, nowMs).apply {
                    timedOut = true
                    terminalError = err
                }
                fencedTaskIds.add(descriptor.taskId)
                return AppResult.Failure(err)
            }

            return when (val decision = scheduler.evaluateAdmission(descriptor, nowMs)) {
                is AdmissionDecision.Reject -> {
                    tasks[descriptor.taskId] = MutableTaskEntry(descriptor, TaskState.REJECTED, nowMs).apply {
                        terminalError = decision.error
                    }
                    fencedTaskIds.add(descriptor.taskId)
                    AppResult.Failure(decision.error)
                }
                AdmissionDecision.AdmitImmediately -> admitImmediately(descriptor, nowMs)
                AdmissionDecision.QueueForCapacity -> {
                    val entry = MutableTaskEntry(descriptor, TaskState.QUEUED, nowMs)
                    tasks[descriptor.taskId] = entry
                    AppResult.Success(entry.toRecord())
                }
            }
        }
    }

    override fun startTask(taskId: TaskId): AppResult<TaskRecord> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val entry = tasks[taskId]
            when {
                entry == null -> missingTaskFailure(taskId, nowMs)
                entry.state != TaskState.ADMITTED -> AppResult.Failure(
                    taskDomainError("INVALID_TASK_START", ErrorCategory.INPUT_ERROR, taskId, nowMs),
                )
                else -> {
                    entry.state = TaskState.RUNNING
                    entry.lastTransitionMonotonicMs = nowMs
                    AppResult.Success(entry.toRecord())
                }
            }
        }
    }

    override fun attachNativeWork(taskId: TaskId, lease: LeaseToken, workId: OperationId): AppResult<NativeWorkToken> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val entry = tasks[taskId]
            when {
                entry == null -> missingTaskFailure(taskId, nowMs)
                entry.state != TaskState.RUNNING && entry.state != TaskState.ADMITTED -> AppResult.Failure(
                    taskDomainError("CANNOT_ATTACH_NATIVE_WORK", ErrorCategory.INPUT_ERROR, taskId, nowMs),
                )
                else -> bufferLeaseManager.attachNativeWork(lease.leaseId, taskId, workId).also { attached ->
                    if (attached is AppResult.Success) {
                        entry.attachedNativeWork[workId] = attached.value
                    }
                }
            }
        }
    }

    override fun requestCancellation(taskId: TaskId, reasonCode: String): AppResult<TaskRecord> =
        synchronized(lock) {
            initiateCancellationLocked(taskId, timedOut = false, reasonCode, clock.monotonicMillis())
        }

    override fun timeoutTask(taskId: TaskId): AppResult<TaskRecord> =
        synchronized(lock) {
            initiateCancellationLocked(taskId, timedOut = true, "TASK_TIMED_OUT", clock.monotonicMillis())
        }

    override fun confirmNativeWorkCompleted(taskId: TaskId, workId: OperationId): AppResult<TaskRecord> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val entry = tasks[taskId]
            val leaseResult = if (entry != null) bufferLeaseManager.confirmNativeWorkCompleted(workId) else null
            when {
                entry == null -> missingTaskFailure(taskId, nowMs)
                leaseResult is AppResult.Failure -> leaseResult
                else -> {
                    entry.attachedNativeWork.remove(workId)
                    if (entry.state == TaskState.CANCELLATION_REQUESTED && entry.attachedNativeWork.isEmpty()) {
                        finalizeCancellation(entry, nowMs)
                    }
                    AppResult.Success(entry.toRecord())
                }
            }
        }
    }

    override fun completeTask(
        taskId: TaskId,
        succeeded: Boolean,
        error: DomainError?,
    ): AppResult<TaskRecord> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val entry = tasks[taskId]
            when {
                entry == null -> missingTaskFailure(taskId, nowMs)
                entry.state in TERMINAL_OR_CANCELLING_STATES -> AppResult.Success(entry.toRecord())
                else -> {
                    entry.state = if (succeeded) TaskState.COMPLETED else TaskState.FAILED
                    entry.terminalError = if (succeeded) null else error
                    entry.lastTransitionMonotonicMs = nowMs
                    releaseAndPromoteLocked(taskId, nowMs)
                    AppResult.Success(entry.toRecord())
                }
            }
        }
    }

    override fun <T : Any> deliverContextResult(
        taskId: TaskId,
        update: ContextUpdate<T>,
    ): OperationOutcome<ContextEntry<T>> {
        val nowMs = clock.monotonicMillis()
        synchronized(lock) {
            val entry = tasks[taskId]
            val fenced = entry == null || taskId in fencedTaskIds || entry.state in TERMINAL_OR_CANCELLING_STATES
            if (fenced) {
                val code = "LATE_RESULT_BLOCKED_AFTER_CANCEL_OR_TIMEOUT"
                val error = taskDomainError(code, ErrorCategory.TIMEOUT, taskId, nowMs)
                CoordinationErrors.isolate(
                    sink = isolatedResultSink,
                    sessionId = update.sessionId,
                    reasonCode = "POST_CANCEL_OR_TIMEOUT_LATE_RESULT",
                    payloadType = "context:${update.key}",
                    error = error,
                )
                val status = if (entry?.timedOut == true) ExecutionStatus.TIMED_OUT else ExecutionStatus.CANCELLED
                return OperationOutcome(executionStatus = status, value = null, error = error)
            }

            return when (val contextResult = contextStore.putContext(update)) {
                is AppResult.Success -> {
                    entry!!.state = TaskState.COMPLETED
                    entry.lastTransitionMonotonicMs = nowMs
                    releaseAndPromoteLocked(taskId, nowMs)
                    OperationOutcome.completed(contextResult.value)
                }
                is AppResult.Failure -> {
                    entry!!.state = TaskState.FAILED
                    entry.terminalError = contextResult.error
                    entry.lastTransitionMonotonicMs = nowMs
                    releaseAndPromoteLocked(taskId, nowMs)
                    OperationOutcome.failed(contextResult.error)
                }
            }
        }
    }

    override fun stateOf(taskId: TaskId): TaskState? = synchronized(lock) { tasks[taskId]?.state }

    override fun recordOf(taskId: TaskId): TaskRecord? = synchronized(lock) { tasks[taskId]?.toRecord() }

    private fun pruneFinishedTasksLocked() {
        if (tasks.size <= MAX_RETAINED_TASKS) return
        val finished = tasks.entries
            .filter { it.value.state in TERMINAL_OR_CANCELLING_STATES && it.value.attachedNativeWork.isEmpty() }
            .take(tasks.size - MAX_RETAINED_TASKS)
            .map { it.key }
        finished.forEach {
            tasks.remove(it)
            fencedTaskIds.remove(it)
        }
    }

    private fun admitImmediately(descriptor: CoordinatedTaskDescriptor, nowMs: Long): AppResult<TaskRecord> {
        for (targetId in scheduler.preemptionCandidatesFor(descriptor)) {
            initiateCancellationLocked(targetId, timedOut = false, "PREEMPTED_BY_SAFETY_CRITICAL", nowMs)
        }
        val state = if (scheduler.acquireExecutionSlot(descriptor) is AppResult.Success) {
            TaskState.ADMITTED
        } else {
            TaskState.QUEUED
        }
        val entry = MutableTaskEntry(descriptor, state, nowMs)
        tasks[descriptor.taskId] = entry
        return AppResult.Success(entry.toRecord())
    }

    private fun initiateCancellationLocked(
        taskId: TaskId,
        timedOut: Boolean,
        reasonCode: String,
        nowMs: Long,
    ): AppResult<TaskRecord> {
        val entry = tasks[taskId]
        return when {
            entry == null -> missingTaskFailure(taskId, nowMs)
            entry.state in FINAL_TASK_STATES -> {
                fencedTaskIds.add(taskId)
                AppResult.Success(entry.toRecord())
            }
            else -> {
                fencedTaskIds.add(taskId)
                entry.timedOut = entry.timedOut || timedOut
                val errCategory = if (timedOut) ErrorCategory.TIMEOUT else ErrorCategory.RUNTIME_ERROR
                entry.terminalError = taskDomainError(reasonCode, errCategory, taskId, nowMs)
                entry.state = TaskState.CANCELLATION_REQUESTED
                entry.cancellationState = CancellationState.CANCEL_REQUESTED
                entry.lastTransitionMonotonicMs = nowMs
                if (entry.attachedNativeWork.isEmpty()) {
                    finalizeCancellation(entry, nowMs)
                }
                AppResult.Success(entry.toRecord())
            }
        }
    }

    private fun finalizeCancellation(entry: MutableTaskEntry, nowMs: Long) {
        entry.cancellationState = CancellationState.CANCELLED_CONFIRMED
        entry.state = if (entry.timedOut) TaskState.TIMED_OUT else TaskState.CANCELLED
        entry.lastTransitionMonotonicMs = nowMs
        releaseAndPromoteLocked(entry.descriptor.taskId, nowMs)
    }

    private fun releaseAndPromoteLocked(completedTaskId: TaskId, nowMs: Long) {
        scheduler.releaseExecutionSlot(completedTaskId)
        val queuedDescriptors = tasks.values.filter { it.state == TaskState.QUEUED }.map { it.descriptor }
        val next = scheduler.selectNextCandidate(queuedDescriptors, nowMs) ?: return
        val nextEntry = tasks[next.taskId] ?: return
        if (scheduler.acquireExecutionSlot(next) is AppResult.Success) {
            nextEntry.state = TaskState.ADMITTED
            nextEntry.lastTransitionMonotonicMs = nowMs
        }
    }

    companion object {
        private const val MAX_RETAINED_TASKS = 128
        private val FINAL_TASK_STATES = setOf(
            TaskState.COMPLETED,
            TaskState.CANCELLED,
            TaskState.TIMED_OUT,
            TaskState.REJECTED,
        )
        private val TERMINAL_OR_CANCELLING_STATES = FINAL_TASK_STATES + setOf(
            TaskState.CANCELLATION_REQUESTED,
            TaskState.FAILED,
        )
    }
}

private fun <T> missingTaskFailure(taskId: TaskId, nowMs: Long): AppResult<T> =
    AppResult.Failure(taskDomainError("UNKNOWN_TASK", ErrorCategory.INPUT_ERROR, taskId, nowMs))
