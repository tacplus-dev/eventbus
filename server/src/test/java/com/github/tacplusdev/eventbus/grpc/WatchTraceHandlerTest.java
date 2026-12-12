// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.core.read.ListAppender;
import com.github.tacplusdev.eventbus.model.chassis.servicemanager.Caller;
import com.github.tacplusdev.eventbus.model.types.services.eventbus.Eventbus;
import com.github.tacplusdev.eventbus.model.types.sys.errors.ProtoException;
import com.github.tacplusdev.eventbus.model.types.sys.trace.Trace;
import io.grpc.stub.ServerCallStreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WatchTrace on kernel trace tokens (#63, tacplus-dev/tacplus#265):
 * a watch needs a token that verifies against the kernel's JWKS and the
 * kernel's grant (a trace role covering the token's scope); a tenant-scoped
 * watch sees another tenant's hop only as the crossed-context marker; a watch
 * ends at the token's exp or when its stream closes, and nothing about it
 * remains; neither the token nor the trace id is ever logged.
 */
class WatchTraceHandlerTest {

    private static final String TENANT = "acme0001";
    private static final String OTHER_TENANT = "beta0002";
    private static final String SKIPPER = "spiffe://td/tenants/" + TENANT + "/services/skipper";

    private TraceTokenSigner kernel;
    private AtomicLong now;
    private ScheduledExecutorService expiry;
    private Logger logger;
    private Level savedLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() throws Exception {
        kernel = new TraceTokenSigner("kernel-1");
        now = new AtomicLong(System.currentTimeMillis() / 1000);
        expiry = Executors.newSingleThreadScheduledExecutor();

        org.slf4j.Logger slf4j = LoggerFactory.getLogger(WatchTraceHandler.class);
        assertInstanceOf(Logger.class, slf4j, "the server logs through logback; this test reads its log lines there");
        logger = (Logger) slf4j;
        savedLevel = logger.getLevel();
        // DEBUG too: a debug line with the id would reach a fleet that turns it on.
        logger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        logger.setLevel(savedLevel);
        expiry.shutdownNow();
    }

    /** A kernel that grants every watch the token's own claims, recording what it was asked. */
    private static final class GrantingKernel implements WatchTraceHandler.TraceWatchAuthorizer {
        final String scope;
        final String role;
        final List<String[]> asked = Collections.synchronizedList(new ArrayList<>());
        String grantTraceId;

        GrantingKernel(String scope, String role) {
            this.scope = scope;
            this.role = role;
        }

        @Override
        public WatchTraceHandler.WatchGrant authorize(String token, String watcher, String watcherTid, String traceId) {
            asked.add(new String[] {token, watcher, watcherTid, traceId});
            String[] parts = token.split("\\.");
            String payload = new String(java.util.Base64.getUrlDecoder().decode(parts[1]));
            String id = grantTraceId != null ? grantTraceId
                    : com.google.gson.JsonParser.parseString(payload).getAsJsonObject().get("trace_id").getAsString();
            return new WatchTraceHandler.WatchGrant(id, scope, 0, role);
        }
    }

    private WatchTraceHandler handler(WatchTraceHandler.TraceWatchAuthorizer authorizer) {
        return new WatchTraceHandler(kernel::keyFor, authorizer, now::get, expiry);
    }

    private static Caller caller(String sub, String tid) {
        return new Caller("{\"sub\":\"" + sub + "\",\"tid\":\"" + tid + "\"}", "req-1");
    }

    private static Eventbus.WatchTraceRequest request(String token) {
        return Eventbus.WatchTraceRequest.newBuilder().setTraceToken(token).build();
    }

    private String token(String traceId, String scope) throws Exception {
        return kernel.sign(traceId, scope, now.get() - 10, now.get() + 3000);
    }

    private static Trace.TraceEvent hop(String traceId, String tid, String service) {
        return Trace.TraceEvent.newBuilder()
                .setTraceId(traceId)
                .setKind(Trace.TraceEventKind.TRACE_EVENT_KIND_INTERNAL_REQUEST)
                .setRound(Trace.TraceRound.newBuilder().setService(service).setInstanceId("i-1").setTimestampMs(1234))
                .setTid(tid)
                .setPeer("/tenants/" + tid + "/services/caller")
                .setError("boom")
                .build();
    }

    private static Trace.TraceEvent crossedContextMarker(String traceId) {
        return Trace.TraceEvent.newBuilder()
                .setTraceId(traceId)
                .setKind(Trace.TraceEventKind.TRACE_EVENT_KIND_CROSSED_CONTEXT)
                .setRound(Trace.TraceRound.newBuilder().setTimestampMs(1234))
                .build();
    }

