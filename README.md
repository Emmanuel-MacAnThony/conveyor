# Conveyor

A hosted job platform in Java and Spring Boot. Customers push their code as container images and send jobs over an API. We run the jobs on Kubernetes and tell them the result by webhook.

The full design and failure analysis are in **[CONVEYOR.md](CONVEYOR.md)**.

## Why it exists

Slow or unreliable work (charging a card, sending an email) must not slow down or break a customer's request. The customer's app sends a job, we save it and reply `202` straight away, and workers run it in the background with the customer's own code.

## How it works

```mermaid
flowchart LR
    dev([developer])
    app([customer app])
    browser([browser])

    subgraph platform[Conveyor]
        registry[(registry)]
        api[api]
        db[(database<br/>accounts, keys, functions)]
        console[console]

        subgraph queue[queue shards]
            q0[(queue-0)]
            q1[(queue-1)]
            q2[(queue-2)]
        end

        subgraph runners[runner pods, a few per function]
            agent[agent] -- localhost --> code[customer code]
        end

        reaper[reaper]
        notifier[notifier]
        cleanup[cleanup]
        prepuller[prepuller<br/>one per node]
    end

    dev -- push image --> registry
    dev -- register function --> api
    app -- "send job (API key, Idempotency-Key)" --> api
    api -. 202 + job id .-> app
    browser --> console -- same REST API --> api
    api --> db
    api -- route by hash of key --> queue
    agent -- claim / heartbeat / report --> queue
    reaper -- requeue expired leases --> queue
    cleanup -- delete old jobs --> queue
    queue -- finished jobs --> notifier
    notifier -- "webhook (result + event id)" --> app
    prepuller -- pull images ahead of time --> registry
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

## Guarantees

| If... | Conveyor... |
|---|---|
| the api crashes before replying and the client retries | returns the original job, not a second one (`Idempotency-Key`, scoped per customer) |
| a worker dies mid-job | gives the job to another worker once its lease expires |
| a worker freezes, wakes up and reports late | rejects the report: only the current lease number counts |
| a job may still run twice (at-least-once) | passes the same job id every time, so the handler can use it as its own idempotency key |
| the handler fails | retries with backoff up to `max_attempts`, or stops at once on a permanent failure |
| jobs end up failed | keeps them, so the customer can re-run them after a fix |
| a webhook delivery fails | retries it; each carries an event id so repeats can be dropped |
| one customer floods the system | applies per-customer limits so others aren't stuck behind them |
| a queue shard is down | per function: `reject` the job, or `reroute` it to a healthy shard |
| a shard's disk is destroyed | loses that shard's jobs; customers re-send them (no replication, by design) |

## Using it

Register a function (after pushing its image to the registry):

```
POST /functions
Authorization: Bearer <api key>

{ "name": "payments", "image": "acme/payments:v1",
  "max_attempts": 5, "when_shard_down": "reject", "min_pods": 1 }
```

Send a job:

```
POST /jobs
Authorization: Bearer <api key>
Idempotency-Key: order-1234

{ "function": "payments", "type": "charge_card", "payload": { "amount": 4200 } }

→ 202 { "job_id": "s1-42" }
```

The customer's container only answers one call from the agent:

```
POST localhost:8080/run  { "job_id": "s1-42", "type": "charge_card", "payload": {...}, "attempt": 1 }

200  success, body is the result
422  permanent failure, don't retry
else try again later
```

The result arrives at the account's webhook URL with an event id.
