# Conveyor

A hosted job platform in Java and Spring Boot. Customers push their code as container images and send jobs over an API. We run the jobs on Kubernetes and tell them the result by webhook.

Built one *Kubernetes in Action* (1st edition) chapter at a time. The design, the failure analysis and every chapter's steps are in **[CONVEYOR.md](CONVEYOR.md)**.

## Why it exists

Slow or unreliable work (charging a card, sending an email) must not slow down or break a customer's request. The customer's app sends a job, we save it and reply `202` straight away, and workers run it in the background with the customer's own code.

## How it works

```
 developer ── push image ──▶ registry
           ── register function ──▶ api ──▶ database (accounts, functions)

 customer app ── send job ──▶ api ── route by hash(key) ──▶ queue-0 | queue-1 | queue-2
              ◀── 202 ───────┘                                  ▲
                                                                │ claim / heartbeat / report
                                          runner pod: agent ──localhost──▶ customer code
 customer app ◀── webhook ── notifier ◀── finished jobs
```

| Component | Role |
|---|---|
| **api** | Front door: checks API keys, takes jobs, picks the shard, replies `202`; registers functions |
| **queue** (shards) | Stores jobs on its own disk and hands them out with leases |
| **runner pod** | The worker: our **agent** claims jobs; the customer's container does the work |
| **reaper** | Requeues jobs whose lease expired; releases retries when their wait is over |
| **notifier** | Sends results to the customer's webhook, with retries and an event id |
| **cleanup** | Deletes old finished jobs; keeps failed ones for re-runs |
| **prepuller** | Downloads customers' images onto every node ahead of time |
| **console** | Next.js UI: jobs, failed jobs and re-runs, functions |

## Repo layout

| Module | What it is | Image |
|---|---|---|
| `proto/` | gRPC contract, compiled to Java classes shared by agent and queue | none |
| `agent/` | Our half of every runner pod. Kept small: it runs next to strangers' code | `conveyor/agent` |
| `platform/` | Everything else. One jar with a main per role (`apps/`), logic in `internal/`, helpers in `pkg/` | `conveyor/platform` |

Every platform Deployment runs the same image and picks its role:

```
java -Dloader.main=dev.conveyor.apps.queue.QueueApplication -jar platform.jar
```

Other folders: `console/` (Next.js), `customers/` (fake companies for testing), `deploy/` (Kubernetes manifests), `loadgen/` and `bench/` (performance track), `e2e/`, `docs/` (RFCs, ADRs, notes, perf results).

## Requirements

- JDK 25+ on `JAVA_HOME`
- Docker
- [`kind`](https://kind.sigs.k8s.io/) and `kubectl`

## Commands

```
make test      compile and test everything; no Docker images, no Kubernetes
make build     all jars
make cluster   create the local kind cluster (1 control plane + 3 workers)
make deploy    build images, load them into kind, apply manifests
make e2e       end-to-end tests against the cluster
make clean     delete the cluster and build output
```

## Progress

| Chapter | Conveyor step | Status |
|---|---|---|
| 1–2 | api takes a job and replies `202` | ⬜ |
| 3 | runner pod: agent + customer container | ⬜ |
| 4 | leases, retries, idempotency; ReplicaSet, CronJob, DaemonSet | ⬜ |
| 5 | notifier and webhooks; Services, Ingress | ⬜ |
| 6 | WAL, Postgres, API keys, console | ⬜ |
| 7 | config reload, customer secrets | ⬜ |
| 8 | registering a function creates its runner pods | ⬜ |
| 9 | function versions and rollback | ⬜ |
| 10 | StatefulSet shards, routing, reject/reroute | ⬜ |
| gRPC | agent ↔ queue over gRPC | ⬜ |
| 11 | reaper with lease-number checks | ⬜ |
| 12–13 | RBAC, pod security, tenant isolation | ⬜ |
| 14–15 | resource limits, autoscaling, scale to zero | ⬜ |
| 16–17 | scheduling, restarts under load with zero double charges | ⬜ |
| 18 | Function CRD and operator | ⬜ |
