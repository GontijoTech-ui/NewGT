package com.gtstore

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object AppLogger {

    private const val TAG = "GTStoreLog"
    private const val FILE_NAME = "gtstore_debug.log"
    private const val DOWNLOADS_LOG_FILE_NAME = "gtstore_llama_log.txt"
    private const val MAX_LIVE_LINES = 400
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val liveDateFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val sessionStarted = AtomicBoolean(false)
    private var logFile: File? = null

    private val _liveLines = MutableStateFlow<List<String>>(emptyList())
    val liveLines: StateFlow<List<String>> = _liveLines.asStateFlow()

    fun init(context: Context) {
        if (!sessionStarted.compareAndSet(false, true)) return
        try {
            // Usa o diretório de dados do app (compatível com Android 10, 11, 12, 13, 14, 15)
            // Não precisa de permissão de escrita e nunca dá Permission Denied (EACCES)
            val appCtx = context.applicationContext
            val baseDir = appCtx.getExternalFilesDir(null) ?: appCtx.filesDir
            val logsDir = File(baseDir, "logs")
            if (!logsDir.exists()) {
                logsDir.mkdirs()
            }

            logFile = File(logsDir, FILE_NAME)
            if (!logFile!!.exists()) {
                logFile!!.createNewFile()
            } else if (_liveLines.value.isEmpty()) {
                val tail = runCatching {
                    logFile!!.readLines()
                        .asSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toList()
                        .takeLast(MAX_LIVE_LINES)
                }.getOrDefault(emptyList())
                if (tail.isNotEmpty()) {
                    _liveLines.value = tail
                }
            }

            log("=== INÍCIO DA SESSÃO DO APP ===")
        } catch (e: Exception) {
            sessionStarted.set(false)
            Log.e(TAG, "Falha crítica ao iniciar arquivo de log: ${e.message}")
        }
    }

    @Synchronized
    fun log(message: String) {
        val now = Date()
        val timestamp = dateFormat.format(now)
        val formattedLine = "[$timestamp] $message\n"
        val displayLine = "[${liveDateFormat.format(now)}] $message"

        // Atualiza o stream em tempo real da interface
        val updated = (_liveLines.value + displayLine).let { list ->
            if (list.size > MAX_LIVE_LINES) list.takeLast(MAX_LIVE_LINES) else list
        }
        _liveLines.value = updated

        // Escreve no Logcat
        Log.d(TAG, message)

        // Escreve no arquivo de texto local
        try {
            logFile?.let { file ->
                FileWriter(file, true).use { writer ->
                    writer.append(formattedLine)
                }
            }
        } catch (_: Exception) {
        }
    }

    fun writeLogToDownloads(context: Context, message: String) {
        writeLinesToDownloads(context, listOf(message))
    }

    private fun writeLinesToDownloads(context: Context, messages: List<String>) {
        if (messages.isEmpty()) return
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date())
        val sb = StringBuilder(messages.size * 96)
        for (msg in messages) {
            log(msg)
            sb.append('[').append(timestamp).append("] ").append(msg).append('\n')
        }
        val payload = sb.toString().toByteArray(Charsets.UTF_8)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val projection = arrayOf(MediaStore.Downloads._ID)
                val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
                val selectionArgs = arrayOf(DOWNLOADS_LOG_FILE_NAME)

                val existingUri = resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                        ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                    } else {
                        null
                    }
                }

                val targetUri = existingUri ?: run {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, DOWNLOADS_LOG_FILE_NAME)
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                }

                if (targetUri != null) {
                    resolver.openOutputStream(targetUri, "wa")?.use { out ->
                        out.write(payload)
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                val outFile = File(downloadsDir, DOWNLOADS_LOG_FILE_NAME)
                outFile.appendBytes(payload)
            }
        } catch (_: Exception) {
            // Evita falhar a operação principal caso não consiga gravar em Downloads
        }
    }

    fun getLogContent(): String {
        return try {
            logFile?.takeIf { it.exists() }?.readText() ?: "Arquivo de log ainda não possui dados."
        } catch (e: Exception) {
            "Erro ao ler log: ${e.message}"
        }
    }

    @Synchronized
    fun clearLog() {
        try {
            _liveLines.value = emptyList()
            logFile?.writeText("")
            log("=== LOG REINICIADO ===")
        } catch (_: Exception) {
        }
    }

    fun getLogPath(): String {
        return logFile?.absolutePath ?: "Indisponível"
    }
}
