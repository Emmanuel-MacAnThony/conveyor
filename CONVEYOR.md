# CONVEYOR
> A hosted job platform, built in Java and Spring Boot, one *Kubernetes in Action* chapter at a time. Customers push their code as container images, send jobs over an API, and we run the jobs on our Kubernetes cluster and tell them the result.

**The problem (in our own words):** slow or unreliable work must not slow down or break a customer's request. The customer's app sends a job, we save it and reply `202` straight away, and our workers run it in the background with the customer's code.

**Who it's for:** companies that don't want to run their own queue and workers. They write the handler; we handle never losing a job, running it, retrying it, scaling, and telling them how it went.

**Why Java and Spring:** you're learning both, so Conveyor trains three things at once: Java, Spring Boot and Kubernetes. A separate [performance track](#performance-track) makes you write fast Java, with numbers to prove it.

Chapter numbers follow the **1st edition** of *Kubernetes in Action* (Marko Lukša, Manning).

---

## Design Decisions

These came out of the design analysis, before any code. Each one was reasoned from a failure.

| # | Decision | Why |
|---|---|---|
| 1 | **The api saves the job first, then replies `202` with a job ID** | The customer must never be told "got it" for a job we don't have |
| 2 | **We run the workers, with the customer's code** | Most to learn: running strangers' code safely, fair sharing, deploying their code |
| 3 | **Customers push their code as a container image to our registry** | Any language; we don't build anything. Same as Lambda and Cloud Run |
| 4 | **A job names a function; the latest version runs by default** | A bug fix to the handler shouldn't force the customer to change their app |
| 5 | **API keys only, scoped per customer** | Customer apps are machines. Full user login is Warden's job, not Conveyor's |
| 6 | **Idempotency key in a header, created by the customer app, saved *with* the job, scoped per customer** | A retry after a lost reply must return the original job, not create a second one. Saving the key separately reopens the gap |
| 7 | **The shard is picked by hashing the idempotency key** | Every retry lands on the shard that has the original |
| 8 | **Shards share nothing. One copy each. If a shard's disk is destroyed, its jobs are lost and customers re-send them** | Replication is a whole project of its own. Accepted trade-off |
| 9 | **Per function, the customer chooses what happens when its shard is down: `reject` or `reroute`** | Rerouting keeps jobs flowing but can duplicate them. A duplicate email is fine; a duplicate payment isn't. Only the customer knows which |
| 10 | **Workers hold a lease, renewed by heartbeats. Each handout gets a higher lease number, and the queue only accepts reports with the current number** | A slow worker keeps its job; a dead one loses it; a frozen worker that wakes up can't overwrite the new owner |
| 11 | **We promise *at least once*. The handler gets the job ID to use as its own idempotency key downstream** | A frozen worker may already have done the work. Only the handler can stop the side effect happening twice |
| 12 | **Failures are "try again" (retry with backoff, up to a limit) or "permanent" (stop now)** | A timeout may work in a minute; a declined card never will |
| 13 | **Failed jobs are kept, and customers can re-run them** | After fixing a bug, they want their 10,000 failed jobs back (a dead-letter queue) |
| 14 | **Results go to the customer by webhook, retried with backoff, each with an event ID** | The customer may receive the same notification twice; the event ID lets them drop the repeat |
| 15 | **Per-customer limits** | One customer's million jobs must not make everyone else wait |
| 16 | **We build the queue's storage ourselves (a log file per shard). Postgres holds only customer setup** | Pods that own data on a disk make Volumes and StatefulSets real; "saved" becomes something you prove under crashes; the performance track gets a hot path we control. Postgres-backed queues (River, Oban) are simpler, but teach none of that |
| 17 | **Accounts and API keys are created by an admin-only endpoint. No signup page** | Signup is a product feature, not a distributed systems lesson. The key is shown once and only its hash is kept |
| 18 | **Per function, the customer chooses `min_pods`: 0 (scale to zero) or more (always warm)** | Idle pods cost money; zero pods means the first job after a quiet spell waits for a cold start. Only the customer knows which matters more |
| 19 | **A console in Next.js. You log in by pasting an API key; the console calls the api from its server, never from the browser** | The key stays in an httpOnly cookie, out of browser JavaScript. The console uses the same public API as customers, so it gets no special access |
| 20 | **A webhook's event ID is the job ID plus the run number (`s1-42-run2`). A run is one start of the job by the customer (the first send, or a re-run of a failed job); retries inside a run don't change it** | The event ID must stay the same across retries of one notification, so the customer can drop repeats, but change for a new outcome. With the job ID alone, a re-run's success looks like a repeat of the earlier failure and the customer drops it |
| 21 | **Idempotency keys are remembered for 7 days** | A customer's app can be down for more than a day and replay old requests when it comes back. Within the window a repeat returns the original job; after it, the same key makes a new job. We publish this window as part of the promise |
| 22 | **Cleanup deletes a finished job only when its notification is done (delivered or given up) and the 7-day key window has passed. Failed jobs are kept longer, for re-runs** | Deleting earlier either loses a result the customer was never told about, or forgets a key so a late repeat runs the job again |
| 23 | **The notifier polls the shards for jobs with `notify_status = PENDING`; shards never push to it** | The shard's only job is storing jobs safely. With push, the shard would also have to track confirmations, retry and back off. With polling, all webhook work lives in the notifier, and a notifier outage just leaves jobs `PENDING` until it's back |
| 24 | **Each shard has a generation number, kept in Postgres and bumped whenever the shard starts on an empty disk. The job ID carries shard + generation (`s1-g2-42`). Asking for a job from an older generation returns `410 Gone`; an unknown job from the current generation returns `404`** | After a disk is lost, the shard has no memory of its old jobs, so it can't tell "never existed" from "lost". The generation in the ID lets it answer without remembering. The number lives in Postgres because the disk that would hold it is the thing that was destroyed. A shard with an empty disk and no Postgres refuses to start rather than guess its generation |

---

## System Model

**Path 1: a customer deploys code** (rare)

```
 developer ── push image ──────────────▶ registry
           ── register function ──▶ api ──▶ database (accounts, functions)
                                     └────▶ starts runner pods for that function
```

**Path 2: a job runs** (constant)

