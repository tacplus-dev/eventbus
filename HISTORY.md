# History: eventbus

Append-only: add entries at the end, never edit or remove one (CI enforces it). One line each:
`- <YYYY-MM-DD> <who: looper|agent|jody> <kind: issue|decision|release|deploy> <one line> (<links>)`

- 2026-10-27 looper issue Jetty 11.0.25 (via Javalin 6.7.0) has HIGH advisories with no public Jetty 11 fix: move to Javalin 7 / Jetty 12 (#9, 325f31b)
- 2026-10-27 looper issue No gates: the justfile has no `gates` recipe, so `just gates` fails on main (#10, e8cd5e2)
- 2026-10-27 looper issue Base image follows Debian 12: move to gcr.io/distroless/java21-debian13 (#11, 41729c6)
- 2026-10-28 looper issue guava 33.5.0-android (via grpc-protobuf) has a HIGH advisory (GHSA-xxph-c9ww-hj94): pin 33.7.2-android (#12, ea38520)
- 2026-10-28 looper issue snappy-java 1.1.10.5 (via kafka-clients 3.9.2) has 2 HIGH + 1 MODERATE advisories: pin 1.1.10.12 (#13, 8453887)
- 2026-10-29 looper issue Gates fail on main: stratum now needs tacplus 2.5; move the tacplus floor from 2.4 to 2.5 (#15, 5d7c330)
- 2026-10-29 looper issue plexus-utils 3.5.1 (via maven-plugin-api 3.9.9 in codegen) has a HIGH advisory (GHSA-6fmv-xxpf-w3cw): bump maven-plugin-api to 3.9.16 (#16, 4881d2f)
- 2026-10-31 looper issue server/ and codegen/ justfiles pin the retired tacplus 2.0.2 image (floor is 2.5): the recipes fail with 'manifest unknown' (#17, 1bde5cd)
- 2026-11-02 looper issue maven-shade-plugin 3.6.1 runs on plexus-utils 3.5.1 (GHSA-6fmv-xxpf-w3cw, HIGH): override it to 3.6.1 (#18, 0d0bf9b)
- 2026-11-03 looper issue PublishHandler: no test that the inbound trace_id reaches the Kafka record, and untraced messages inherit an earlier trace_id (#19, 8d4b741)
- 2026-11-03 looper issue exec-maven-plugin 3.5.0, build-helper-maven-plugin 3.6.0 and maven-antrun-plugin 3.1.0 run on plexus-utils with GHSA-6fmv-xxpf-w3cw (and commons-io with GHSA-78wr-2p64-hpwj), both HIGH: bump them and override antrun (#20, bcbe0b0)
- 2026-11-05 looper issue Hazelcast 5.7.0 shades jackson 2.21.2 and 3.1.2 (8 HIGH advisories) into event-bus.jar, and nothing in eventbus uses Hazelcast: drop the dependency (#21, 2b199ee)
- 2026-11-05 looper issue maven-jar-plugin 3.5.0 and maven-plugin-plugin 3.15.1 load aircompressor 0.27 (GHSA-vx9q-rhv9-3jvg, HIGH): override plexus-archiver to 4.15.0 (#23, 6f180f3)
- 2026-11-05 looper issue Gates flake: KafkaIntegrationTest.topicManager_deleteTopic fails when TopicManager.listTopics describes a just-deleted topic (#24, 3125719)
- 2026-11-05 looper issue maven-compiler-plugin 3.15.0, resources, jar, plugin-plugin, protobuf and os-maven-plugin realms load plexus-utils (GHSA-6fmv-xxpf-w3cw) and commons-io 2.11.0 (GHSA-78wr-2p64-hpwj), both HIGH: bump compiler to 3.16.0 and override the rest (#22, c786bbb)
- 2026-11-05 looper issue Trace propagation: no test that TypedRpcGenerator wires getTraceId/onTraceId into the generated Publish bindings (#25, a88e22f)
- 2026-11-08 looper issue tacplus floor 2.5 is behind the latest released line (2.6) (#27)
- 2026-11-09 looper issue maven-plugin-plugin 3.15.1 loads guava 33.2.1 and jsoup 1.18.1 (HIGH), os-maven-plugin 1.7.1 loads commons-lang3 3.5: override them in pluginManagement (#26)
- 2026-11-28 looper release v0.1.3 (https://github.com/tacplus-dev/eventbus/releases/tag/v0.1.3)
- 2026-11-28 looper issue Security job red on every full-gates build: generated CollectionRuntime synchronizes on Ring.this (SpotBugs USO_UNSAFE_OBJECT_SYNCHRONIZATION, tacplus#712): move tacplus.lock to the patch that fixes it (#29)
- 2026-11-28 looper issue Pinned images behind their lines: relock (tacplus.lock: tacplus 2.6.1 → 2.6.13, and 1 more) (#36)
- 2026-11-28 looper release v0.1.4 (https://github.com/tacplus-dev/eventbus/releases/tag/v0.1.4)
- 2026-11-28 looper issue Root pom is behind fleet-dev's default-lifecycle pins, and clean and deploy are unset (commons-io 2.6, plexus-utils 4.0.1: HIGH); pin clean 3.5.0, resources 3.5.0, jar 3.5.1, install/deploy 3.2.0 (#32)
- 2026-11-28 looper issue Take the launcher from a pinned tacplus-dev release, not SeaBeam's schematic image (#14)
- 2026-11-28 looper issue Trace propagation: no test that a Publish's trace_id reaches the WatchTrace stream (dispatchTrace → WatchTraceHandler.dispatch) (#28)
- 2026-11-28 looper issue maven-site-plugin is unpinned: Maven's default 3.12.1 realm loads dom4j 1.1 (CRITICAL) and 17 HIGH (velocity 1.7, commons-compress 1.20, Jetty 9.4.46, …); pin 3.22.0 with beanutils/jsoup overrides (Jetty 9.4 has no public fix) (#34)
- 2026-11-28 looper release v0.2.0 (https://github.com/tacplus-dev/eventbus/releases/tag/v0.2.0)
- 2026-11-28 looper issue Release image: 79 unfixed MEDIUM/LOW base-image advisories; the Dockerfile's FROMs follow latest and it has no HEALTHCHECK (trivy DS-0001, DS-0026) (#31)
- 2026-11-28 looper issue Pinned images behind their lines: relock (tacplus.lock: tacplus 2.6.14 → 2.6.16, and 1 more) (#40)
- 2026-11-29 looper issue Pinned images behind their lines: relock (tacplus.lock: tacplus 2.6.16 → 2.6.17, and 1 more) (#44)
- 2026-11-30 looper issue Release image's launcher kills eventbus every ~5m: HEALTH_PORT=8443 (TLS) with launcher v0.1.0's plaintext probe (#46)
- 2026-12-01 looper release v0.2.1 (https://github.com/tacplus-dev/eventbus/releases/tag/v0.2.1)
- 2026-12-01 looper release v0.2.2 (https://github.com/tacplus-dev/eventbus/releases/tag/v0.2.2)
- 2026-12-01 looper release v0.2.3 (https://github.com/tacplus-dev/eventbus/releases/tag/v0.2.3)
- 2026-12-07 looper issue Security job red on main: the site realm's four Jetty exceptions expired 2026-12-04 (no fixed site release; the scan never reported them, so they were removed); WatchTraceHandler's SpotBugs HIGH reported (#34)
- 2026-12-07 looper issue Security job red on main: WatchTraceHandler.Watch locked its gRPC stream observer (SpotBugs HIGH USO_UNSAFE_OBJECT_SYNCHRONIZATION x2); it locks a private object now (#63)
- 2026-12-08 project looper tacplus.lock: tacplus main commit 5e7e5901 → 591a2681 (the chassis: Go pool drops its active endpoint when none is routable, Rust static pool keeps redialing endpoints down at startup, Rust/Java keep the refresh token across renewals: tacplus#1246, #1248, #1249); build image unchanged
- 2026-12-10 project looper: pin tacplus main 4437592c (tacplus#1256: the explicit tenant settings-write grant; stratum's contract now declares its SliceWriter, which an older tacplus cannot read); build image unchanged.
- 2026-12-10 project looper base image gcr.io/distroless/java21-debian13 132eb554 → 29750d2a: glibc 2.41-12+deb13u4 → deb13u6 (CVE-2026-136270), base-files 13.8+deb13u8, libfreetype6 +deb13u2, Temurin 21.0.13+9 → 21.0.13.1+2; security-baseline.json regenerated on the new digest.