    @Test
    void aTenantWatchSeesItsTenantsHops_andAnotherTenantsOnlyAsTheMarker() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        GrantingKernel granting = new GrantingKernel(TENANT, "tenant");
        WatchTraceHandler handler = handler(granting);
        Stream watch = new Stream();

        handler.subscribeTrace(caller(SKIPPER, TENANT), request(token(traceId, TENANT)), watch);

        assertEquals(1, watch.events.size(), "the first event is the trace id alone");
        assertEquals(Trace.TraceEvent.newBuilder().setTraceId(traceId).build(), watch.events.get(0));

        Trace.TraceEvent own = hop(traceId, TENANT, "billing");
        handler.dispatch(own);
        handler.dispatch(hop(traceId, OTHER_TENANT, "secret-service"));
        handler.dispatch(hop(traceId, "", "kernel"));
        handler.dispatch(hop(TraceTokenSigner.newTraceId(), TENANT, "unwatched"));

        assertEquals(4, watch.events.size(), "one event per hop of the watched trace, none of another trace");
        assertEquals(own, watch.events.get(1), "a hop in the watch's tenant is shown whole");
        Trace.TraceEvent marker = crossedContextMarker(traceId);
        assertEquals(marker, watch.events.get(2),
                "another tenant's hop is the marker alone: no service, instance, rpc, tid, peer or error");
        assertEquals(marker, watch.events.get(3), "a hop of no tenant is outside a tenant watch too");
    }

    @Test
    void aRequesterWatchIsScopedToItsTenantLikeATenantWatch() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        WatchTraceHandler handler = handler(new GrantingKernel(TENANT, "requester"));
        Stream watch = new Stream();
        handler.subscribeTrace(caller("cred-pair:cp-alpha", TENANT), request(token(traceId, TENANT)), watch);

        Trace.TraceEvent first = Trace.TraceEvent.newBuilder().setTraceId(traceId).build();
        assertEquals(List.of(first), watch.events);

        Trace.TraceEvent own = hop(traceId, TENANT, "billing");
        handler.dispatch(own);
        handler.dispatch(hop(traceId, OTHER_TENANT, "secret-service"));
        handler.dispatch(hop(traceId, "", "kernel"));
        handler.dispatch(hop(TraceTokenSigner.newTraceId(), TENANT, "unwatched"));

        Trace.TraceEvent marker = crossedContextMarker(traceId);
        assertEquals(List.of(first, own, marker, marker), watch.events);
    }

    @Test
    void twoTenantsWatchesOfOneTraceEachSeeOnlyTheirOwnTenantsHopsWhole() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        Map<String, GrantingKernel> grants = Map.of(TENANT, new GrantingKernel(TENANT, "tenant"),
                OTHER_TENANT, new GrantingKernel(OTHER_TENANT, "tenant"));
        WatchTraceHandler handler = handler((token, watcher, tid, inbound) ->
                grants.get(tid).authorize(token, watcher, tid, inbound));
        Stream acme = new Stream();
        Stream beta = new Stream();
        handler.subscribeTrace(caller(SKIPPER, TENANT), request(token(traceId, TENANT)), acme);
        handler.subscribeTrace(caller("spiffe://td/tenants/" + OTHER_TENANT + "/services/skipper", OTHER_TENANT),
                request(token(traceId, OTHER_TENANT)), beta);

        Trace.TraceEvent billing = hop(traceId, TENANT, "billing");
        Trace.TraceEvent mail = hop(traceId, OTHER_TENANT, "mail");
        handler.dispatch(billing);
        handler.dispatch(mail);

        Trace.TraceEvent first = Trace.TraceEvent.newBuilder().setTraceId(traceId).build();
        Trace.TraceEvent marker = crossedContextMarker(traceId);
        assertEquals(List.of(first, billing, marker), acme.events);
        assertEquals(List.of(first, marker, mail), beta.events);
    }

    @Test
    void aPlatformWatchSeesEveryHop_andEveryWatcherOfATraceGetsIt() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        String token = token(traceId, "platform");
        WatchTraceHandler handler = handler(new GrantingKernel("platform", "platform"));
        Stream admiral = new Stream();
        Stream second = new Stream();
        handler.subscribeTrace(caller("spiffe://td/system/services/admiral", ""), request(token), admiral);
        handler.subscribeTrace(caller("spiffe://td/system/services/admiral", ""), request(token), second);
        assertEquals(2, handler.activeStreamCount());

        Trace.TraceEvent a = hop(traceId, TENANT, "billing");
        Trace.TraceEvent b = hop(traceId, OTHER_TENANT, "mail");
        handler.dispatch(a);
        handler.dispatch(b);

        assertEquals(List.of(a, b), admiral.events.subList(1, 3));
        assertEquals(List.of(a, b), second.events.subList(1, 3));
    }

    @Test
    void theKernelIsAskedWithTheTokenTheCallerAndTheInboundTraceId() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        String token = token(traceId, TENANT);
        String inbound = TraceTokenSigner.newTraceId();
        GrantingKernel granting = new GrantingKernel(TENANT, "tenant");

        handler(granting).subscribeTrace(caller(SKIPPER, TENANT),
                request(token).toBuilder().setTraceId(inbound).build(), new Stream());

        assertEquals(1, granting.asked.size());
        assertArrayEquals(new String[] {token, SKIPPER, TENANT, inbound}, granting.asked.get(0),
                "AuthorizeTraceWatch gets the token, the watcher's sub and tid, and the request's trace_id");
    }

    @Test
    void aWatchWithoutTheRoleIsRefused_andLeavesNothing() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        WatchTraceHandler handler = handler((token, watcher, tid, inbound) -> {
            throw ProtoException.newErrPermissionDenied(null, "trace watch: no trace role covers the scope");
        });
        Stream watch = new Stream();

        ProtoException e = assertThrows(ProtoException.class, () ->
                handler.subscribeTrace(caller("spiffe://td/tenants/" + TENANT + "/users/u1", TENANT),
                        request(token(traceId, TENANT)), watch));
        assertEquals(ProtoException.PERMISSION_DENIED, e.getCode());
        assertTrue(watch.events.isEmpty(), "a refused watch gets no event, not even the trace id");
        assertEquals(0, handler.activeStreamCount());

        handler.dispatch(hop(traceId, TENANT, "billing"));
        assertTrue(watch.events.isEmpty());
    }

    @Test
    void withoutTheKernelsAuthorizeTraceWatchEveryWatchIsRefused() throws Exception {
        List<io.grpc.ManagedChannel> channels = new ArrayList<>();
        try {
            var unreachable = FakeKernelMint.unreachable(channels);
            WatchTraceHandler handler = handler(new KernelTraceWatchAuthorizer(() -> unreachable));
            Stream watch = new Stream();

            ProtoException e = assertThrows(ProtoException.class, () ->
                    handler.subscribeTrace(caller(SKIPPER, TENANT), request(token(TraceTokenSigner.newTraceId(), TENANT)), watch));
            assertEquals(ProtoException.UNAVAILABLE, e.getCode());
            assertTrue(watch.events.isEmpty());
            assertEquals(0, handler.activeStreamCount());
        } finally {
            channels.forEach(io.grpc.ManagedChannel::shutdownNow);
        }
    }

    @Test
    void aTokenThatDoesNotVerifyIsRefusedBeforeTheKernelIsAsked() throws Exception {
        GrantingKernel granting = new GrantingKernel(TENANT, "tenant");
        WatchTraceHandler handler = handler(granting);
        String traceId = TraceTokenSigner.newTraceId();
        TraceTokenSigner stranger = new TraceTokenSigner("kernel-1");
        long t = now.get();

        Map<String, String> refusals = new java.util.LinkedHashMap<>();
        refusals.put("trace token: signature does not verify", stranger.sign(traceId, TENANT, t - 10, t + 3000));
        refusals.put("trace token: expired", kernel.sign(traceId, TENANT, t - 3600, t - 120));
        refusals.put("trace token: lifetime is not within an hour", kernel.sign(traceId, TENANT, t - 10, t + 7200));
        refusals.put("trace token: aud is not trace", kernel.sign(Map.of("aud", "eventbus", "trace_id", traceId,
                "scope", TENANT, "requester", "/users/u1", "iat", t - 10, "exp", t + 3000)));
        refusals.put("trace token: claims are not exactly aud, trace_id, scope, requester, iat and exp",
                kernel.sign(Map.of("aud", "trace", "trace_id", traceId, "scope", TENANT,
                        "requester", "/users/u1", "iat", t - 10, "exp", t + 3000, "iss", "kernel")));
        refusals.put("trace token: not a compact JWS", traceId);

        for (Map.Entry<String, String> refusal : refusals.entrySet()) {
            Stream watch = new Stream();
            ProtoException e = assertThrows(ProtoException.class, () ->
                    handler.subscribeTrace(caller(SKIPPER, TENANT), request(refusal.getValue()), watch));
            assertEquals(ProtoException.UNAUTHENTICATED, e.getCode(), refusal.getKey());
            assertEquals(refusal.getKey(), e.getMessage());
            assertTrue(watch.events.isEmpty());
        }
        assertTrue(granting.asked.isEmpty(), "the kernel is asked only about a token that verifies");
        assertEquals(0, handler.activeStreamCount());
    }

    @Test
    void aSignedTokenWithAMalformedTraceIdOrScopeIsRefusedBeforeTheKernelIsAsked() throws Exception {
        GrantingKernel granting = new GrantingKernel(TENANT, "tenant");
        WatchTraceHandler handler = handler(granting);
        String traceId = TraceTokenSigner.newTraceId();
        String badId = "trace token: trace_id is not 22 base64url characters";
        String badScope = "trace token: scope is not a tid or platform";
        long t = now.get();

        record Refusal(String id, String scope, String message) {}
        for (Refusal refusal : List.of(
                new Refusal(traceId.substring(0, 21), TENANT, badId),
                new Refusal(traceId + "A", TENANT, badId),
                new Refusal("+" + traceId.substring(1), TENANT, badId),
                new Refusal(traceId, "ACME0001", badScope),
                new Refusal(traceId, "acme001", badScope))) {
            String token = kernel.sign(Map.of("aud", "trace", "trace_id", refusal.id(), "scope", refusal.scope(),
                    "requester", "/users/u1", "iat", t - 10, "exp", t + 3000));
            Stream watch = new Stream();
            ProtoException e = assertThrows(ProtoException.class, () ->
                    handler.subscribeTrace(caller(SKIPPER, TENANT), request(token), watch));
            assertEquals(ProtoException.UNAUTHENTICATED, e.getCode());
            assertFalse(e.getMessage().contains(token));
            assertFalse(e.getMessage().contains(refusal.id()));
            assertEquals(refusal.message(), e.getMessage());
            assertTrue(watch.events.isEmpty());
            assertTrue(granting.asked.isEmpty());
            assertEquals(0, handler.activeStreamCount());
        }
    }

    @Test
    void aWatchNeedsAnAuthenticatedCaller() throws Exception {
        GrantingKernel granting = new GrantingKernel(TENANT, "tenant");
        String token = token(TraceTokenSigner.newTraceId(), TENANT);
        for (Caller nobody : new Caller[] {null, new Caller("{}", "req-1")}) {
            ProtoException e = assertThrows(ProtoException.class, () ->
                    handler(granting).subscribeTrace(nobody, request(token), new Stream()));
            assertEquals(ProtoException.UNAUTHENTICATED, e.getCode());
        }
        assertTrue(granting.asked.isEmpty());
    }

    @Test
    void aGrantForAnotherTraceOrScopeIsRefused() throws Exception {
        GrantingKernel otherTrace = new GrantingKernel(TENANT, "tenant");
        otherTrace.grantTraceId = TraceTokenSigner.newTraceId();
        GrantingKernel otherScope = new GrantingKernel("platform", "platform");
        for (GrantingKernel granting : List.of(otherTrace, otherScope)) {
            Stream watch = new Stream();
            ProtoException e = assertThrows(ProtoException.class, () -> handler(granting)
                    .subscribeTrace(caller(SKIPPER, TENANT), request(token(TraceTokenSigner.newTraceId(), TENANT)), watch));
            assertEquals(ProtoException.PERMISSION_DENIED, e.getCode());
            assertTrue(watch.events.isEmpty());
        }
    }

    @Test
    void aWatchEndsAtItsTokensExp_andNothingRemains() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        // The real clock: the expiry thread ends the watch a second from now.
        WatchTraceHandler handler = new WatchTraceHandler(kernel::keyFor, new GrantingKernel(TENANT, "tenant"),
                () -> System.currentTimeMillis() / 1000, expiry);
        long t = System.currentTimeMillis() / 1000;
        Stream watch = new Stream();
        handler.subscribeTrace(caller(SKIPPER, TENANT), request(kernel.sign(traceId, TENANT, t - 10, t + 1)), watch);
        assertEquals(1, handler.activeStreamCount());

        assertTrue(watch.completed.await(5, TimeUnit.SECONDS), "the stream completes at the token's exp");
        assertEquals(0, handler.activeStreamCount());
        handler.dispatch(hop(traceId, TENANT, "billing"));
        assertEquals(1, watch.events.size(), "an ended watch gets no more events");
    }

    @Test
    void anEventAfterExpEndsTheWatchInsteadOfReachingIt() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        WatchTraceHandler handler = handler(new GrantingKernel(TENANT, "tenant"));
        Stream watch = new Stream();
        handler.subscribeTrace(caller(SKIPPER, TENANT), request(token(traceId, TENANT)), watch);

        now.addAndGet(3001);
        handler.dispatch(hop(traceId, TENANT, "billing"));

        assertEquals(1, watch.events.size());
        assertEquals(0, watch.completed.getCount(), "the stream is completed");
        assertEquals(0, handler.activeStreamCount());
    }

    @Test
    void neitherTheTokenNorTheTraceIdIsLogged_andNothingRemainsAfterTheStreamsEnd() throws Exception {
        WatchTraceHandler handler = handler(new GrantingKernel(TENANT, "tenant"));
        List<String> secrets = new ArrayList<>();

        // One stream the client cancels, one whose send fails, one open at shutdown.
        String cancelledId = TraceTokenSigner.newTraceId();
        String brokenId = TraceTokenSigner.newTraceId();
        String openId = TraceTokenSigner.newTraceId();
        Stream cancelled = new Stream();
        Stream broken = new Stream();
        Stream open = new Stream();
        for (Object[] w : new Object[][] {{cancelledId, cancelled}, {brokenId, broken}, {openId, open}}) {
            String token = token((String) w[0], TENANT);
            secrets.add((String) w[0]);
            secrets.add(token);
            handler.subscribeTrace(caller(SKIPPER, TENANT), request(token), (Stream) w[1]);
        }
        assertEquals(3, handler.activeStreamCount());

        cancelled.cancel();
        broken.failSends = true;
        handler.dispatch(hop(brokenId, TENANT, "billing"));
        assertEquals(1, handler.activeStreamCount(),
                "a cancelled stream and a stream whose send failed must leave nothing behind");
        handler.dispatch(hop(cancelledId, TENANT, "billing"));
        assertEquals(1, cancelled.events.size(), "an ended watch gets no more events");

        // Refusals log too: neither theirs.
        String refusedId = TraceTokenSigner.newTraceId();
        String expired = kernel.sign(refusedId, TENANT, now.get() - 3600, now.get() - 120);
        secrets.add(refusedId);
        secrets.add(expired);
        assertThrows(ProtoException.class, () -> handler.subscribeTrace(caller(SKIPPER, TENANT), request(expired), new Stream()));
        String deniedId = TraceTokenSigner.newTraceId();
        String denied = token(deniedId, TENANT);
        secrets.add(deniedId);
        secrets.add(denied);
        assertThrows(ProtoException.class, () -> handler((tk, w, tid, in) -> {
            throw ProtoException.newErrPermissionDenied(null, "no role");
        }).subscribeTrace(caller(SKIPPER, TENANT), request(denied), new Stream()));

        handler.shutdown();
        assertEquals(0, handler.activeStreamCount());
        assertEquals(0, open.completed.getCount(), "shutdown completes an open watch");

        assertFalse(appender.list.isEmpty(), "the watch lifecycle should still be logged");
        for (ILoggingEvent line : appender.list) {
            String text = line.getFormattedMessage()
                    + (line.getThrowableProxy() == null ? "" : line.getThrowableProxy().getMessage());
            for (String secret : secrets) {
                assertFalse(text.contains(secret), "a log line carries a trace id or token: " + line.getMessage());
            }
        }
    }

    /** A server stream that records what it is sent; it can be cancelled, or fail its sends. */
    private static final class Stream extends ServerCallStreamObserver<Trace.TraceEvent> {
        final List<Trace.TraceEvent> events = Collections.synchronizedList(new ArrayList<>());
        final java.util.concurrent.CountDownLatch completed = new java.util.concurrent.CountDownLatch(1);
        private final AtomicReference<Runnable> onCancel = new AtomicReference<>();
        volatile boolean failSends;

        void cancel() {
            onCancel.get().run();
        }

        @Override public void onNext(Trace.TraceEvent value) {
            if (failSends) throw new IllegalStateException("send failed on " + value.getTraceId());
            events.add(value);
        }
        @Override public void onError(Throwable t) { }
        @Override public void onCompleted() { completed.countDown(); }
        @Override public boolean isCancelled() { return false; }
        @Override public void setOnCancelHandler(Runnable onCancelHandler) { onCancel.set(onCancelHandler); }
        @Override public void setCompression(String compression) { }
        @Override public boolean isReady() { return true; }
        @Override public void setOnReadyHandler(Runnable onReadyHandler) { }
        @Override public void request(int count) { }
        @Override public void setMessageCompression(boolean enable) { }
        @Override public void disableAutoInboundFlowControl() { }
    }
}
