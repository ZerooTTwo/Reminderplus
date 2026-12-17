package com.ybhgl.reminder.util

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.ybhgl.reminder.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 崩溃日志管理：
 * - [install] 接管未捕获异常，在进程退出前把设备信息与完整堆栈写入应用私有目录；
 * - 用户可在「设置 → 关于 → 导出崩溃日志」把日志保存为文本文件或分享给开发者；
 * - 日志只保存在本机，不会自动上传；最多保留最近 [MAX_LOG_COUNT] 条。
 */
object CrashLogManager {
    private const val LOG_DIR_NAME = "crash_logs"
    private const val EXPORT_DIR_NAME = "crash_logs"
    private const val LOG_PREFIX = "crash-"
    private const val LOG_SUFFIX = ".log"
    private const val MAX_LOG_COUNT = 20
    private const val FILE_TIME_PATTERN = "yyyyMMdd-HHmmss-SSS"
    private const val EXPORT_TIME_PATTERN = "yyyyMMdd-HHmmss"
    private const val DISPLAY_TIME_PATTERN = "yyyy-MM-dd HH:mm:ss.SSS Z"

    private val installed = AtomicBoolean(false)

    /**
     * 在 Application.onCreate() 中尽早调用。
     * 写入完成后交还给原来的处理器（通常是系统默认处理器），不吞掉系统原生崩溃流程。
     */
    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                synchronized(this) {
                    writeCrashLog(appContext, thread, throwable)
                }
            } catch (_: Throwable) {
                // 记录日志失败不能影响系统原有的崩溃处理流程
            }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    private fun crashDir(context: Context): File = File(context.filesDir, LOG_DIR_NAME)

    private fun writeCrashLog(context: Context, thread: Thread, throwable: Throwable) {
        val dir = crashDir(context)
        if (!dir.exists() && !dir.mkdirs()) return

        val now = Date()
        val timeTag = SimpleDateFormat(FILE_TIME_PATTERN, Locale.US).format(now)
        var file = File(dir, "$LOG_PREFIX$timeTag$LOG_SUFFIX")
        var index = 1
        while (file.exists()) {
            file = File(dir, "$LOG_PREFIX$timeTag-$index$LOG_SUFFIX")
            index++
        }

        val stackTrace = StringWriter().also { writer ->
            PrintWriter(writer).use { printer -> throwable.printStackTrace(printer) }
        }.toString()

        val report = buildString {
            appendLine("==== Reminder+ 崩溃日志 ====")
            appendLine("崩溃时间: ${SimpleDateFormat(DISPLAY_TIME_PATTERN, Locale.US).format(now)}")
            appendLine("应用版本: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            appendLine("进程: ${context.packageName}")
            appendLine("线程: ${thread.name} (id=${thread.id})")
            appendLine()
            appendLine("==== 异常堆栈 ====")
            append(stackTrace)
            if (!stackTrace.endsWith("\n")) appendLine()
        }
        file.writeText(report, Charsets.UTF_8)
        pruneOldLogs(dir)
    }

    private fun pruneOldLogs(dir: File) {
        val logs = listLogFiles(dir).sortedByDescending { it.name }
        logs.drop(MAX_LOG_COUNT).forEach { old ->
            runCatching { old.delete() }
        }
    }

    private fun listLogFiles(dir: File): List<File> {
        return dir.listFiles { candidate ->
            candidate.isFile && candidate.name.startsWith(LOG_PREFIX) && candidate.name.endsWith(LOG_SUFFIX)
        }?.toList() ?: emptyList()
    }

    /** 返回所有已保存的崩溃日志，最新的在前。 */
    fun getCrashLogs(context: Context): List<File> {
        val dir = crashDir(context.applicationContext)
        return listLogFiles(dir).sortedByDescending { it.name }
    }

    /** 用于系统「保存文件」界面预填的文件名。 */
    fun suggestedExportFileName(): String {
        val timeTag = SimpleDateFormat(EXPORT_TIME_PATTERN, Locale.US).format(Date())
        return "Reminder-crash-logs-$timeTag.txt"
    }

    /** 把当前所有崩溃日志（最新的在前）合并成一份可读文本。 */
    fun buildExportText(context: Context): String {
        val appContext = context.applicationContext
        val logs = getCrashLogs(appContext)
        val exportedAt = SimpleDateFormat(DISPLAY_TIME_PATTERN, Locale.US).format(Date())
        return buildString {
            appendLine("Reminder+ 崩溃日志导出")
            appendLine("导出时间: $exportedAt")
            appendLine("日志条数: ${logs.size}")
            appendLine("说明: 以下内容由用户手动导出，仅包含崩溃堆栈、应用版本与设备信息。")
            logs.forEachIndexed { index, file ->
                appendLine()
                appendLine("==================== 第 ${index + 1} 条 / 共 ${logs.size} 条（${file.name}） ====================")
                val content = runCatching { file.readText(Charsets.UTF_8) }
                    .getOrElse { "（读取失败: ${it.javaClass.simpleName}）" }
                appendLine(content.trimEnd())
            }
        }
    }

    /** 通过系统保存（SAF）把崩溃日志写入用户选择的位置。 */
    fun writeExportToUri(context: Context, uri: Uri): Boolean {
        return try {
            val bytes = buildExportText(context).toByteArray(Charsets.UTF_8)
            val stream = context.contentResolver.openOutputStream(uri, "wt") ?: return false
            stream.use { output ->
                output.write(bytes)
                output.flush()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 在缓存目录生成导出文件，并调起系统分享面板。
     * 只通过 FileProvider 临时授予读取权限，文件不会暴露给其他应用直接访问。
     */
    fun shareCrashLogs(context: Context): Boolean {
        return try {
            val appContext = context.applicationContext
            val exportDir = File(appContext.cacheDir, EXPORT_DIR_NAME)
            if (!exportDir.exists() && !exportDir.mkdirs()) return false
            // 只清理本功能专用的缓存子目录，避免历史导出文件越积越多
            exportDir.listFiles()?.forEach { cached ->
                if (cached.isFile) cached.delete()
            }
            val exportFile = File(exportDir, suggestedExportFileName())
            exportFile.writeText(buildExportText(appContext), Charsets.UTF_8)

            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.provider",
                exportFile
            )
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Reminder+ 崩溃日志")
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(appContext.contentResolver, "crash_logs", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, "分享崩溃日志").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(chooser)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