```
 customer app ── send job (API key, Idempotency-Key) ──▶ api
              ◀── 202 + job id ─────────────────────────  │
                                                          ▼  route by hash(key)
                                         ┌─────────┬─────────┬─────────┐
                                         │ queue-0 │ queue-1 │ queue-2 │  each on its own disk
                                         └────▲────┴────▲────┴────▲────┘
                                              │ claim / heartbeat / report
                                ┌─────────────┴──────────────────────┐
                                │ runner pod (one set per function)  │
                                │  agent (ours) ──▶ customer's code  │
                                └────────────────────────────────────┘
 customer app ◀── webhook: result + event id ── notifier ◀── finished jobs
```

**Path 3: a person looks** (occasional)

```
 browser ── API key (cookie) ──▶ console (Next.js) ── same REST API ──▶ api
```

| Component | Responsibility |
|---|---|
| **api** | Checks the API key, takes jobs in, applies per-customer limits, replies `202`; registers functions; lets customers re-run failed jobs; admin endpoint creates accounts and keys |
| **console** (Next.js) | Web UI for customers: jobs, failed jobs with re-run, functions and versions, webhook deliveries |
| **database** (Postgres) | Customer setup: accounts, API keys, functions, webhook URLs, limits. Changes rarely |
| **registry** | Stores customers' images |
| **queue** (3 shards) | Stores jobs and their leases. Each shard owns its jobs on its own disk |
| **runner pod** | Two containers: our **agent** claims jobs, heartbeats and reports; the **customer's container** runs the handler |
| **reaper** | Requeues jobs whose lease expired; releases retries whose backoff has passed |
| **notifier** | Polls the shards for finished jobs not yet notified; sends each result to the customer's webhook URL, with retries and an event ID (job ID + run) |
| **cleanup** | Deletes finished jobs once notified and past the 7-day key window (failed jobs are kept longer, for re-runs) |
| **image pre-puller** | One per node: pulls customers' images ahead of time so new runner pods start fast |
| **operator** (ch 18) | Turns a `Function` resource into runner pods, autoscaling and limits |

**Fake customers for testing** (in their own namespaces):
- **acme:** a `payments` function (`charge_card`) that calls **fakepay**, a fake payment provider we write. Fakepay counts charges per idempotency key, so a double charge shows up as a number.
- **bolt:** an `emails` function (`send_welcome`), where duplicates are harmless.
- **demo:** `sleep`, `hash` (burns CPU) and `fetch` (network) functions, for load, limits and network tests. Write one of them in a language other than Java, to prove any language works.

---

## Data Model

**Database (customer setup, Postgres with Flyway migrations)**

```
account                         api_key
┌───────────────────────────┐   ┌──────────────────────────┐
│ id                acme    │1─*│ account_id   acme        │
│ webhook_url       https:… │   │ key_hash     (never the  │
│ max_jobs_per_sec  100     │   │              key itself) │
│ max_running       50      │   │ revoked_at               │
└─────────────┬─────────────┘   └──────────────────────────┘
              │1
              │*
function
┌──────────────────────────────────────┐
│ account_id       acme                │
│ name             payments            │
│ image            acme/payments       │
│ current_version  v7                  │  "latest" = this one
│ when_shard_down  reject | reroute    │
│ max_attempts     5                   │
│ min_pods         0 | 1 | 2 ...       │  0 = scale to zero when idle
└──────────────────────────────────────┘
```

**Queue (jobs, in each shard)**

```
job
┌───────────────────────────────────────────────────────────────┐
│ id               s1-g2-42        shard + generation + unique id │
│ account          acme            from the API key              │
│ function         payments        from the customer             │
│ type             charge_card     from the customer             │
│ payload          {"amount": 50}  from the customer             │
│ idempotency_key  order-42        from the customer (header)    │
│ status           QUEUED | LEASED | RETRY_WAIT | SUCCEEDED | FAILED │
│ run              1               +1 on each customer re-run     │
│ attempts         2                                             │
│ max_attempts     5               copied from the function      │
│ lease_number     2               goes up on every handout      │
│ lease_expires_at 10:00:35        pushed forward by heartbeats  │
│ next_attempt_at  10:01:10        retry backoff                 │
│ error            {kind: retry | permanent, message}            │
│ result           ...                                           │
│ ran_on           pod, node                                     │
│ notify_status    PENDING | DELIVERED | FAILED                  │
│ notify_attempts  1                                             │
│ created_at, finished_at                                        │
└───────────────────────────────────────────────────────────────┘

rules:  (account, idempotency_key) is unique
        shard = hash(account + idempotency_key), or a random shard if there's no key
        the job id carries the shard number and generation, so GET /jobs/{id} goes straight to it
```

---

## The Core Logic

### Job lifecycle

```
QUEUED ──claim──▶ LEASED ──success──▶ SUCCEEDED
   ▲                 │
   │                 ├── release (runner shutting down) ──▶ QUEUED   (attempt not counted)
   │                 ├── "try again" error, attempts left ──▶ RETRY_WAIT ──(backoff passes)──▶ QUEUED
   │                 ├── "permanent" error, or last attempt failed ──▶ FAILED
   │                 └── lease expires (no heartbeats) ──▶ QUEUED
   │
   └── customer re-runs a FAILED job ──── (from FAILED)
```

The last attempt goes straight from LEASED to FAILED, with no RETRY_WAIT first: we already know no attempts are left, so waiting out a backoff would only delay the failure webhook. SUCCEEDED is final.

### Rules that must always hold

1. **One state at a time,** and only along the arrows above.
2. **Only the current lease number counts.** Heartbeats and reports with an older number are rejected.
3. **Saved before replying.** No `202`, and no state change acknowledged, until it's on disk.
4. **Bounded retries.** A job stops after `max_attempts` "try again" failures, or at the first "permanent" one.
5. **At least once.** A job may run twice; only one result is recorded. The handler always gets the same job ID.
6. **One clock per shard.** Lease deadlines are judged by the shard's clock, never the worker's.
7. **Customers never see each other's data.** Every lookup is scoped by account.

### Customer-facing API (REST)

