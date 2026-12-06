// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import com.github.tacplusdev.eventbus.model.s2sm.internal.grpc.clients.services.kernel.MintGrpcClient;
import com.github.tacplusdev.eventbus.model.types.services.kernel.Kernel;
import com.github.tacplusdev.eventbus.model.types.sys.errors.ProtoException;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The kernel's watch decision and audit, through the generated kernel S2S
 * client: kernel.Mint/AuthorizeTraceWatch (kernel#113, eventbus#63).
 *
 * The kernel's refusals pass through as it gave them: UNAUTHENTICATED for a
 * token that does not verify, PERMISSION_DENIED for a watcher holding no trace
 * role that covers its scope. Anything else (the kernel unreachable or slow,
 * no client, eventbus's own credential failing, any other code) is
 * UNAVAILABLE: without the kernel's answer there is neither a role decision
 * nor an audit, and a watch needs both.
 */
public final class KernelTraceWatchAuthorizer implements WatchTraceHandler.TraceWatchAuthorizer {

    private static final Logger logger = LoggerFactory.getLogger(KernelTraceWatchAuthorizer.class);

    /** How long a watch waits for the kernel's answer. */
    static final long TIMEOUT_SECONDS = 10;

    private final Supplier<MintGrpcClient> mint;

    /** @param mint the generated kernel.Mint client (the service manager's), resolved on each call */
    public KernelTraceWatchAuthorizer(Supplier<MintGrpcClient> mint) {
        this.mint = mint;
    }

    @Override
    public WatchTraceHandler.WatchGrant authorize(String traceToken, String watcher, String watcherTid,
                                                  String traceId) throws ProtoException {
        Kernel.AuthorizeTraceWatchRequest request = Kernel.AuthorizeTraceWatchRequest.newBuilder()
                .setTraceToken(traceToken)
                .setWatcher(watcher)
                .setWatcherTid(watcherTid)
                // The watch request's own trace_id (tacplus-dev/looper#51).
                .setTraceId(traceId)
                .build();
        Kernel.AuthorizeTraceWatchResponse response;
        try {
            MintGrpcClient client = mint.get();
            if (client == null) {
                throw new IllegalStateException("no kernel client");
            }
            response = client.withTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).authorizeTraceWatch(request);
        } catch (ProtoException e) {
            if (fromKernel(e) && (e.getCode() == ProtoException.UNAUTHENTICATED
                    || e.getCode() == ProtoException.PERMISSION_DENIED)) {
                throw e;
            }
            throw unavailable(e);
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
        return new WatchTraceHandler.WatchGrant(response.getTraceId(), response.getScope(), response.getExp(),
                response.getRole());
    }

    /** A refusal the kernel answered with, not one the client made up before or without asking it. */
    private static boolean fromKernel(ProtoException e) {
        return e.getCause() instanceof StatusRuntimeException;
    }

    private static ProtoException unavailable(RuntimeException e) {
        // The code and the class only: a message may quote the request.
        logger.warn("Trace watch: no answer from the kernel's AuthorizeTraceWatch ({}{})",
                e.getClass().getSimpleName(), e instanceof ProtoException p ? ", code " + p.getCode() : "");
        return new ProtoException(ProtoException.UNAVAILABLE, "trace watch: the kernel is not available");
    }
}
