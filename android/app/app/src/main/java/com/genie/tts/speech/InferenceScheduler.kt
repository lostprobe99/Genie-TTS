package com.genie.tts.speech

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** 排队等待推理超过时限。 */
internal class QueueTimeoutException : Exception()

private val inferenceLane = ThreadLocal<Boolean>()

internal fun requireInferenceLane() {
    check(inferenceLane.get() == true) { "合成只能在推理队列上跑" }
}

/** 取消当前这一路合成。`also` 用来接接口那边已有的断开判断。 */
internal class CancelHandle(private val also: () -> Boolean = { false }) {
    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    fun isCancelled(): Boolean = cancelled.get() || also()
}

/**
 * 主屏、试听和接口共用的合成队列。同一时间只跑一路。
 * 播放不在这条队列上。
 */
internal class InferenceScheduler {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "genie-infer").apply { isDaemon = true }
    }

    fun <T> call(block: () -> T): T = invoke(block)

    fun <T> call(handle: CancelHandle, block: (() -> Boolean) -> T): T {
        return invoke { block { handle.isCancelled() } }
    }

    /**
     * 带排队超时的提交：等 `waitMs` 还没轮到就取消任务并抛 [QueueTimeoutException]，
     * 避免并发请求在单车道推理队列里无限堆积。
     */
    fun <T> call(waitMs: Long, handle: CancelHandle, block: (() -> Boolean) -> T): T {
        return invoke(waitMs, handle) { block { handle.isCancelled() } }
    }

    private fun <T> invoke(block: () -> T): T = invoke(null, null, block)

    private fun <T> invoke(waitMs: Long?, handle: CancelHandle?, block: () -> T): T {
        if (inferenceLane.get() == true) return block()
        val future = executor.submit(Callable {
            inferenceLane.set(true)
            try {
                block()
            } finally {
                inferenceLane.remove()
            }
        })
        try {
            return if (waitMs == null) future.get() else future.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            handle?.cancel()
            future.cancel(false)
            throw QueueTimeoutException()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        }
    }
}