```
POST /jobs                        Idempotency-Key header → 202 {job_id}   (same reply for a repeat key)
GET  /jobs/{id}                   → status, attempts, result or error
POST /functions                   {name, image, when_shard_down, max_attempts, min_pods}
GET  /functions/{name}/failed     → failed jobs
POST /functions/{name}/failed/rerun   → re-run them
GET  /jobs?function=&status=      → recent jobs, paged       (for the console)
GET  /functions                   → functions and versions   (for the console)
GET  /deliveries                  → webhook deliveries       (for the console)

POST /admin/accounts              admin key → {account_id, api_key}   (key shown once)
```

### Agent ↔ queue

```
claim(function)                        → job + lease_number, or nothing
heartbeat(job_id, lease_number)        → new expiry, or rejected (you lost the job)
complete(job_id, lease_number, result) → ok, or rejected
fail(job_id, lease_number, kind, msg)  → ok (RETRY_WAIT or FAILED), or rejected
release(job_id, lease_number)          → ok (back to QUEUED, attempt not counted), or rejected
```

### Agent ↔ customer container (proposed; confirm in the ch 3 RFC)

```
POST localhost:8080/run {job_id, type, payload, attempt}
  200  → success, body is the result
  422  → permanent failure
  anything else, or no answer in time → try again
```

### Still open (decided in the chapter shown)

| Question | Chapter |
|---|---|
| Lease length, heartbeat interval, backoff numbers | 4 |
| How long failed jobs are kept | 4 |
| How a running job is affected when the customer deploys a new version, and how they roll back | 9 |
| How workers share a shard fairly between customers | 15 |

---

## The Rules

- **One chapter at a time.** Read it, then add only that chapter's piece.
- **Every chapter follows the same steps:** Read → **Analyse** → **Logic** → **Tests first** → **Build** → **Deploy** → **Break it** → **Done when**.
  - **Analyse:** answer the chapter's questions in writing before any code, in the chapter's RFC.
  - **Logic:** the design that comes out of the analysis.
  - **Tests first:** write the listed tests, watch them fail, then build.
  - **Build** is Java and Spring. **Deploy** is Kubernetes.
- **Core logic is plain Java, no Spring.** `domain/` and `usecases/` in `platform/.../internal/`, and everything in `pkg/`, never import Spring, so their tests run in milliseconds. An ArchUnit test fails the build if they do.
- **`internal/api/` only translates.** It turns a REST or gRPC request into a use-case call and back. No logic there.
- **Break it before moving on.** If you haven't watched it fail, you haven't learned it.
- **Tag each chapter** in git (`ch05`).

---

## Setup

- Java 25, Spring Boot 4, Maven (3 modules: proto, agent, platform), JUnit 5, AssertJ, Testcontainers (Postgres), Docker, `kind`, `kubectl`, `kustomize`.
- Console: Node 22+, Next.js (App Router, TypeScript), Vitest, Playwright.
- A **multi-node kind cluster**: 1 control plane + 3 workers.
- Namespaces: `conveyor` for the platform; `tenant-acme`, `tenant-bolt`, `tenant-demo` for customers' runner pods; `customers` for the fake customers' apps, webhook receivers and fakepay.

**Repo layout**

Three Maven modules, two images. Inside `platform/`, the same shape as relay: `apps/` is relay's `cmd/`, `internal/` holds the logic, `pkg/` holds shared helpers.

```
conveyor/
├── pom.xml                          root: lists proto, agent, platform; pins every version once
├── Makefile                         make test, make images, make deploy...
├── kind-config.yaml                 1 control plane + 3 workers
│
├── proto/
│   ├── pom.xml                      runs the protobuf plugin → generated gRPC classes
│   └── src/main/proto/
│       └── queue.proto              Claim, Heartbeat, Complete, Fail, Release
│
├── agent/                           → agent image, goes in every runner pod
│   ├── pom.xml                      needs: proto, an HTTP client. Nothing else
│   ├── Dockerfile
│   └── src/main/java/dev/conveyor/agent/
│       ├── AgentApplication.java
│       ├── AgentLoop.java           claim → call customer → heartbeat → report
│       ├── QueueClient.java         talks to the queue
│       └── CustomerClient.java      HTTP to localhost:8080
│
├── platform/                        → platform image, runs as api, queue, reaper...
│   ├── pom.xml                      needs: proto, Spring Web, Security, Postgres,
│   │                                       Flyway, gRPC, fabric8
│   ├── Dockerfile
│   └── src/main/
│       ├── java/dev/conveyor/
│       │   ├── apps/                one main per role; each scans only its own packages
│       │   │   ├── api/
│       │   │   ├── queue/
│       │   │   ├── reaper/
│       │   │   ├── notifier/
│       │   │   ├── cleanup/
│       │   │   ├── prepuller/
│       │   │   └── operator/
│       │   ├── internal/            all the logic
│       │   │   ├── api/
│       │   │   │   ├── rest/        customers → jobs, functions, accounts
│       │   │   │   └── grpc/        agents → claim, heartbeat, report (gRPC stage)
│       │   │   ├── config/
│       │   │   ├── job/
│       │   │   │   ├── domain/      Job, JobStatus, Lease, lifecycle rules
│       │   │   │   ├── infra/       WAL-backed store
│       │   │   │   └── usecases/    enqueue, get, rerun, claim, heartbeat,
│       │   │   │                    complete, fail, release, requeue-expired
│       │   │   ├── function/
│       │   │   │   ├── domain/
│       │   │   │   ├── infra/       Postgres, Kubernetes client
│       │   │   │   └── usecases/    register, list
│       │   │   ├── account/
│       │   │   │   ├── domain/
│       │   │   │   ├── infra/
│       │   │   │   └── usecases/    create
│       │   │   └── delivery/
│       │   │       ├── domain/
│       │   │       ├── infra/       webhook HTTP client
│       │   │       └── usecases/    send
│       │   └── pkg/                 ids, shard (hash → shard), wal, result
│       └── resources/db/migration/  Flyway
│
├── console/                         Next.js UI (own package.json, not in the Maven build)
├── customers/                       fake outside companies, each its own image
│   ├── acme/
│   ├── bolt/
│   ├── demo/
│   └── fakepay/
│
├── loadgen/                         performance track
├── bench/
├── e2e/
├── deploy/                          Kubernetes manifests, growing chapter by chapter
└── docs/                            rfc/  adr/  notes/  perf/
```

