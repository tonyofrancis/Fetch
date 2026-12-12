package com.tonyodev.fetch2.fetch

class LiveSettings(val namespace: String) {

    private val lock = Any()

    @Volatile
    var didSanitizeDatabaseOnFirstEntry: Boolean = false

    /** True between freeze() and unfreeze(). Only those two may change it. */
    @Volatile
    var isQueueFrozen: Boolean = false

    /** The handler that froze the queue, so that closing it releases the freeze for the namespace. */
    @Volatile
    var queueFreezeOwner: Any? = null

    fun execute(func: (LiveSettings) -> Unit) {
        synchronized(lock) {
            func(this)
        }
    }

}