package com.tonyodev.fetch2core

import java.io.Closeable
import java.io.IOException

/**
 * Class that can be used to wrap an output Stream of file output resource.
 * */
abstract class OutputResourceWrapper : Closeable {

    /** Write bytes to resource
     * @param byteArray data
     * @param offSet write offset
     * @param length data length
     * */
    @Throws(IOException::class)
    abstract fun write(byteArray: ByteArray, offSet: Int = 0, length: Int = byteArray.size)

    /** Set write offset position
     * @param offset write offset position
     * */
    @Throws(IOException::class)
    abstract fun setWriteOffset(offset: Long)

    /** False when opening this writer can discard bytes from an earlier attempt. */
    open val preservesExistingBytes: Boolean get() = true

    /** Current size when the writer can inspect it. */
    open val length: Long get() = Long.MAX_VALUE

    /** True for writers that can shorten a previously opened destination. */
    open val supportsTruncation: Boolean get() = false

    /** Flush resource buffer*/
    @Throws(IOException::class)
    abstract fun flush()

    /**
     * Cuts the resource to [length] bytes. Fetch calls this when a download completes so that bytes left from
     * an older, longer file at the same path don't remain at the end. The default does nothing; override it
     * in custom wrappers that can truncate.
     * */
    @Throws(IOException::class)
    open fun truncate(length: Long) {
    }

}