// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.tacplusdev.eventbus.generated.TopicRegistry;
import com.github.tacplusdev.eventbus.grpc.WatchTraceHandler;
import com.github.tacplusdev.eventbus.kafka.KafkaSubscriber;
import com.github.tacplusdev.eventbus.kafka.TopicManager;
import com.github.tacplusdev.eventbus.model.types.sys.trace.Trace;

/**
 * Fans the trace topic's events out to this node's WatchTrace streams (#63):
 * every hop a fleet service publishes to eventbus.TraceEventBus.trace_events
 * reaches {@link WatchTraceHandler#dispatch}, which shows it whole or as a
 * marker by its {@code tid}. A trace is never recorded: the topic is
 * ephemeral, and LATEST replays none of it.
 */
final class TraceTopicDispatch implements AutoCloseable {

	private static final Logger logger = LoggerFactory.getLogger(TraceTopicDispatch.class);

	private final KafkaSubscriber.Session session;
	private final Thread thread;

	TraceTopicDispatch(KafkaSubscriber subscriber, TopicManager topicManager, WatchTraceHandler watchTraceHandler) {
		String traceTopic = TopicRegistry.TOPIC_TRACE_EVENT_BUS_TRACE_EVENTS;
		topicManager.markEphemeral(traceTopic);
		KafkaSubscriber.SeekParams seekParams = new KafkaSubscriber.SeekParams(
				KafkaSubscriber.SeekMode.LATEST, 0, 0, "eventbus-trace-dispatch",
				false, KafkaSubscriber.BackpressurePolicy.BUFFER, 1, List.of());
		session = subscriber.createSession(traceTopic, seekParams);
		thread = new Thread(() -> session.run(seekParams, record -> {
			try {
				Trace.TraceEvent event = Trace.TraceEvent.parseFrom(record.value());
				watchTraceHandler.dispatch(event);
			} catch (Exception e) {
				logger.warn("Failed to parse trace event at offset={}: {}", record.offset(), e.getMessage());
			}
			return true;
		}), "eventbus-trace-dispatch");
		thread.setDaemon(true);
		thread.start();
		logger.info("Trace dispatch consumer started on topic {}", traceTopic);
	}

	@Override
	public void close() {
		thread.interrupt();
		session.close();
	}
}
