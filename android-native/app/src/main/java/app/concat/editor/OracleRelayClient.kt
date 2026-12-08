package app.concat.editor

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.io.ByteArrayOutputStream

internal class OracleRelayClient(private val app: ConcatApplication) {
    private val mutableStatus = MutableStateFlow("Disconnected")
    val status: StateFlow<String> = mutableStatus
    private var worker: Job? = null
    private val store = RelayConnectionStore(app)
    private val prefs = app.getSharedPreferences("concat_relay_connection", android.content.Context.MODE_PRIVATE)
    private val stored = MutableStateFlow(store.exists())
    val remembered: StateFlow<Boolean> = stored
    private val mutablePaused = MutableStateFlow(prefs.getBoolean("paused", false))
    val paused: StateFlow<Boolean> = mutablePaused
    private class RelayHttpError(val code: Int) : java.io.IOException("HTTP $code")

    private fun setPaused(value: Boolean) {
        check(prefs.edit().putBoolean("paused",value).commit()) { "Unable to save connection preference" }
        mutablePaused.value=value
    }
    @Synchronized fun resumeSaved(manual: Boolean = false) {
        if(worker?.isActive == true || !store.exists()) return
        if(manual) {
            try { setPaused(false) } catch (_: Exception) { mutableStatus.value="Could not save connection preference"; return }
        } else if(mutablePaused.value) return
        if(manual) {
            if(!prefs.edit().putBoolean("all_access_consent_v1",true).commit()) {
                mutableStatus.value="Could not save connection consent"; return
            }
        } else if(!prefs.getBoolean("all_access_consent_v1",false)) {
            mutableStatus.value="Confirm the new connection permissions in Settings"
            return
        }
        mutableStatus.value="Restoring saved connection"
        worker=app.scope.launch(Dispatchers.IO) {
            var saved: Pair<String,String>? = null
            for(attempt in 1..3) {
                ensureActive()
                try { saved=store.load(); if(saved!=null) break }
                catch(e: CancellationException) { throw e }
                catch(_: Exception) { }
                if(attempt<3) delay(1500)
            }
            ensureActive()
            if(saved==null) {
                mutableStatus.value="Saved connection unavailable; retry or enter token again"
                return@launch
            }
            // Restore the already encrypted record. Do not rewrite it on startup.
            connectLoop(saved.first,saved.second,true,true)
        }
    }

    @Synchronized fun start(endpoint: String, token: String, remember: Boolean = true) {
        if(worker?.isActive==true) return
        val secret=token.trim()
        if(secret.isEmpty() && store.exists()) { resumeSaved(true); return }
        val root=try {
            val uri=URI(endpoint.trim().trimEnd('/'))
            require(uri.scheme=="https" && uri.host!=null && uri.userInfo==null && uri.query==null && uri.fragment==null)
            require(secret.length in 43..256 && secret.matches(Regex("[A-Za-z0-9_-]+")))
            uri.toASCIIString()
        } catch(_: Exception) {
            mutableStatus.value="Enter a valid HTTPS relay URL and device token"; return
        }
        app.mcp.clearRelayPermissions()
        try {
            if(remember) store.save(root,secret) else store.clear()
            stored.value=store.exists()
            setPaused(false)
            check(prefs.edit().putBoolean("all_access_consent_v1",true).commit())
        } catch(_: Exception) {
            stored.value=store.exists()
            mutableStatus.value="Could not save connection; retry"
            return
        }
        mutableStatus.value="Connecting"
        worker=app.scope.launch(Dispatchers.IO) { connectLoop(root,secret,remember,false) }
    }
    @Synchronized private fun grantFor(context: kotlin.coroutines.CoroutineContext) {
        context.ensureActive()
        app.mcp.grantRelayPermissions()
    }

    private suspend fun connectLoop(root: String, token: String, remember: Boolean, restore: Boolean) {
        var checked=false
        var permissionsReady=false
        while(currentCoroutineContext().isActive) {
            try {
                if(!checked) {
                    // Old relays may not implement ping; long polling remains compatible.
                    try {
                        check(exchange(root,"/device/ping",token,null).optBoolean("ok"))
                        currentCoroutineContext().ensureActive()
                        if(!permissionsReady) {
                            grantFor(currentCoroutineContext())
                            permissionsReady=true
                        }
                        mutableStatus.value="Connected"
                    } catch(e: RelayHttpError) { if(e.code!=404) throw e }
                    checked=true
                }
                val poll=exchange(root,"/device/poll",token,null)
                currentCoroutineContext().ensureActive()
                if(!permissionsReady) {
                    grantFor(currentCoroutineContext())
                    permissionsReady=true
                }
                mutableStatus.value="Connected"
                val job=poll.optJSONObject("job") ?: continue
                val ticket=job.getString("ticket")
                require(ticket.matches(Regex("[0-9a-f]{32}")))
                val reply=app.mcp.relayRequest(job.getJSONObject("request"))
                currentCoroutineContext().ensureActive()
                try { exchange(root,"/device/result",token,JSONObject().put("ticket",ticket).put("reply",reply)) }
                catch(e: RelayHttpError) { if(e.code!=409) throw e } // expired request: never replay an edit
            } catch(e: CancellationException) { throw e }
            catch(e: RelayHttpError) {
                currentCoroutineContext().ensureActive()
                checked=false
                permissionsReady=false
                app.mcp.clearRelayPermissions()
                if(e.code==401 || e.code==403) {
                    app.mcp.clearRelayPermissions()
                    mutableStatus.value="Authentication rejected; check the device token"
                    return
                }
                mutableStatus.value="Relay HTTP "+e.code+"; reconnecting"
                delay(2000)
            } catch(e: Exception) {
                currentCoroutineContext().ensureActive()
                checked=false
                permissionsReady=false
                app.mcp.clearRelayPermissions()
                mutableStatus.value=when(e) {
                    is java.net.UnknownHostException -> "DNS unavailable; reconnecting"
                    is java.net.SocketTimeoutException -> "Connection timed out; reconnecting"
                    is javax.net.ssl.SSLException -> "TLS connection failed; reconnecting"
                    else -> "Connection failed; reconnecting"
                }
                delay(2000)
            }
        }
    }

    @Synchronized fun stop(forget: Boolean = false) {
        worker?.cancel()
        worker=null
        app.mcp.clearRelayPermissions()
        try {
            setPaused(true)
            if(forget) { store.clear(); prefs.edit().remove("all_access_consent_v1").commit() }
            stored.value=store.exists()
            mutableStatus.value=if(stored.value) "Disconnected (saved connection retained)" else "Disconnected"
        } catch(_: Exception) {
            stored.value=store.exists()
            mutableStatus.value="Disconnected; could not save preference"
        }
    }

    private fun exchange(root: String, path: String, token: String, body: JSONObject?): JSONObject {
        val connection = URL(root+path).openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8000
            connection.readTimeout = 25000
            connection.useCaches = false
            connection.setRequestProperty("Authorization","Bearer "+token)
            connection.setRequestProperty("Accept","application/json")
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                require(bytes.size <= 2*1024*1024)
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type","application/json")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val code=connection.responseCode
            if(code!=200) throw RelayHttpError(code)
            return connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    require(out.size()+n <= 2*1024*1024)
                    out.write(buf,0,n)
                }
                JSONObject(out.toString("UTF-8"))
            }
        } finally { connection.disconnect() }
    }
}