**Why three modules**
- **proto:** the agent (client) and the queue (server) need the same generated gRPC classes, so they live in one small module both use.
- **agent:** it runs beside strangers' code in every runner pod, so its jar holds only proto and an HTTP client. No database driver, no Kubernetes client, and it can't compile against them.
- **platform:** everything else shares one jar. The roles still run as separate pods and scale separately.
- **root pom:** builds all three in the right order with one command, and pins shared versions (gRPC, protobuf) so the client and server can't drift apart.

**One image, many pods.** Every platform Deployment uses the same image and names its main. Each main scans only its own packages, so a pod starts only its own piece:

```
api pods      java -Dloader.main=dev.conveyor.apps.api.ApiApplication       -jar platform.jar
queue pods    java -Dloader.main=dev.conveyor.apps.queue.QueueApplication   -jar platform.jar
reaper pod    java -Dloader.main=dev.conveyor.apps.reaper.ReaperApplication -jar platform.jar
```

**How the layers connect:** `apps/queue` starts → `internal/api/grpc` takes the request → `job/usecases/claim` does the work → `job/infra` stores it.

**Two loops, both local**
- **Inner loop, many times an hour:** `make test`. Compile and test everything; no Docker, no Kubernetes.
- **Outer loop, a few times a day:** `make deploy`. Build images, load them into kind, apply manifests, then break things.

Code never depends on Docker or Kubernetes networking: every address comes from config (`QUEUE_ADDRESS=localhost:9090` in a test, `queue-0.queue.conveyor.svc:9090` in the cluster).

**Makefile targets**

| Target | Does |
|---|---|
| `make test` | `mvn test` at the root: unit + integration tests (Testcontainers needs Docker) |
| `make build` | `mvn package`: all jars |
| `make images` | `docker build` the agent, platform, customer and console images |
| `make cluster` | create the kind cluster from `kind-config.yaml` |
| `make load` | `kind load docker-image ...` so the cluster has our images |
| `make deploy` | `images` + `load` + `kubectl apply -k deploy/` |
| `make e2e` | run the end-to-end tests against the cluster |
| `make clean` | delete the kind cluster and build output |

---

## Chapter by Chapter

### Ch 1–2 — Introducing Kubernetes; First steps with Docker and Kubernetes

**Analyse**
- What does the api need to check before it can say `202`? (Look at decision 1.)
- What should `POST /jobs` return for a job it accepted, and for a bad request?
- Which parts of a Spring Boot image change often, and which rarely?

**Logic:** the `Job` record and `JobState`, with one method that allows only the arrows in the lifecycle.

**Tests first**
- Every allowed move succeeds; every other move throws.
- A new job starts `QUEUED`, `attempts = 0`, `lease_number = 0`.
- `POST /jobs` then `GET /jobs/{id}` returns the same job (`@WebMvcTest`).

**Build:** `api` with an in-memory store: `POST /jobs`, `GET /jobs/{id}`, Actuator health.

**Deploy:** a multi-stage Dockerfile (Maven build → `eclipse-temurin:25-jre`, non-root, Spring Boot layered jar). Create the kind cluster, load the image, `kubectl run` it.

**Break it:** no `ENTRYPOINT`; wrong port; a full JDK base image (compare sizes with `docker history`).

**Done when:** `curl` sends a job to `api` in the cluster and gets `202` with a job ID.

### Ch 3 — Pods

The chapter where the **runner pod** is born: two containers sharing one pod.

**Analyse**
- The agent and the customer's container live in the same pod. What do they share (network, storage, lifetime)? Why is `localhost` enough for them to talk?
- Confirm or change the agent ↔ customer container contract (`200` / `422` / anything else).
- If the customer's container crashes, what happens to the agent, and the other way round?

**Logic:** the agent calls the customer container and turns its answer into success, "permanent" or "try again".

**Tests first**
- `200` → success with the body as result; `422` → permanent; `500`, a timeout or a refused connection → try again.

**Build**
- The `agent` (Spring Boot), for now running one hard-coded job against the customer container.
- The first demo function: an image with a tiny HTTP server answering `POST /run`.

**Deploy**
- A runner pod manifest with both containers. Labels: `app`, `component`, `account`, `function`.
- Namespaces `conveyor` and `tenant-demo`.
- `kubectl port-forward`, `logs -c <container>`, `exec`.

**Break it:** delete the pod: it doesn't come back. Kill only the customer container: watch the pod's restart count and what the agent sees meanwhile.

**Done when:** the agent runs a job through the customer container over localhost, and you can explain what the two containers share.

### Ch 4 — Replication and other controllers

The chapter where the queue logic is built.

**Analyse**
- Decide the open numbers: lease length, heartbeat interval, backoff (with a cap and random jitter), how long failed jobs are kept.
- Two agents claim at the same moment. How do you make sure they never get the same job?
- **Liveness:** what should the agent's liveness check look at? Should it check that the queue is reachable? Think about what happens to every runner if the queue goes down.

**Logic**
- `queue` v1, one in-memory instance: `claim`, `heartbeat`, `complete`, `fail(kind)`, `release`, all checking the lease number.
- Idempotency: `(account, idempotency_key)` unique; a repeat returns the original job.
- Retries with backoff; `FAILED` jobs kept; re-run moves `FAILED` → `QUEUED` with attempts reset.
- The agent: claim → heartbeat while the customer code runs → report.

**Tests first** (with a fake `Clock` you can move forward)
- The same idempotency key twice → one job; the same key from another account → a separate job.
- 50 threads claim from 1,000 jobs at once: every job handed out exactly once.
- Heartbeats keep a long job's lease alive; with no heartbeat, the lease expires and the job is claimable again with a higher lease number.
- A report with an old lease number is rejected and changes nothing.
- "Try again" → `RETRY_WAIT` with the right backoff; on the last attempt → `FAILED`; "permanent" → `FAILED` at once.
- Re-run puts a failed job back to `QUEUED`.

**Build:** the queue service; the agent's claim loop with heartbeats; an Actuator `HealthIndicator` showing the claim loop is moving.

