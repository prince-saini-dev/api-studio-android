package cloud.apistudio

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import java.io.File
import java.io.FileNotFoundException

/** Lets the app the user shares a report to read that one PDF, and nothing else. Not exported. */
public class ApiStudioReportProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun file(uri: Uri): File {
        val name = uri.lastPathSegment.orEmpty()
        val context = context
        if (context == null || !REPORT_NAME.matches(name)) throw FileNotFoundException(uri.toString())
        return File(ReportSharing.directory(context), name)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Reports are read-only.")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val file = try { file(uri) } catch (_: FileNotFoundException) { null }
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(columns)
        if (file != null && file.exists()) {
            cursor.addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) file.name else if (it == OpenableColumns.SIZE) file.length() else null })
        }
        return cursor
    }

    override fun getType(uri: Uri): String = "application/pdf"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0

    private companion object {
        val REPORT_NAME = Regex("api_studio_report_\\d{8}_\\d{6}\\.pdf")
    }
}

internal object ReportSharing {
    private const val KEEP_FILES = 3

    fun directory(context: Context) = File(context.cacheDir, "apistudio_reports")

    /** Asks what went wrong, then shares. */
    fun ask(activity: Activity) {
        val input = EditText(activity).apply {
            hint = "What went wrong?"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 3
        }
        val space = (20 * activity.resources.displayMetrics.density).toInt()
        AlertDialog.Builder(activity)
            .setTitle("Report a problem")
            .setMessage("The report includes your recent screens, taps and app requests.")
            .setView(FrameLayout(activity).apply { setPadding(space, 0, space, 0); addView(input) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Send") { _, _ -> share(activity, ReportOptions(note = input.text.toString())) }
            .show()
    }

    /** Builds the PDF in the background, then opens the share sheet. */
    fun share(activity: Activity, options: ReportOptions) {
        Toast.makeText(activity, "Preparing report…", Toast.LENGTH_SHORT).show()
        Thread({
            val uri = try {
                val report = ApiStudio.buildSupportReport(options)
                val directory = directory(activity).apply { mkdirs() }
                directory.listFiles()?.sortedByDescending { it.name }?.drop(KEEP_FILES - 1)?.forEach { it.delete() }
                File(directory, report.fileName).writeBytes(report.pdf)
                Uri.parse("content://${activity.packageName}.apistudio.reports/${report.fileName}")
            } catch (error: Throwable) {
                ApiStudio.client?.debug("Could not build the report: $error")
                null
            }
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                try {
                    activity.startActivity(Intent.createChooser(intent(checkNotNull(uri)), null))
                } catch (_: Exception) {
                    Toast.makeText(activity, "The report could not be made.", Toast.LENGTH_LONG).show()
                }
            }
        }, "ApiStudio-report").start()
    }

    private fun intent(uri: Uri) = Intent(Intent.ACTION_SEND).apply {
        type = "application/pdf"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
