# API rate limiter — working Java proof of concept

This middleware prevents one organization from admitting unlimited requests to
application handlers. Every business request must pass an organization-wide quota
and an organization + HTTP method + endpoint quota. Writes have stricter defaults
than reads. Limiter state is entirely in memory.

**Stack:** Java 17, Gradle 8.7 wrapper, JDK HTTP server/Filter, JUnit Jupiter 5.10.2.
The application has no third-party runtime dependencies, database, or external cache.

## Included deliverables

| Deliverable | Source |
| --- | --- |
| Middleware registered before business handlers | [RateLimitFilter.java](src/main/java/com/boostlingo/ratelimit/RateLimitFilter.java) |
| Atomic in-memory quota engine | [InMemoryRateLimiter.java](src/main/java/com/boostlingo/ratelimit/InMemoryRateLimiter.java) |
| Configuration loader and validation | [AppConfig.java](src/main/java/com/boostlingo/ratelimit/AppConfig.java) |
| Standard/premium policies and org overrides | [Default configuration](config/rate-limiter.properties), [small demo configuration](config/demo.properties) |
| Minimal integration and sample routes | [DemoServer.java](src/main/java/com/boostlingo/ratelimit/DemoServer.java), [Endpoint.java](src/main/java/com/boostlingo/ratelimit/Endpoint.java), [Main.java](src/main/java/com/boostlingo/ratelimit/Main.java) |
| Automated checks | [17 JUnit tests](src/test/java/com/boostlingo/ratelimit/RateLimiterTests.java) |
| Design, commands, limitations and AI iteration | This README and [AI_USAGE.md](AI_USAGE.md) |

## Build and run

Extract the submission ZIP, open a terminal in its `boostlingo-rate-limiter`
directory, and run:

```sh
./gradlew clean build
./gradlew run --args='config/demo.properties'
```

Requires **JDK 17** (`java` and `javac`) and a POSIX shell for these examples.
Use `gradlew.bat` for the Gradle commands on Windows. The wrapper pins Gradle 8.7;
no global Gradle or Maven installation is required. The first build needs network
access for any uncached Gradle/JUnit artifacts. Cached builds can use `--offline`.

The server runs at **http://127.0.0.1:8080**. Ctrl-C stops it. Change `server.port`
if that port is occupied. The demo config uses a 10-second window and small quotas.
For the requested 100/500-request policies, run:

```sh
./gradlew run --args='config/rate-limiter.properties'
```

Other commands:

```sh
./gradlew test       # JUnit checks, including real loopback HTTP requests
./gradlew build      # compile, test, JAR and application distributions
./gradlew run        # defaults to config/rate-limiter.properties
```

The optional `build.sh`, `test.sh` and `run.sh [config-file]` scripts delegate to
Gradle. Test reports are generated under `build/reports/tests/test/index.html` and
`build/test-results/test/`; distribution ZIP/TAR files are under `build/distributions/`.
Those generated application distributions differ from the source submission ZIP:
the source ZIP includes the tests, wrapper, documentation and Java sources.

## Sample routes and a quick demonstration

Demo identity is an allowlisted `X-API-Key` mapped to an org and policy on the
server. `demo-standard` belongs to acme; `demo-premium` belongs to globex. These
public demo keys are not production credentials. `X-Org-Id` and `X-Tier` headers
cannot choose an identity or upgrade a policy.

| Method | Route | Quota category | Admitted response |
| --- | --- | --- | --- |
| GET, HEAD | `/health` | Public and unmetered | 200 |
| GET, HEAD | `/items` | Read | 200 |
| GET, HEAD | `/items/{id}` | Read | 200 |
| POST | `/items` | Write | 201 |
| PUT, PATCH, DELETE | `/items/{id}` | Write | 200 |

The routes return success metadata; they demonstrate middleware integration and
do not implement persistent CRUD. Each business method/template pair has its own
per-org bucket. GET and HEAD have separate method keys with the same read default.
Individual IDs and query strings never create new buckets.

