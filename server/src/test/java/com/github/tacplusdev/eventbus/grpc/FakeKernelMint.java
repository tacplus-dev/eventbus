// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import com.github.tacplusdev.eventbus.model.s2sm.internal.grpc.clients.services.kernel.MintGrpcClient;
import com.github.tacplusdev.eventbus.model.types.services.kernel.Kernel;
import com.github.tacplusdev.eventbus.model.types.services.kernel.MintGrpc;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;

import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * A kernel serving kernel.Mint/AuthorizeTraceWatch on a local port (kernel#113),
 * answering with a function of the request; it records each request and the
 * bearer it came with. {@link #client()} is the generated kernel.Mint client
 * eventbus runs, on a channel to it.
 */
final class FakeKernelMint implements AutoCloseable {

    static final String S2S_TOKEN = "eventbus-s2s-test-token";
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    final List<Kernel.AuthorizeTraceWatchRequest> asked = Collections.synchronizedList(new ArrayList<>());
    final List<String> bearers = Collections.synchronizedList(new ArrayList<>());
    private final Server server;
    private final ManagedChannel channel;

    /** @param answer the response to a request, or throws a StatusRuntimeException (the kernel's refusal) */
    FakeKernelMint(Function<Kernel.AuthorizeTraceWatchRequest, Kernel.AuthorizeTraceWatchResponse> answer)
            throws Exception {
        MintGrpc.MintImplBase mint = new MintGrpc.MintImplBase() {
            @Override
            public void authorizeTraceWatch(Kernel.AuthorizeTraceWatchRequest request,
                                            StreamObserver<Kernel.AuthorizeTraceWatchResponse> response) {
                asked.add(request);
                Kernel.AuthorizeTraceWatchResponse answered;
                try {
                    answered = answer.apply(request);
                } catch (StatusRuntimeException e) {
                    response.onError(e);
                    return;
                }
                response.onNext(answered);
                response.onCompleted();
            }
        };
        ServerInterceptor bearer = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                              ServerCallHandler<Q, R> next) {
                bearers.add(headers.get(AUTHORIZATION));
                return next.startCall(call, headers);
            }
        };
        this.server = ServerBuilder.forPort(0).addService(ServerInterceptors.intercept(mint, bearer)).build().start();
        this.channel = ManagedChannelBuilder.forAddress("localhost", server.getPort()).usePlaintext().build();
    }

    /** A kernel that grants every watch the given answer. */
    static FakeKernelMint granting(Kernel.AuthorizeTraceWatchResponse grant) throws Exception {
        return new FakeKernelMint(request -> grant);
    }

    /** A kernel that refuses every watch with the given status. */
    static FakeKernelMint refusing(Status status) throws Exception {
        return new FakeKernelMint(request -> {
            throw status.asRuntimeException();
        });
    }

    /** The generated kernel.Mint client on a channel to this kernel, with eventbus's S2S bearer. */
    MintGrpcClient client() {
        return new MintGrpcClient(channel, () -> S2S_TOKEN);
    }

    /** A new channel to this kernel; the caller closes it. */
    ManagedChannel newChannel() {
        return ManagedChannelBuilder.forAddress("localhost", server.getPort()).usePlaintext().build();
    }

    /** The generated kernel.Mint client on a channel to a port where nothing listens. */
    static MintGrpcClient unreachable(List<ManagedChannel> opened) throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", port).usePlaintext().build();
        opened.add(channel);
        return new MintGrpcClient(channel, () -> S2S_TOKEN);
    }

    @Override
    public void close() throws Exception {
        channel.shutdownNow();
        channel.awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow();
        server.awaitTermination(5, TimeUnit.SECONDS);
    }
}
