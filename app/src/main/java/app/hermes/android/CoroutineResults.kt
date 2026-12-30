package app.hermes.android

import kotlinx.coroutines.CancellationException

internal inline fun <T> cancellableRunCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        Result.failure(err)
    }