With `config/demo.properties`, standard has **5 total requests**, **5 per read
endpoint**, and **2 per write endpoint** per 10-second window. Premium has 10/10/4.
In a second terminal, execute this block promptly after starting the server:

```sh
# First two writes return 201; the third returns endpoint 429 + Retry-After.
for i in 1 2 3; do
  curl -i -X POST -H 'X-API-Key: demo-standard' http://127.0.0.1:8080/items
done

# Three reads still pass: the rejected write did not consume org quota.
# The fourth read returns org 429, because the org has admitted five calls total.
for i in 1 2 3 4; do
  curl -i -H 'X-API-Key: demo-standard' http://127.0.0.1:8080/items
done

# Another org remains independent.
curl -i -H 'X-API-Key: demo-premium' http://127.0.0.1:8080/items

# Example item route; counts against the premium org and its PUT-template bucket.
curl -i -X PUT -H 'X-API-Key: demo-premium' http://127.0.0.1:8080/items/123
```

If the demonstration crosses a window boundary, counts reset. Restart and repeat
promptly, or rely on the deterministic tests, which advance an injected clock and
do not sleep. For longer demos, adjust `window.seconds` and restart.

## Configuration schema

Configuration is an external UTF-8 Java properties file, read once at startup.
Edit the file and restart to change limits; no Java edit or recompile is required.
All quotas use the same `window.seconds`. There is no hot reload.

| Key | Default / required | Meaning and validation |
| --- | --- | --- |
| `server.host` | `127.0.0.1` | Nonblank bind address. Default is loopback. |
| `server.port` | `8080` | Integer 0–65535; 0 requests an ephemeral port. |
| `server.threads` | `8` | Worker threads, 1–64. |
| `window.seconds` | `60` | Common fixed window, 1–3600 seconds. |
| `max.active.orgs` | `1000` | Maximum orgs tracked per window, 1–100000. |
| `policy.<name>.total` | Required for each policy | Organization-wide admitted-request quota. |
| `policy.<name>.read` | Required for each policy | Quota for each org + read method/template. |
| `policy.<name>.write` | Required for each policy | Quota for each org + write method/template. |
| `org.<id>.policy` | Required for each org | Name of an existing policy. |
| `org.<id>.api-key` | Required for each org | Nonblank demo key, uniquely assigned to one org. |
| `org.<id>.total` | Inherits policy | Optional organization-specific total override. |
| `org.<id>.read` | Inherits policy | Optional organization-specific read override. |
| `org.<id>.write` | Inherits policy | Optional organization-specific write override. |

All quota values must be integers from 1 to 1000000. The effective write quota
must be strictly lower than the effective read quota. Org IDs are 1–64 letters,
digits, underscores or hyphens. At least one org/key is required. Unknown keys,
missing policy references, duplicate API-key assignments and invalid effective
policies fail startup. Policy/org overrides do not introduce separate window sizes.

Complete default file:

```properties
# Demo keys are public examples, not production credentials.
server.host=127.0.0.1
server.port=8080
server.threads=8
window.seconds=60
max.active.orgs=1000

policy.standard.total=100
policy.standard.read=100
policy.standard.write=20
policy.premium.total=500
policy.premium.read=500
policy.premium.write=100

org.acme.policy=standard
org.acme.api-key=demo-standard
org.globex.policy=premium
org.globex.api-key=demo-premium
# Example per-organization override, independent of other standard clients.
org.custom.policy=standard
org.custom.api-key=demo-custom
org.custom.total=150
```

`custom` demonstrates a 150-request total without changing other standard orgs.
Its per-endpoint limits still inherit read=100 and write=20. Endpoint quotas apply
per organization; they are not global pools shared by different clients. Separate
write routes have separate counters, with the org-wide total limiting their sum.

## Minimal integration example

