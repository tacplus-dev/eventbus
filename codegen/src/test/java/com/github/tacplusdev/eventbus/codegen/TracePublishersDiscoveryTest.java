// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.codegen;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The trace topic admits the services that declare (spec.event_publish) on it
 * (eventbus#63, tacplus-dev/tacplus#265): every service's hops of a traced call
 * are published there, so its publish policy is its owner's plus each declared
 * publisher's. No other topic's policy moves, and a declaration that would admit
 * anything but its own service fails generation.
 */
class TracePublishersDiscoveryTest {

    private static final String TRACE_PUBLISH = "PublishToTraceEvents";
    private static final String TRACE_SUBSCRIBE = "SubscribeToTraceEvents";

    @TempDir
    Path tempDir;

    @Test
    void traceTopic_publishAdmitsItsOwnerAndEveryDeclaredPublisher() throws IOException {
        Map<String, List<String>> auth = authOf(discover(fixture()), "trace_events");
        assertEquals(List.of("eventbus", "gateway", "kernel"), auth.get(TRACE_PUBLISH),
                "the declared publishers (gateway, kernel) join the owner on the publish rpc");
        assertEquals(List.of("eventbus"), auth.get(TRACE_SUBSCRIBE),
                "reading the trace topic stays eventbus's alone");
    }

    @Test
    void otherTopic_aDeclarationDoesNotWidenIt() throws IOException {
        // gateway also declares event_publish on letsencrypt's topic: only the
        // record's own producer surface (the registry's policy) decides there.
        Map<String, List<String>> auth = authOf(discover(fixture()), "stream");
        assertEquals(List.of("letsencrypt"), auth.get("PublishToStream"));
        assertEquals(List.of("stratum"), auth.get("SubscribeToStream"));
    }

    @Test
    void traceTopic_withNoDeclaredPublisher_staysOwnerOnly() throws IOException {
        JsonObject registry = fixture();
        for (var child : registry.getAsJsonArray("children")) {
            JsonObject node = child.getAsJsonObject();
            String name = node.get("name").getAsString();
            if (name.equals("gateway") || name.equals("kernel")) {
                node.remove("event_publishes");
            }
        }
        Map<String, List<String>> auth = authOf(discover(registry), "trace_events");
        assertEquals(List.of("eventbus"), auth.get(TRACE_PUBLISH));
    }

    @Test
    void aC2sDeclaration_failsGeneration() {
        IllegalStateException e = refused(binding -> {
            binding.addProperty("auth_model", "c2s");
            binding.remove("auth_services");
        });
        assertTrue(e.getMessage().contains("method_s2s"), e.getMessage());
    }

    @Test
    void anAuthDisabledDeclaration_failsGeneration() {
        IllegalStateException e = refused(binding -> binding.addProperty("auth_disabled", true));
        assertTrue(e.getMessage().contains("must not disable auth"), e.getMessage());
    }

    @Test
    void aDeclarationNamingAnotherService_failsGeneration() {
        IllegalStateException e = refused(binding -> binding.add("auth_services", strings("gateway", "tasks")));
        assertTrue(e.getMessage().contains("\"tasks\""), e.getMessage());
    }

    @Test
    void aDeclarationWithAPattern_failsGeneration() {
        IllegalStateException e = refused(binding -> binding.add("auth_services", strings("gate.*")));
        assertTrue(e.getMessage().contains("must name only its own service"), e.getMessage());
        assertThrows(IllegalStateException.class,
                () -> discover(withGatewayTraceBinding(b -> b.add("auth_services", strings("*")))));
    }

    @Test
    void aDeclarationNamingNoService_failsGeneration() {
        refused(binding -> binding.add("auth_services", new JsonArray()));
    }

    // ---- helpers ----

    private IllegalStateException refused(Consumer<JsonObject> edit) {
        return assertThrows(IllegalStateException.class, () -> discover(withGatewayTraceBinding(edit)));
    }

    /** The fixture with gateway's trace declaration edited. */
    private JsonObject withGatewayTraceBinding(Consumer<JsonObject> edit) {
        JsonObject registry = fixture();
        for (var child : registry.getAsJsonArray("children")) {
            JsonObject node = child.getAsJsonObject();
            if (!node.get("name").getAsString().equals("gateway")) {
                continue;
            }
            for (var b : node.getAsJsonArray("event_publishes")) {
                JsonObject binding = b.getAsJsonObject();
                if (binding.get("topic_ref").getAsString().equals("eventbus.TraceEventBus.trace_events")) {
                    edit.accept(binding);
                }
            }
        }
        return registry;
    }

    private JsonObject fixture() {
        try (var in = getClass().getClassLoader().getResourceAsStream("test-registry-trace-publishers.json")) {
            return JsonParser.parseString(new String(in.readAllBytes())).getAsJsonObject();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<TopicDiscovery.TopicField> discover(JsonObject registry) throws IOException {
        Path path = Files.createTempFile(tempDir, "registry", ".json");
        Files.writeString(path, registry.toString());
        return new TopicDiscovery(path).discoverTopics();
    }

    private static Map<String, List<String>> authOf(List<TopicDiscovery.TopicField> topics, String field) {
        return topics.stream()
                .filter(t -> t.getFieldName().equals(field))
                .findFirst()
                .orElseThrow()
                .getMethodAuthServices();
    }

    private static JsonArray strings(String... values) {
        JsonArray array = new JsonArray();
        for (String v : values) {
            array.add(v);
        }
        return array;
    }
}
