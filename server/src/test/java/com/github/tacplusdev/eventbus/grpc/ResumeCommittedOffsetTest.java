// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import com.github.tacplusdev.eventbus.kafka.KafkaEmbeddedBroker;
import com.github.tacplusdev.eventbus.kafka.KafkaPublisher;
import com.github.tacplusdev.eventbus.kafka.KafkaSubscriber;
import com.github.tacplusdev.eventbus.kafka.TopicManager;
import com.github.tacplusdev.eventbus.model.chassis.key.ImmutableKey;
import com.github.tacplusdev.eventbus.model.chassis.key.KeyHelpers;
import com.github.tacplusdev.eventbus.model.chassis.servicemanager.Auth;
import com.github.tacplusdev.eventbus.model.chassis.token.TokenWrapper;
import com.github.tacplusdev.eventbus.model.types.services.eventbus.Eventbus;
import com.github.tacplusdev.eventbus.model.types.sys.key.KeyOuterClass;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Empty;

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
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Subscribe that names a consumer group and leaves {@code start_from} unset
 * resumes that group from its committed offset.
 *
 * <p>An unset {@code start_from} used to mean LATEST whatever the group, so a
 * named group's subscriber that restarted (a pod roll, a reconnect) skipped
 * every record published while it was away, although Kafka held the group's
 * committed offset all along. A named group now seeks each partition to its
 * committed offset, or to the beginning where the group has committed nothing.
 * With no group there is nothing to resume, and an unset {@code start_from}
 * stays LATEST.
 *
 * <p>Real sessions against an embedded broker, driven through the real
 * SubscribeHandler under a gRPC context carrying a verified token.
 */
class ResumeCommittedOffsetTest {

    private static final String TOPIC = "test.resume.Events";

    private static final String SUB = "spiffe://test/system/services/stratum";

    private static KafkaEmbeddedBroker broker;
    private static String bootstrapAddress;
    private static TopicManager topicManager;
    private static KafkaPublisher publisher;
    private static ImmutableKey signingKey;

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void startBroker() throws Exception {
        Uuid clusterId = KafkaEmbeddedBroker.clusterIdFromSeed("resume-committed-offset-test");
        KafkaEmbeddedBroker.BrokerDefaults defaults =
                new KafkaEmbeddedBroker.BrokerDefaults(2, 1, 1);
        List<KafkaEmbeddedBroker.Peer> voters =
                List.of(new KafkaEmbeddedBroker.Peer(1, "localhost", 39393));

        broker = new KafkaEmbeddedBroker(
                1, KafkaEmbeddedBroker.Role.COMBINED, tempDir.resolve("kafka-data"),
                "localhost", 39392, 39393,
                voters, clusterId, defaults, null);

        bootstrapAddress = broker.localAddress();
        Thread.sleep(3000);

        topicManager = new TopicManager(bootstrapAddress, 2, 1, 1);
        publisher = new KafkaPublisher(bootstrapAddress);
        topicManager.ensureTopicExists(TOPIC);

        KeyOuterClass.Key proto = KeyHelpers.newEd25519Key();
        signingKey = ImmutableKey.from(proto);
    }

    @AfterAll
    static void stopBroker() {
        if (publisher != null) publisher.close();
        if (topicManager != null) topicManager.close();
        if (broker != null) broker.close();
    }

    /**
     * A named group with nothing committed reads from the beginning; after it
     * restarts it reads exactly what was published while it was away, and
     * nothing it had already consumed.
     */
    @Test
    void namedGroupUnsetStartFrom_afterRestart_receivesOnlyNewRecords() throws Exception {
        String group = "resume";
        String bound = SUB + "|" + group;

        publish("before", 6);

        KafkaSubscriber first = new KafkaSubscriber(bootstrapAddress);
        List<String> firstKeys = Collections.synchronizedList(new ArrayList<>());
        SubscribeHandler<Empty> firstHandler = subscribeAs(first, group, firstKeys);
        assertTrue(awaitCondition(() -> firstKeys.size() >= 6),
                "a named group with nothing committed should start from the beginning, received "
                        + firstKeys);
        // Every record it received is committed before it goes away.
        assertTrue(awaitCondition(() -> topicManager.getConsumerGroupLag(bound).totalLag() == 0
                        && !topicManager.getConsumerGroupLag(bound).partitionLags().isEmpty()),
                "the group should have committed what it consumed");

        firstHandler.onError(new RuntimeException("subscriber restarting"));
        assertTrue(awaitCondition(() -> first.getSessionsActive() == 0),
                "the first session should close");

        publish("while-away", 4);

        KafkaSubscriber second = new KafkaSubscriber(bootstrapAddress);
        List<String> secondKeys = Collections.synchronizedList(new ArrayList<>());
        SubscribeHandler<Empty> secondHandler = subscribeAs(second, group, secondKeys);
        assertTrue(awaitCondition(() -> secondKeys.size() >= 4),
                "the restarted group should receive what was published while it was away, received "
                        + secondKeys);
        // Anything redelivered would have arrived in the same polls.
        Thread.sleep(2000);
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            expected.add("while-away-" + i);
        }
        List<String> got = new ArrayList<>(secondKeys);
        Collections.sort(got);
        assertEquals(expected, got, "the restarted group should resume from its committed offset");