The complete runnable integration is [DemoServer.java](src/main/java/com/boostlingo/ratelimit/DemoServer.java).
It creates a root HTTP context, installs the filter once, and keeps quota logic
out of its handler. These are the registration lines inside that constructor:

```java
var limiter = new InMemoryRateLimiter(
        config.windowSeconds(), config.maxActiveOrgs(), clock);
context.getFilters().add(new RateLimitFilter(config, limiter));
```

For a small application using that integration:

```java
import com.boostlingo.ratelimit.AppConfig;
import com.boostlingo.ratelimit.DemoServer;
import java.nio.file.Path;

public final class MinimalIntegration {
    public static void main(String[] args) throws Exception {
        AppConfig config = AppConfig.load(Path.of("config/demo.properties"));
        DemoServer server = new DemoServer(config, System::nanoTime);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        server.start();
        System.out.println("Listening on port " + server.port());
    }
}
```

The supplied [Main.java](src/main/java/com/boostlingo/ratelimit/Main.java) already
provides this entry point with a configurable file argument. Existing routes are
declared centrally in [Endpoint.java](src/main/java/com/boostlingo/ratelimit/Endpoint.java).
To add another application route, extend that registry/resolver and its handler;
do not add rate-limiter calls to each route.

```text
Request → demo identity + canonical route → atomic quota decision → business handler
                                             └─ denial response; handler is skipped
```

## Quota semantics and error responses

The limiter uses fixed windows anchored to process start, not calendar minutes or
the rolling last minute. One short synchronized section reads a monotonic clock,
expires old state, checks both quotas, then increments both or neither. The clock
is sampled inside the lock; queued callers cannot apply a stale window decision.
The lock is released before response serialization or business-handler execution.

An admitted request consumes both quotas even if the handler later fails. A
rate-denied request consumes neither. Retries are new requests; there is no refund.
Independent concurrent counters would not make the two-quota operation atomic.

Example endpoint denial under the small demo configuration:

```http
HTTP/1.1 429 Too Many Requests
Content-Type: application/json; charset=utf-8
Cache-Control: no-store
Retry-After: 7
X-RateLimit-Violations: endpoint

{"error":"rate_limit_exceeded","violations":[{"scope":"endpoint","limit":2,"windowSeconds":10,"endpoint":"POST /items"}],"retryAfterSeconds":7}
```

The actual retry value is the positive whole-second ceiling of time until the next
window. If both quotas are exhausted, both violations are returned. Retry-After
gives the earliest retry time, not a reservation of capacity in the next window.
HEAD responses have no body; the scope header still identifies exhausted limits.

Other responses:

| Status | Meaning |
| --- | --- |
| 401 | Missing, invalid or ambiguous demo key; no business quota consumed. |
| 404 | Authenticated request to an unsupported route; no business quota consumed. |
| 405 + `Allow` | Authenticated request using an unsupported method for a known route. |
| 503 + `Retry-After` | `max.active.orgs` reached for a new org. Error: `rate_limiter_capacity_exceeded`. |

State capacity is different from an exceeded org quota, so it returns 503 rather
than a misleading 429. Existing active orgs retain their counters. Expired state is
cleared at the next window; active entries are never evicted to grant fresh quota.
All error responses use JSON and `Cache-Control: no-store`, with bodyless HEAD
responses as required by HTTP semantics.

## Verification

Validated December 22, 2026 with Java 17.0.12 and Gradle 8.7:

* `./gradlew --no-daemon clean build` succeeded: **17 tests, 0 failures, 0 errors,
  0 skipped**; Java compilation uses `-Xlint:all -Werror`.
* Tests cover quota boundaries, org isolation, premium/org overrides, shared totals
  across routes, denial without partial charging, both exhausted scopes, exact
  window reset and retry rounding, state-capacity behavior and config validation.
