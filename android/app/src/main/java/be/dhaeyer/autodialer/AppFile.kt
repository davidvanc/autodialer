package be.dhaeyer.autodialer

import android.app.Activity
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Geeft de app zelf door als bestand, om ze met Quick Share op een andere gsm te zetten.
 * Alleen de app: de nummers en de instellingen staan er niet in.
 */
class AppFile : ContentProvider() {

    private val apk get() = File(context!!.applicationInfo.sourceDir)

    override fun onCreate() = true

    override fun getType(uri: Uri) = TYPE

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("alleen lezen")
        return ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** De andere app vraagt hiermee de naam en de grootte. */
    override fun query(
        uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?,
    ): Cursor {
        val known = mapOf(OpenableColumns.DISPLAY_NAME to NAME, OpenableColumns.SIZE to apk.length())
        val columns = (projection?.filter { it in known } ?: known.keys).toList()
        return MatrixCursor(columns.toTypedArray()).apply { addRow(columns.map { known[it] }) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, where: String?, args: Array<String>?) = 0

    companion object {
        private const val NAME = "Autodialer.apk"
        private const val TYPE = "application/vnd.android.package-archive"

        /** Opent het deelscherm van Android, met Quick Share erin. */
        fun share(activity: Activity) {
            val uri = Uri.parse("content://${activity.packageName}.app/$NAME")
            val send = Intent(Intent.ACTION_SEND)
                .setType(TYPE)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(NAME, uri)
            activity.startActivity(Intent.createChooser(send, null))
        }
    }
}
