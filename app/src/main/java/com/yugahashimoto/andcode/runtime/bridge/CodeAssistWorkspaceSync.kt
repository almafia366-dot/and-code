package com.yugahashimoto.andcode.runtime.bridge

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Mirrors a CodeAssist project into AndiCode's PRoot-mounted /workspace directory.
 *
 * CodeAssist projects live under another Android package's app-specific storage and cannot be
 * opened directly by AndiCode under scoped storage. This transport uses CodeAssist's UID-checked
 * content provider, streams file descriptors, and performs optimistic SHA-256 checks on write-back.
 */
internal class CodeAssistWorkspaceSync(context: Context) {
    private val resolver: ContentResolver = context.contentResolver
    private val json = Json { ignoreUnknownKeys = true }

    data class Snapshot(
        val sourceRoot: String,
        val guestDirectory: String,
        val mirrorDirectory: File,
        val sourceHashes: Map<String, String>,
    )

    suspend fun workspaceDirectoryFor(
        sourceRoot: String,
        target: RuntimeTarget,
    ): String {
        val workspaceRoot =
            target.localDirectory(GUEST_WORKSPACE_ROOT)
                ?: error("AndiCode's local runtime workspace is unavailable.")
        require(workspaceRoot.isDirectory) { "AndiCode workspace directory is missing." }
        val name = "codeassist-" + sha256(sourceRoot.toByteArray()).take(16)
        val mirror = File(workspaceRoot, name).canonicalFile
        require(mirror.path.startsWith(workspaceRoot.canonicalPath + File.separator)) {
            "Invalid AndiCode workspace mapping."
        }
        mirror.mkdirs()
        return "$GUEST_WORKSPACE_ROOT/$name"
    }

    suspend fun syncFromCodeAssist(
        sourceRoot: String,
        target: RuntimeTarget,
    ): Snapshot {
        val guestDirectory = workspaceDirectoryFor(sourceRoot, target)
        val mirror =
            File(
                requireNotNull(target.localDirectory(GUEST_WORKSPACE_ROOT)),
                guestDirectory.removePrefix("$GUEST_WORKSPACE_ROOT/"),
            ).canonicalFile
        val hashes = linkedMapOf<String, String>()
        val seen = linkedSetOf<String>()
        copyDirectoryFromProvider(sourceRoot, "", mirror, hashes, seen)
        mirror.walkTopDown()
            .filter { it.isFile && it.canonicalFile == it.absoluteFile.toPath().normalize().toFile() }
            .toList()
            .forEach { file ->
                val relative = file.relativeTo(mirror).invariantSeparatorsPath
                if (relative !in seen) file.delete()
            }
        return Snapshot(sourceRoot, guestDirectory, mirror, hashes)
    }

    fun syncToCodeAssist(snapshot: Snapshot): List<String> {
        val conflicts = mutableListOf<String>()
        val currentFiles =
            snapshot.mirrorDirectory.walkTopDown()
                .filter { it.isFile && it.canonicalFile == it.absoluteFile.toPath().normalize().toFile() }
                .associateBy { it.relativeTo(snapshot.mirrorDirectory).invariantSeparatorsPath }

        currentFiles.forEach { (relative, file) ->
            val currentHash = sha256(file)
            if (snapshot.sourceHashes[relative] == currentHash) return@forEach
            val uri = fileUri(snapshot.sourceRoot, relative, snapshot.sourceHashes[relative] ?: MISSING_SHA)
            val descriptor = runCatching { resolver.openFileDescriptor(uri, "wt") }.getOrNull()
            if (descriptor == null) {
                conflicts += relative
            } else {
                runCatching {
                    ParcelOutput(descriptor).use { output -> FileInputStream(file).use { it.copyTo(output) } }
                }.onFailure { conflicts += relative }
            }
        }

        snapshot.sourceHashes.forEach { (relative, expectedHash) ->
            if (relative !in currentFiles) {
                val result = call(METHOD_DELETE, snapshot.sourceRoot, relative, expectedHash)
                if (!result.getBoolean(KEY_OK)) conflicts += relative
            }
        }
        if (conflicts.isNotEmpty()) {
            val paths = conflicts.distinct().take(12).joinToString()
            error("Concurrent CodeAssist edits prevented safe write-back: $paths")
        }
        return currentFiles.keys.toList()
    }

