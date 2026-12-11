package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.TaskId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * System-wide compute/memory/thermal operational pressure tier (`Phase 2`, Sec. 6).
 */
enum class SystemResourceState {
    NORMAL,
    CONSTRAINED,
    CRITICAL,
    RECOVERY,
}

/**
 * Scheduling priority tiers enforced across coordinated tasks (`Phase 2`, Sec. 6).
 */
enum class PriorityClass {
    SAFETY_CRITICAL,
    INTERACTIVE_FOREGROUND,
    BACKGROUND_USEFUL,
    OPTIONAL_ENHANCEMENT,
}

/**
 * Outcome of evaluating whether a task may execute under current [SystemResourceState] and budget.
 */
sealed interface AdmissionDecision {
    data object AdmitImmediately : AdmissionDecision
    data object QueueForCapacity : AdmissionDecision
    data class Reject(val error: com.wameed.vision.core.common.DomainError) : AdmissionDecision
}

/**
 * Arbitrates bounded execution capacity, priority preemption, starvation-preventing aging,
 * and pressure throttling (`FR-047`, `FR-050`, `FR-051`).
 */
interface ResourceScheduler {
    val resourceStateFlow: StateFlow<SystemResourceState>

    fun currentResourceState(): SystemResourceState

    fun setResourceState(state: SystemResourceState)

    fun evaluateAdmission(
        descriptor: CoordinatedTaskDescriptor,
        nowMonotonicMs: Long,
    ): AdmissionDecision

    fun acquireExecutionSlot(descriptor: CoordinatedTaskDescriptor): AppResult<Unit>

    fun releaseExecutionSlot(taskId: TaskId)

    fun preemptionCandidatesFor(incoming: CoordinatedTaskDescriptor): List<TaskId>

    fun effectivePriorityScore(
        descriptor: CoordinatedTaskDescriptor,
        nowMonotonicMs: Long,
    ): Long

    fun selectNextCandidate(
        queued: Collection<CoordinatedTaskDescriptor>,
        nowMonotonicMs: Long,
    ): CoordinatedTaskDescriptor?

    fun activeTaskCount(): Int
}

/**
 * Deterministic priority + aging + pressure-aware [ResourceScheduler].
 */
