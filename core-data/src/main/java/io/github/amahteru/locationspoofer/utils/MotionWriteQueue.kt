package io.github.amahteru.locationspoofer.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Input edges and step toggles must reach StepEngine in a single order, even with slow IO. */
internal class MotionWriteQueue(
    scope: CoroutineScope,
    mutex: Mutex,
    onFailure: (Exception) -> Unit,
) {
    private data class Write(
        val apply: () -> Boolean,
        val result: CompletableDeferred<Boolean>? = null,
    )

    private val writes = Channel<Write>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (write in writes) {
                try {
                    val success = mutex.withLock { write.apply() }
                    write.result?.complete(success)
                } catch (e: CancellationException) {
                    write.result?.cancel(e)
                    throw e
                } catch (e: Exception) {
                    onFailure(e)
                    write.result?.completeExceptionally(e)
                }
            }
        }
    }

    fun enqueue(apply: () -> Boolean) {
        writes.trySend(Write(apply)).getOrThrow()
    }

    suspend fun submit(apply: () -> Boolean): Boolean {
        val result = CompletableDeferred<Boolean>()
        writes.send(Write(apply, result))
        return result.await()
    }
}
