package app.hermes.android

/** Evidence for this exact managed acquisition, never a claim about the
 * availability of Hugging Face, an inference endpoint or any other model.
 * Caches, accepted requests and previously completed jobs are insufficient. */
internal class ModelDownloadEvidence(
    private val owner: ModelWorkspaceAccess,
    private val catalogId: String?,
    repo: String?,
    parts: List<String>,
) {
    val target =
        owner.services.downstream(
            ServiceId.MODEL_DOWNLOAD,
            ServiceAction.DOWNLOAD,
            ServiceScope.of("managed-gguf", catalogId, repo, *parts.toTypedArray()),
            owner.profile,
        )
    private val epoch = owner.services.epochFor(target)
    private val observation = owner.services.begin(target)
    private var closed = false

    fun confirm(
        receipt: LocalModelDownloadReceipt,
        job: LocalModelJob,
        status: LocalModelsStatus,
    ): Boolean {
        if (closed) return false
        closed = true
        if (receipt.alreadyDownloaded ||
            receipt.jobId == null ||
            job.jobId != receipt.jobId ||
            job.kind != "model-download" ||
            job.modelId != (catalogId ?: receipt.modelId) ||
            job.status != "done" ||
            job.totalBytes == null ||
            job.totalBytes <= 0L ||
            job.doneBytes < job.totalBytes ||
            !status.supported ||
            status.models.singleOrNull { it.id == receipt.modelId && it.sizeBytes > 0L } == null
        ) {
            return false
        }
        try {
            owner.verify()
        } catch (_: ApiException) {
            return false
        }
        if (!owner.services.isCurrent(target) || owner.services.epochFor(target) != epoch) return false
        observation.success()
        return true
    }
}
