# EventBus

EventBus is a distributed event streaming service built on embedded Kafka
(KRaft mode, no ZooKeeper). It provides typed pub/sub with replay,
configurable backpressure, consumer group management, and topic administration.
Topics are auto-generated from proto state field annotations — each annotated
field gets typed Publish and Subscribe RPCs.

## Architecture

```
  producers ──► Publish{State}{Field}  ──► embedded Kafka ──► Subscribe{State}{Field} ──► consumers
                                              │
                                        KRaft consensus
                                        (controller + broker)
```

EventBus nodes run in KRaft mode with configurable roles (controller, broker,
or both). The service manages its own Kafka lifecycle, including cluster
formation, topic creation, and partition management. State changes from any
service's proto-defined state fields can be published to and consumed from
EventBus topics.

## RPCs

### eventbus.Admin

| RPC | Description |
|-----|-------------|
| `ListTopics` | List all topics |
| `GetTopicInfo` | Get topic metadata (partitions, config, offsets) |
| `DeleteTopic` | Delete a topic |
| `AlterTopicConfig` | Modify topic configuration |
| `GetConsumerGroupLag` | Get consumer group lag |
| `ListConsumerGroups` | List all consumer groups |
| `ResetConsumerGroupOffsets` | Reset offsets for a consumer group |
| `DeleteConsumerGroup` | Delete a consumer group |
| `GetClusterHealth` | Get embedded Kafka cluster health |

### eventbus.TraceSession

| RPC | Description |
|-----|-------------|
| `SubscribeTrace` (WatchTrace) | Server-streaming: watch one trace's events, given its trace token (#63) |

Watching a trace (tacplus-dev/tacplus#265) needs the trace token the kernel issued (kernel#113) and an
authenticated caller holding a trace role that covers the token's scope: the tenant trace role within one
tenant, the platform trace role across tenants.

- eventbus verifies the token against the kernel's JWKS (the generated `TraceTokens.verify`); a token that
  does not verify is refused with `UNAUTHENTICATED` naming the failed check.
- The kernel decides the role and audits every watch, allowed or refused (`kernel.Mint/AuthorizeTraceWatch`);
  eventbus keeps no role policy. eventbus calls it as itself through the generated kernel client
  (`KernelTraceWatchAuthorizer`), with the token, the caller's verified `sub` and `tid`, and the watch
  request's `trace_id`. The kernel's `UNAUTHENTICATED` and `PERMISSION_DENIED` reach the caller as they are;
  without the kernel's answer (unreachable, no answer in 10 s, any other code) the watch is refused with
  `UNAVAILABLE`.
- The stream's first event carries only the trace id; then each hop's `trace.TraceEvent`, until the caller
  closes the stream or the token's `exp` (no renewal). A tenant-scoped watch sees a hop in another tenant,
  or in none, only as one `TRACE_EVENT_KIND_CROSSED_CONTEXT` event (the trace id, the kind and the time).
- The trace topic is ephemeral (a minute's retention and segment roll): it only fans events out to the
  nodes' watches. Neither a trace token nor a trace id is ever logged.

**Who publishes hops.** Every service's hops of a traced call reach the trace's watcher (tacplus#265), so the
trace topic `eventbus.TraceEventBus.trace_events` trusts the fleet's services as publishers. Its
`PublishToTraceEvents` admits eventbus and every service that declares `(spec.event_publish)` on it (gateway#101,
kernel#113): the codegen (`TopicDiscovery`) adds each declaring service, read from the registry's
`event_publishes`, to the policy tacplus generates for the topic (`["eventbus"]`). The caller is checked as it is
on every topic: a verified S2S service token whose service path is one of them. A person, an anonymous caller and
an undeclared service are refused. A declaration must be `method_s2s` and name only its own service; any other
shape fails generation. No other topic's policy changes.

An event's `tid` and `peer` are the publisher's statement, not eventbus's: the publishing service's generated
wrapper fills them from the caller it verified (the gateway: the caller it proxies for, never a tid the identity
did not prove). eventbus does not stamp or check them against the publisher's own token, which, for the
gateway and kernel, carries no tid; a tenant watch shows a hop whole when its `tid` is the watch's tenant. So
admitting a service to the trace topic trusts it to state its callers' tenants truthfully, as the trace design
does. The consumer logs nothing an event states.

## Configuration

| Field | Default | Description |
|-------|---------|-------------|
| `node_role` | — | KRaft process role (controller, broker, or both) |
| `data_dir` | /var/lib/eventbus/data | Kafka data directory |
| `default_retention_hours` | 168 | Default topic retention (7 days) |
| `default_partitions` | 6 | Default partition count for new topics |
| `default_replication_factor` | 3 | Default replication factor |
| `controller_count` | 3 | Number of controller nodes |
| `broker_count` | 1 | Number of broker nodes |
| `broker_port` | 9092 | Kafka broker listen port |
| `controller_port` | 9093 | Kafka controller listen port |
| `cluster_seed` | — | Cluster seed for node discovery (required) |

## Build

```bash
just        # generate + compile
just gates  # generate, check generated output is untracked, build, test
just clean  # remove build artifacts
```

The top-level justfile is the only build entry point; the modules have no justfiles of their own.

## Releasing

eventbus is released by version, and fleets pin a release line, `MAJOR.MINOR`, which is always that line's
highest patch ([tacplus#180](https://github.com/tacplus-dev/tacplus/issues/180)). Versions are `0.x` until
SeaBeam's launch (2026-12-01), when `1.0.0` is cut; on `0.x` a minor may break, a patch never does.

A change merged to main is released by the same run that merged it: a fix as the next patch, a feature as the
next minor. To cut one, from the green commit to release:

```sh
git tag -a v0.2.0 -m "eventbus 0.2.0: ..."   # vMAJOR.MINOR.PATCH; a patch to an older line is tagged on release/MAJOR.MINOR
git push origin v0.2.0
```

The tag runs [release.yml](.github/workflows/release.yml): `just gates` on the tag in the build image its
`tacplus.lock` pins, then `ghcr.io/tacplus-dev/eventbus:<version>` from the [Dockerfile](Dockerfile), labelled
with the version and commit (`org.opencontainers.image.version`, `.revision`), and `:<MAJOR.MINOR>` moved to it
only when it is the line's highest patch, so the line tag never goes backwards and no other line moves
([tools/release-tags.sh](tools/release-tags.sh)). The GitHub release's notes are the commits since the previous
release ([tools/release-notes.sh](tools/release-notes.sh)); a patch on an older line is never marked Latest. A
pre-release (`v0.2.0-rc.1`) publishes only its own tag. The image is built for linux/arm64; amd64 is off, as in
the fleets, and `PLATFORMS` in release.yml turns it on. It runs under the
[launcher](https://github.com/tacplus-dev/launcher) release the Dockerfile pins by sha256 (#14); for a tag
from before #14 (v0.1.1 to v0.1.3), whose Dockerfile copies it from the build context, release.yml builds it
from source at the commit `LAUNCHER_COMMIT` names.
The package is public, so pulls need no credential.

Running the workflow by hand is a dry run: `gh workflow run release.yml -f version=v0.2.0` tags HEAD as that
version on the runner, runs the gates, builds the image and prints the tags and notes it would get, and
publishes nothing. `-f existing=true` publishes a tag that already exists (pushed before release.yml, or whose
run failed) from its own tree. A tag without a `tacplus.lock` (v0.1.0) cannot be rebuilt as it was gated, and
is refused: release the next patch instead.

## Proto

[`services/eventbus.proto`](../../proto/services/eventbus.proto)
