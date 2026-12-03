// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import com.github.tacplusdev.eventbus.model.types.sys.trace.Trace;
import com.github.tacplusdev.eventbus.model.chassis.servicemanager.Caller;
import com.github.tacplusdev.eventbus.model.s2sm.internal.grpc.servers.services.eventbus.TraceSession;
import com.github.tacplusdev.eventbus.model.types.sys.errors.ProtoException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Implements the generated TraceSessionHandler interface for WatchTrace.
 *
 * WatchTrace opens a server-streaming trace session:
 * 1. Server generates a unique trace_id and sends it as the first TraceEvent:
 *    22 base64url characters, 128 bits from a CSPRNG (tacplus#265)
 * 2. Client attaches the trace_id to subsequent requests
 * 3. Services processing traced requests publish TraceEvents to the trace topic
 * 4. EventBus dispatches matching events to this stream via {@link #dispatch}
 * 5. On disconnect, the trace_id entry is cleaned up
 *
 * auth_disabled: true — the trace_id itself is the access credential, so it
 * is never logged: not on open, close or a failed send (#63).
 */
public class WatchTraceHandler implements TraceSession.TraceSessionHandler {

    private static final Logger logger = LoggerFactory.getLogger(WatchTraceHandler.class);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final ConcurrentHashMap<String, StreamObserver<Trace.TraceEvent>> traceStreams =
            new ConcurrentHashMap<>();

    /** A new trace id: 16 bytes from a CSPRNG, 22 base64url characters, no padding. */
    static String newTraceId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Dispatches a trace event to the active WatchTrace stream matching the trace_id.
     * Unknown trace_ids are silently dropped.
     */
    public void dispatch(Trace.TraceEvent event) {
        String traceId = event.getTraceId();
        if (traceId.isEmpty()) {
            return;
        }
        StreamObserver<Trace.TraceEvent> observer = traceStreams.get(traceId);
        if (observer != null) {
            try {
                synchronized (observer) {
                    observer.onNext(event);
                }
            } catch (Exception e) {
                // Neither the id nor the exception, whose message may quote the event.
                logger.debug("Trace stream send failed ({}), removing", e.getClass().getSimpleName());
                traceStreams.remove(traceId);
            }
        }
    }

    @Override
    public void subscribeTrace(Caller caller, StreamObserver<Trace.TraceEvent> responseObserver) throws ProtoException {
        String traceId = newTraceId();

        // Register cleanup on client disconnect
        if (responseObserver instanceof ServerCallStreamObserver) {
            ServerCallStreamObserver<Trace.TraceEvent> serverObserver =
                    (ServerCallStreamObserver<Trace.TraceEvent>) responseObserver;
            serverObserver.setOnCancelHandler(() -> {
                traceStreams.remove(traceId);
                logger.info("Trace stream closed (client cancelled)");
            });
        }

        traceStreams.put(traceId, responseObserver);
        logger.info("Trace stream opened");

        // First message: TraceEvent with only trace_id set (the "here's your trace_id" message)
        responseObserver.onNext(Trace.TraceEvent.newBuilder()
                .setTraceId(traceId)
                .build());
    }

    /** Returns the number of active trace streams (for diagnostics). */
    public int activeStreamCount() {
        return traceStreams.size();
    }

    /** Closes all active trace streams during shutdown. */
    public void shutdown() {
        traceStreams.forEach((traceId, observer) -> {
            try {
                synchronized (observer) {
                    observer.onCompleted();
                }
            } catch (Exception e) {
                // Stream already closed
            }
        });
        traceStreams.clear();
        logger.info("WatchTrace shutdown, all trace streams closed");
    }
}
