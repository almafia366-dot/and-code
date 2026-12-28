package com.yugahashimoto.andcode.runtime.bridge

import android.content.ContentResolver
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Mirrors a CodeAssist project through its authenticated ContentProvider into AndiCode's own
 * /workspace. The OpenCode runtime therefore edits a real local directory, never an inaccessible
 * path inside another app's Android/data sandbox.
 *
 * A snapshot is captured before each prompt. Changes are copied back only when the host file still
 * has the SHA-256 observed in that snapshot, so concurrent CodeAssist edits are never overwritten.
 */
internal class CodeAssistWorkspaceMirror(
    private val resolver: ContentResolver,
) {
    data class Prepared(
        val externalRoot: String,
        val runtimeRoot: String,
        val localRoot: File,
        val baseline: Map<String, String>,
    )

    suspend fun prepare(
        target: RuntimeTarget,
        externalRoot: String,
    ): Prepared {
        val normalizedRoot = externalRoot.trim().trimEnd('/', '\\')
        require(normalizedRoot.isNotBlank()) { "CodeAssist project directory is missing." }
        val workspace =
            target.localDirectory("/workspace")
                ?: error("AndiCode local workspace is unavailable.")
        val runtimeRoot = runtimeDirectory(normalizedRoot)
        val key = runtimeRoot.substringAfterLast("/")
        val localRoot = File(workspace, ".andcode/bridge/$key").canonicalFile
        val workspaceRoot = workspace.canonicalFile
        require(localRoot.path.startsWith(workspaceRoot.path + File.separator)) {
            "Resolved AndiCode mirror path escaped its workspace."
        }
        if (!localRoot.exists() && !localRoot.mkdirs()) {
            error("Could not create the AndiCode project mirror.")
        }

        val remote = listRemoteFiles(normalizedRoot)
        val local = listLocalFiles(localRoot)
        (local.keys - remote.keys).forEach { relative ->
            safeLocalFile(localRoot, relative).delete()
        }
        remote.forEach { (relative, entry) ->
            val file = safeLocalFile(localRoot, relative)
            if (!file.isFile || sha256(file) != entry.sha256) {
                copyFromHost(externalRoot, relative, file)
            }
        }
        return Prepared(normalizedRoot, runtimeRoot, localRoot, remote.mapValues { it.value.sha256 })
    }

    /**
     * Copies agent changes back with optimistic concurrency checks. Conflicts are returned to the
     * chat instead of silently overwriting a file changed in CodeAssist while the agent was running.
     */
    fun syncBack(prepared: Prepared): List<String> {
        val warnings = mutableListOf<String>()
        val current =
            runCatching { listRemoteFiles(prepared.externalRoot) }
                .getOrElse { return listOf("Could not refresh CodeAssist workspace before sync: ${it.message}") }
        val local = listLocalFiles(prepared.localRoot)

        local.forEach { (relative, file) ->
            syncLocalFile(prepared, current, relative, file, warnings)
        }
        (prepared.baseline.keys - local.keys).forEach { relative ->
            syncDeletedFile(prepared, current, relative, warnings)
        }
        return warnings
    }

    private fun syncLocalFile(
        prepared: Prepared,
        current: Map<String, RemoteFile>,
        relative: String,
        file: File,
        warnings: MutableList<String>,
    ) {
        val localHash =
            try {
                sha256(file)
            } catch (_: Exception) {
                warnings += "$relative: could not read the AndiCode copy."
                return
            }
        val baselineHash = prepared.baseline[relative]
        if (baselineHash == localHash) return
        if (baselineHash != current[relative]?.sha256) {
            warnings += "$relative: changed in CodeAssist while AndiCode was working; kept the CodeAssist version."
            return
        }
        runCatching { copyToHost(prepared.externalRoot, relative, file, baselineHash ?: MISSING_SHA) }
            .onFailure { warnings += "$relative: sync rejected (${it.message ?: "workspace changed"})." }
    }

    private fun syncDeletedFile(
        prepared: Prepared,
        current: Map<String, RemoteFile>,
        relative: String,
        warnings: MutableList<String>,
    ) {
        val expected = prepared.baseline.getValue(relative)
        if (current[relative]?.sha256 != expected) {
            warnings += "$relative: deletion skipped because the CodeAssist file changed during the turn."
            return
        }
        runCatching { deleteHostFile(prepared.externalRoot, relative, expected) }
            .onFailure { warnings += "$relative: delete rejected (${it.message ?: "workspace changed"})." }
    }

    fun runtimeDirectory(externalRoot: String): String {
        val normalizedRoot = externalRoot.trim().trimEnd('/', '\\')
        require(normalizedRoot.isNotBlank()) { "CodeAssist project directory is missing." }
        if (normalizedRoot.startsWith(MIRROR_PREFIX)) return normalizedRoot
        return codeAssistMirrorPath(normalizedRoot)
    }

    private data class RemoteFile(
        val sha256: String,
        val size: Long,
    )

    private fun listRemoteFiles(
        root: String,
    ): Map<String, RemoteFile> {
        val result = linkedMapOf<String, RemoteFile>()
        var totalBytes = 0L

        fun visit(relativeDirectory: String) {
            require(relativeDirectory.split('/').size <= MAX_DEPTH) {
                "CodeAssist project directory nesting is too deep to mirror safely."
            }
            val extras = Bundle().apply {
                putString(KEY_ROOT, root)
                putString(KEY_PATH, relativeDirectory)
            }
            val response = resolver.call(BASE_URI, METHOD_LIST, null, extras)
                ?: error("CodeAssist workspace provider returned no directory listing.")
            val entries = JSONArray(response.getString(KEY_ENTRIES) ?: "[]")
            for (index in 0 until entries.length()) {
                val entry = entries.getJSONObject(index)
                val name = entry.getString("name")
                requireSafeRelative(name)
                val relative = if (relativeDirectory.isBlank()) name else "$relativeDirectory/$name"
                requireSafeRelative(relative)
                if (entry.optBoolean("directory")) {
                    visit(relative)
                } else {
                    val size = entry.optLong("size", 0L).coerceAtLeast(0L)
                    totalBytes += size
                    require(result.size < MAX_FILES) { "CodeAssist project contains too many files to mirror." }
                    require(totalBytes <= MAX_TOTAL_BYTES) { "CodeAssist project is too large to mirror safely." }
                    val hash = entry.optString("sha256")
                    require(hash.matches(SHA256_REGEX)) { "CodeAssist returned an invalid file fingerprint for $relative." }
                    result[relative] = RemoteFile(hash, size)
                }
            }
        }

        visit("")
        return result
    }

    private fun listLocalFiles(root: File): Map<String, File> {
        val result = linkedMapOf<String, File>()
        if (!root.isDirectory) return result
        val canonicalRoot = root.canonicalFile
        fun visit(directory: File) {
            directory.listFiles().orEmpty().forEach { child ->
                if (child.name in IGNORED_DIRECTORIES) return@forEach
                val canonical = runCatching { child.canonicalFile }.getOrNull() ?: return@forEach
                if (canonical.path != canonicalRoot.path &&
                    !canonical.path.startsWith(canonicalRoot.path + File.separator)
                ) return@forEach
                if (child.isDirectory) {
                    visit(child)
                } else if (child.isFile) {
                    val relative = child.relativeTo(root).path.replace(File.separatorChar, '/')
                    if (runCatching { requireSafeRelative(relative) }.isSuccess) result[relative] = child
                }
            }
        }
        visit(root)
        return result
    }

    private fun copyFromHost(
        root: String,
        relative: String,
        destination: File,
    ) {
        val uri = fileUri(root, relative)
        val descriptor = resolver.openFileDescriptor(uri, "r")
            ?: error("CodeAssist could not open $relative for reading.")
        destination.parentFile?.mkdirs()
        val temporary = File(destination.parentFile, ".${destination.name}.andicode-tmp")
        try {
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output) }
            }
            if (!temporary.renameTo(destination)) {
                destination.delete()
                if (!temporary.renameTo(destination)) error("Could not replace the local mirror file $relative.")
            }
        } finally {
            temporary.delete()
        }
    }

    private fun copyToHost(
        root: String,
        relative: String,
        source: File,
        expectedSha: String,
    ) {
        val uri = fileUri(root, relative, expectedSha)
        val descriptor =
            resolver.openFileDescriptor(uri, "wt")
                ?: error("CodeAssist could not open $relative for writing.")
        FileInputStream(source).use { input ->
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output -> input.copyTo(output) }
        }
    }

    private fun deleteHostFile(
        root: String,
        relative: String,
        expectedSha: String,
    ) {
        val extras = Bundle().apply {
            putString(KEY_ROOT, root)
            putString(KEY_PATH, relative)
            putString(KEY_EXPECTED_SHA, expectedSha)
        }
        val response = resolver.call(BASE_URI, METHOD_DELETE, null, extras)
            ?: error("CodeAssist workspace provider returned no delete result.")
        check(response.getBoolean(KEY_OK)) {
            response.getString(KEY_ERROR) ?: "CodeAssist refused to delete $relative."
        }
    }

    private fun fileUri(
        root: String,
        relative: String,
        expectedSha: String? = null,
    ): Uri =
        BASE_URI.buildUpon()
            .appendPath("file")
            .appendQueryParameter(KEY_ROOT, root)
            .appendQueryParameter(KEY_PATH, relative)
            .apply { expectedSha?.let { appendQueryParameter(KEY_EXPECTED_SHA, it) } }
            .build()

    private fun safeLocalFile(
        root: File,
        relative: String,
    ): File {
        requireSafeRelative(relative)
        val canonicalRoot = root.canonicalFile
        val file = File(root, relative).canonicalFile
        require(file.path.startsWith(canonicalRoot.path + File.separator)) {
            "Workspace path escaped the AndiCode mirror: $relative"
        }
        return file
    }

    private fun requireSafeRelative(path: String) {
        require(path.isNotBlank() && !path.startsWith('/') && '\\' !in path) {
            "Workspace path must be relative."
        }
        require(path.split('/').all { it.isNotBlank() && it != "." && it != ".." }) {
            "Workspace path contains an unsafe segment."
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val AUTHORITY = "com.tyron.code.andicode.workspace"
        const val KEY_ROOT = "root"
        const val KEY_PATH = "path"
        const val KEY_ENTRIES = "entries"
        const val KEY_EXPECTED_SHA = "expected_sha"
        const val KEY_OK = "ok"
        const val KEY_ERROR = "error"
        const val METHOD_LIST = "list"
        const val METHOD_DELETE = "delete"
        const val MISSING_SHA = "__missing__"
        const val MIRROR_PREFIX = "/workspace/.andcode/bridge/"
        const val MAX_FILES = 20_000
        const val MAX_DEPTH = 64
        const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
        val SHA256_REGEX = Regex("[0-9a-f]{64}")
        val IGNORED_DIRECTORIES = setOf(
            ".gradle", ".kotlin", ".idea", "build", "node_modules", ".cxx", ".externalNativeBuild", "out",
        )
        val BASE_URI: Uri = Uri.parse("content://$AUTHORITY")
    }
}

/** Stable, app-private workspace location for one CodeAssist project. */
internal fun codeAssistMirrorPath(externalRoot: String): String {
    val normalizedRoot = externalRoot.trim().trimEnd('/', '\\')
    require(normalizedRoot.isNotBlank()) { "CodeAssist project directory is missing." }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(normalizedRoot.toByteArray())
        .joinToString("") { "%02x".format(it) }
    return "/workspace/.andcode/bridge/${digest.take(32)}"
}
