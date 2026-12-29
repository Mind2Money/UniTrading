package com.unitrading.license

import com.unitrading.*
import com.unitrading.app.*
import com.unitrading.chart.drawing.*
import com.unitrading.cloud.*
import java.io.*
import java.net.*
import java.util.Base64
import kotlinx.coroutines.runBlocking

/** Run only as an isolated JVM. All HTTPS requests end in a local Flask test client through stdin. */
fun main(args: Array<String>) = runBlocking {
    val backend = ProcessBuilder("python3",args.single(),"--bridge").redirectError(ProcessBuilder.Redirect.INHERIT).start()
    try {
        val output=backend.outputStream.bufferedWriter()
        val input=backend.inputStream.bufferedReader()
        var calls=0
        fun send(side:Int,body:ByteArray):Pair<Int,ByteArray> {
            calls++
            check(!body.decodeToString().contains("PRIVATE_DRAWING_TEXT"))
            output.write("$side "+Base64.getEncoder().encodeToString(body)+"\n")
            output.flush()
            val response=checkNotNull(input.readLine()).split(" ",limit=2)
            return response[0].toInt() to Base64.getDecoder().decode(response[1])
        }
        URL.setURLStreamHandlerFactory { proto ->
            if (proto!="https" && proto!="http") null else object:URLStreamHandler() {
                override fun openConnection(u:URL):URLConnection {
                    check(u.path=="/ut/v1/drawing-templates")
                    return object:HttpURLConnection(u) {
                        val payload=ByteArrayOutputStream()
                        val response by lazy { send(if (getRequestProperty("Authorization")=="Bearer phone-test") 1 else 0,payload.toByteArray()) }
                        override fun connect() {}
                        override fun disconnect() {}
                        override fun usingProxy()=false
                        override fun getOutputStream()=payload
                        override fun getInputStream()=ByteArrayInputStream(response.second)
                        override fun getResponseCode()=response.first
                        override fun getContentLengthLong()=response.second.size.toLong()
                    }
                }
            }
        }
        val data=MemorySnapshotStore()
        val store=DesktopWorkspaceSessionStore(data,data::delete)
        val win=checkNotNull(WindowsCommunity(TradingRuntime(store),store).actions.drawingTemplates)
        check(win.session()==null)
        Community.token="windows-test"
        val desktopEpoch=checkNotNull(win.session())
        val android=CommunityClient { op,_,body ->
            if (op=="login") "m".repeat(43).encodeToByteArray() else {
                check(op=="drawing-templates")
                CommunityHttp.post(op,"phone-test",body)
            }
        }
        android.authenticate("mock","offline")
        val phone=android.drawingTemplates
        val mobileEpoch=checkNotNull(phone.session())
        val tool=DrawingTool.FIB_RETRACEMENT
        val source=Drawing("test",tool, listOf(DrawingPoint(1000,112.5)),DrawingStyle("#114455",3f),
            levels=listOf(DrawingLevel(0.618,"#667788")),text="PRIVATE_DRAWING_TEXT")
        val preset=DrawingDefaults.of(source)
        val name="回撤 0.618"
        val saved=win.edit(desktopEpoch,tool,name,"",preset)
        check(phone.list(mobileEpoch,tool)==saved)
        val rev=saved.entries.single().revision
        val changed=phone.edit(mobileEpoch,tool,name,rev,preset.copy(style=preset.style.copy(width=4f)))
        check(win.list(desktopEpoch,tool)==changed)
        val conflict=runCatching { win.edit(desktopEpoch,tool,name,rev,null) }.exceptionOrNull()
        check((conflict as TemplateFailure).status==409)
        check(phone.edit(mobileEpoch,tool,name,changed.entries.single().revision,null).entries.isEmpty())
        check(win.list(desktopEpoch,tool).entries.isEmpty())
        check(calls==7)
        // Captions use the same account transport, in a separate revisioned collection.
        val device = CaptionLibrary(MemorySnapshotStore())
        val other = CaptionLibrary(MemorySnapshotStore())
        device.sync(win, desktopEpoch)
        val initial = checkNotNull(device.cloud(win, desktopEpoch))
        check(initial.book.items.isEmpty())
        val pair = CaptionBook(listOf(
            CaptionTemplate("PDH", "PDH {{price}}", "#ff0022", 2, 10, favorite = true),
            CaptionTemplate("PDL", "{{symbol}} PDL", "#229988", 8)))
        device.sync(win, desktopEpoch, initial, pair)
        val savedCaptions = checkNotNull(device.cloud(win, desktopEpoch))
        other.restorePins(phone, mobileEpoch)
        val afterRestoring = calls
        other.restorePins(phone, mobileEpoch)
        check(calls == afterRestoring)
        val remote = checkNotNull(other.cloud(phone, mobileEpoch))
        check(remote.book == pair)
        val reordered = pair.move(1, 0)
        other.sync(phone, mobileEpoch, remote, reordered)
        val stale = runCatching { device.sync(win, desktopEpoch, savedCaptions, pair.remove(0)) }.exceptionOrNull()
        check((stale as TemplateFailure).status == 409)
        device.sync(win, desktopEpoch)
        check(device.cloud(win, desktopEpoch)?.book == reordered)
        check(win.list(desktopEpoch, tool).entries.isEmpty())
        val beforeLogout = calls
        android.clear()
        check(runCatching { phone.list(mobileEpoch,tool) }.isFailure && calls == beforeLogout)
        check(other.cloud(phone, mobileEpoch) == null)
        println("PASS Windows -> Flask/SQLite -> Android -> Windows, private styles and captions, stale writes blocked. $calls mock sends.")
    } finally { backend.destroy() }
}