    private fun copyDirectoryFromProvider(
        root: String,
        relativeDirectory: String,
        destination: File,
        hashes: MutableMap<String, String>,
        seen: MutableSet<String>,
    ) {
        val response = call(METHOD_LIST, root, relativeDirectory)
        val entries = json.parseToJsonElement(response.getString(KEY_ENTRIES).orEmpty()).jsonArray
        entries.forEach { element ->
            copyProviderEntry(root, relativeDirectory, destination, element.jsonObject, hashes, seen)
        }
    }

    private fun copyProviderEntry(
        root: String,
        relativeDirectory: String,
        destination: File,
        entry: kotlinx.serialization.json.JsonObject,
        hashes: MutableMap<String, String>,
        seen: MutableSet<String>,
    ) {
        val name =
            entry["name"]?.jsonPrimitive?.content
                ?: error("CodeAssist returned a workspace entry without a name.")
        val relative = listOf(relativeDirectory, name).filter(String::isNotEmpty).joinToString("/")
        val child = File(destination, relative).canonicalFile
        require(child.path.startsWith(destination.canonicalPath + File.separator)) {
            "CodeAssist returned a path outside the project."
        }
        if (entry["directory"]?.jsonPrimitive?.content == "true") {
            if (child.isFile) child.delete()
            child.mkdirs()
            copyDirectoryFromProvider(root, relative, destination, hashes, seen)
            return
        }
        copyFileFromProvider(root, relative, child, entry, hashes, seen)
    }

    private fun copyFileFromProvider(
        root: String,
        relative: String,
        child: File,
        entry: kotlinx.serialization.json.JsonObject,
        hashes: MutableMap<String, String>,
        seen: MutableSet<String>,
    ) {
        val expectedHash =
            entry["sha256"]?.jsonPrimitive?.content
                ?: error("CodeAssist did not return a file checksum for $relative.")
        if (child.isFile && sha256(child) == expectedHash) {
            hashes[relative] = expectedHash
            seen += relative
            return
        }
        if (child.isDirectory) child.deleteRecursively()
        child.parentFile?.mkdirs()
        val descriptor =
            resolver.openFileDescriptor(fileUri(root, relative), "r")
                ?: error("Could not open CodeAssist file: $relative")
        ParcelInput(descriptor).use { input ->
            FileOutputStream(child).use { output -> input.copyTo(output) }
        }
        hashes[relative] = expectedHash
        seen += relative
    }

    private fun call(
        method: String,
        root: String,
        relative: String,
        expectedHash: String? = null,
    ): Bundle {
        val extras =
            Bundle().apply {
                putString(KEY_ROOT, root)
                putString(KEY_PATH, relative)
                expectedHash?.let { putString(KEY_EXPECTED_SHA, it) }
            }
        return resolver.call(Uri.parse(PROVIDER_URI), method, null, extras)
            ?: error("CodeAssist workspace provider returned no response.")
    }

    private fun fileUri(
        root: String,
        relative: String,
        expectedHash: String? = null,
    ): Uri =
        Uri.parse(PROVIDER_URI).buildUpon()
            .appendQueryParameter(KEY_ROOT, root)
            .appendQueryParameter(KEY_PATH, relative)
            .apply { expectedHash?.let { appendQueryParameter(KEY_EXPECTED_SHA, it) } }
            .build()

    private fun sha256(file: File): String =
        FileInputStream(file).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class ParcelInput(descriptor: ParcelFileDescriptor) :
        java.io.FilterInputStream(ParcelFileDescriptor.AutoCloseInputStream(descriptor))

    private class ParcelOutput(descriptor: ParcelFileDescriptor) :
        java.io.FilterOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(descriptor))

    private companion object {
        const val PROVIDER_URI = "content://com.tyron.code.andicode.workspace"
        const val GUEST_WORKSPACE_ROOT = "/workspace"
        const val METHOD_LIST = "list"
        const val METHOD_DELETE = "delete"
        const val KEY_ROOT = "root"
        const val KEY_PATH = "path"
        const val KEY_ENTRIES = "entries"
        const val KEY_EXPECTED_SHA = "expected_sha"
        const val KEY_OK = "ok"
        const val MISSING_SHA = "__missing__"
    }
}
