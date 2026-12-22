package com.example.domain.model

enum class StorageFolderOption(
    val storageKey: String,
    val relativeDisplayPath: String
) {
    DOWNLOADS("downloads", "Downloads/ShareLish"),
    DOCUMENTS("documents", "Documents/ShareLish"),
    APP_SPECIFIC("app_specific", "Android/data/ShareLish/files");

    companion object {
        fun fromStorageKey(key: String?): StorageFolderOption {
            return entries.firstOrNull { it.storageKey == key } ?: DOWNLOADS
        }
    }
}
