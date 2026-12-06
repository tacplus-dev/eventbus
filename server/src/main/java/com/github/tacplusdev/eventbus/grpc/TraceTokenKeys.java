// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import com.github.tacplusdev.eventbus.model.chassis.grpcserver.Authorizer;
import com.github.tacplusdev.eventbus.model.chassis.jwk.ImmutableJwk;
import com.github.tacplusdev.eventbus.model.types.sys.jwk.JwkOuterClass;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The kernel's JWKS, the keys a trace token verifies against (#63): fed by the
 * same generated JWK view watch the Authorizer runs ({@link Authorizer#remoteSource}),
 * since the Authorizer's own key cache is not reachable from handler code.
 * Empty until the first view arrives, so every token is refused until then.
 */
public final class TraceTokenKeys implements Authorizer.JwkSink, Function<String, ImmutableJwk> {

    private static final Logger logger = LoggerFactory.getLogger(TraceTokenKeys.class);

    private volatile Map<String, ImmutableJwk> keys = Map.of();

    @Override
    public void update(Map<String, JwkOuterClass.Jwk> entries) {
        Map<String, ImmutableJwk> next = new ConcurrentHashMap<>();
        for (Map.Entry<String, JwkOuterClass.Jwk> entry : entries.entrySet()) {
            try {
                next.put(entry.getKey(), ImmutableJwk.from(entry.getValue()));
            } catch (Exception e) {
                logger.warn("Skipping invalid JWK for trace tokens: kid={}", entry.getKey());
            }
        }
        keys = next;
    }

    /** The key of a kid, or null. */
    @Override
    public ImmutableJwk apply(String kid) {
        return kid == null ? null : keys.get(kid);
    }
}
