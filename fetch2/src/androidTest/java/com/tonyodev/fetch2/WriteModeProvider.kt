package com.tonyodev.fetch2

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

class WriteModeProvider : ContentProvider() {
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val flags = when (mode) {
            "rw" -> {
                if (!File(context!!.cacheDir, uri.lastPathSegment!! + ".allow-rw").exists()) {
                    throw FileNotFoundException("Read/write mode disabled")
                }
                ParcelFileDescriptor.MODE_READ_WRITE
            }
            "r" -> ParcelFileDescriptor.MODE_READ_ONLY
            "w" -> ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_CREATE
            else -> throw FileNotFoundException("Provider only supports r and w")
        }
        return ParcelFileDescriptor.open(File(context!!.cacheDir, uri.lastPathSegment!!), flags)
    }
    override fun getType(uri: Uri) = "application/octet-stream"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
