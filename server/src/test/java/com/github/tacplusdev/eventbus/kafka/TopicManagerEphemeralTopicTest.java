// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.kafka;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.config.ConfigResource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The trace topic is ephemeral (#63, tacplus#265): a trace is never recorded,
 * so its events stay on the broker only as long as Kafka needs to fan them out
 * to the nodes' WatchTrace streams, not the default retention every other
 * topic gets. A trace topic an older eventbus created with that default is
 * brought down to it too.
 */
class TopicManagerEphemeralTopicTest {

    private static KafkaEmbeddedBroker broker;
    private static Admin admin;
    private static TopicManager topicManager;

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void startBroker() throws Exception {
        Uuid clusterId = KafkaEmbeddedBroker.clusterIdFromSeed("topic-manager-ephemeral-topic-test");
        KafkaEmbeddedBroker.BrokerDefaults defaults =
                new KafkaEmbeddedBroker.BrokerDefaults(1, 1, 1);
        List<KafkaEmbeddedBroker.Peer> voters =
                List.of(new KafkaEmbeddedBroker.Peer(1, "localhost", 21393));

        broker = new KafkaEmbeddedBroker(
                1, KafkaEmbeddedBroker.Role.COMBINED, tempDir.resolve("kafka-data"),
                "localhost", 21392, 21393,
                voters, clusterId, defaults, null);
        Thread.sleep(3000);

        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.localAddress());
        admin = Admin.create(props);
        // 168h, the default retention a recorded topic gets.
        topicManager = new TopicManager(broker.localAddress(), 1, 1, 168);
    }

    @AfterAll
    static void stopBroker() {
        if (topicManager != null) topicManager.close();
        if (admin != null) admin.close();
        if (broker != null) broker.close();
    }

    @Test
    void anEphemeralTopicIsCreatedWithTheShortestRetention() throws Exception {
        String topic = "test.ephemeral.New";
        topicManager.markEphemeral(topic);
        topicManager.ensureTopicExists(topic);

        assertEphemeral(topic);
    }

    @Test
    void anEphemeralTopicCreatedWithTheDefaultRetentionIsBroughtDownToIt() throws Exception {
        String topic = "test.ephemeral.Existing";
        TopicManager older = new TopicManager(broker.localAddress(), 1, 1, 168);
        try {
            older.ensureTopicExists(topic);
        } finally {
            older.close();
        }
        assertEquals(String.valueOf(168 * 3600_000L), config(topic).get("retention.ms").value());

        topicManager.markEphemeral(topic);
        topicManager.ensureTopicExists(topic);

        assertEphemeral(topic);
    }

    @Test
    void anotherTopicKeepsTheDefaultRetention() throws Exception {
        String topic = "test.ephemeral.Recorded";
        topicManager.markEphemeral("test.ephemeral.SomethingElse");
        topicManager.ensureTopicExists(topic);

        assertEquals(String.valueOf(168 * 3600_000L), config(topic).get("retention.ms").value());
    }

    private static void assertEphemeral(String topic) throws Exception {
        Config config = config(topic);
        assertEquals(String.valueOf(TopicManager.EPHEMERAL_RETENTION_MS), config.get("retention.ms").value(),
                "retention.ms of " + topic);
        assertEquals(String.valueOf(TopicManager.EPHEMERAL_RETENTION_MS), config.get("segment.ms").value(),
                "segment.ms of " + topic + ": Kafka deletes only closed segments");
        assertEquals("delete", config.get("cleanup.policy").value(), "cleanup.policy of " + topic);
    }

    private static Config config(String topic) throws Exception {
        ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
        return admin.describeConfigs(List.of(resource)).all().get().get(resource);
    }
}
