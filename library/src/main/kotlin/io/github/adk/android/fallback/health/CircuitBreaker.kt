package io.github.adk.android.fallback.health

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 每个后端一个熔断器：连续失败 -> OPEN -> 冷却到期转 HALF_OPEN 放一个探测 -> 成功回 CLOSED。
 * OPEN 期间 HealthRegistry 直接返回失败，不再浪费一次真实模型加载。
 */
internal class CircuitBreaker(
    private val failureThreshold: Int,
    private val cooldownMs: Long,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    enum class State { CLOSED, OPEN, HALF_OPEN }

    private val mutex = Mutex()
    private var state = State.CLOSED
    private var failures = 0
    private var openUntil = 0L
    private var halfOpenInFlight = 0

    suspend fun allow(): Boolean = mutex.withLock {
        when (state) {
            State.CLOSED -> true
            State.OPEN -> if (now() >= openUntil) {
                state = State.HALF_OPEN
                halfOpenInFlight = 0
                true
            } else {
                false
            }
            State.HALF_OPEN -> halfOpenInFlight < 1
        }.also { if (it && state == State.HALF_OPEN) halfOpenInFlight++ }
    }

    suspend fun onSuccess() = mutex.withLock {
        state = State.CLOSED
        failures = 0
        halfOpenInFlight = 0
        openUntil = 0L
    }

    suspend fun onFailure() = mutex.withLock {
        failures++
        halfOpenInFlight = 0
        if (state == State.HALF_OPEN || failures >= failureThreshold) {
            state = State.OPEN
            openUntil = now() + cooldownMs
        }
    }

    suspend fun reset() = mutex.withLock {
        state = State.CLOSED
        failures = 0
        halfOpenInFlight = 0
        openUntil = 0L
    }

    suspend fun snapshot(): Triple<State, Int, String?> = mutex.withLock {
        Triple(state, failures, if (state == State.OPEN) "circuit open until $openUntil" else null)
    }
}
