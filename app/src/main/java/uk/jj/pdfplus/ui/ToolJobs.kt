package uk.jj.pdfplus.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import uk.jj.pdfplus.App
import uk.jj.pdfplus.MainActivity
import uk.jj.pdfplus.data.Library
import uk.jj.pdfplus.pdf.NeedsPassword
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal class ToolResult(val files: List<File>, val message: String, val mime: String = "application/pdf")

internal object ToolJobs {
    var busy by mutableStateOf<String?>(null)
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var result by mutableStateOf<ToolResult?>(null)
    private var staging: File? = null
    val outputDirectory: File get() = checkNotNull(staging)
    private val cancel = AtomicBoolean(false)
    fun requestCancel() { cancel.set(true) }
    fun checkpoint() { if (busy != null && cancel.get()) throw CancellationException("Operation cancelled") }

    fun run(label: String, work: suspend ((Int, Int) -> Unit) -> ToolResult) {
        if (busy != null) return
        val app = App.instance
        busy = label; progress = 0f; cancel.set(false)
        val service = Intent(app, PdfTaskService::class.java)
        runCatching { app.startForegroundService(service) }
        app.scope.launch {
            try {
                val root = App.outputDir()
                val stage = java.nio.file.Files.createTempDirectory(root.toPath(), ".pdfplus-job-").toFile()
                staging = stage
                File(stage, ".pdfplus-incomplete").createNewFile()
                val output = work { done, total ->
                    checkpoint()
                    progress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                }
                checkpoint()
                val published = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val transferred = mutableMapOf<File, File>()
                    val files = mutableListOf<File>()
                    for (entry in output.files) {
                        val relative = entry.relativeTo(stage)
                        check(!relative.path.startsWith(".."))
                        val top = File(stage, relative.path.substringBefore(File.separatorChar))
                        val destination = transferred.getOrPut(top) {
                            check(entry.isFile) { "The output file is missing" }
                            val target = Library.uniqueFile(root, top.name)
                            java.nio.file.Files.move(top.toPath(), target.toPath())
                            target
                        }
                        files.add(if (entry == top) destination else File(destination, entry.relativeTo(top).path))
                    }
                    files
                }
                published.filter { it.extension.equals("pdf", true) }.forEach { Library.register(it) }
                result = ToolResult(published, output.message, output.mime)
            } catch (_: CancellationException) { result = ToolResult(emptyList(), "Operation cancelled before export.") }
            catch (e: Exception) { result = ToolResult(emptyList(), if (e is NeedsPassword) "The PDF password no longer matches this file. Select the current copy and try again." else e.message ?: "Could not finish the operation.") }
            finally { val directory = staging; staging = null; kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { directory?.deleteRecursively() }; busy = null; app.stopService(service) }
        }
    }
}

class PdfTaskService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = "pdf-tools"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channel, "PDF operations", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, PdfTaskService::class.java).setAction("cancel"), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, channel).setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(ToolJobs.busy ?: "PDF+").setContentText("Processing document").setOngoing(true)
            .setContentIntent(open).addAction(android.R.drawable.ic_delete, "Cancel", stop).build()
        startForeground(508, notification)
        if (intent?.action == "cancel") ToolJobs.requestCancel()
        if (ToolJobs.busy == null) stopSelf()
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int, fgsType: Int) { ToolJobs.requestCancel(); stopSelf(startId) }
}
