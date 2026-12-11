// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.kafka;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.DescribeConfigsResult;
import org.apache.kafka.common.KafkaFuture;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.kafka.common.internals.KafkaFutureImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An ephemeral topic's configs are set when ensureTopicExists returns, as the
 * broker reports them (tacplus#1169). The controller acks a create or an
 * alter once it has committed it, but DescribeConfigs is answered from the
 * broker's metadata image, which replays that commit on its own queue: a
 * release gate read the 168h retention right after the alter was acked, and
 * a loaded run found no topic right after an acked create. A recorded topic
 * that ensureTopicExists creates is waited for the same way.
 *
 * <p>The admin client in front of the embedded broker answers the first
 * describeConfigs of a topic as a broker that has not replayed the change
 * yet, so the window is hit every run. The test then reads the configs
 * through that same client, as the gate did.
 */
class TopicManagerConfigConvergenceTest {

    private static final String EXISTING = "test.convergence.Existing";
    private static final String FRESH = "test.convergence.Fresh";
    private static final String STALE = "test.convergence.Stale";
    private static final String RECORDED = "test.convergence.Recorded";
    private static final int STALE_CALLS = 3;

    private static KafkaEmbeddedBroker broker;
    private static Admin realAdmin;
    private static final List<TopicManager> managers = new ArrayList<>();

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void startBroker() throws Exception {
        broker = new KafkaEmbeddedBroker(
                1, KafkaEmbeddedBroker.Role.COMBINED, tempDir.resolve("kafka-data"),
                "localhost", 22292, 22293, List.of(new KafkaEmbeddedBroker.Peer(1, "localhost", 22293)),
                KafkaEmbeddedBroker.clusterIdFromSeed("config-convergence-test"),
                new KafkaEmbeddedBroker.BrokerDefaults(1, 1, 1), null);
        realAdmin = newAdmin();
        TopicManager setup = new TopicManager(broker.localAddress(), 1, 1, 168);
        managers.add(setup);
        setup.ensureTopicExists(EXISTING);
        setup.ensureTopicExists(STALE);

        // Take the pre-alter snapshots only after the broker can see both topics.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!realAdmin.listTopics().names().get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                .containsAll(List.of(EXISTING, STALE))) {
            assertTrue(System.nanoTime() < deadline, "broker did not list the setup topics");
            Thread.sleep(100);
        }
    }

    @AfterAll
    static void stopBroker() {
        managers.forEach(TopicManager::close);
        if (realAdmin != null) realAdmin.close();
        if (broker != null) broker.close();
    }

    @Test
    void waitsForAlteredConfigs() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Admin proxy = laggingAdmin(EXISTING, preChangeConfig(EXISTING), STALE_CALLS, calls);
        TopicManager manager = new TopicManager(proxy, 1, 1, 168);
        managers.add(manager);
        manager.markEphemeral(EXISTING);
        manager.ensureTopicExists(EXISTING);

        assertEphemeral(proxy, EXISTING);
        assertEphemeral(realAdmin, EXISTING);
    }

    @Test
    void waitsForCreatedTopicToBecomeVisible() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        KafkaFutureImpl<Config> unknown = new KafkaFutureImpl<>();
        unknown.completeExceptionally(new UnknownTopicOrPartitionException(FRESH));
        Admin proxy = laggingAdmin(FRESH, unknown, STALE_CALLS, calls);
        TopicManager manager = new TopicManager(proxy, 1, 1, 168);
        managers.add(manager);
        manager.markEphemeral(FRESH);
        manager.ensureTopicExists(FRESH);

        assertEphemeral(proxy, FRESH);
        assertEphemeral(realAdmin, FRESH);
    }

    @Test
    void waitsForCreatedRecordedTopicToBecomeVisible() throws Exception {
        KafkaFutureImpl<Config> unknown = new KafkaFutureImpl<>();
        unknown.completeExceptionally(new UnknownTopicOrPartitionException(RECORDED));
        Admin proxy = laggingAdmin(RECORDED, unknown, STALE_CALLS, new AtomicInteger());
        TopicManager manager = new TopicManager(proxy, 1, 1, 168);
        managers.add(manager);
        manager.ensureTopicExists(RECORDED);

        for (Admin admin : List.of(proxy, realAdmin)) {
            Config config = config(admin, RECORDED);
            assertEquals("604800000", config.get("retention.ms").value(), "retention.ms of " + RECORDED);
            assertEquals("lz4", config.get("compression.type").value(), "compression.type of " + RECORDED);
        }
    }

    @Test
    void timesOutWithoutCachingTheTopic() throws Exception {
        Admin proxy = laggingAdmin(STALE, preChangeConfig(STALE), Integer.MAX_VALUE, new AtomicInteger());
        TopicManager manager = new TopicManager(proxy, 1, 1, 168, Duration.ofMillis(500));
        managers.add(manager);
        manager.markEphemeral(STALE);

        for (int attempt = 0; attempt < 2; attempt++) {
            IllegalStateException error = assertThrows(IllegalStateException.class, () -> manager.ensureTopicExists(STALE));
            for (String detail : List.of(STALE, "retention.ms", "604800000", "60000", "500ms")) {
                assertTrue(error.getMessage().contains(detail), error.getMessage());
            }
        }
    }

    private static Admin newAdmin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.localAddress()));
    }

    private static Config config(String topic) throws Exception {
        return config(realAdmin, topic);
    }

    private static Config config(Admin admin, String topic) throws Exception {
        ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
        return admin.describeConfigs(List.of(resource)).all().get().get(resource);
    }

    private static KafkaFuture<Config> preChangeConfig(String topic) throws Exception {
        Config config = config(topic);
        assertEquals("604800000", config.get("retention.ms").value());
        return KafkaFuture.completedFuture(config);
    }

    private static void assertEphemeral(Admin admin, String topic) throws Exception {
        Config config = config(admin, topic);
        assertEquals("60000", config.get("retention.ms").value(), "retention.ms of " + topic);
        assertEquals("60000", config.get("segment.ms").value(), "segment.ms of " + topic);
        assertEquals("delete", config.get("cleanup.policy").value(), "cleanup.policy of " + topic);
        assertEquals("lz4", config.get("compression.type").value(), "compression.type of " + topic);
    }

    private static Admin laggingAdmin(String topic, KafkaFuture<Config> reply, int staleCalls, AtomicInteger calls) {
        Admin delegate = newAdmin();
        ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
        return (Admin) Proxy.newProxyInstance(
                Admin.class.getClassLoader(), new Class<?>[]{Admin.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("describeConfigs")
                            && args[0] instanceof Collection<?> resources && resources.contains(resource)
                            && calls.incrementAndGet() <= staleCalls) {
                        return new DescribeConfigsResult(Map.of(resource, reply)) {};
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException ite) {
                        throw ite.getCause();
                    }
                });
    }
}