class DefaultResourceScheduler(
    private val clock: Clock,
    private val maxConcurrentTasks: Int = DEFAULT_MAX_CONCURRENT_TASKS,
    private val safetyReservedSlots: Int = DEFAULT_SAFETY_RESERVED_SLOTS,
    private val agingStepMs: Long = DEFAULT_AGING_STEP_MS,
) : ResourceScheduler {

    init {
        require(maxConcurrentTasks >= 2) { "maxConcurrentTasks must be >= 2" }
        require(safetyReservedSlots in 1 until maxConcurrentTasks) {
            "safetyReservedSlots must be in 1 until maxConcurrentTasks"
        }
        require(agingStepMs > 0L) { "agingStepMs must be > 0" }
    }

    private val lock = Any()
    private val activeTasks = LinkedHashMap<TaskId, CoordinatedTaskDescriptor>()
    private val _resourceStateFlow = MutableStateFlow(SystemResourceState.NORMAL)
    override val resourceStateFlow: StateFlow<SystemResourceState> = _resourceStateFlow.asStateFlow()

    override fun currentResourceState(): SystemResourceState = _resourceStateFlow.value

    override fun setResourceState(state: SystemResourceState) {
        _resourceStateFlow.value = state
    }

    override fun evaluateAdmission(
        descriptor: CoordinatedTaskDescriptor,
        nowMonotonicMs: Long,
    ): AdmissionDecision = synchronized(lock) {
        val state = _resourceStateFlow.value
        val policyRejection = checkResourcePolicy(descriptor, state, nowMonotonicMs)
        when {
            policyRejection != null -> AdmissionDecision.Reject(policyRejection)
            canAcquireSlot(descriptor.priority, state) -> AdmissionDecision.AdmitImmediately
            descriptor.priority == PriorityClass.SAFETY_CRITICAL -> AdmissionDecision.AdmitImmediately
            else -> AdmissionDecision.QueueForCapacity
        }
    }

    override fun acquireExecutionSlot(descriptor: CoordinatedTaskDescriptor): AppResult<Unit> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val state = _resourceStateFlow.value
            val policyError = checkResourcePolicy(descriptor, state, nowMs)
            when {
                activeTasks.containsKey(descriptor.taskId) -> AppResult.Success(Unit)
                policyError != null -> AppResult.Failure(policyError)
                !canAcquireSlot(descriptor.priority, state) -> AppResult.Failure(
                    CoordinationErrors.build(
                        code = "EXECUTION_CAPACITY_EXHAUSTED",
                        category = ErrorCategory.RESOURCE_ERROR,
                        source = "DefaultResourceScheduler",
                        nowMs = nowMs,
                        message = "No execution slot available for ${descriptor.priority}",
                    ).copy(taskId = descriptor.taskId),
                )
                else -> {
                    activeTasks[descriptor.taskId] = descriptor
                    AppResult.Success(Unit)
                }
            }
        }
    }

    override fun releaseExecutionSlot(taskId: TaskId) {
        synchronized(lock) {
            activeTasks.remove(taskId)
        }
    }

    override fun preemptionCandidatesFor(incoming: CoordinatedTaskDescriptor): List<TaskId> = synchronized(lock) {
        if (incoming.priority != PriorityClass.SAFETY_CRITICAL || activeTasks.size < maxConcurrentTasks) {
            return emptyList()
        }
        activeTasks.values
            .filter { it.priority != PriorityClass.SAFETY_CRITICAL }
            .sortedByDescending { it.priority.ordinal }
            .map { it.taskId }
    }

    override fun effectivePriorityScore(
        descriptor: CoordinatedTaskDescriptor,
        nowMonotonicMs: Long,
    ): Long {
        val base = when (descriptor.priority) {
            PriorityClass.SAFETY_CRITICAL -> SAFETY_BASE_SCORE
            PriorityClass.INTERACTIVE_FOREGROUND -> INTERACTIVE_BASE_SCORE
            PriorityClass.BACKGROUND_USEFUL -> BACKGROUND_BASE_SCORE
            PriorityClass.OPTIONAL_ENHANCEMENT -> OPTIONAL_BASE_SCORE
        }
        val waitMs = (nowMonotonicMs - descriptor.createdAtMonotonicMs).coerceAtLeast(0L)
        val agingBoost = if (descriptor.priority == PriorityClass.SAFETY_CRITICAL) {
            0L
        } else {
            (waitMs / agingStepMs).coerceAtMost(MAX_AGING_BOOST)
        }
        return base + agingBoost
    }

    override fun selectNextCandidate(
        queued: Collection<CoordinatedTaskDescriptor>,
        nowMonotonicMs: Long,
    ): CoordinatedTaskDescriptor? {
        val state = _resourceStateFlow.value
        return queued
            .filter { checkResourcePolicy(it, state, nowMonotonicMs) == null }
            .filter { canAcquireSlot(it.priority, state) }
            .maxWithOrNull(
                compareBy<CoordinatedTaskDescriptor> { effectivePriorityScore(it, nowMonotonicMs) }
                    .thenByDescending { -it.createdAtMonotonicMs },
            )
    }

    override fun activeTaskCount(): Int = synchronized(lock) { activeTasks.size }

    private fun canAcquireSlot(priority: PriorityClass, state: SystemResourceState): Boolean {
        val nonSafetyLimit = maxConcurrentTasks - safetyReservedSlots
        val activeNonSafety = activeTasks.values.count { it.priority != PriorityClass.SAFETY_CRITICAL }
        val hasTotalHeadroom = activeTasks.size < maxConcurrentTasks
        return when (priority) {
            PriorityClass.SAFETY_CRITICAL -> hasTotalHeadroom
            PriorityClass.INTERACTIVE_FOREGROUND -> {
                val cap = if (state == SystemResourceState.RECOVERY) 1 else nonSafetyLimit
                hasTotalHeadroom && activeNonSafety < cap
            }
            PriorityClass.BACKGROUND_USEFUL -> when (state) {
                SystemResourceState.NORMAL -> hasTotalHeadroom && activeNonSafety < nonSafetyLimit
                SystemResourceState.CONSTRAINED -> hasTotalHeadroom && activeNonSafety < 1
                SystemResourceState.CRITICAL, SystemResourceState.RECOVERY -> false
            }
            PriorityClass.OPTIONAL_ENHANCEMENT ->
                state == SystemResourceState.NORMAL && hasTotalHeadroom && activeNonSafety < nonSafetyLimit
        }
    }

    private fun checkResourcePolicy(
        descriptor: CoordinatedTaskDescriptor,
        state: SystemResourceState,
        nowMs: Long,
    ): com.wameed.vision.core.common.DomainError? {
        val blocked = when (state) {
            SystemResourceState.NORMAL -> false
            SystemResourceState.CONSTRAINED -> descriptor.priority == PriorityClass.OPTIONAL_ENHANCEMENT
            SystemResourceState.CRITICAL,
            SystemResourceState.RECOVERY, -> descriptor.priority == PriorityClass.OPTIONAL_ENHANCEMENT ||
                descriptor.priority == PriorityClass.BACKGROUND_USEFUL
        }
        return if (blocked) {
            CoordinationErrors.build(
                code = "THROTTLED_BY_RESOURCE_PRESSURE",
                category = ErrorCategory.RESOURCE_ERROR,
                source = "DefaultResourceScheduler",
                nowMs = nowMs,
                message = "Priority ${descriptor.priority} rejected under $state resource state",
            ).copy(taskId = descriptor.taskId)
        } else {
            null
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_TASKS = 4
        const val DEFAULT_SAFETY_RESERVED_SLOTS = 1
        const val DEFAULT_AGING_STEP_MS = 100L
        private const val SAFETY_BASE_SCORE = 10_000L
        private const val INTERACTIVE_BASE_SCORE = 1_000L
        private const val BACKGROUND_BASE_SCORE = 100L
        private const val OPTIONAL_BASE_SCORE = 10L
        private const val MAX_AGING_BOOST = 500L
    }
}
