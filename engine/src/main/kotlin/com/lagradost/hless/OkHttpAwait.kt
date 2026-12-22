package com.lagradost.hless

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Runs the call on OkHttp's own threads and hands the response to [read] there. Unlike a
 * blocking `execute()`, a coroutine timeout or cancellation returns at once and cancels the
 * call (also while it hangs in a DNS lookup, which cannot be interrupted itself).
 */
internal suspend fun <T> Call.await(read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use(read)
            } catch (e: Throwable) {
                continuation.resumeWithException(e)
                return
            }
            continuation.resume(result)
        }
    })
}

/** OkHttp's default runs only 5 asynchronous calls to one host at a time; the others wait. */
internal fun dispatcher(total: Int, perHost: Int): Dispatcher = Dispatcher().apply {
    maxRequests = total
    maxRequestsPerHost = perHost
}

internal fun hostOf(url: String): String? = url.toHttpUrlOrNull()?.host
