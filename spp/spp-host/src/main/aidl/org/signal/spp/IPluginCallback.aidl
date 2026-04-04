package org.signal.spp;

/** Callback for async plugin responses. */
oneway interface IPluginCallback {
    void onResponse(String jsonRpcMessage);
}
