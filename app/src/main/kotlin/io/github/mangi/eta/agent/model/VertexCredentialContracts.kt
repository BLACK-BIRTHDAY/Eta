package io.github.mangi.eta.agent.model

internal data class VertexCredentialEntry(
    val credentials: VertexAiServiceAccountAuth.ServiceAccountCredentials,
    val rawJson: String,
    val fingerprint: String,
)

internal data class VertexCredentialMergeResult(
    val entries: List<VertexCredentialEntry>,
    val addedCount: Int,
    val duplicateCount: Int,
    val invalidCount: Int,
    val cappedCount: Int,
)

internal sealed interface VertexRotationOutcome<out T> {
    data class Success<T>(val value: T) : VertexRotationOutcome<T>
    data class RateLimited429(val createFailure: () -> Throwable) : VertexRotationOutcome<Nothing>
}
