package io.github.kernelpilot.ui.screens

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import io.github.kernelpilot.core.parse.Parse.KmsgRecord
import io.github.kernelpilot.data.Settings
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class LogExport(val rows: List<KmsgRecord>, val errorsOnly: Boolean, val name: String)

// Keep the exact snapshot across picker configuration changes without putting logs in a Bundle.
internal class LogExportModel : ViewModel() {
    var pending: LogExport? = null
}

internal enum class LogSaveResult { SAVED, MISSING, DENIED, UNAVAILABLE, CREATE_FAILED, WRITE_FAILED }

internal class LogFolderInfo(val name: String? = null, val failure: LogSaveResult? = null)

private fun directory(tree: Uri): Uri =
    DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

internal fun logFolderInfo(resolver: ContentResolver, tree: Uri): LogFolderInfo {
    return try {
        resolver.query(directory(tree), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) LogFolderInfo(it.getString(0))
            else LogFolderInfo(failure = LogSaveResult.MISSING)
        } ?: LogFolderInfo(failure = LogSaveResult.UNAVAILABLE)
    } catch (_: SecurityException) {
        LogFolderInfo(failure = LogSaveResult.DENIED)
    } catch (_: FileNotFoundException) {
        LogFolderInfo(failure = LogSaveResult.MISSING)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        LogFolderInfo(failure = LogSaveResult.UNAVAILABLE)
    }
}

internal suspend fun Settings.selectLogFolder(
    resolver: ContentResolver, tree: Uri, enable: Boolean,
): Boolean = withContext(Dispatchers.IO) {
    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    try {
        val old = get(Settings.kernelLogFolder).takeIf { it.isNotBlank() }?.let(Uri::parse)
        resolver.takePersistableUriPermission(tree, flags)
        try {
            setKernelLogFolder(tree.toString(), enable)
        } catch (e: IOException) {
            if (old != tree) runCatching { resolver.releasePersistableUriPermission(tree, flags) }
            throw e
        }
        if (old != null && old != tree) runCatching { resolver.releasePersistableUriPermission(old, flags) }
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}

internal fun LogExport.write(resolver: ContentResolver, uri: Uri): LogSaveResult {
    return try {
        val output = resolver.openOutputStream(uri) ?: return LogSaveResult.WRITE_FAILED
        output.bufferedWriter().use { writer -> rows.forEach { writer.appendLine(logText(it)) } }
        LogSaveResult.SAVED
    } catch (_: SecurityException) {
        LogSaveResult.DENIED
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        LogSaveResult.WRITE_FAILED
    }
}

internal fun LogExport.saveInFolder(resolver: ContentResolver, tree: Uri): LogSaveResult {
    val uri = try {
        DocumentsContract.createDocument(resolver, directory(tree), "text/plain", name)
    } catch (_: SecurityException) {
        return LogSaveResult.DENIED
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    // Older Android versions and some providers return null for a missing directory.
    // Probe only on failure. A failed create alone doesn't invalidate the folder.
    if (uri == null) return logFolderInfo(resolver, tree).failure ?: LogSaveResult.CREATE_FAILED
    val result = write(resolver, uri)
    if (result != LogSaveResult.SAVED) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
    return result
}
