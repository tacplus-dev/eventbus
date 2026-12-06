// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus.grpc;

import com.github.tacplusdev.eventbus.model.chassis.jwk.ImmutableJwk;
import com.github.tacplusdev.eventbus.model.types.sys.jwk.JwkOuterClass;
import com.github.tacplusdev.eventbus.model.types.sys.key.KeyOuterClass;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

/**
 * Signs trace tokens as the kernel does (kernel#113): a compact JWS with the
 * header exactly {alg: EdDSA, kid} and the payload exactly aud, trace_id,
 * scope, requester, iat and exp. The key is drawn per run and never written.
 */
public final class TraceTokenSigner {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    final String kid;
    private final KeyPair keyPair;
    private final ImmutableJwk jwk;

    public TraceTokenSigner(String kid) throws Exception {
        this.kid = kid;
        this.keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] spki = keyPair.getPublic().getEncoded();
        byte[] x = Arrays.copyOfRange(spki, spki.length - 32, spki.length);
        this.jwk = ImmutableJwk.from(JwkOuterClass.Jwk.newBuilder()
                .setKty(KeyOuterClass.KeyType.KEY_TYPE_OKP)
                .setCrv("Ed25519")
                .setX(B64.encodeToString(x))
                .setKid(kid)
                .build());
    }

    /** The JWKS of this signer alone. */
    public ImmutableJwk keyFor(String kid) {
        return this.kid.equals(kid) ? jwk : null;
    }

    /** A new trace id: 16 bytes from a CSPRNG, 22 base64url characters. */
    public static String newTraceId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return B64.encodeToString(bytes);
    }

    public String sign(String traceId, String scope, long iat, long exp) throws Exception {
        return sign(Map.of("aud", "trace", "trace_id", traceId, "scope", scope,
                "requester", "/users/0123456789abcdefghij", "iat", iat, "exp", exp));
    }

    public String sign(Map<String, Object> claims) throws Exception {
        String header = B64.encodeToString(
                ("{\"alg\":\"EdDSA\",\"kid\":\"" + kid + "\"}").getBytes(StandardCharsets.UTF_8));
        String payload = B64.encodeToString(new com.google.gson.Gson().toJson(claims).getBytes(StandardCharsets.UTF_8));
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(keyPair.getPrivate());
        signer.update((header + "." + payload).getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + "." + B64.encodeToString(signer.sign());
    }

    /**
     * A kernel that grants every watch under the given role, answering with
     * the token's own trace id and scope (it trusts the token; the handler
     * has verified it before asking).
     */
    public static WatchTraceHandler.TraceWatchAuthorizer grantingAsClaimed(String role) {
        return (token, watcher, watcherTid, traceId) -> {
            String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
            com.google.gson.JsonObject claims = com.google.gson.JsonParser.parseString(payload).getAsJsonObject();
            return new WatchTraceHandler.WatchGrant(claims.get("trace_id").getAsString(),
                    claims.get("scope").getAsString(), claims.get("exp").getAsLong(), role);
        };
    }
}
