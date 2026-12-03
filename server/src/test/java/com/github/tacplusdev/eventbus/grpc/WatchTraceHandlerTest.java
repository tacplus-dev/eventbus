// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tacplusdev.eventbus.model.types.sys.trace.Trace;
import io.grpc.stub.ServerCallStreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WatchTrace's trace ids and what a trace leaves behind (#63, tacplus#265):
 * an id is 22 base64url characters (128 bits from a CSPRNG), the format field
 * 200 carries on every hop; the id is never logged, on open, on a failed send,
 * on cancel or at shutdown; and nothing about a trace remains once its stream
 * ends.
 */
class WatchTraceHandlerTest {

    private ch.qos.logback.classic.Logger logger;
    private Level savedLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void captureLogs() {
        org.slf4j.Logger slf4j = LoggerFactory.getLogger(WatchTraceHandler.class);
        assertInstanceOf(ch.qos.logback.classic.Logger.class, slf4j,
                "the server logs through logback; this test reads its log lines there");
        logger = (ch.qos.logback.classic.Logger) slf4j;
        savedLevel = logger.getLevel();
        // DEBUG too: a debug line with the id would reach a fleet that turns it on.
        logger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(appender);
        logger.setLevel(savedLevel);
    }

    @Test
    void aTraceIdIs22Base64urlCharacters_andEachIsNew() throws Exception {
        WatchTraceHandler handler = new WatchTraceHandler();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            List<Trace.TraceEvent> events = new ArrayList<>();
            handler.subscribeTrace(null, new Stream(events));
            String id = events.get(0).getTraceId();
            assertTrue(id.matches("[A-Za-z0-9_-]{22}"), "not 22 base64url characters: " + id);
            assertTrue(seen.add(id), "a trace id was drawn twice");
        }
    }

    @Test
    void theTraceIdIsNeverLogged_andNothingRemainsAfterTheStreamEnds() throws Exception {
        WatchTraceHandler handler = new WatchTraceHandler();

        // One stream the client cancels, one whose send fails, one open at shutdown.
        List<Trace.TraceEvent> cancelledEvents = new ArrayList<>();
        Stream cancelled = new Stream(cancelledEvents);
        handler.subscribeTrace(null, cancelled);
        String cancelledId = cancelledEvents.get(0).getTraceId();

        List<Trace.TraceEvent> brokenEvents = new ArrayList<>();
        Stream broken = new Stream(brokenEvents);
        handler.subscribeTrace(null, broken);
        String brokenId = brokenEvents.get(0).getTraceId();

        List<Trace.TraceEvent> openEvents = new ArrayList<>();
        handler.subscribeTrace(null, new Stream(openEvents));
        String openId = openEvents.get(0).getTraceId();
        assertEquals(3, handler.activeStreamCount());

        cancelled.cancel();
        broken.failSends = true;
        handler.dispatch(Trace.TraceEvent.newBuilder().setTraceId(brokenId).build());
        assertEquals(1, handler.activeStreamCount(),
                "a cancelled stream and a stream whose send failed must leave nothing behind");

        // An event for an ended trace reaches no one.
        handler.dispatch(Trace.TraceEvent.newBuilder().setTraceId(cancelledId).build());
        assertEquals(1, cancelledEvents.size(), "an ended trace must get no more events");

        handler.shutdown();
        assertEquals(0, handler.activeStreamCount());

        assertFalse(appender.list.isEmpty(), "the stream lifecycle should still be logged");
        for (ILoggingEvent line : appender.list) {
            String text = line.getFormattedMessage()
                    + (line.getThrowableProxy() == null ? "" : line.getThrowableProxy().getMessage());
            for (String id : List.of(cancelledId, brokenId, openId)) {
                assertFalse(text.contains(id), "a log line carries a trace id: " + line.getMessage());
            }
        }
    }

    /** A server stream that records what it is sent; it can be cancelled, or fail its sends. */
    private static final class Stream extends ServerCallStreamObserver<Trace.TraceEvent> {
        private final List<Trace.TraceEvent> events;
        private Runnable onCancel;
        boolean failSends;

        Stream(List<Trace.TraceEvent> events) {
            this.events = events;
        }

        void cancel() {
            onCancel.run();
        }

        @Override public void onNext(Trace.TraceEvent value) {
            if (failSends) throw new IllegalStateException("send failed on " + value.getTraceId());
            events.add(value);
        }
        @Override public void onError(Throwable t) { }
        @Override public void onCompleted() { }
        @Override public boolean isCancelled() { return false; }
        @Override public void setOnCancelHandler(Runnable onCancelHandler) { this.onCancel = onCancelHandler; }
        @Override public void setCompression(String compression) { }
        @Override public boolean isReady() { return true; }
        @Override public void setOnReadyHandler(Runnable onReadyHandler) { }
        @Override public void request(int count) { }
        @Override public void setMessageCompression(boolean enable) { }
        @Override public void disableAutoInboundFlowControl() { }
    }
}
