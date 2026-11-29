package com.tonyodev.fetch2fileserver.provider

import com.tonyodev.fetch2core.FileResource

interface FileResourceProvider {

    val id: String

    fun execute()

    fun interrupt()

    /**
     * Ends the connection without corrupting a transfer: an idle connection closes now, one that is sending
     * a file or catalog finishes it first. Used by a non-forced shutDown.
     * */
    fun finishAndClose() {
        interrupt()
    }

    fun isServingFileResource(fileResource: FileResource): Boolean

}