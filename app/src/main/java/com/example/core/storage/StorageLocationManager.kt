package com.example.core.storage

import com.example.domain.model.StorageFolderOption

/**
 * Storage contract prepared for Stage 2 incoming file persistence via MediaStore / SAF.
 */
interface IncomingFileWriter {
    suspend fun targetDirectoryLabel(option: StorageFolderOption): String
}

class StorageLocationManager : IncomingFileWriter {

    override suspend fun targetDirectoryLabel(option: StorageFolderOption): String {
        return option.relativeDisplayPath
    }

    fun getAvailableOptions(): List<StorageFolderOption> = StorageFolderOption.entries

    fun getDisplayPath(option: StorageFolderOption): String = option.relativeDisplayPath
}