**Deploy**
- Runner pods as a **ReplicaSet** (3 replicas).
- **Liveness probes** on every component.
- **CronJob** `cleanup`: deletes old finished jobs, keeping failed ones for the retention you decided.
- **DaemonSet** `prepuller`: on every node, pulls the images of registered functions ahead of time.

**Break it**
- Delete a runner pod: the ReplicaSet replaces it, and its job's lease expires and is picked up again.
- Hang the claim loop: liveness kills it. Make the probe too aggressive and watch it kill healthy runners mid-job.
- Relabel a runner pod out of the ReplicaSet's selector: a replacement appears; the old one keeps running unmanaged.

**Done when:** jobs flow end to end; the concurrency test passes 100 times in a row; a killed runner's job is finished by another.

### Ch 5 — Services

**Analyse**
- For each component: what does "alive" mean, and what does "ready" mean?
- If the notifier can't reach a customer, should the notifier be not-ready?
- A customer's webhook URL is down. How fast should the notifier retry, and when does it give up? What goes in the event ID so it stays the same across retries?

**Logic**
- The notifier: take finished jobs → POST `{event_id, job_id, status, result or error}` → retry with backoff → mark `DELIVERED` or `FAILED`.

**Tests first**
- A failed delivery is retried with backoff and stops at the limit.
- Every retry carries the same event ID.
- The fake webhook receiver drops repeats by event ID.

**Build:** the notifier; a webhook receiver for each fake customer.

**Deploy**
- ClusterIP Services for `api` and `queue`; the agent finds the queue by DNS.
- **Readiness probes**; **Ingress** for `api`; a **headless Service** for `queue` (used in ch 10).
- The notifier reaching the fake customers' receivers in the `customers` namespace by DNS.

**Break it:** stop a webhook receiver: watch retries back off, then the delivery fail. Return a slow `200` so the notifier times out and resends: the receiver gets the event twice and drops one.

**Done when:** a customer app sends a job and receives its result by webhook, with no hard-coded addresses anywhere.

### Ch 6 — Volumes

**Analyse**
- What do you write to the log: the whole job after each change, or just the change? What does each cost?
- The power goes out mid-write. What does the end of the file look like, and how does replay notice?
- A corrupt record in the *middle* of the log: stop, skip, or refuse to start?
- Postgres needs a disk too. What's different about its data compared with the queue's?

**Logic**
- WAL record: `[length][CRC32][record]`. Write → `FileChannel.force` → only then reply. Replay on start; cut the file at the first torn record.
- Idempotency keys are part of the logged job, so they survive a restart too.
- Accounts, API keys and functions in Postgres, with Flyway migrations. API keys stored only as hashes.
- A Spring Security filter that checks the API key and sets the account for the request.

**Tests first**
- Write 1,000 records, read them back: identical.
- Cut the file mid-record: replay keeps the complete ones and trims the rest.
- **Crash test:** 10,000 random operations, "crash" at a random point, replay: the state matches what was acknowledged.
- After a restart, a repeat idempotency key still returns the original job.
- No API key → `401`. Acme's key can't read Bolt's job → `404`. (Testcontainers Postgres.)

**Build:** the `wal` package; the queue writes through it; Postgres, Flyway and API-key auth in `api`.

**Deploy**
- The queue's log on a **PersistentVolumeClaim**.
- Postgres with a PVC (a Deployment for now; ch 10 turns it into a StatefulSet).
- The **registry** with a PVC, and kind's nodes set up to pull from it.

**Break it**
- Delete the queue pod: jobs survive. Switch its volume to `emptyDir` and repeat: jobs are lost.
- Kill the queue between write and fsync (a test hook): what does replay see?
- Delete the registry pod: images survive on the PVC.

**Done when:** the queue and Postgres survive restarts with nothing lost; every request needs a valid API key; customers only see their own jobs.

#### Ch 6 add-on — accounts and the console

**Analyse**
- How does a new customer get their first API key, if every endpoint needs one?
- The console needs the API key to call the api. If browser JavaScript holds it, what can a malicious script on the page do?
- Should the console read the database directly, or go through the api like any customer? What breaks either way?

**Logic**
- `POST /admin/accounts`, protected by a separate admin key. Returns the new API key once; only its hash is stored.
- Console login: paste the API key → a Next.js server action checks it against the api → stores it in an **httpOnly, Secure, SameSite** cookie.
- Every console page is a server component that calls the api with the key from the cookie. The browser only ever talks to the console.
- Pages: jobs (status, attempts, error), failed jobs with **re-run**, functions, webhook deliveries.

**Tests first**
- Admin endpoint: no admin key → `401`; a customer's API key → `403`; the returned key works once, and isn't stored in plain text.
- Console (Vitest): the api client sends the key from the cookie; a `401` from the api logs you out.
- Console (Playwright, against the real api): log in as acme, see acme's jobs only, re-run a failed job.

**Build:** the admin endpoint in `api`; the `console` app (`output: "standalone"` so the image is small).

**Deploy**
- The console as its own **Deployment** and **Service**, behind the Ingress at `/console`.
- The api address comes from an env var. The console calls the api's Service name inside the cluster, not the public URL.

**Break it**
- Open dev tools: the API key must not appear in any script, response body or JS-readable cookie.
- Scale the console to 0: customers' jobs keep flowing. The UI isn't on the job path.

**Later chapters add to it:** version rollback button (ch 9), live waiting jobs per function (ch 15).

**Done when:** you create an account with the admin key, log into the console with its API key, and re-run a failed job from the browser.

### Ch 7 — ConfigMaps and Secrets

**Analyse**
- Customers' handlers need secrets, such as acme's payment API key. Where do they live, and who can read them?
- Which agent settings are safe to change while it runs (concurrency, heartbeat interval)? What about lease length, given leases already handed out?
- Why a mounted file rather than an environment variable for secrets?

**Logic**
- A config reloader in the agent: read → validate → swap in all at once, or keep the old config and log why.
- Customer secrets: `POST /functions/{name}/secrets` stores them as a Kubernetes Secret in the customer's namespace, mounted into *their* container only, never the agent.

**Tests first**
- A valid new config replaces the old; an invalid one is ignored.
- Concurrency 4 → 8 → 2: running jobs aren't interrupted.
- The customer's secret is visible inside their container and not inside the agent.

