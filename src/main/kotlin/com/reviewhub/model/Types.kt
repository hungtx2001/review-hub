package com.reviewhub.model

import kotlinx.serialization.Serializable

@Serializable
data class Hunk(
    val id: String,
    val oldStart: Int,
    val oldLines: List<String> = emptyList(),
    val newStart: Int,
    val newLines: List<String> = emptyList(),
    val decision: String = "pending",
    val reviewNote: String? = null,
    val scope: String? = null
)

@Serializable
data class ChangeSet(
    val id: String,
    val workspace: String,
    val path: String,
    val absPath: String? = null,
    val origin: String = "mcp",
    val applied: Boolean = false,
    val binary: Boolean = false,
    val baseline: String = "",
    val proposed: String = "",
    val baselineExists: Boolean = true,
    val proposedExists: Boolean = true,
    val hunks: List<Hunk> = emptyList(),
    val status: String = "pending",
    val createdAt: Long = 0,
    val updatedAt: Long = 0
)

@Serializable
data class ChangeSummary(
    val id: String,
    val workspace: String,
    val path: String,
    val origin: String = "mcp",
    val applied: Boolean = false,
    val status: String = "pending",
    val binary: Boolean = false,
    val baselineExists: Boolean = true,
    val proposedExists: Boolean = true,
    val added: Int = 0,
    val removed: Int = 0,
    val accepted: Int = 0,
    val rejected: Int = 0,
    val pending: Int = 0,
    val updatedAt: Long = 0
)

@Serializable
data class HubEntry(
    val url: String,
    val token: String,
    val pid: Long,
    val workspace: String? = null,
    val updatedAt: Long = 0,
    val protocol: Int = 1
)

@Serializable
data class ListChangesResponse(
    val files: List<ChangeSummary> = emptyList()
)

@Serializable
data class GetChangeResponse(
    val changeSet: ChangeSet
)

@Serializable
data class DecideResult(
    val changeId: String,
    val status: String,
    val resolved: Boolean,
    val remaining: Int,
    val hunks: List<Hunk> = emptyList()
)

@Serializable
data class DecideRequest(
    val changeId: String? = null,
    val path: String? = null,
    val workspace: String? = null,
    val hunkIds: List<String>? = null,
    val customContent: String? = null,
    val reviewNote: String? = null
)

@Serializable
data class CheckpointItem(
    val id: String,
    val name: String,
    val setAt: Long,
    val files: Map<String, String> = emptyMap(),
    val initialSnapshots: Map<String, String> = emptyMap()
)

@Serializable
data class CheckpointInfo(
    val workspace: String,
    val setAt: Long,
    val id: String = "cp-initial",
    val name: String = "Initial Baseline"
)

@Serializable
data class CommitResult(
    val success: Boolean,
    val commitHash: String? = null,
    val branch: String? = null,
    val message: String? = null,
    val error: String? = null
)

@Serializable
data class RejectedHunkNote(
    val hunkId: String,
    val note: String
)

@Serializable
data class ReviewStatusResult(
    val workspace: String,
    val path: String? = null,
    val changeId: String? = null,
    val status: String,
    val totalHunks: Int = 0,
    val pendingHunks: Int = 0,
    val acceptedHunks: Int = 0,
    val rejectedHunks: Int = 0,
    val rejectedNotes: List<RejectedHunkNote> = emptyList()
)

@Serializable
data class EditorDiagnostic(
    val line: Int,
    val column: Int,
    val severity: String,
    val message: String
)
