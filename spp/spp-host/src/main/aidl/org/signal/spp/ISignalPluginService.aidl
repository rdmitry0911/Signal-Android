package org.signal.spp;

import org.signal.spp.ISignalPluginHost;

/**
 * Signal Plugin Service — implemented by plugins, called by Rinq host.
 * Carries JSON-RPC 2.0 messages for plugin/* method dispatch.
 */
interface ISignalPluginService {
    /** Synchronous plugin/* call — host sends request, plugin returns response. */
    String handleMessage(String jsonRpcMessage);

    /** Fire-and-forget notification from host to plugin. */
    oneway void handleNotification(String jsonRpcMessage);

    /**
     * One-time delivery of the host's signal/* binder. The host calls this
     * once after bindService completes; the plugin should retain the binder
     * to make signal/* JSON-RPC requests back into the donor.
     *
     * Forward-compatibility: this is the LAST method in the interface so
     * AIDL transaction codes for handleMessage/handleNotification stay
     * stable. Old plugins that haven't been recompiled against this AIDL
     * version will throw RemoteException UNKNOWN_TRANSACTION when the host
     * invokes attachHost; the host swallows it and the plugin continues to
     * function for donor->plugin calls only (just without signal/* access).
     */
    oneway void attachHost(ISignalPluginHost host);
}