**Build:** the reloader (`WatchService`; `@ConfigurationProperties` only binds at startup); the secrets endpoint; the database password read via `configtree`.

**Deploy**
- Agent settings in a **ConfigMap**, mounted as a file.
- **Secrets:** the database password; the admin key; registry pull credentials (`imagePullSecrets`); customers' secrets per tenant namespace.

**Break it:** time how long a ConfigMap change takes to reach the file. Mount with `subPath` and see it never update. Remove the pull secret and read the `ImagePullBackOff`.

**Done when:** acme's handler charges fakepay using its own secret, and you change agent concurrency live.

### Ch 8 — Pod metadata and the Kubernetes API

**Analyse**
- When a customer registers a function, something has to create its runner pods. What should the api create, in which namespace, and with what permissions?
- Every job records where it ran. Where does the agent learn its pod and node name?

**Logic:** `POST /functions` saves the function in Postgres, then creates a runner Deployment in the customer's namespace through the Kubernetes API. (Ch 18 replaces this with an operator.)

**Tests first**
- Registering a function produces a runner Deployment with the right image, labels and namespace (against a fake Kubernetes client).
- A claimed job records `ran_on`.
- `POST /jobs` for a function the account hasn't registered → `404 function_not_found`, and nothing is saved. Another account's function counts as unregistered. The job's `max_attempts` comes from the function instead of the fixed 5. (Until now submit accepts any function name.)

**Build:** the fabric8 Kubernetes client in `api`; `ran_on` in the agent.

**Deploy**
- **Downward API:** pod name and node name into the agent.
- A broad RoleBinding for `api` for now. Ch 12 locks it down.

**Break it:** remove the binding: function registration fails with a `403`. Read it carefully.

**Done when:** registering a function through the API starts its runner pods, and `GET /jobs/{id}` shows which pod and node ran it.

### Ch 9 — Deployments

**Analyse**
- A customer pushes `v8` of their function while `v7` runners are mid-job. What happens to those jobs? How does a customer roll back a bad version? (Open question from the analysis.)
- The agent gets SIGTERM halfway through a job. Finish it, or give it back? Based on what?
- Draw the timeline of a pod stopping. What can go wrong in the gap?

**Logic**
- Deploying a new version updates the function's `current_version` and rolls its runner Deployment.
- The agent's shutdown: stop claiming → finish jobs that can finish in time → `release` the rest → exit.

**Tests first**
- After shutdown starts, the agent makes no more claims.
- A job that can't finish in time is released without counting an attempt.

**Build:** `POST /functions/{name}/versions` and rollback; `server.shutdown=graceful` plus the agent's `SmartLifecycle` drain.

**Deploy:** runner pods and `api` as **Deployments**; `maxSurge`, `maxUnavailable`, `minReadySeconds`, `terminationGracePeriodSeconds` sized for the longest job; `kubectl rollout undo`.

**Break it**
- Deploy a customer version that fails readiness: the rollout stalls and v7 keeps serving.
- Roll a function while 100 `sleep 30` jobs run: none lost or double-run.
- Set the grace period shorter than a job and watch it get killed (the lease takes care of it).

**Done when:** a customer can deploy and roll back a function under load without losing a job.

### Ch 10 — StatefulSets

The core distributed piece.

**Analyse**
- Which hash function picks the shard? Same answer on every JVM and every restart? Even spread?
- Jobs without an idempotency key go to a random shard. How does `GET /jobs/{id}` still find them?
- How does a queue pod know which shard it is?
- `when_shard_down`: how does the api know a shard is down, and fast enough?
- Postgres moves to a StatefulSet. What does it gain?

**Logic**
- `shard = hash(account + idempotency_key)`; the shard number written into the job ID.
- Each queue pod takes its shard number from its hostname (`queue-1` → 1).
- Shard down: `reject` → `503`; `reroute` → the next healthy shard.
- Agents claim from all shards for their function, skipping a shard that's down.

**Tests first**
- 100,000 keys spread within ±2% across 3 shards; the same key always lands on the same shard.
- `queue-2` parses to shard 2; a bad hostname fails at startup.
- Shard down: a `reject` function gets `503`; a `reroute` function lands on a healthy shard.

**Build:** routing in `api`; shard identity in `queue`; multi-shard claiming in the agent.

**Deploy:** `queue` as a **StatefulSet** of 3 with `volumeClaimTemplates` and the headless Service; Postgres as a StatefulSet.

**Break it**
- Delete `queue-1`: it returns with the same name and the same disk, jobs intact; the other shards never stopped.
- With `queue-1` down, send payments (`reject`) and emails (`reroute`). Then recreate the duplicate trap: email saved on queue-1, reply lost, retry rerouted. Count the duplicates.
- Delete `queue-1` *and* its PVC: its jobs are gone. That's decision 8.

**Done when:** losing a shard affects only its own jobs, and each function behaves as its `when_shard_down` setting says.

### gRPC stage (after Ch 10, not in the book)

Calls inside the cluster move from JSON/HTTP to gRPC: agent ↔ queue and `api` → queue. The public API stays REST.

**Analyse**
- What does a `.proto` contract give you when the agent and the queue are built from different versions?
- Polling vs streaming: with a stream, the queue pushes jobs. What stops it pushing more than the agent can run?
- A stream breaks right after the queue pushed a job. Does anything new need to happen? (Look at the lease.)
- Which gRPC status code fits a stale lease, a shard that's down, a bad request?
- A gRPC client keeps one connection. A ClusterIP Service picks a pod per connection. With 3 `api` pods, what do you expect?

**Logic**
- `queue.proto`: `Claim` as a stream where the agent sends "I can take N more"; `Heartbeat`, `Complete`, `Fail`, `Release` as single calls, each carrying the lease number.
- gRPC handlers in `internal/api/grpc/` only translate messages; they call the same use cases REST does.
- Stale lease → `ABORTED`; shard down → `UNAVAILABLE`; bad input → `INVALID_ARGUMENT`. Every call has a deadline.

**Tests first** (in-process gRPC server)
- The queue never pushes more jobs than the credits sent.
- A broken stream leaves its jobs to expire and be reclaimed.
- An old `.proto` client still works against a new server with an added field.

**Build / Deploy:** the `proto/` module; gRPC servers and clients; gRPC health; Kubernetes `grpc:` probes; `loadgen` inside the cluster.