* Concurrency scenarios coordinate 200 callers with latches, verifying the exact
  admitted count and preserved quota. Injected-clock tests avoid time-based sleeps.
* Real loopback HTTP tests verify middleware placement, handler bypass, route
  normalization, identity/tier spoofing, 429/Retry-After, HEAD, 401, 404/405 and 503.
* A Gradle launch/HTTP smoke check verified health 200, missing-key 401, writes
  201/201/429, positive Retry-After, valid JSON and an unaffected premium org.

JUnit assertions fail the build; Gradle produces an HTML/XML report. HTTP checks
require permission to bind ephemeral loopback ports. Generated reports are not
included in the source ZIP and are recreated by `./gradlew test`.

## Known limitations and the infrastructure migration

| Constraint | What breaks / next step |
| --- | --- |
| Process restart | Counters and window origin reset, granting fresh quota. Config-change restarts have the same effect. |
| Horizontal scaling | Each process grants its own allowance. N replicas can admit roughly N times the intended quota, with differing origins. Sticky routing does not fix failover or rescaling. |
| Fixed-window boundaries | Nearly two windows' allowance can arrive close to a boundary. Use a token bucket or sliding-window design when smoothing is required. |
| Memory and contention | Org state is capped and keys use eight finite method/templates. Expired state is cleared under a coarse global lock. New orgs receive 503 at capacity; active entries are not evicted. The lock serializes admission work. |
| Unequal request cost | Counts do not measure CPU, DB work or simultaneous expensive requests. Use cost-aware quotas, concurrency limits, queues/backpressure and saturation monitoring as appropriate. |
| Network/auth load | Health, invalid/denied requests, parsing and slow connections still cost resources. This is not complete edge/DDoS protection or a production authentication system. |

The demo uses a fixed worker pool, bounded 128-task queue, caller-runs backpressure
and socket backlog 64. It has no TLS, persistence or full observability. Replace
public demo-key identity with trusted authenticated tenant context for integration.

With shared infrastructure, move **the joint check-and-consume** to one atomic
operation in a central limiter or shared store, with bounded TTL and consistent
server-side time/window rules. Redis scripting is one option; related keys must
be co-located for clustered atomic scripts. Two independent increments repeat the
partial-charge bug. Explicitly choose fail-open or fail-closed on store timeouts,
test multiple replicas and observe denial rates, decision latency, state size and
service saturation without unbounded per-tenant metric labels.

## AI usage and engineering gates

AI assisted with the plan, implementation, tests and documentation. The retained
design choices were fixed windows, joint quota admission, normalized bounded keys,
external configuration and explicit failure modes. Edwin redirected a real tooling
assumption: the assistant initially chose shell-only builds after checking Maven;
Edwin pointed out that Gradle was installed and used in Artikulon. The build was
then converted to the existing Gradle 8.7/JUnit setup, and its tests and launch were
verified. See [AI_USAGE.md](AI_USAGE.md) for the actual sequence. No timed challenge
completion is claimed by these build results.

For a team using coding agents, require compile/deterministic tests, independent
design/diff review, HTTP verification and a human merge decision. AI review is a
source of findings, not proof. Track accepted changes, rework/retries, review rounds,
flakiness, cycle time, escaped defects and model cost. If agent activity increases
while accepted work stalls, narrow the task/context, stop fan-out, inspect repeated
failures and repair the shared workflow before expanding it. These are proposed
team practices, not claimed historical measurements.

## Submission

Submit the provided **source ZIP** for the file option. Its top-level
`boostlingo-rate-limiter/` directory contains the middleware, configuration,
integration example, sample routes, tests, wrapper and documentation needed to
rebuild it. Extract before running the commands above.

References: [JDK Filter middleware](https://docs.oracle.com/en/java/javase/17/docs/api/jdk.httpserver/com/sun/net/httpserver/Filter.html),
[HTTP 429](https://www.rfc-editor.org/rfc/rfc6585.html#section-4).
