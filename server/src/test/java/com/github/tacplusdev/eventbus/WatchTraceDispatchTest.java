// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus;

import com.github.tacplusdev.eventbus.grpc.PublishHandler;
import com.github.tacplusdev.eventbus.grpc.TraceTokenSigner;
import com.github.tacplusdev.eventbus.grpc.WatchTraceHandler;
import com.github.tacplusdev.eventbus.kafka.KafkaEmbeddedBroker;
import com.github.tacplusdev.eventbus.kafka.KafkaPublisher;
import com.github.tacplusdev.eventbus.kafka.TopicManager;
import com.github.tacplusdev.eventbus.model.chassis.key.ImmutableKey;
import com.github.tacplusdev.eventbus.model.chassis.key.KeyHelpers;
import com.github.tacplusdev.eventbus.model.chassis.grpcserver.Authorizer;
import com.github.tacplusdev.eventbus.model.chassis.servicemanager.Auth;
import com.github.tacplusdev.eventbus.model.chassis.servicemanager.Caller;
import com.github.tacplusdev.eventbus.model.chassis.token.TokenWrapper;
import com.github.tacplusdev.eventbus.model.types.services.eventbus.Eventbus;
import com.github.tacplusdev.eventbus.model.types.services.letsencrypt.Letsencrypt;
import com.github.tacplusdev.eventbus.model.types.sys.trace.Trace;

import io.grpc.Context;
import io.grpc.stub.StreamObserver;

