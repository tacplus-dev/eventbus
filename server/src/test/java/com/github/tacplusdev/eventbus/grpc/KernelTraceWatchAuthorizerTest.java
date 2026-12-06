// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tacplusdev.eventbus.model.chassis.servicemanager.Caller;
import com.github.tacplusdev.eventbus.model.s2sm.internal.grpc.clients.services.kernel.MintGrpcClient;
import com.github.tacplusdev.eventbus.model.types.services.eventbus.Eventbus;
import com.github.tacplusdev.eventbus.model.types.services.kernel.Kernel;
import com.github.tacplusdev.eventbus.model.types.sys.errors.ProtoException;
import com.github.tacplusdev.eventbus.model.types.sys.trace.Trace;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WatchTrace asks the kernel (#63, kernel#113): SubscribeTrace calls
 * kernel.Mint/AuthorizeTraceWatch through the generated kernel client, on a
 * kernel serving it on a local port. A grant opens the watch under the
 * kernel's answer; the kernel's UNAUTHENTICATED and PERMISSION_DENIED pass
 * through; a kernel that cannot be reached, or answers otherwise, is
 * UNAVAILABLE; the call carries the watch request's trace_id (field 200);
 * neither the token nor a trace id is logged.
 */
class KernelTraceWatchAuthorizerTest {

    private static final String TENANT = "acme0001";
    private static final String SKIPPER = "spiffe://td/tenants/" + TENANT + "/services/skipper";

    private TraceTokenSigner signer;
    private long now;
    private ScheduledExecutorService expiry;
    private final List<ManagedChannel> channels = new ArrayList<>();
    private final List<String> secrets = Collections.synchronizedList(new ArrayList<>());
    private final List<Logger> loggers = new ArrayList<>();
    private final List<Level> savedLevels = new ArrayList<>();
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() throws Exception {
        signer = new TraceTokenSigner("kernel-1");
        now = System.currentTimeMillis() / 1000;
        expiry = Executors.newSingleThreadScheduledExecutor();
        appender = new ListAppender<>();
        appender.start();
        for (Class<?> c : new Class<?>[] {WatchTraceHandler.class, KernelTraceWatchAuthorizer.class}) {
            org.slf4j.Logger slf4j = LoggerFactory.getLogger(c);
            assertInstanceOf(Logger.class, slf4j, "the server logs through logback; this test reads its log lines there");
            Logger logger = (Logger) slf4j;
            loggers.add(logger);
            savedLevels.add(logger.getLevel());
            logger.setLevel(Level.DEBUG);
            logger.addAppender(appender);
        }
    }

    @AfterEach
    void tearDown() {
        for (int i = 0; i < loggers.size(); i++) {
            loggers.get(i).detachAppender(appender);
            loggers.get(i).setLevel(savedLevels.get(i));
        }
        channels.forEach(ManagedChannel::shutdownNow);
        expiry.shutdownNow();
        // Every test: no log line carries a token or a trace id it used.
        for (ILoggingEvent line : appender.list) {
            String text = line.getFormattedMessage()
                    + (line.getThrowableProxy() == null ? "" : line.getThrowableProxy().getMessage());
            for (String secret : secrets) {
                assertFalse(text.contains(secret), "a log line carries a trace id or token: " + line.getMessage());
            }
        }
    }

    private WatchTraceHandler handler(Supplier<MintGrpcClient> mint) {
        return new WatchTraceHandler(signer::keyFor, new KernelTraceWatchAuthorizer(mint), () -> now, expiry);
    }

    private String newTraceId() {
        String id = TraceTokenSigner.newTraceId();
        secrets.add(id);
        return id;
    }

    private String token(String traceId, String scope) throws Exception {
        String token = signer.sign(traceId, scope, now - 10, now + 3000);
        secrets.add(token);
        return token;
    }

    private static Caller caller(String sub, String tid) {
        return new Caller("{\"sub\":\"" + sub + "\",\"tid\":\"" + tid + "\"}", "req-1");
    }

    private static Eventbus.WatchTraceRequest request(String token, String inboundTraceId) {
        return Eventbus.WatchTraceRequest.newBuilder().setTraceToken(token).setTraceId(inboundTraceId).build();
    }

    private static Kernel.AuthorizeTraceWatchResponse grant(String traceId, String scope, long exp, String role) {
        return Kernel.AuthorizeTraceWatchResponse.newBuilder()
                .setTraceId(traceId).setScope(scope).setRequester("/users/0123456789abcdefghij")
                .setExp(exp).setRole(role).build();
    }

    @Test
    void aGrantOpensTheWatch_andTheKernelIsAskedWithTheTokenTheWatcherAndTheInboundTraceId() throws Exception {
        String traceId = newTraceId();
        String inbound = newTraceId();
        String token = token(traceId, TENANT);
        try (FakeKernelMint kernel = FakeKernelMint.granting(grant(traceId, TENANT, now + 3000, "tenant"))) {
            WatchTraceHandler handler = handler(kernel::client);
            Events watch = new Events();

            handler.subscribeTrace(caller(SKIPPER, TENANT), request(token, inbound), watch);

            assertEquals(1, handler.activeStreamCount(), "the kernel's grant opens the watch");
            assertEquals(List.of(Trace.TraceEvent.newBuilder().setTraceId(traceId).build()), watch.events);
            assertEquals(List.of(Kernel.AuthorizeTraceWatchRequest.newBuilder()
                            .setTraceToken(token).setWatcher(SKIPPER).setWatcherTid(TENANT).setTraceId(inbound).build()),
                    kernel.asked, "AuthorizeTraceWatch gets the token, the watcher's sub and tid, and field 200 "
                            + "the watch request's trace_id");
            assertEquals(List.of("Bearer " + FakeKernelMint.S2S_TOKEN), kernel.bearers,
                    "eventbus calls the kernel as itself, with its S2S token");
            handler.shutdown();
        }
    }

    @Test
    void theGrantIsTheKernelsAnswer() throws Exception {
        String traceId = newTraceId();
        try (FakeKernelMint kernel = FakeKernelMint.granting(grant(traceId, "platform", now + 60, "platform"))) {
            WatchTraceHandler.WatchGrant grant = new KernelTraceWatchAuthorizer(kernel::client)
                    .authorize(token(traceId, "platform"), "spiffe://td/system/services/admiral", "", newTraceId());
            assertEquals(new WatchTraceHandler.WatchGrant(traceId, "platform", now + 60, "platform"), grant);
            assertEquals("", kernel.asked.get(0).getWatcherTid(), "a watcher of no tenant sends no tid");
        }
    }

    @Test
    void theKernelsExpEndsTheWatchWhenEarlierThanTheTokens() throws Exception {
        String traceId = newTraceId();
        try (FakeKernelMint kernel = FakeKernelMint.granting(grant(traceId, TENANT, now + 5, "tenant"))) {
            WatchTraceHandler handler = handler(kernel::client);
            Events watch = new Events();
            handler.subscribeTrace(caller(SKIPPER, TENANT), request(token(traceId, TENANT), newTraceId()), watch);

            now += 5;
            handler.dispatch(Trace.TraceEvent.newBuilder().setTraceId(traceId).setTid(TENANT).build());
            assertEquals(1, watch.events.size(), "no event reaches a watch past the kernel's exp");
            assertEquals(0, handler.activeStreamCount());
        }
    }

    @Test
    void theKernelsRefusalsPassThrough_andLeaveNothing() throws Exception {
        Status[] refusals = {
                Status.UNAUTHENTICATED.withDescription("trace token: expired"),
                Status.PERMISSION_DENIED.withDescription("trace watch: no trace role covers the scope"),
        };
        for (Status refusal : refusals) {
            try (FakeKernelMint kernel = FakeKernelMint.refusing(refusal)) {
                WatchTraceHandler handler = handler(kernel::client);
                Events watch = new Events();
                ProtoException e = assertThrows(ProtoException.class, () -> handler.subscribeTrace(
                        caller(SKIPPER, TENANT), request(token(newTraceId(), TENANT), newTraceId()), watch));
                assertEquals(refusal.getCode().value(), e.getCode(), refusal.toString());
                assertEquals(refusal.getDescription(), e.getMessage(), "the kernel's reason, as it gave it");
                assertEquals(1, kernel.asked.size());
                assertTrue(watch.events.isEmpty(), "a refused watch gets no event, not even the trace id");
                assertEquals(0, handler.activeStreamCount());
            }
        }
    }

    @Test
    void withoutTheKernelsAnswerTheWatchIsUnavailable() throws Exception {
        List<Supplier<MintGrpcClient>> noAnswer = new ArrayList<>();
        MintGrpcClient unreachable = FakeKernelMint.unreachable(channels);
        noAnswer.add(() -> unreachable);
        noAnswer.add(() -> null);
        noAnswer.add(() -> {
            throw new IllegalStateException("no service manager");
        });
        // eventbus's own S2S credential failing is no refusal of the watcher's.
        FakeKernelMint kernel = FakeKernelMint.granting(grant("x", TENANT, 0, "tenant"));
        FakeKernelMint internal = FakeKernelMint.refusing(Status.INTERNAL.withDescription("boom"));
        FakeKernelMint stillBooting = FakeKernelMint.refusing(Status.UNAVAILABLE);
        try (kernel; internal; stillBooting) {
            noAnswer.add(() -> new MintGrpcClient(kernelChannel(kernel), () -> {
                throw new IllegalStateException("no token for kernel");
            }));
            noAnswer.add(internal::client);
            noAnswer.add(stillBooting::client);
            for (Supplier<MintGrpcClient> mint : noAnswer) {
                WatchTraceHandler handler = handler(mint);
                Events watch = new Events();
                ProtoException e = assertThrows(ProtoException.class, () -> handler.subscribeTrace(
                        caller(SKIPPER, TENANT), request(token(newTraceId(), TENANT), newTraceId()), watch));
                assertEquals(ProtoException.UNAVAILABLE, e.getCode());
                assertEquals("trace watch: the kernel is not available", e.getMessage());
                assertTrue(watch.events.isEmpty());
                assertEquals(0, handler.activeStreamCount());
            }
            assertTrue(kernel.asked.isEmpty(), "without eventbus's own credential the kernel is not called");
        }
    }

    @Test
    void aGrantForAnotherTraceIsRefused() throws Exception {
        try (FakeKernelMint kernel = FakeKernelMint.granting(grant(newTraceId(), TENANT, now + 3000, "tenant"))) {
            WatchTraceHandler handler = handler(kernel::client);
            Events watch = new Events();
            ProtoException e = assertThrows(ProtoException.class, () -> handler.subscribeTrace(
                    caller(SKIPPER, TENANT), request(token(newTraceId(), TENANT), newTraceId()), watch));
            assertEquals(ProtoException.PERMISSION_DENIED, e.getCode());
            assertTrue(watch.events.isEmpty());
        }
    }

    /** A channel to the kernel's port of its own, closed after the test. */
    private ManagedChannel kernelChannel(FakeKernelMint kernel) {
        ManagedChannel channel = kernel.newChannel();
        channels.add(channel);
        return channel;
    }

    /** A stream that records what it is sent. */
    private static final class Events implements StreamObserver<Trace.TraceEvent> {
        final List<Trace.TraceEvent> events = Collections.synchronizedList(new ArrayList<>());

        @Override public void onNext(Trace.TraceEvent value) { events.add(value); }
        @Override public void onError(Throwable t) { }
        @Override public void onCompleted() { }
    }
}
