package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * A restored automatic action needs both its preferences record and a matching private file.
 * Removing the file does not depend on rewriting the preferences XML or allocating a new file.
 * Neither the filename nor its contents carry a message, path, Bot name or notification handle.
 */
internal class DeliveryEvidence(
    context: Context,
    account: String,
    purpose: String,
) {
    private val directory = File(context.filesDir, "delivery-evidence/${phoneTextDigest(account)}/$purpose")

    private fun file(key: String) = File(directory, phoneTextDigest(key))

    internal fun hasRecord(key: String): Boolean = file(key).exists()

    fun matches(
        key: String,
        value: String,
    ): Boolean =
        runCatching {
            val target = file(key)
            target.length() == 64L && target.readText() == phoneTextDigest(value)
        }.getOrDefault(false)

    fun grant(
        key: String,
        value: String,
    ): Boolean {
        if (matches(key, value)) return true
        val target = file(key)
        return runCatching {
            check(directory.isDirectory || directory.mkdirs())
            val staged = File.createTempFile("grant-", ".tmp", directory)
            try {
                FileOutputStream(staged).use {
                    it.write(phoneTextDigest(value).encodeToByteArray())
                    it.fd.sync()
                }
                Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                if (staged.exists()) staged.delete()
            }
        }.isSuccess
    }

    fun revoke(key: String): Boolean {
        val target = file(key)
        return runCatching {
            Files.deleteIfExists(target.toPath())
            true
        }.getOrElse {
            // A directory may reject an unlink while still allowing truncation of its file.
            runCatching { FileOutputStream(target).use { it.fd.sync() } }.isSuccess
        }
    }
}

internal enum class RevocationCommitFailure {
    WriteRejected,
    UpdateFailed,
    CommitFailed,
}

internal sealed interface RevocationCommitResult {
    data object Committed : RevocationCommitResult

    data class Failed(
        val reason: RevocationCommitFailure,
        val cause: Exception? = null,
    ) : RevocationCommitResult
}

/** A failed commit may already have altered the in-memory map. Retry the original edit once
 * with a fresh revision so even a same-value retry cannot be treated as an empty transaction.
 * Exceptions thrown while building the edit ([update]) are not retried as disk-write failures. */
internal fun SharedPreferences.commitRevocationDetailed(
    update: SharedPreferences.Editor.() -> Unit,
): RevocationCommitResult {
    var lastResult = RevocationCommitResult.Failed(RevocationCommitFailure.WriteRejected)
    repeat(2) { attempt ->
        val edit =
            try {
                edit().apply(update)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return RevocationCommitResult.Failed(RevocationCommitFailure.UpdateFailed, error)
            }
        var attemptFailure: RevocationCommitResult.Failed? = null
        val committed =
            try {
                if (attempt != 0) edit.putString("delivery-revision", UUID.randomUUID().toString())
                edit.commit()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                attemptFailure = RevocationCommitResult.Failed(RevocationCommitFailure.CommitFailed, error)
                false
            }
        if (committed) return RevocationCommitResult.Committed
        lastResult = attemptFailure ?: RevocationCommitResult.Failed(RevocationCommitFailure.WriteRejected)
    }
    return lastResult
}

internal fun SharedPreferences.commitRevocation(update: SharedPreferences.Editor.() -> Unit): Boolean =
    commitRevocationDetailed(update) is RevocationCommitResult.Committed
