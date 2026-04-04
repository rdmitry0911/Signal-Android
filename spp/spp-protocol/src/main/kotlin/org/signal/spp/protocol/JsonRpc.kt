package org.signal.spp.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * JSON-RPC 2.0 message types — wire-compatible with the Rust spp-protocol crate.
 */

const val JSONRPC_VERSION = "2.0"

@Serializable
data class JsonRpcRequest(
  val jsonrpc: String = JSONRPC_VERSION,
  val id: Long,
  val method: String,
  val params: JsonElement? = null
)

@Serializable
data class JsonRpcResponse(
  val jsonrpc: String = JSONRPC_VERSION,
  val id: Long,
  val result: JsonElement? = null,
  val error: RpcError? = null
) {
  val isSuccess: Boolean get() = error == null

  companion object {
    fun success(id: Long, result: JsonElement) = JsonRpcResponse(id = id, result = result)
    fun error(id: Long, code: Int, message: String) = JsonRpcResponse(id = id, error = RpcError(code, message))
  }
}

@Serializable
data class JsonRpcNotification(
  val jsonrpc: String = JSONRPC_VERSION,
  val method: String,
  val params: JsonElement? = null
)

@Serializable
data class RpcError(
  val code: Int,
  val message: String,
  val data: JsonElement? = null
)
