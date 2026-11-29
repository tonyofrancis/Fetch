package com.tonyodev.fetch2core.server

import android.os.Parcel
import android.os.Parcelable
import com.tonyodev.fetch2core.Extras
import org.json.JSONObject
import java.io.Serializable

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
            val json = JSONObject()
            json.put(FIELD_TYPE, type)
            json.put(FIELD_FILE_RESOURCE_ID, fileResourceId)
            json.put(FIELD_RANGE_START, rangeStart)
            json.put(FIELD_RANGE_END, rangeEnd)
            json.put(FIELD_AUTHORIZATION, authorization)
            json.put(FIELD_CLIENT, client)
            json.put(FIELD_EXTRAS, JSONObject(extras.toJSONString()))
            json.put(FIELD_PAGE, page)
            json.put(FIELD_SIZE, size)
            json.put(FIELD_PERSIST_CONNECTION, persistConnection)
            return json.toString()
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