**Break it**
- **The load-balancing trap:** `loadgen` → 3 `api` pods through a ClusterIP Service: one pod gets almost everything. Fix with a headless Service and client-side round robin; write the ADR.
- Renumber a `.proto` field and watch an old agent misread messages with no error.

**Done when:** every internal call is gRPC, the correctness tests still pass, and load spreads evenly.

### Ch 11 — Understanding Kubernetes internals

**Analyse**
- The reaper runs as 2 copies, one leader. Can leader election *guarantee* only one acts? (Think of a frozen process again.)
- If not, what keeps jobs safe? (Look at decision 10.)

**Logic**
- The reaper asks each shard for expired leases and requeues each one only if it's still `LEASED`, the lease number still matches, and the shard's clock says it's past expiry.
- It also moves `RETRY_WAIT` jobs whose backoff has passed back to `QUEUED`.

**Tests first**
- Two reapers requeue the same job at once: exactly one succeeds.
- Requeue before expiry, or after completion, is refused.

**Build:** the reaper with fabric8's `LeaderElector`; `api` watches runner pods with an informer instead of listing them.

**Deploy:** reaper with 2 replicas and a `Lease` object.

**Break it:** kill the leader and measure the takeover gap. Freeze it (`kill -STOP`), let the other take over, unfreeze: no job requeued twice.

**Done when:** a dead runner's jobs are requeued and finished, and reaper failover never requeues twice.

### Ch 12 — Securing the Kubernetes API server

**Analyse:** fill in a table first: each component down the side, each Kubernetes call it makes across the top. Nothing outside the table gets a permission.

**Deploy**
- A ServiceAccount per component; nothing uses `default`.
- `api` may manage Deployments and Secrets **only in tenant namespaces**; the reaper only its `Lease`; runner pods get **no API access at all** (`automountServiceAccountToken: false`), so customer code can't talk to the Kubernetes API.
- Replace the broad binding from ch 8.

**Tests first:** a script of `kubectl auth can-i` checks, one per table cell, written before the RBAC.

**Break it:** from inside a customer container, try to list pods or read Secrets: `403`, or no token at all.

**Done when:** every component has exactly what it uses, and customer code has nothing.

### Ch 13 — Securing cluster nodes and the network

Running strangers' code safely: the "rugged" part.

**Analyse**
- Draw who may talk to whom. Can acme's container reach bolt's? The queue? Postgres? The internet?
- With a read-only root filesystem, what will the JVM and the customer's code try to write?
- What could a malicious customer image try to do to the node?

**Deploy**
- **securityContext** on every pod: non-root, read-only root filesystem, no privilege escalation, all capabilities dropped. Pod Security Admission `restricted` on tenant namespaces.
- **NetworkPolicies:** default-deny everywhere; agent → queue; customer container → internet only (it needs fakepay), never other tenants or the platform; nothing reaches Postgres except `api`.

**Tests first:** a connectivity test (a pod per role, trying every other role) that encodes the drawing.

**Break it:** a demo function that tries to reach Postgres, another tenant and the Kubernetes API: all blocked. A customer image that runs as root: rejected.

**Done when:** the connectivity test matches the drawing exactly.

### Ch 14 — Managing pods' computational resources

Fair sharing, part 1: one customer can't take the cluster's CPU and memory.

**Analyse**
- How much memory does the agent need beyond its heap (threads, metaspace, buffers)?
- Should the queue be `Guaranteed`? Runner pods? Who gets killed first when a node runs out of memory?
- A CPU-throttled agent may miss heartbeats. What happens to its lease?

**Deploy**
- Requests and limits everywhere; check each pod's QoS class.
- Agent JVM: `-XX:MaxRAMPercentage=75`; check the processor count it sees.
- A **ResourceQuota** and **LimitRange** per tenant namespace.

**Break it**
- `hash` jobs with a low CPU limit: throttling, not crashes. Do any leases expire?
- A demo function that eats memory: `OOMKilled`. In the agent: `OutOfMemoryError` vs `OOMKilled`; know the difference.
- Exceed demo's quota: its new pods stay pending while acme's run normally.

**Done when:** one tenant hitting its limits doesn't affect another, and you can predict throttling, OOM kills and pending pods before running.

### Ch 15 — Automatic scaling

Fair sharing, part 2: per-customer limits on jobs (decision 15).

**Analyse**
- Each function scales on its own waiting jobs. Which jobs count (not `RETRY_WAIT`, not future `next_attempt_at`)?
- Per-customer limits: limit how fast a customer can *send* jobs, how many can *run* at once, or both? Where is each enforced?
- `min_pods: 0`: how long idle before scaling to zero? When the first job arrives, what wakes the function up, and how long does that job wait?
- Acme has 1,000,000 jobs waiting on a shard; bolt has 10. How does the shard hand out jobs so bolt isn't stuck behind acme? (Open question from the analysis.)

**Logic**
- Each shard reports waiting jobs per function.
- The api rejects a customer above `max_jobs_per_sec` with `429`.
- Fair claiming across customers in a shard, as designed in the analysis.

**Tests first**
- The waiting-jobs count excludes `RETRY_WAIT` and future retries.
- Above the rate limit → `429`; below → `202`.
- With acme's million jobs queued, bolt's jobs are claimed within a set time.
- A `min_pods: 0` function with no waiting jobs scales to 0; one waiting job scales it back to 1.

**Build:** Micrometer gauges per function; the rate limiter; fair claiming.

