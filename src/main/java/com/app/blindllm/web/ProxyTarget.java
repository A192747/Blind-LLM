package com.app.blindllm.web;

import java.net.URI;

/**
 * A parsed proxy target: the upstream URL plus the parts needed by compatibility
 * handlers. Kept out of {@link ProxyController} so other handlers can use it.
 */
record ProxyTarget(URI uri, String safeValue, String scheme, String host, String path) {

    boolean isLocal() {
        String hostWithoutPort = host;
        int colon = host.lastIndexOf(':');
        if (colon > 0) {
            hostWithoutPort = host.substring(0, colon);
        }
        return hostWithoutPort.equalsIgnoreCase("localhost")
                || hostWithoutPort.equals("127.0.0.1");
    }

    String baseUrl() {
        return scheme + "://" + host;
    }
}
