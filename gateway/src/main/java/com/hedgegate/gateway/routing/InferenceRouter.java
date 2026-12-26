package com.hedgegate.gateway.routing;

import com.hedgegate.gateway.provider.InferenceProvider;

public interface InferenceRouter {

    /**
     * Resolves which provider should handle the incoming inference request.
     *
     * @param requestedProviderId optional explicit provider identifier from client request
     * @return enabled {@link InferenceProvider} selected for execution
     */
    InferenceProvider selectProvider(String requestedProviderId);
}
