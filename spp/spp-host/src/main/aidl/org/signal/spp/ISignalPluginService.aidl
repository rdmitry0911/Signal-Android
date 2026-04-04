package org.signal.spp;

/**
 * Signal Plugin Service — implemented by plugins, called by Rinq host.
 * Carries JSON-RPC 2.0 messages for plugin/* method dispatch.
 */
interface ISignalPluginService {
    /** Synchronous plugin/* call — host sends request, plugin returns response. */
    String handleMessage(String jsonRpcMessage);

    /** Fire-and-forget notification from host to plugin. */
    oneway void handleNotification(String jsonRpcMessage);
}
