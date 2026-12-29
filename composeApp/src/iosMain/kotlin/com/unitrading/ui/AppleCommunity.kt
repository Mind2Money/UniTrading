package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.unitrading.app.TradingRuntime
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

private data class AppleSession(val generation:Long=0,val user:String="",val token:String="")

/** Session-only community access. No broker credentials, layout sync or persistent password. */
private class AppleCommunity {
    val active=MutableStateFlow(AppleSession())
    private val http=HttpClient(Darwin) {
        followRedirects=false
        install(HttpTimeout) { requestTimeoutMillis=35000 }
    }
    private val base="https://unitrading.online/ut/v1/"
    private suspend fun bytes(response:HttpResponse):ByteArray {
        if(response.status.value!=200)throw PineHttpError(response.status.value)
        val max=8*1024*1024
        require((response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0)<=max)
        return response.body<ByteArray>().also { require(it.size<=max) }
    }
    val pine=CommunityPine({active.value.let { it.generation.takeIf { _ -> it.token.isNotEmpty() } }}) { epoch,op,data ->
        val session=active.value
        if(epoch!=session.generation || session.token.isBlank())throw PineHttpError(401)
        require(op in setOf("pine-social","pine-media","pine-index","pine-publish","pine-get","pine-delete"))
        val response=http.post(base+op){
            bearerAuth(session.token)
            contentType(ContentType.Application.OctetStream)
            setBody(data)
        }
        if(response.status.value==401)active.compareAndSet(session,AppleSession(epoch+1))
        val raw=bytes(response)
        val url=if(op=="pine-media" && raw.size in 10..8192)raw.decodeToString() else ""
        if(url.startsWith("https://"))bytes(http.get(url)) else raw
    }
    suspend fun login(name:String,password:String,newPassword:String?):Boolean {
        val form=listOf("name" to name.trim(),"password" to password,"platform" to "ios")+
            listOfNotNull(newPassword?.let{"new_password" to it})
        val response=http.post(base+if(newPassword==null)"login" else "activate"){
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(form.formUrlEncode())
        }
        val value=bytes(response).decodeToString()
        if(value=="CHANGE_REQUIRED")return false
        require(value.matches(Regex("[A-Za-z0-9_-]{43}")))
        active.value=AppleSession(active.value.generation+1,name.trim().lowercase(),value)
        return true
    }
    suspend fun logout() {
        val current=active.value
        active.value=AppleSession(current.generation+1)
        bytes(http.post(base+"logout"){bearerAuth(current.token)})
    }
    fun close(){http.close()}
}

@Composable
internal fun AppleCommunityHost(runtime:TradingRuntime,content:@Composable ()->Unit) {
    val client=remember(runtime){AppleCommunity()}
    var show by remember{mutableStateOf(false)}
    val actions=remember(client){
        CommunityActions({show=true},{show=true}).apply {
            socialOnly=true
            authorName={client.active.value.user}
            pine=client.pine
        }
    }
    DisposableEffect(client){onDispose{client.close()}}
    CompositionLocalProvider(LocalCommunity provides actions){content()}
    if(!show)return
    val session by client.active.collectAsState()
    val theme by runtime.theme.settings.collectAsState()
    val scope=rememberCoroutineScope()
    var user by remember{mutableStateOf("")}
    var password by remember{mutableStateOf("")}
    var replace by remember{mutableStateOf(false)}
    var next by remember{mutableStateOf("")}
    var status by remember{mutableStateOf("")}
    var busy by remember{mutableStateOf(false)}
    TradingTheme(theme) {
        FeedDialog("社区账户",{if(!busy)show=false}){
            if(session.token.isNotEmpty())WideLabel("@"+session.user,bold=true)
            else {
                OutlinedTextField(user,{user=it.take(32)},Modifier.fillMaxWidth(),enabled=!busy&&!replace,
                    label={Text("社区用户名")},singleLine=true)
                OutlinedTextField(password,{password=it.take(128)},Modifier.fillMaxWidth(),enabled=!busy,
                    label={Text("社区密码")},singleLine=true,visualTransformation=PasswordVisualTransformation(),
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password))
                if(replace)OutlinedTextField(next,{next=it.take(128)},Modifier.fillMaxWidth(),enabled=!busy,
                    label={Text("设置新密码，至少 12 位")},singleLine=true,visualTransformation=PasswordVisualTransformation(),
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password))
            }
            if(status.isNotBlank())Text(status,color=TradingColors.Loss)
            Button({
                busy=true
                scope.launch {
                    try {
                        if(session.token.isNotEmpty()){ client.logout();show=false }
                        else if(client.login(user,password,if(replace)next else null))show=false
                        else { replace=true;status="首次登录需要设置新密码" }
                    } catch(e:CancellationException){ throw e }
                    catch(_:Exception){status=if(session.token.isEmpty())"登录失败，请检查社区账号、密码及网络" else "已在本机退出，请检查其他登录设备"}
                    finally{busy=false}
                }
            },enabled=!busy&&(session.token.isNotBlank() || user.isNotBlank()&&password.isNotBlank()&&(!replace||next.length>=12))){
                Text(if(session.token.isNotBlank())"退出社区" else if(replace)"激活并登录" else "登录社区")
            }
        }
    }
}
