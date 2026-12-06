// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import com.github.tacplusdev.eventbus.model.chassis.jwk.ImmutableJwk;
import com.github.tacplusdev.eventbus.model.chassis.servicemanager.Caller;
import com.github.tacplusdev.eventbus.model.chassis.token.TraceTokens;
import com.github.tacplusdev.eventbus.model.s2sm.internal.grpc.servers.services.eventbus.TraceSession;
import com.github.tacplusdev.eventbus.model.types.services.eventbus.Eventbus;
import com.github.tacplusdev.eventbus.model.types.sys.errors.ProtoException;
import com.github.tacplusdev.eventbus.model.types.sys.trace.Trace;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * WatchTrace (TraceSession/SubscribeTrace) on kernel trace tokens (#63,
 * tacplus-dev/tacplus#265, kernel#113).
 *
 * A watch:
 * 1. The caller is authenticated (the generated wrapper: any user, any
 *    service) and presents a trace token.
 * 2. eventbus verifies the token against the kernel's JWKS
 *    ({@link TraceTokens#verify}): UNAUTHENTICATED, naming the failed check,
 *    when it does not.
 * 3. The kernel decides whether the caller holds a trace role covering the
 *    token's scope and audits the watch, allowed or refused
 *    ({@link TraceWatchAuthorizer}, kernel.Mint/AuthorizeTraceWatch).
 *    eventbus keeps no role policy of its own.
 * 4. The first event carries only the trace id; then each hop's TraceEvent
 *    as {@link #dispatch} receives it from the trace topic, until the caller
 *    closes the stream or the token's exp, whichever comes first.
 * 5. A tenant-scoped watch sees a hop of another tenant (or of none) only as
 *    one TRACE_EVENT_KIND_CROSSED_CONTEXT event: the trace id, the kind and
 *    the time. A platform watch sees every hop.
 *
 * Neither the token nor the trace id is ever logged or kept: a watch lives in
 * memory while its stream is open, and nothing remains once it ends.
 */
public class WatchTraceHandler implements TraceSession.TraceSessionHandler {

    private static final Logger logger = LoggerFactory.getLogger(WatchTraceHandler.class);

    /**
     * The kernel's answer to one watch (kernel.AuthorizeTraceWatchResponse):
     * the token's trace id, scope and exp, as the kernel verified them, and
     * the grant it was allowed under ("tenant", "platform" or "requester").
     */
    public record WatchGrant(String traceId, String scope, long exp, String role) { }

    /**
     * Asks the kernel whether a caller may watch the trace a token names, and
     * has it audit the watch (kernel.Mint/AuthorizeTraceWatch, kernel#113).
     * Returns the grant, or throws the kernel's refusal: UNAUTHENTICATED for a
     * token that does not verify, PERMISSION_DENIED for a watcher holding no
     * trace role that covers its scope.
     */
    @FunctionalInterface
    public interface TraceWatchAuthorizer {
        /**
         * @param traceToken the token SubscribeTrace was given
         * @param watcher    the caller's sub claim (a SPIFFE URI)
         * @param watcherTid the caller's tid claim, "" when it has none
         * @param traceId    the inbound request's field 200, which the kernel
         *                   call carries (tacplus-dev/looper#51)
         */
        WatchGrant authorize(String traceToken, String watcher, String watcherTid, String traceId)
                throws ProtoException;
    }

    /**
     * The authorizer until kernel.Mint/AuthorizeTraceWatch reaches the
     * registry's kernel contract, which eventbus generates its kernel client
     * from: every watch is refused (UNAVAILABLE). Without the kernel there is
     * neither a role decision nor an audit, and a watch needs both.
     */
    public static final TraceWatchAuthorizer KERNEL_NOT_AVAILABLE = (token, watcher, tid, traceId) -> {
        throw new ProtoException(ProtoException.UNAVAILABLE,
                "trace watch: the kernel's AuthorizeTraceWatch is not available");
    };

    /** One open watch: a stream, the scope it may see, and when it ends. */
    private final class Watch {
        final String traceId;
        final StreamObserver<Trace.TraceEvent> observer;
        final String scope;
        final long expEpochSeconds;
        final AtomicBoolean ended = new AtomicBoolean();
        volatile ScheduledFuture<?> endAtExp;

        Watch(String traceId, StreamObserver<Trace.TraceEvent> observer, String scope, long expEpochSeconds) {
            this.traceId = traceId;
            this.observer = observer;
            this.scope = scope;
            this.expEpochSeconds = expEpochSeconds;
        }

        boolean seesEveryHop() {
            return TraceTokens.SCOPE_PLATFORM.equals(scope);
        }

        void send(Trace.TraceEvent event) {
            synchronized (observer) {
                observer.onNext(event);
            }
        }

        /** Forgets the watch; completes its stream when complete is set. Idempotent. */
        void end(boolean complete) {
            if (!ended.compareAndSet(false, true)) {
                return;
            }
            watches.computeIfPresent(traceId, (id, set) -> {
                set.remove(this);
                return set.isEmpty() ? null : set;
            });
            ScheduledFuture<?> timer = endAtExp;
            if (timer != null) {
                timer.cancel(false);
            }
            if (complete) {
                try {
                    synchronized (observer) {
                        observer.onCompleted();
                    }
                } catch (Exception e) {
                    // The stream is closed already.
                }
            }
        }
    }

    /** The open watches by trace id; one trace may have several watchers. */
    private final ConcurrentHashMap<String, Set<Watch>> watches = new ConcurrentHashMap<>();

    private final Function<String, ImmutableJwk> keyFor;
    private final TraceWatchAuthorizer authorizer;
    private final LongSupplier nowEpochSeconds;
    private final ScheduledExecutorService expiry;

    /**
     * @param keyFor          the kernel JWKS key of a kid, or null
     * @param authorizer      the kernel's watch decision and audit
     * @param nowEpochSeconds the clock tokens are checked against
     * @param expiry          ends each watch at its token's exp
     */
    public WatchTraceHandler(Function<String, ImmutableJwk> keyFor, TraceWatchAuthorizer authorizer,
                             LongSupplier nowEpochSeconds, ScheduledExecutorService expiry) {
        this.keyFor = keyFor;
        this.authorizer = authorizer;
        this.nowEpochSeconds = nowEpochSeconds;
        this.expiry = expiry;
    }

    /** A handler on the system clock, with its own expiry thread. */
    public WatchTraceHandler(Function<String, ImmutableJwk> keyFor, TraceWatchAuthorizer authorizer) {
        this(keyFor, authorizer, () -> System.currentTimeMillis() / 1000,
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "eventbus-trace-expiry");
                    t.setDaemon(true);
                    return t;
                }));
    }

    /**
     * Dispatches a hop's trace event to every open watch of its trace: as it
     * is to a platform watch and to a tenant watch of the hop's tenant, as a
     * crossed-context marker to any other. Events of no open watch are
     * dropped.
     */
    public void dispatch(Trace.TraceEvent event) {
        String traceId = event.getTraceId();
        if (traceId.isEmpty()) {
            return;
        }
        Set<Watch> open = watches.get(traceId);
        if (open == null) {
            return;
        }
        long now = nowEpochSeconds.getAsLong();
        for (Watch watch : open) {
            if (now >= watch.expEpochSeconds) {
                watch.end(true);
                continue;
            }
            Trace.TraceEvent shown = watch.seesEveryHop() || watch.scope.equals(event.getTid())
                    ? event
                    : crossedContext(event);
            try {
                watch.send(shown);
            } catch (Exception e) {
                // Neither the id nor the exception, whose message may quote the event.
                logger.debug("Trace stream send failed ({}), removing", e.getClass().getSimpleName());
                watch.end(false);
            }
        }
    }

    /** What a tenant watch sees of a hop outside its tenant: the trace id, the kind and the time. */
    static Trace.TraceEvent crossedContext(Trace.TraceEvent hop) {
        return Trace.TraceEvent.newBuilder()
                .setTraceId(hop.getTraceId())
                .setKind(Trace.TraceEventKind.TRACE_EVENT_KIND_CROSSED_CONTEXT)
                .setRound(Trace.TraceRound.newBuilder()
                        .setTimestampMs(hop.getRound().getTimestampMs())
                        .build())
                .build();
    }

    @Override
    public void subscribeTrace(Caller caller, Eventbus.WatchTraceRequest request,
                               StreamObserver<Trace.TraceEvent> responseObserver) throws ProtoException {
        if (caller == null || caller.getSubject().isEmpty()) {
            throw ProtoException.newErrUnauthorized(null, "trace watch: no authenticated caller");
        }
        long now = nowEpochSeconds.getAsLong();
        Trace.TraceTokenClaims claims;
        try {
            claims = TraceTokens.verify(request.getTraceToken(), keyFor, now);
        } catch (TraceTokens.InvalidTraceTokenException e) {
            // The message names the failed check, never the token.
            logger.info("Trace watch refused: {}", e.getMessage());
            throw ProtoException.newErrUnauthorized(null, "%s", e.getMessage());
        }

        // The kernel decides the role and audits the watch, allowed or refused.
        WatchGrant grant;
        try {
            grant = authorizer.authorize(request.getTraceToken(), caller.getSubject(), caller.getTid(),
                    request.getTraceId());
        } catch (ProtoException e) {
            logger.info("Trace watch refused by the kernel (code {})", e.getCode());
            throw e;
        }
        if (grant == null || !claims.getId().equals(grant.traceId()) || !claims.getScope().equals(grant.scope())) {
            logger.warn("Trace watch refused: the kernel's grant does not match the token");
            throw ProtoException.newErrPermissionDenied(null, "trace watch: the grant does not match the token");
        }
        // No renewal: the token's exp ends the watch (the kernel's, if earlier).
        long exp = grant.exp() > 0 ? Math.min(claims.getExp(), grant.exp()) : claims.getExp();
        if (exp <= now) {
            throw ProtoException.newErrUnauthorized(null, "trace token: expired");
        }

        Watch watch = new Watch(claims.getId(), responseObserver, claims.getScope(), exp);
        // First event: the trace id alone, before any hop's.
        watch.send(Trace.TraceEvent.newBuilder().setTraceId(watch.traceId).build());

        watches.computeIfAbsent(watch.traceId, id -> ConcurrentHashMap.newKeySet()).add(watch);
        watch.endAtExp = expiry.schedule(() -> {
            if (!watch.ended.get()) {
                watch.end(true);
                logger.info("Trace watch ended (token expired)");
            }
        }, exp - now, TimeUnit.SECONDS);
        if (responseObserver instanceof ServerCallStreamObserver<Trace.TraceEvent> serverObserver) {
            serverObserver.setOnCancelHandler(() -> {
                watch.end(false);
                logger.info("Trace watch closed (client cancelled)");
            });
            if (serverObserver.isCancelled()) {
                watch.end(false);
            }
        }
        logger.info("Trace watch opened ({} scope, {} role)",
                watch.seesEveryHop() ? "platform" : "tenant", grant.role());
    }

    /** Returns the number of open watches (for diagnostics). */
    public int activeStreamCount() {
        int n = 0;
        for (Set<Watch> set : watches.values()) {
            n += set.size();
        }
        return n;
    }

    /** Ends every open watch, completing its stream, during shutdown. */
    public void shutdown() {
        for (Set<Watch> set : watches.values()) {
            for (Watch watch : set) {
                watch.end(true);
            }
        }
        watches.clear();
        expiry.shutdownNow();
        logger.info("WatchTrace shutdown, all trace streams closed");
    }
}
