package com.tonyodev.fetch2.helper

import com.tonyodev.fetch2.NetworkType
import org.junit.Assert.*
import org.junit.Test

class FileServerNetworkTest {
    @Test fun restrictedTransfersRespectTheActiveTransport() {
        for (type in listOf(NetworkType.WIFI_ONLY, NetworkType.UNMETERED)) {
            assertFalse(allowsDownloadTransport(true, type) { false })
            assertTrue(allowsDownloadTransport(true, type) { it == type })
        }
    }

    @Test fun unrestrictedLocalServerCanRunOffline() {
        assertTrue(allowsDownloadTransport(true, NetworkType.ALL) { false })
        assertFalse(allowsDownloadTransport(false, NetworkType.ALL) { false })
    }
}