import org.apache.kafka.common.Uuid;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Trace propagation on publish, the WatchTrace hop (tacplus-dev/looper#51,
 * #28): a published message's field-200 {@code trace_id} reaches the WatchTrace
 * sessions watching it, as an internal-request TraceEvent carrying that
 * trace_id and the publisher's tenant (#63), and no other session. {@link com.github.tacplusdev.eventbus.grpc.PublishTraceIdTest}
 * covers the Kafka hop and stops at the dispatcher callback; this goes through
 * the real {@link EventBusHandler#dispatchTrace(WatchTraceHandler, String, String)}
 * into a real {@link WatchTraceHandler}, wired as the bindings wire it.
 */
class WatchTraceDispatchTest {

    private static KafkaEmbeddedBroker broker;
    private static TopicManager topicManager;
    private static KafkaPublisher publisher;
    private static ImmutableKey signingKey;

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void startBroker() throws Exception {
        Uuid clusterId = KafkaEmbeddedBroker.clusterIdFromSeed("watch-trace-dispatch-test");
        KafkaEmbeddedBroker.BrokerDefaults defaults =
                new KafkaEmbeddedBroker.BrokerDefaults(1, 1, 1);
        List<KafkaEmbeddedBroker.Peer> voters =
                List.of(new KafkaEmbeddedBroker.Peer(1, "localhost", 39993));

        broker = new KafkaEmbeddedBroker(
                1, KafkaEmbeddedBroker.Role.COMBINED, tempDir.resolve("kafka-data"),
                "localhost", 39992, 39993,
                voters, clusterId, defaults, null);

        String bootstrapAddress = broker.localAddress();
        Thread.sleep(3000);

        topicManager = new TopicManager(bootstrapAddress, 1, 1, 1);
        publisher = new KafkaPublisher(bootstrapAddress);

        signingKey = ImmutableKey.from(KeyHelpers.newEd25519Key());
    }

    @AfterAll
    static void stopBroker() {
        if (publisher != null) publisher.close();
        if (topicManager != null) topicManager.close();
        if (broker != null) broker.close();
    }

    /**
     * WatchTrace sessions A and B on two traces, and C on A's trace scoped to
     * another tenant; one publish stream, by a service of A's tenant, sending
     * a message traced with A's trace_id, an untraced one, and one with a
     * trace_id no session watches. A gets exactly one event after its first,
     * with its trace_id, kind INTERNAL_REQUEST and the publisher's tid; C gets
     * the crossed-context marker in its place; B gets nothing after its first.
     */
    @Test
    void aPublishsTraceIdReachesItsWatchTraceSession_andNoOther() throws Exception {
        String topic = "test.watchtracedispatch.Cert";
        topicManager.ensureTopicExists(topic);

        TraceTokenSigner kernel = new TraceTokenSigner("kernel-1");
        WatchTraceHandler watchTrace = new WatchTraceHandler(kernel::keyFor,
                TraceTokenSigner.grantingAsClaimed("tenant"));
        String traceA = TraceTokenSigner.newTraceId();
        String traceB = TraceTokenSigner.newTraceId();
        List<Trace.TraceEvent> sessionA = Collections.synchronizedList(new ArrayList<>());
        List<Trace.TraceEvent> sessionB = Collections.synchronizedList(new ArrayList<>());
        List<Trace.TraceEvent> sessionC = Collections.synchronizedList(new ArrayList<>());
        watch(watchTrace, kernel, traceA, TENANT, sessionA);
        watch(watchTrace, kernel, traceB, TENANT, sessionB);
        watch(watchTrace, kernel, traceA, OTHER_TENANT, sessionC);
        assertEquals(1, sessionA.size(), "a session's first event is its trace_id");
        assertEquals(1, sessionB.size(), "a session's first event is its trace_id");
        assertEquals(traceA, sessionA.get(0).getTraceId(), "the first event must carry the session's trace_id");
        assertEquals(traceB, sessionB.get(0).getTraceId(), "the first event must carry the session's trace_id");

        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        StreamObserver<Eventbus.PublishResponse> resp = new StreamObserver<>() {
            @Override public void onNext(Eventbus.PublishResponse value) { }
            @Override public void onError(Throwable t) { error.set(t); done.countDown(); }
            @Override public void onCompleted() { done.countDown(); }
        };

        TokenWrapper token = TokenWrapper.create()
                .setIssuer("test-issuer")
                .setAudience("eventbus")
                .setExpiration(System.currentTimeMillis() / 1000 + 3600)
                .setSubType("service")
                .setSubject("spiffe://test/tenants/" + TENANT + "/services/letsencrypt")
                .setTid(TENANT)
                .setNamespace("acme");
        token.sign(signingKey);

        Context ctx = Auth.withVerifiedTokenSlot(Context.current())
                .withValue(Authorizer.AUTH_HEADER_CTX_KEY, "Bearer " + token.getBase64());
        ctx.run(() -> {
            Auth.recordVerifiedToken(token);
            PublishHandler<Letsencrypt.LetsEncryptCert> handler = new PublishHandler<>(
                    topic, publisher, topicManager, resp,
                    null, Letsencrypt.LetsEncryptCert::getTraceId,
                    traceId -> EventBusHandler.dispatchTrace(watchTrace, "instance-1", traceId));
            handler.onNext(cert("traced", traceA));
            handler.onNext(cert("untraced", ""));
            handler.onNext(cert("unwatched", TraceTokenSigner.newTraceId()));
            handler.onCompleted();
        });
        assertTrue(done.await(30, TimeUnit.SECONDS), "publish stream did not terminate");
        assertNull(error.get(), "publish should have succeeded: " + error.get());

        assertEquals(2, sessionA.size(),
                "session A must get exactly one event after its first: its publish's, and none for the untraced or unwatched ones");
        Trace.TraceEvent event = sessionA.get(1);
        assertEquals(traceA, event.getTraceId(), "the event must carry the publish's trace_id");
        assertEquals(Trace.TraceEventKind.TRACE_EVENT_KIND_INTERNAL_REQUEST, event.getKind());
        assertEquals("instance-1", event.getRound().getInstanceId());
        assertEquals(TENANT, event.getTid(), "the event must carry the publisher's tid");
        // A service's peer is its location-agnostic identity (the chassis's TraceTokens.caller).
        assertEquals("/system/services/letsencrypt", event.getPeer());

        assertEquals(2, sessionC.size(), "session C, on the same trace, gets one event for the publish");
        assertEquals(Trace.TraceEventKind.TRACE_EVENT_KIND_CROSSED_CONTEXT, sessionC.get(1).getKind(),
                "another tenant's watch sees the publish only as the marker");
        assertEquals("", sessionC.get(1).getRound().getService());
        assertEquals("", sessionC.get(1).getTid());

        assertEquals(1, sessionB.size(),
                "session B must get nothing after its first: no publish carried its trace_id");
    }

    private static final String TENANT = "acme0001";
    private static final String OTHER_TENANT = "beta0002";

    private static void watch(WatchTraceHandler watchTrace, TraceTokenSigner kernel, String traceId,
                              String scope, List<Trace.TraceEvent> events) throws Exception {
        long now = System.currentTimeMillis() / 1000;
        watchTrace.subscribeTrace(
                new Caller("{\"sub\":\"spiffe://test/tenants/" + scope + "/services/skipper\",\"tid\":\"" + scope + "\"}", "r"),
                Eventbus.WatchTraceRequest.newBuilder().setTraceToken(kernel.sign(traceId, scope, now - 10, now + 3000)).build(),
                capturing(events));
    }

    private static StreamObserver<Trace.TraceEvent> capturing(List<Trace.TraceEvent> events) {
        return new StreamObserver<>() {
            @Override public void onNext(Trace.TraceEvent value) { events.add(value); }
            @Override public void onError(Throwable t) { }
            @Override public void onCompleted() { }
        };
    }

    private static Letsencrypt.LetsEncryptCert cert(String certSetId, String traceId) {
        return Letsencrypt.LetsEncryptCert.newBuilder()
                .setCertSetId(certSetId)
                .setTraceId(traceId)
                .build();
    }
}
