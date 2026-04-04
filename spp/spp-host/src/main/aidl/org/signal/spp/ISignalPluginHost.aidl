package org.signal.spp;

import org.signal.spp.IPluginCallback;

/**
 * Signal Plugin Host — implemented by Rinq, called by plugins.
 * Carries JSON-RPC 2.0 messages identical to the desktop wire format.
 */
interface ISignalPluginHost {
    /** Synchronous signal/* call — plugin sends request, host returns response. */
    String sendMessage(String jsonRpcMessage);

    /** Async signal/* call — response delivered via callback. */
    oneway void sendAsync(String jsonRpcMessage, IPluginCallback callback);
}