**Deploy:** Prometheus; **KEDA** scaling each function on its waiting jobs, down to `min_pods` (the built-in HPA can't go to 0); scale up fast, down slowly.

**Break it**
- Acme floods 100,000 jobs while bolt sends 10: measure bolt's wait, before and after fairness.
- Remove the scale-down window and watch runners flap.
- Measure the cold start: time from enqueue to start of run for a scaled-to-zero function, with and without the prepuller.
- Kind can't add nodes, so the cluster autoscaler is reading only.

**Done when:** a flood from one customer scales only their runners, and other customers' jobs still finish on time.

### Ch 16 — Advanced scheduling

**Analyse**
- Should customer code run on the same nodes as the queue and Postgres? Why not?
- A node holding a queue shard dies. Where can that shard restart, given its disk?

**Deploy**
- **Taint** two nodes `workload=tenants:NoSchedule`; runner pods tolerate it and require it, so customer code never shares a node with the platform.
- **Pod anti-affinity** on `queue`: no two shards on one node.
- **Topology spread** for each function's runners.

**Break it:** drain the node with a shard and see where it goes. Add a fourth shard with no room: `Pending`. Read why.

**Done when:** the placement matches your drawing before you apply it.

### Ch 17 — Best practices for developing apps

**Analyse:** write the stop sequence of a runner pod second by second: preStop, SIGTERM, drain, grace period. Which components need a PodDisruptionBudget, and with what numbers?

**Build:** structured JSON logs with `account`, `function`, `job_id`, `lease_number` in MDC.

**Deploy:** init containers (agent waits for its customer container and a queue shard); startup probes (JVM start, WAL replay); preStop hooks; PDBs for the queue, Postgres and the reaper.

**Break it:** restart every component while 1,000 jobs flow. Count lost jobs, double charges in fakepay and failed requests. Fix until all are zero.

**Done when:** a full restart under load is invisible to customers.

### Ch 18 — Extending Kubernetes

**Analyse**
- Operators work from *state* ("make it look like this"), not events. What does that mean if the operator was down while three functions changed?
- The HPA changes a runner Deployment's replicas, and the operator manages that Deployment. Who owns `replicas`? (ADR.)

**Logic**
- A `Function` custom resource. `api` now writes a `Function` instead of creating Deployments itself.
- `reconcile(function)` produces the tenant namespace, quota, NetworkPolicies, runner Deployment and HPA, then applies only what differs and writes `status`.

```yaml
apiVersion: conveyor.dev/v1
kind: Function
metadata: { name: payments, namespace: tenant-acme }
spec:
  image: registry.conveyor/acme/payments:v7
  whenShardDown: reject
  maxAttempts: 5
  minRunners: 1
  maxRunners: 20
status:
  runners: 3
  conditions: [...]
```

**Tests first**
- A `Function` produces the expected objects (a pure function, no cluster).
- Reconciling twice changes nothing the second time.
- Deleting a `Function` removes everything it created.

**Build:** the operator (Java Operator SDK; CRD generated from the Java class).

**Break it:** delete a function's Deployment by hand: recreated. Kill the operator, change three functions, restart it: it converges.

**Done when:** `POST /functions` is all it takes for a customer to go live, with no hand-written manifests.

---

## Performance Track

Each stage slots in after a chapter. Every stage: **guess** where the time goes → **measure** → change **one** thing → **measure again** → write it up in `docs/perf/Pn.md`. Correctness tests must still pass after every change.

**Target:** 10,000 jobs/second into one shard, with p99 enqueue under 20ms, without breaking any rule. Adjust after P0 if your machine can't get there, and write down why.

| Stage | After | What |
|---|---|---|
| **P0** Measure first | Ch 6 | `loadgen` sending at a fixed rate, latencies in an HdrHistogram; Micrometer timers on enqueue, claim, report, WAL append. Record the baseline |
| **P1** Group commit | P0 | One writer thread batches waiting records and fsyncs once for the batch. Nobody is answered before their record is on disk. The biggest win |
| **P2** The claim path | Ch 10 | JMH benchmarks of claim/complete at 1k–1M jobs; one lock vs a single owner thread. Claim time must stay flat as jobs grow |
| **P3** Agent threads and round trips | Ch 9 | Virtual threads vs a thread pool for `sleep`/`fetch` vs `hash`; claiming several jobs per call |
| **P4** JSON vs gRPC | gRPC stage | Same load over both, with a properly pooled HTTP client; compare jobs/s, p99, CPU and bytes per job; JFR to show why |
| **P5** The JVM in a container | Ch 14 | G1 vs ZGC vs Serial at two container sizes; JFR recorded inside a pod |
| **P6** Startup | Ch 15 | Pod created → first job claimed; the JDK's AOT cache and Spring AOT; how fast a burst drains with each |

The kind cluster on a Mac runs in a Linux VM, so fsync numbers may not match a real server. Compare runs on the same machine only.

---

## Exit Bar

- **Chaos run:** 10,000 jobs from three customers, a random pod deleted every 10 seconds for 10 minutes (shards, reaper leader, runners, notifier). Afterwards: every job `SUCCEEDED` or `FAILED` with a reason; fakepay shows **zero double charges**; every result delivered by webhook (duplicates dropped by event ID); `reject` functions never duplicated.
- **Isolation:** acme's code can't reach bolt, the platform or the Kubernetes API; a flood from one customer doesn't delay another past the target.
- **Performance:** the target is met, and the chaos run still passes on the fast version.
- **Docs:** `docs/notes/` per chapter, `docs/perf/` per stage, and an ADR for every decision in the table above.

---

## Concepts You'll Be Able to Explain

| Area | What |
|---|---|
| Kubernetes | Multi-container pods, controllers, Services, probes, volumes, ConfigMaps and Secrets, the Kubernetes API from Java, Deployments, StatefulSets, leader election, RBAC, NetworkPolicy, Pod Security, quotas, HPA on custom metrics, taints and affinity, operators |
| Distributed systems | Idempotency keys, sharding, leases and lease numbers (fencing), at-least-once delivery, retries with backoff, dead-letter queues, write-ahead logs, availability vs duplicates, webhooks with event IDs, fair sharing between tenants |
| Platform design | Control plane vs data plane, running untrusted code, multi-tenancy, deploying customers' code, per-customer limits |
| Java and Spring | Multi-module Maven, Spring Security API-key auth, Flyway, Actuator health groups, config reload, graceful shutdown, fabric8, Java Operator SDK, gRPC, JVM memory in containers |
| Performance | Fixed-rate load testing and percentiles, group commit, JMH, locking vs single owner thread, virtual threads, JFR, GC choice, JVM startup |

---

## Overlap With Crucible

Crucible (CI runner) also runs untrusted code in isolated pods. Conveyor now does too (chapters 12–14). The difference: Conveyor's core is the queue, leases and multi-tenant fairness; Crucible's is build isolation and caching. Revisit Crucible's scope before starting it, so the two don't repeat each other.
