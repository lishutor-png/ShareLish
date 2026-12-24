package com.example.domain.model

enum class FilePickerMode(val storageKey: String) {
    SYSTEM_DOCUMENT_PICKER("system_saf"),
    APP_CHOOSER("app_chooser");

    companion object {
        fun fromStorageKey(key: String?): FilePickerMode {
            return entries.firstOrNull { it.storageKey == key } ?: SYSTEM_DOCUMENT_PICKER
        }
    }
}
