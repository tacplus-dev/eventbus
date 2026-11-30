// Copyright (c) 2026 Jody Scott
// SPDX-License-Identifier: Apache-2.0
package com.github.tacplusdev.eventbus;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The release image's launcher (v0.1.0 and later) probes {@code HEALTH_PORT}
 * in plaintext unless {@code HEALTH_CA} is set, and kills the service after
 * {@code HEALTH_TIMEOUT} (5m) of failed probes. Pointing it at the TLS port
 * 8443 without a CA failed every probe and restarted eventbus every ~5½
 * minutes (#46). It must probe the chassis's plaintext grpc.health.v1 listener,
 * {@code health_probe_port} (8444), the port the kubelet probes too.
 */
class ReleaseImageHealthPortTest {

	/** The chassis's default plaintext health_probe_port. */
	private static final String PLAINTEXT_HEALTH_PORT = "8444";
	private static final String TLS_PORT = "8443";

	private static final Pattern ENV = Pattern.compile("^ENV\\s+(\\w+)=(\"[^\"]*\"|\\S+)\\s*$");

	@Test
	void launcherProbesThePlaintextHealthPort_orTlsWithItsCa() throws IOException {
		Map<String, String> env = dockerfileEnv();
		String port = env.get("HEALTH_PORT");
		assertNotNull(port, "the release Dockerfile sets no HEALTH_PORT for the launcher");
		if (TLS_PORT.equals(port)) {
			assertTrue(env.containsKey("HEALTH_CA") && env.containsKey("HEALTH_SERVER_NAME"),
					"HEALTH_PORT=8443 is the TLS port: the launcher's plaintext probe fails there "
							+ "without HEALTH_CA and HEALTH_SERVER_NAME");
			return;
		}
		assertEquals(PLAINTEXT_HEALTH_PORT, port,
				"HEALTH_PORT must be the plaintext health_probe_port");
	}

	private static Map<String, String> dockerfileEnv() throws IOException {
		Map<String, String> env = new HashMap<>();
		for (String line : Files.readAllLines(dockerfile())) {
			Matcher m = ENV.matcher(line.trim());
			if (m.matches()) {
				env.put(m.group(1), m.group(2).replaceAll("^\"|\"$", ""));
			}
		}
		return env;
	}

	/** The repository's Dockerfile: surefire runs in the server module. */
	private static Path dockerfile() {
		Path p = Path.of("..", "Dockerfile");
		assertTrue(Files.isRegularFile(p), "no Dockerfile at " + p.toAbsolutePath());
		return p;
	}
}
