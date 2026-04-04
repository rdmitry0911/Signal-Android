package org.signal.spp.host

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.signal.spp.IPluginCallback
import org.signal.spp.ISignalPluginHost
import org.signal.spp.protocol.JsonRpcRequest
import org.signal.spp.protocol.JsonRpcResponse
import org.signal.spp.protocol.RpcError

/**
 * AIDL binder that plugins call for signal methods.
 * Deserializes JSON-RPC, dispatches to SignalHandlers, returns JSON-RPC response.
 */
class PluginHostBinder(
  private val handlers: SignalHandlers,
  private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)
) : ISignalPluginHost.Stub() {

  companion object {
    private const val TAG = "PluginHostBinder"
  }

  override fun sendMessage(jsonRpcMessage: String): String {
    return try {
      val request = Json.decodeFromString<JsonRpcRequest>(jsonRpcMessage)
      Log.d(TAG, "signal/${request.method} id=${request.id}")

      val result = runBlocking(Dispatchers.IO) {
        handlers.handle(request.method, request.params)
      }

      Json.encodeToString(JsonRpcResponse.success(request.id, result))
    } catch (e: Exception) {
      Log.e(TAG, "Error handling message", e)
      try {
        val request = Json.decodeFromString<JsonRpcRequest>(jsonRpcMessage)
        Json.encodeToString(JsonRpcResponse.error(request.id, -32603, e.message ?: "Internal error"))
      } catch (_: Exception) {
        Json.encodeToString(JsonRpcResponse.error(0, -32700, "Parse error: ${e.message}"))
      }
    }
  }

  override fun sendAsync(jsonRpcMessage: String, callback: IPluginCallback?) {
    scope.launch {
      val response = sendMessage(jsonRpcMessage)
      try {
        callback?.onResponse(response)
      } catch (e: Exception) {
        Log.w(TAG, "Callback failed", e)
      }
    }
  }
}
