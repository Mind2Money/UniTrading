package com.unitrading.cloud

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Never send a community credential to the object store or follow an HTTP redirect. */
internal fun resolveMedia(op:String, bytes:ByteArray):ByteArray {
    if(op!="pine-media" || bytes.size !in 10..8192 || bytes[0]!=104.toByte())return bytes
    val url=bytes.decodeToString()
    if(!url.startsWith("https://")) return bytes
    val connection=URL(url).openConnection() as HttpURLConnection
    try {
        connection.instanceFollowRedirects=false
        connection.connectTimeout=9000
        connection.readTimeout=20000
        connection.useCaches=false
        val max=4*1024*1024
        check(connection.responseCode==200 && connection.contentLengthLong<=max)
        return connection.inputStream.use { input ->
            val buffer=ByteArray(16384)
            val sink=ByteArrayOutputStream()
            while(true) {
                val count=input.read(buffer)
                if(count<0)break
                require(sink.size()+count<=max)
                sink.write(buffer,0,count)
            }
            sink.toByteArray()
        }
    } finally { connection.disconnect() }
}
