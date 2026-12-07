// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus;

import com.github.tacplusdev.eventbus.generated.TopicRegistry;
import com.github.tacplusdev.eventbus.generated.TypedEventBusBindings;
import com.github.tacplusdev.eventbus.grpc.TraceTokenSigner;
import com.github.tacplusdev.eventbus.grpc.WatchTraceHandler;
import com.github.tacplusdev.eventbus.kafka.KafkaEmbeddedBroker;
import com.github.tacplusdev.eventbus.kafka.KafkaPublisher;
import com.github.tacplusdev.eventbus.kafka.KafkaSubscriber;
import com.github.tacplusdev.eventbus.kafka.TopicManager;
import com.github.tacplusdev.eventbus.model.chassis.grpcserver.Authorizer;
import com.github.tacplusdev.eventbus.model.chassis.key.ImmutableKey;
import com.github.tacplusdev.eventbus.model.chassis.key.KeyHelpers;
import com.github.tacplusdev.eventbus.model.chassis.servicemanager.Auth;
import com.github.tacplusdev.eventbus.model.chassis.servicemanager.Caller;
import com.github.tacplusdev.eventbus.model.chassis.token.TokenWrapper;
import com.github.tacplusdev.eventbus.model.types.services.eventbus.Eventbus;
import com.github.tacplusdev.eventbus.model.types.sys.jwk.JwkOuterClass;
import com.github.tacplusdev.eventbus.model.types.sys.key.KeyOuterClass;
import com.github.tacplusdev.eventbus.model.types.sys.trace.Trace;

import com.google.protobuf.Message;

import io.grpc.CallOptions;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;

