package com.danielealbano.androidremotecontrolmcp.services.storage

import android.net.Uri
import android.os.Build
import javax.inject.Inject

/**
 * Routes built-in storage operations to the MediaStore implementation on Android 10+ (API 29, where scoped storage
 * and RELATIVE_PATH exist) and to the direct-file implementation with READ/WRITE_EXTERNAL_STORAGE on Android 9.
 */
class AdaptiveMediaStoreFileOperations
    @Inject
    constructor(
        private val modern: MediaStoreFileOperationsImpl,
        private val legacy: LegacyBuiltinFileOperationsImpl,
    ) : MediaStoreFileOperations {
        private val delegate: MediaStoreFileOperations
            get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) modern else legacy

        override suspend fun listFiles(
            locationId: String,
            path: String,
            offset: Int,
            limit: Int,
        ): FileListResult = delegate.listFiles(locationId, path, offset, limit)

        override suspend fun readFile(
            locationId: String,
            path: String,
            offset: Int,
            limit: Int,
        ): FileReadResult = delegate.readFile(locationId, path, offset, limit)

        override suspend fun readFileBytes(
            locationId: String,
            path: String,
            maxBytes: Long,
        ): FileBytesResult = delegate.readFileBytes(locationId, path, maxBytes)

        override suspend fun writeFile(
            locationId: String,
            path: String,
            content: String,
        ) = delegate.writeFile(locationId, path, content)

        override suspend fun appendFile(
            locationId: String,
            path: String,
            content: String,
        ) = delegate.appendFile(locationId, path, content)

        override suspend fun replaceInFile(
            locationId: String,
            path: String,
            oldString: String,
            newString: String,
            replaceAll: Boolean,
        ): FileReplaceResult = delegate.replaceInFile(locationId, path, oldString, newString, replaceAll)

        override suspend fun downloadFromUrl(
            locationId: String,
            path: String,
            url: String,
        ): Long = delegate.downloadFromUrl(locationId, path, url)

        override suspend fun deleteFile(
            locationId: String,
            path: String,
        ) = delegate.deleteFile(locationId, path)

        override suspend fun createFileUri(
            locationId: String,
            path: String,
            mimeType: String,
        ): Uri = delegate.createFileUri(locationId, path, mimeType)
    }
