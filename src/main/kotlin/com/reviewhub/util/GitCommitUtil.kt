package com.reviewhub.util

import com.reviewhub.model.ChangeSummary
import com.reviewhub.model.CommitResult
import java.io.File
import java.util.concurrent.TimeUnit

object GitCommitUtil {

    fun generateConventionalMessage(changes: List<ChangeSummary>): String {
        if (changes.isEmpty()) {
            return "chore: update workspace files"
        }

        val allPaths = changes.map { it.path }
        val allTest = allPaths.all { it.contains("test", ignoreCase = true) || it.contains("spec", ignoreCase = true) }
        val allDocs = allPaths.all { it.endsWith(".md", ignoreCase = true) || it.endsWith(".txt", ignoreCase = true) }
        val hasNewFiles = changes.any { !it.baselineExists && it.proposedExists }

        val type = when {
            allTest -> "test"
            allDocs -> "docs"
            hasNewFiles -> "feat"
            else -> "refactor"
        }

        val fileNames = allPaths.map { File(it).nameWithoutExtension }.distinct().take(3).joinToString(", ")
        val suffix = if (allPaths.size > 3) " and ${allPaths.size - 3} other files" else ""

        return "$type: update $fileNames$suffix"
    }

    fun executeGitCommand(dir: File, vararg args: String): Pair<Int, String> {
        return try {
            val isWindows = System.getProperty("os.name").lowercase().contains("win")
            val gitCmd = if (isWindows) "git.exe" else "git"
            val proc = ProcessBuilder(gitCmd, *args)
                .directory(dir)
                .redirectErrorStream(true)
                .start()

            val output = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                Pair(-1, "Git command timed out")
            } else {
                Pair(proc.exitValue(), output.trim())
            }
        } catch (e: Exception) {
            Pair(-1, e.message ?: "Failed to execute git")
        }
    }

    fun commit(workspaceDir: File, message: String, branch: String? = null): CommitResult {
        if (!workspaceDir.exists() || !workspaceDir.isDirectory) {
            return CommitResult(success = false, error = "Workspace directory does not exist: ${workspaceDir.absolutePath}")
        }

        // 1. Optional create and checkout branch
        if (!branch.isNullOrBlank()) {
            val (bCode, bOut) = executeGitCommand(workspaceDir, "checkout", "-b", branch.trim())
            if (bCode != 0 && !bOut.contains("already exists")) {
                // Try switching if already exists
                val (swCode, swOut) = executeGitCommand(workspaceDir, "checkout", branch.trim())
                if (swCode != 0) {
                    return CommitResult(success = false, error = "Failed to switch/create branch $branch: $bOut / $swOut")
                }
            }
        }

        // 2. Stage all changes
        val (addCode, addOut) = executeGitCommand(workspaceDir, "add", "-A")
        if (addCode != 0) {
            return CommitResult(success = false, error = "Failed to stage changes: $addOut")
        }

        // 3. Commit
        val (commitCode, commitOut) = executeGitCommand(workspaceDir, "commit", "-m", message)
        if (commitCode != 0 && !commitOut.contains("nothing to commit")) {
            return CommitResult(success = false, error = "Failed to commit: $commitOut")
        }

        // 4. Retrieve commit hash & current branch
        val (_, hashOut) = executeGitCommand(workspaceDir, "rev-parse", "--short", "HEAD")
        val (_, branchOut) = executeGitCommand(workspaceDir, "rev-parse", "--abbrev-ref", "HEAD")

        return CommitResult(
            success = true,
            commitHash = hashOut.lines().firstOrNull() ?: "",
            branch = branchOut.lines().firstOrNull() ?: branch,
            message = message
        )
    }
}