import org.apache.kafka.common.Uuid;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The trace topic admits the fleet's services that declare
 * {@code (spec.event_publish)} on it (eventbus#63, tacplus-dev/tacplus#265),
 * and nobody else. gateway (gateway#101's TracePublisher, a test-depend) and
 * kernel (kernel#113) declare it; their hops, published over a real gRPC socket
 * through the generated per-topic bindings and the real chassis Authorizer,
 * land on the embedded Kafka trace topic and reach a WatchTrace through the
 * production {@link TraceTopicDispatch}: whole on the watch of the event's
 * tid, a marker on another tenant's. A person's, an anonymous and an
 * undeclared service's publish are refused and reach no watch.
 *
 * <p>The event's {@code tid}/{@code peer} are the publisher's statement: the
 * gateway, a /system service with no tid of its own, publishes the tid of the
 * caller it served, and eventbus neither stamps nor checks it.
 */
class TracePublisherAdmissionTest {

    private static final String AUDIENCE = "eventbus";
    private static final String TENANT = "acme0001";
    private static final String OTHER_TENANT = "beta0002";

    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    @SuppressWarnings("unchecked")
    private static final MethodDescriptor<Message, Object> PUBLISH_TRACE =
            (MethodDescriptor<Message, Object>) (MethodDescriptor<?, ?>)
                    TypedEventBusBindings.PUBLISH_TO_TRACE_EVENT_BUS_TRACE_EVENTS;

    private static KafkaEmbeddedBroker broker;
    private static TopicManager topicManager;
    private static KafkaPublisher publisher;
    private static KafkaSubscriber subscriber;
    private static ImmutableKey key;
    private static Server server;
    private static WatchTraceHandler watchTrace;
    private static TraceTokenSigner kernelSigner;
    private static TraceTopicDispatch dispatch;

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void start() throws Exception {
        Uuid clusterId = KafkaEmbeddedBroker.clusterIdFromSeed("trace-publisher-admission-test");
        broker = new KafkaEmbeddedBroker(
                1, KafkaEmbeddedBroker.Role.COMBINED, tempDir.resolve("kafka-data"),
                "localhost", 22192, 22193,
                List.of(new KafkaEmbeddedBroker.Peer(1, "localhost", 22193)), clusterId,
                new KafkaEmbeddedBroker.BrokerDefaults(1, 1, 1), null);
        String bootstrap = broker.localAddress();
        Thread.sleep(3000);
        topicManager = new TopicManager(bootstrap, 1, 1, 1);
        publisher = new KafkaPublisher(bootstrap);
        subscriber = new KafkaSubscriber(bootstrap);

        kernelSigner = new TraceTokenSigner("kernel-1");
        watchTrace = new WatchTraceHandler(kernelSigner::keyFor, TraceTokenSigner.grantingAsClaimed("tenant"));
        String traceTopic = TopicRegistry.TOPIC_TRACE_EVENT_BUS_TRACE_EVENTS;
        topicManager.markEphemeral(traceTopic);
        topicManager.ensureTopicExists(traceTopic);
        dispatch = new TraceTopicDispatch(subscriber, topicManager, watchTrace);

        key = ImmutableKey.from(KeyHelpers.newEd25519Key());
        Authorizer authorizer = authorizerWithKey(key);
        // Wired as EventBusHandler.additionalServices and the ServiceManager wire it.
        TypedEventBusBindings.registerMethodAuth(authorizer);
        ServerBuilder<?> builder = ServerBuilder.forPort(0);
        for (ServerServiceDefinition perTopic : TypedEventBusBindings.buildPerTopicLazy(
                () -> publisher, () -> subscriber, () -> topicManager, traceId -> { })) {
            ServerServiceDefinition svc = ServerInterceptors.intercept(
                    perTopic, Auth.requestIdInterceptor(), authorizer.authorizingInterceptor());
            builder.addService(ServerInterceptors.intercept(svc, authorizer.enforcingInterceptor()));
        }
        server = builder.build().start();

        // The dispatch consumer reads from LATEST: until its position is fixed a
        // hop is missed. Probe with eventbus's own hops until one reaches a watch.
        String probe = TraceTokenSigner.newTraceId();
        List<Trace.TraceEvent> probeWatch = watch(probe, TENANT);
        long deadline = System.currentTimeMillis() + 60_000;
        while (probeWatch.size() < 2 && System.currentTimeMillis() < deadline) {
            assertEquals(Status.Code.OK,
                    publish(serviceToken("spiffe://test/system/services/eventbus"), hop(probe, "eventbus", "")).getCode());
            Thread.sleep(500);
        }
        assertTrue(probeWatch.size() >= 2, "the trace dispatch consumer never delivered a probe hop");
    }

    @AfterAll
    static void stop() throws Exception {
        if (server != null) {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (dispatch != null) dispatch.close();
        if (watchTrace != null) watchTrace.shutdown();
        if (publisher != null) publisher.close();
        if (topicManager != null) topicManager.close();
        if (broker != null) broker.close();
    }

    @Test
    void declaredPublishers_hopsReachTheWatchOfTheirTid() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        List<Trace.TraceEvent> tenantWatch = watch(traceId, TENANT);
        List<Trace.TraceEvent> otherWatch = watch(traceId, OTHER_TENANT);

        // The gateway's hop carries the tid and peer of the person it proxied for.
        Trace.TraceEvent gatewayHop = hop(traceId, "gateway", "/tenants/" + TENANT + "/users/u1");
        // kernel's hop carries the tid of the tenant's service it served.
        Trace.TraceEvent kernelHop = hop(traceId, "kernel", "/tenants/" + TENANT + "/services/docmanager");

        assertEquals(Status.Code.OK, publish(serviceToken("spiffe://test/system/services/gateway"), gatewayHop).getCode(),
                "gateway declares event_publish on the trace topic and must be admitted");
        assertEquals(Status.Code.OK, publish(serviceToken("spiffe://test/system/services/kernel"), kernelHop).getCode(),
                "kernel declares event_publish on the trace topic and must be admitted");

        awaitSize(tenantWatch, 3);
        assertEquals(List.of(gatewayHop, kernelHop), tenantWatch.subList(1, 3),
                "the tenant's watch sees each declared publisher's hop whole");
        awaitSize(otherWatch, 3);
        for (Trace.TraceEvent marker : otherWatch.subList(1, 3)) {
            assertEquals(Trace.TraceEventKind.TRACE_EVENT_KIND_CROSSED_CONTEXT, marker.getKind());
            assertEquals("", marker.getTid());
            assertEquals("", marker.getPeer());
            assertEquals("", marker.getRound().getService());
        }
    }

    @Test
    void aPersonAnAnonymousAndAnUndeclaredService_areRefused_andReachNoWatch() throws Exception {
        String traceId = TraceTokenSigner.newTraceId();
        List<Trace.TraceEvent> tenantWatch = watch(traceId, TENANT);

        Status person = publish(userToken(), hop(traceId, "person", ""));
        assertEquals(Status.Code.PERMISSION_DENIED, person.getCode(), "a person must not publish a trace hop: " + person);
        Status anonymous = publish(null, hop(traceId, "anonymous", ""));
        assertEquals(Status.Code.UNAUTHENTICATED, anonymous.getCode(), "an anonymous caller must not publish: " + anonymous);
        Status tasks = publish(serviceToken("spiffe://test/system/services/tasks"), hop(traceId, "tasks", ""));
        assertEquals(Status.Code.PERMISSION_DENIED, tasks.getCode(),
                "a service that declares no event_publish on the trace topic must not publish: " + tasks);

        // A declared publisher's hop after the refusals: it arriving alone shows
        // none of the refused ones reached the topic.
        Trace.TraceEvent sentinel = hop(traceId, "gateway", "");
        assertEquals(Status.Code.OK, publish(serviceToken("spiffe://test/system/services/gateway"), sentinel).getCode());
        awaitSize(tenantWatch, 2);
        Thread.sleep(500);
        assertEquals(List.of(sentinel), tenantWatch.subList(1, tenantWatch.size()),
                "only the declared publisher's hop may reach the watch");
    }

    // ---- helpers ----

    private static Trace.TraceEvent hop(String traceId, String service, String peer) {
        return Trace.TraceEvent.newBuilder()
                .setTraceId(traceId)
                .setKind(Trace.TraceEventKind.TRACE_EVENT_KIND_INTERNAL_REQUEST)
                .setRound(Trace.TraceRound.newBuilder()
                        .setService(service)
                        .setInstanceId(service + "-0")
                        .setTimestampMs(System.currentTimeMillis()))
                .setTid(TENANT)
                .setPeer(peer)
                .build();
    }

    private static List<Trace.TraceEvent> watch(String traceId, String scope) throws Exception {
        List<Trace.TraceEvent> events = Collections.synchronizedList(new ArrayList<>());
        long now = System.currentTimeMillis() / 1000;
        watchTrace.subscribeTrace(
                new Caller("{\"sub\":\"spiffe://test/tenants/" + scope + "/services/skipper\",\"tid\":\"" + scope + "\"}", "r"),
                Eventbus.WatchTraceRequest.newBuilder()
                        .setTraceToken(kernelSigner.sign(traceId, scope, now - 10, now + 3000))
                        .build(),
                new StreamObserver<>() {
                    @Override public void onNext(Trace.TraceEvent value) { events.add(value); }
                    @Override public void onError(Throwable t) { }
                    @Override public void onCompleted() { }
                });
        assertEquals(1, events.size(), "a watch's first event is its trace id");
        return events;
    }

    private static void awaitSize(List<Trace.TraceEvent> events, int size) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (events.size() < size && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(size, events.size(), "events on the watch: " + events);
    }

    /** One publish stream carrying one event; returns its terminating status. */
    private static Status publish(String bearer, Trace.TraceEvent event) throws Exception {
        ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", server.getPort())
                .usePlaintext()
                .build();
        try {
            Metadata headers = new Metadata();
            if (bearer != null) {
                headers.put(AUTHORIZATION, bearer);
            }
            io.grpc.Channel authed = ClientInterceptors.intercept(
                    channel, MetadataUtils.newAttachHeadersInterceptor(headers));
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Status> status = new AtomicReference<>();
            StreamObserver<Message> req = ClientCalls.asyncBidiStreamingCall(
                    authed.newCall(PUBLISH_TRACE, CallOptions.DEFAULT),
                    new StreamObserver<Object>() {
                        @Override public void onNext(Object value) { }
                        @Override public void onError(Throwable t) {
                            status.set(t instanceof StatusRuntimeException
                                    ? ((StatusRuntimeException) t).getStatus()
                                    : Status.fromThrowable(t));
                            done.countDown();
                        }
                        @Override public void onCompleted() {
                            status.set(Status.OK);
                            done.countDown();
                        }
                    });
            req.onNext(event);
            req.onCompleted();
            assertTrue(done.await(30, TimeUnit.SECONDS), "publish did not terminate");
            return status.get();
        } finally {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static Authorizer authorizerWithKey(ImmutableKey key) {
        byte[] spki = key.getPublicKey().getEncoded();
        byte[] raw = new byte[32];
        System.arraycopy(spki, spki.length - 32, raw, 0, 32);
        JwkOuterClass.Jwk jwk = JwkOuterClass.Jwk.newBuilder()
                .setKid(key.getProto().getId())
                .setKty(KeyOuterClass.KeyType.KEY_TYPE_OKP)
                .setCrv("Ed25519")
                .setX(Base64.getUrlEncoder().withoutPadding().encodeToString(raw))
                .build();
        Map<String, JwkOuterClass.Jwk> entries = new HashMap<>();
        entries.put(jwk.getKid(), jwk);
        return new Authorizer(sink -> sink.update(entries));
    }

    /** A /system service's eventbus-audience S2S token: no tid of its own. */
    private static String serviceToken(String subject) throws Exception {
        TokenWrapper tok = TokenWrapper.create()
                .setIssuer("test-issuer")
                .setAudience(AUDIENCE)
                .setExpiration(System.currentTimeMillis() / 1000 + 3600)
                .setSubType("service")
                .setSubject(subject)
                .setNamespace("/system");
        tok.sign(key);
        return "Bearer " + tok.getBase64();
    }

    /** A person of the tenant: an eventbus-audience user token. */
    private static String userToken() throws Exception {
        TokenWrapper tok = TokenWrapper.create()
                .setIssuer("test-issuer")
                .setAudience(AUDIENCE)
                .setExpiration(System.currentTimeMillis() / 1000 + 3600)
                .setSubType("user")
                .setSubject("spiffe://test/tenants/" + TENANT + "/users/u1")
                .setTid(TENANT)
                .setNamespace("/tenants/" + TENANT);
        tok.sign(key);
        return "Bearer " + tok.getBase64();
    }
}
