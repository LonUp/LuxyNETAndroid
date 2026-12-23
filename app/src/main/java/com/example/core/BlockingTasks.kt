package com.example.core

import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** Bounds both running and queued calls that may ignore interruption, such as JNI and libc DNS. */
internal class BlockingTasks(name: String, workers: Int, queueCapacity: Int) {
    private val executor = ThreadPoolExecutor(
        workers, workers, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(queueCapacity)
    ) { task -> Thread(task, name).apply { isDaemon = true } }

    suspend fun <T> await(block: () -> T): T = suspendCancellableCoroutine { continuation ->
        val task = FutureTask {
            if (continuation.isActive) continuation.resumeWith(runCatching(block))
        }
        continuation.invokeOnCancellation {
            // A running native call may finish later. It has no structured-concurrency child to join.
            task.cancel(false)
            executor.remove(task)
        }
        try {
            executor.execute(task)
            if (task.isCancelled) executor.remove(task)
        } catch (rejected: RejectedExecutionException) {
            continuation.resumeWithException(rejected)
        }
    }
}
