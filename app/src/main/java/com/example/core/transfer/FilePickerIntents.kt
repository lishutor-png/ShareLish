package com.example.core.transfer

import android.content.Intent
import android.net.Uri

/**
 * Builds Play-policy-compliant, zero-permission intents for picking files with user-chosen
 * file explorer apps without hardcoding any vendor package.
 */
object FilePickerIntents {
    fun buildGetContentIntent(): Intent {
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun buildFileExplorerChooserIntent(chooserTitle: String): Intent {
        return Intent.createChooser(buildGetContentIntent(), chooserTitle)
    }

    fun extractUrisFromResult(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val result = linkedSetOf<Uri>()
        val clipData = intent.clipData
        if (clipData != null && clipData.itemCount > 0) {
            for (index in 0 until clipData.itemCount) {
                clipData.getItemAt(index)?.uri?.let(result::add)
            }
        }
        intent.data?.let(result::add)
        return result.toList()
    }
}
