@file:Suppress("TooManyFunctions")

package com.danielealbano.androidremotecontrolmcp.services.storage

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import com.danielealbano.androidremotecontrolmcp.data.model.BuiltinStorageLocation
import com.danielealbano.androidremotecontrolmcp.data.model.FileInfo
import com.danielealbano.androidremotecontrolmcp.data.repository.SettingsRepository
import com.danielealbano.androidremotecontrolmcp.di.IoDispatcher
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import javax.inject.Inject

/**
 * Android 9 (API 28) implementation of [MediaStoreFileOperations] for the built-in storage locations.
 *
 * MediaStore's scoped-storage API (RELATIVE_PATH, IS_PENDING, MediaStore.Downloads, OWNER_PACKAGE_NAME) only exists
 * from API 29. On Android 9 the same built-in locations are backed by their real directories under shared storage
 * (`/sdcard/Download`, `/sdcard/Pictures`, ...) and use READ_EXTERNAL_STORAGE / WRITE_EXTERNAL_STORAGE, which are
 * ordinary runtime permissions on that release.
 */
@Suppress("SwallowedException", "TooGenericExceptionCaught")
class LegacyBuiltinFileOperationsImpl
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val storageLocationProvider: StorageLocationProvider,
        private val settingsRepository: SettingsRepository,
        private val permissionChecker: PermissionChecker,
        private val downloadHttpClient: DownloadHttpClient,
        @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : MediaStoreFileOperations {
        // ─── listFiles ──────────────────────────────────────────────────────

        override suspend fun listFiles(
            locationId: String,
            path: String,
            offset: Int,
            limit: Int,
        ): FileListResult =
            withContext(ioDispatcher) {
                val builtin = resolveBuiltin(locationId)
                BuiltinStorageLocation.validatePath(path)
                requireReadPermission()
                val directory = resolveFile(builtin, path)
                if (!directory.exists()) {
                    throw McpToolException.ActionFailed(
                        "Directory not found: $path in location '$locationId'",
                    )
                }
                if (!directory.isDirectory) {
                    throw McpToolException.ActionFailed(
                        "Path is not a directory: $path in location '$locationId'",
                    )
                }
                val children =
                    directory
                        .listFiles()
                        ?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name })
                        .orEmpty()
                val cappedLimit = limit.coerceAtMost(FileOperationProvider.MAX_LIST_ENTRIES)
                val totalCount = children.size
                val files =
                    children.drop(offset).take(cappedLimit).map { child ->
                        val relativePath = if (path.isEmpty()) child.name else "$path/${child.name}"
                        FileInfo(
                            name = child.name,
                            path = "$locationId/$relativePath",
                            isDirectory = child.isDirectory,
                            size = if (child.isFile) child.length() else 0L,
                            lastModified = child.lastModified().takeIf { it > 0L },
                            mimeType = if (child.isFile) MimeTypeUtils.guessMimeType(child.name) else null,
                        )
                    }
                FileListResult(
                    files = files,
                    totalCount = totalCount,
                    hasMore = offset + cappedLimit < totalCount,
                )
            }

        // ─── readFile ───────────────────────────────────────────────────────

        override suspend fun readFile(
            locationId: String,
            path: String,
            offset: Int,
            limit: Int,
        ): FileReadResult =
            withContext(ioDispatcher) {
                if (offset < 1) {
                    throw McpToolException.InvalidParams("offset must be >= 1, got $offset")
                }
                val builtin = resolveBuiltin(locationId)
                BuiltinStorageLocation.validatePath(path)
                requireReadPermission()
                val file = requireRegularFile(builtin, path)
                checkFileSize(file.length())

                val cappedLimit = limit.coerceAtMost(FileOperationProvider.MAX_READ_LINES)
                val bufferedLines = mutableListOf<String>()
                var totalLines = 0
                BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { reader ->
                    var lineNumber = 1
                    var line: String? = reader.readLine()
                    while (line != null) {
                        totalLines = lineNumber
                        if (lineNumber >= offset && bufferedLines.size < cappedLimit) {
                            bufferedLines.add(line)
                        }
                        lineNumber++
                        line = reader.readLine()
                    }
                }
                val endLine = if (bufferedLines.isEmpty()) offset else offset + bufferedLines.size - 1
                FileReadResult(
                    content = bufferedLines.joinToString("\n"),
                    totalLines = totalLines,
                    hasMore = endLine < totalLines,
                    startLine = offset,
                    endLine = endLine,
                )
            }

        // ─── readFileBytes ──────────────────────────────────────────────────

        override suspend fun readFileBytes(
            locationId: String,
            path: String,
            maxBytes: Long,
        ): FileBytesResult =
            withContext(ioDispatcher) {
                val builtin = resolveBuiltin(locationId)
                BuiltinStorageLocation.validatePath(path)
                requireReadPermission()
                val file = requireRegularFile(builtin, path)
                if (file.length() > maxBytes) {
                    throw McpToolException.ActionFailed(
                        "File size (${file.length()} bytes) exceeds the limit of $maxBytes bytes.",
                    )
                }
                val bytes = FileInputStream(file).use { readCappedBytes(it, maxBytes) }
                FileBytesResult(
                    bytes = bytes,
                    mimeType = MimeTypeUtils.guessMimeType(file.name),
                    fileName = file.name,
                    sizeBytes = bytes.size.toLong(),
                )
            }

        // ─── writeFile ──────────────────────────────────────────────────────

        override suspend fun writeFile(
            locationId: String,
            path: String,
            content: String,
        ) = withContext(ioDispatcher) {
            val builtin = resolveBuiltin(locationId)
            BuiltinStorageLocation.validatePath(path)
            checkWritePermission(locationId)
            requireWritePermission()

            val config = settingsRepository.getServerConfig()
            val bytes = content.toByteArray(Charsets.UTF_8)
            val limitBytes = config.fileSizeLimitMb.toLong() * BYTES_PER_MB
            if (bytes.size.toLong() > limitBytes) {
                throw McpToolException.ActionFailed(
                    "Content size exceeds the configured file size limit of ${config.fileSizeLimitMb} MB.",
                )
            }
            requireDisplayName(path)
            val file = resolveFile(builtin, path)
            if (file.isDirectory) {
                throw McpToolException.ActionFailed("Path is a directory, not a file: $path")
            }
            ensureParent(file)
            FileOutputStream(file, false).use { it.write(bytes) }
            Log.d(TAG, "Wrote ${bytes.size} bytes to $locationId/$path")
            Unit
        }

        // ─── appendFile ─────────────────────────────────────────────────────

        override suspend fun appendFile(
            locationId: String,
            path: String,
            content: String,
        ) = withContext(ioDispatcher) {
            val builtin = resolveBuiltin(locationId)
            BuiltinStorageLocation.validatePath(path)
            checkWritePermission(locationId)
            requireWritePermission()

            val config = settingsRepository.getServerConfig()
            val file = requireRegularFile(builtin, path)
            val bytes = content.toByteArray(Charsets.UTF_8)
            val limitBytes = config.fileSizeLimitMb.toLong() * BYTES_PER_MB
            if (file.length() + bytes.size.toLong() > limitBytes) {
                throw McpToolException.ActionFailed(
                    "Appending would exceed the configured file size limit of ${config.fileSizeLimitMb} MB.",
                )
            }
            FileOutputStream(file, true).use { it.write(bytes) }
            Log.d(TAG, "Appended ${bytes.size} bytes to $locationId/$path")
            Unit
        }

        // ─── replaceInFile ──────────────────────────────────────────────────

        override suspend fun replaceInFile(
            locationId: String,
            path: String,
            oldString: String,
            newString: String,
            replaceAll: Boolean,
        ): FileReplaceResult =
            withContext(ioDispatcher) {
                val builtin = resolveBuiltin(locationId)
                BuiltinStorageLocation.validatePath(path)
                checkWritePermission(locationId)
                requireWritePermission()

                val file = requireRegularFile(builtin, path)
                checkFileSize(file.length())
                val original = file.readText(Charsets.UTF_8)
                val occurrences = countOccurrences(original, oldString)
                if (occurrences == 0) return@withContext FileReplaceResult(replacementCount = 0)
                val modified =
                    if (replaceAll) original.replace(oldString, newString) else original.replaceFirst(oldString, newString)
                val replacementCount = if (replaceAll) occurrences else 1
                file.writeText(modified, Charsets.UTF_8)
                Log.d(TAG, "Replaced $replacementCount occurrence(s) in $locationId/$path")
                FileReplaceResult(replacementCount = replacementCount)
            }

        // ─── downloadFromUrl ────────────────────────────────────────────────

        override suspend fun downloadFromUrl(
            locationId: String,
            path: String,
            url: String,
        ): Long =
            withContext(ioDispatcher) {
                val builtin = resolveBuiltin(locationId)
                BuiltinStorageLocation.validatePath(path)
                checkWritePermission(locationId)
                requireWritePermission()

                val config = settingsRepository.getServerConfig()
                val parsedUrl = parseAndValidateDownloadUrl(url, config)
                requireDisplayName(path)
                val target = resolveFile(builtin, path)
                if (target.isDirectory) {
                    throw McpToolException.ActionFailed("Path is a directory, not a file: $path")
                }
                ensureParent(target)
                val partial = File(target.parentFile, ".${target.name}.part")
                try {
                    downloadHttpClient.download(parsedUrl, config) { response ->
                        val code = response.code
                        if (code !in HTTP_SUCCESS_RANGE) {
                            throw McpToolException.ActionFailed(
                                "Download failed with HTTP status $code for URL: $url",
                            )
                        }
                        val limitBytes = config.fileSizeLimitMb.toLong() * BYTES_PER_MB
                        val contentLength = response.contentLength
                        if (contentLength > 0 && contentLength > limitBytes) {
                            throw McpToolException.ActionFailed(
                                "Server reports file size of $contentLength bytes, exceeds limit of " +
                                    "${config.fileSizeLimitMb} MB.",
                            )
                        }
                        var written = 0L
                        response.body.use { input ->
                            FileOutputStream(partial, false).use { output ->
                                val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                                var read: Int
                                while (input.read(buffer).also { read = it } != -1) {
                                    currentCoroutineContext().ensureActive()
                                    written += read
                                    if (written > limitBytes) {
                                        throw McpToolException.ActionFailed(
                                            "Download exceeds the configured file size limit of " +
                                                "${config.fileSizeLimitMb} MB.",
                                        )
                                    }
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                        if (target.exists()) target.delete()
                        if (!partial.renameTo(target)) {
                            partial.copyTo(target, overwrite = true)
                            partial.delete()
                        }
                        Log.i(TAG, "Downloaded $written bytes from $url to $locationId/$path")
                        written
                    }
                } catch (e: CancellationException) {
                    partial.delete()
                    throw e
                } catch (e: McpToolException) {
                    partial.delete()
                    throw e
                } catch (e: Exception) {
                    partial.delete()
                    throw McpToolException.ActionFailed(
                        "Download failed: ${e.message ?: "Unknown error"}",
                        e,
                    )
                }
            }

        // ─── deleteFile ─────────────────────────────────────────────────────

        override suspend fun deleteFile(
            locationId: String,
            path: String,
        ) = withContext(ioDispatcher) {
            val builtin = resolveBuiltin(locationId)
            BuiltinStorageLocation.validatePath(path)
            checkDeletePermission(locationId)
            requireWritePermission()

            val file = requireRegularFile(builtin, path)
            if (!file.delete()) {
                throw McpToolException.ActionFailed(
                    "Failed to delete file: $path in location '$locationId'",
                )
            }
            Log.d(TAG, "Deleted file: $locationId/$path")
            Unit
        }

        // ─── createFileUri ──────────────────────────────────────────────────

        override suspend fun createFileUri(
            locationId: String,
            path: String,
            mimeType: String,
        ): Uri =
            withContext(ioDispatcher) {
                val builtin = resolveBuiltin(locationId)
                BuiltinStorageLocation.validatePath(path)
                checkWritePermission(locationId)
                requireWritePermission()

                requireDisplayName(path)
                val file = resolveFile(builtin, path)
                if (file.isDirectory) {
                    throw McpToolException.ActionFailed("Path is a directory, not a file: $path")
                }
                if (!file.exists()) {
                    ensureParent(file)
                    if (!file.createNewFile()) {
                        throw McpToolException.ActionFailed("Failed to create file: $path")
                    }
                }
                Uri.fromFile(file)
            }

        // ─── Private helpers ────────────────────────────────────────────────

        private fun resolveBuiltin(locationId: String): BuiltinStorageLocation =
            BuiltinStorageLocation.fromLocationId(locationId)
                ?: throw McpToolException.PermissionDenied("Storage location '$locationId' not found.")

        private fun baseDirectory(builtin: BuiltinStorageLocation): File =
            File(Environment.getExternalStorageDirectory(), builtin.baseRelativePath.trimEnd('/'))

        private fun resolveFile(
            builtin: BuiltinStorageLocation,
            path: String,
        ): File {
            val base = baseDirectory(builtin)
            val segments = path.split("/").filter { it.isNotEmpty() }
            if (segments.isEmpty()) return base
            val file = File(base, segments.joinToString(File.separator))
            val basePath = base.canonicalPath
            val filePath = file.canonicalPath
            if (filePath != basePath && !filePath.startsWith("$basePath${File.separator}")) {
                throw McpToolException.InvalidParams("Path escapes its storage location: $path")
            }
            return file
        }

        private fun ensureParent(file: File) {
            val parent = file.parentFile ?: return
            if (parent.exists() && !parent.isDirectory) {
                throw McpToolException.ActionFailed("Parent path is not a directory: ${parent.name}")
            }
            if (!parent.exists() && !parent.mkdirs()) {
                throw McpToolException.ActionFailed("Failed to create directory for file: ${file.name}")
            }
        }

        private fun requireDisplayName(path: String) {
            if (path.split("/").none { it.isNotEmpty() }) {
                throw McpToolException.InvalidParams("File path cannot be empty")
            }
        }

        private fun requireRegularFile(
            builtin: BuiltinStorageLocation,
            path: String,
        ): File {
            requireDisplayName(path)
            val file = resolveFile(builtin, path)
            if (!file.exists() || !file.isFile) {
                throw McpToolException.ActionFailed(
                    "File not found: $path in location '${builtin.locationId}'",
                )
            }
            return file
        }

        private suspend fun checkFileSize(size: Long) {
            val config = settingsRepository.getServerConfig()
            val limitBytes = config.fileSizeLimitMb.toLong() * BYTES_PER_MB
            if (size > limitBytes) {
                throw McpToolException.ActionFailed(
                    "File size ($size bytes) exceeds the configured limit of ${config.fileSizeLimitMb} MB.",
                )
            }
        }

        private fun requireReadPermission() {
            if (!permissionChecker.hasPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)) {
                throw McpToolException.PermissionDenied(
                    "Storage permission READ_EXTERNAL_STORAGE is not granted",
                )
            }
        }

        private fun requireWritePermission() {
            if (!permissionChecker.hasPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                throw McpToolException.PermissionDenied(
                    "Storage permission WRITE_EXTERNAL_STORAGE is not granted",
                )
            }
        }

        private suspend fun checkWritePermission(locationId: String) {
            if (!storageLocationProvider.isWriteAllowed(locationId)) {
                throw McpToolException.PermissionDenied("Write not allowed")
            }
        }

        private suspend fun checkDeletePermission(locationId: String) {
            if (!storageLocationProvider.isDeleteAllowed(locationId)) {
                throw McpToolException.PermissionDenied("Delete not allowed")
            }
        }

        private fun countOccurrences(
            haystack: String,
            needle: String,
        ): Int {
            if (needle.isEmpty()) return 0
            var count = 0
            var startIndex = 0
            while (true) {
                val index = haystack.indexOf(needle, startIndex)
                if (index < 0) break
                count++
                startIndex = index + needle.length
            }
            return count
        }

        companion object {
            private const val TAG = "MCP:LegacyFileOps"
            private const val BYTES_PER_MB = 1024L * 1024L
            private const val DOWNLOAD_BUFFER_SIZE = 8192
            private val HTTP_SUCCESS_RANGE = 200..299
        }
    }
