package com.tonyodev.fetch2core.server

import android.os.Parcel
import android.os.Parcelable
import com.tonyodev.fetch2core.Extras
import java.io.Serializable
import java.lang.StringBuilder

/**
 * Request object sent to the Fetch File Server as JSON.
 **/
data class FileRequest(val type: Int = TYPE_INVALID,
                       val fileResourceId: String = CATALOG_ID.toString(),
                       val rangeStart: Long = 0L,
                       val rangeEnd: Long = -1L,
                       val authorization: String = "",
                       val client: String = "",
                       val extras: Extras = Extras.emptyExtras,
                       val page: Int = 0,
                       val size: Int = 0,
                       val persistConnection: Boolean = true) : Parcelable, Serializable {

    val toJsonString: String
        get() {
            // Built with JSONObject so values are escaped. String concatenation broke on ids, tokens or
            // names containing quotes or backslashes.
            return org.json.JSONObject()
                    .put(FIELD_TYPE, type)
                    .put(FIELD_FILE_RESOURCE_ID, fileResourceId)
                    .put(FIELD_RANGE_START, rangeStart)
                    .put(FIELD_RANGE_END, rangeEnd)
                    .put(FIELD_AUTHORIZATION, authorization)
                    .put(FIELD_CLIENT, client)
                    .put(FIELD_EXTRAS, org.json.JSONObject(extras.toJSONString()))
                    .put(FIELD_PAGE, page)
                    .put(FIELD_SIZE, size)
                    .put(FIELD_PERSIST_CONNECTION, persistConnection)
                    .toString()
        }

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(type)
        dest.writeString(fileResourceId)
        dest.writeLong(rangeStart)
        dest.writeLong(rangeEnd)
        dest.writeString(authorization)
        dest.writeString(client)
        dest.writeSerializable(HashMap(extras.map))
        dest.writeInt(page)
        dest.writeInt(size)
        dest.writeInt(if (persistConnection) 1 else 0)
    }

    override fun describeContents(): Int {
        return 0
    }

    companion object CREATOR : Parcelable.Creator<FileRequest> {

        const val TYPE_INVALID = -1
        const val TYPE_PING = 0
        const val TYPE_FILE = 1
        const val TYPE_CATALOG = 2
        const val CATALOG_ID = -1L
        const val CATALOG_NAME = "Catalog.json"
        const val CATALOG_FILE = "/Catalog.json"
        const val FIELD_TYPE = "Type"
        const val FIELD_FILE_RESOURCE_ID = "FileResourceId"
        const val FIELD_RANGE_START = "Range-Start"
        const val FIELD_RANGE_END = "Range-End"
        const val FIELD_AUTHORIZATION = "Authorization"
        const val FIELD_CLIENT = "Client"
        const val FIELD_EXTRAS = "Extras"
        const val FIELD_PAGE = "Page"
        const val FIELD_SIZE = "Size"
        const val FIELD_PERSIST_CONNECTION = "Persist-Connection"

        @Suppress("UNCHECKED_CAST", "DEPRECATION")
        override fun createFromParcel(source: Parcel): FileRequest {
            return FileRequest(
                    type = source.readInt(),
                    fileResourceId = source.readString() ?: "",
                    rangeStart = source.readLong(),
                    rangeEnd = source.readLong(),
                    authorization = source.readString() ?: "",
                    client = source.readString() ?: "",
                    extras = Extras(source.readSerializable() as HashMap<String, String>),
                    page = source.readInt(),
                    size = source.readInt(),
                    persistConnection = source.readInt() == 1)
        }

        override fun newArray(size: Int): Array<FileRequest?> {
            return arrayOfNulls(size)
        }

    }

}