        secondHandler.onError(new RuntimeException("done"));
    }

    /** With no group there is nothing to resume: an unset start_from stays LATEST. */
    @Test
    void noGroupUnsetStartFrom_startsAtLatest() throws Exception {
        publish("backlog", 4);

        KafkaSubscriber subscriber = new KafkaSubscriber(bootstrapAddress);
        List<String> keys = Collections.synchronizedList(new ArrayList<>());
        SubscribeHandler<Empty> handler = subscribeAs(subscriber, "", keys);
        assertTrue(awaitCondition(() -> subscriber.getSessionsAssigned() >= 1),
                "the session should be assigned its partitions");

        // seekToEnd resolves on a later poll, so keep publishing until one arrives.
        long deadline = System.currentTimeMillis() + 30_000;
        for (int i = 0; keys.isEmpty() && System.currentTimeMillis() < deadline; i++) {
            publisher.publish(TOPIC, "live-" + i, Map.of(), new byte[0]).get(10, TimeUnit.SECONDS);
            Thread.sleep(500);
        }
        assertTrue(!keys.isEmpty(), "the session should receive records published after it started");
        for (String key : new ArrayList<>(keys)) {
            assertTrue(key.startsWith("live-"), "a session with no group should start at latest, received " + keys);
        }

        handler.onError(new RuntimeException("done"));
    }

    // ---- helpers ----

    private static void publish(String prefix, int count) throws Exception {
        for (int i = 0; i < count; i++) {
            // An empty payload parses as Empty; the key tells the records apart.
            publisher.publish(TOPIC, prefix + "-" + i, Map.of(), new byte[0]).get(10, TimeUnit.SECONDS);
        }
    }

    /**
     * Subscribes through the real handler with start_from unset, as the caller
     * {@link #SUB}, collecting each record's key.
     */
    private static SubscribeHandler<Empty> subscribeAs(
            KafkaSubscriber subscriber, String group, List<String> keys) {
        TokenWrapper token = TokenWrapper.create()
                .setIssuer("test-issuer")
                .setAudience("eventbus")
                .setExpiration(System.currentTimeMillis() / 1000 + 3600)
                .setSubType("service")
                .setSubject(SUB)
                .setNamespace("/local/test");
        token.sign(signingKey);

        AtomicReference<Throwable> error = new AtomicReference<>();
        SubscribeHandler<Empty> handler = new SubscribeHandler<>(
                subscriber, TOPIC, collectingObserver(keys, error), Empty::parseFrom);

        Context ctx = Auth.withVerifiedTokenSlot(Context.current());
        ctx.run(() -> {
            Auth.recordVerifiedToken(token);
            handler.onNext(Eventbus.SubscribeRequest.newBuilder()
                    .setConsumerGroup(group)
                    .build());
        });
        assertNull(error.get(), "subscribe should not have failed");
        return handler;
    }

    private static StreamObserver<DynamicMessage> collectingObserver(
            List<String> keys, AtomicReference<Throwable> error) {
        return new StreamObserver<>() {
            @Override public void onNext(DynamicMessage value) {
                Descriptors.Descriptor record = value.getDescriptorForType();
                DynamicMessage meta = (DynamicMessage) value.getField(record.findFieldByName("meta"));
                ByteString key = (ByteString) meta.getField(
                        meta.getDescriptorForType().findFieldByName("key"));
                keys.add(key.toStringUtf8());
            }
            @Override public void onError(Throwable t) { error.set(t); }
            @Override public void onCompleted() { }
        };
    }

    private static boolean awaitCondition(BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(500);
        }
        return false;
    }
}
