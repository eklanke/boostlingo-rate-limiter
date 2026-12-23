# AI usage and iteration log

Date: December 22, 2026. This log distinguishes explicit user feedback from
assistant-generated implementation choices and observed tool results.

## What was requested and generated

Edwin supplied the challenge and requested a senior Java engineer's implementation
plan, then a project directory and working PoC. The assistant generated the initial
runtime code, tests and documentation. The selected design used in-memory fixed
windows, atomic org/endpoint admission, a monotonic clock, finite normalized routes,
external startup configuration and a hard cap on tracked orgs.

## Specific user redirection

The plan initially proposed Java 21/Spring MVC. Local inspection found Java 17
and no Maven command, and the assistant chose a shell-only Java 17/JDK HTTP build
without checking Gradle. Edwin challenged this: “gradle should installed artikulon
use it”.

Inspection then confirmed global Gradle 4.4.1 and Artikulon's Java-backend Gradle 8.7
wrapper/JUnit 5.10.2. The project was converted to that wrapper and JUnit setup.
Kotlin build/settings files and application packaging were added; the original
shell scripts now delegate to Gradle. Runtime quota logic remained the same.

This is an actual user correction to a tooling assumption. It is not a claim that
Edwin caught a limiter bug, independently reviewed every line, or completed a timed
challenge build. The video should describe actual work and decisions in his own words.

## Retained choices and trade-offs

* One atomic check of both quotas: denials consume neither; the lock ends before
  handler work. Independent atomic increments are insufficient for that invariant.
* Fixed windows keep the PoC small; their boundary bursts are documented rather
  than presented as a rolling-window guarantee.
* Org + method + canonical route keys prevent per-ID/query bucket growth.
* Capped org state expires only at a new window. Active eviction would reset quota.
* JDK Filter registration keeps rate-limit calls out of individual routes.
* Restart, multi-replica inconsistency, contention, memory/capacity, authentication
  and unequal request cost are stated limitations, with a shared-state migration path.

These are assistant design choices retained in the implementation; they are not
all being attributed to explicit candidate redirections.

## Validation actually performed

1. Initial shell build: 17 checks passed, including concurrent callers and real
   HTTP integration. A separate nine-request sequence verified admission, denial,
   org isolation and valid JSON. A console label initially said ten requests;
   that reporting count was corrected to nine.
2. Gradle conversion: `./gradlew --no-daemon clean build` succeeded with **17 JUnit
   tests, zero failures/errors/skips**, Java 17.0.12 and `-Xlint:all -Werror`.
3. Inspected the application distribution for its launcher and both config files.
   Checked wrapper/compatibility scripts for shell syntax.
4. Launched with offline Gradle using a temporary demo config on an ephemeral
   loopback port. Verified health 200, missing-key 401, writes 201/201/429 with
   endpoint scope and positive Retry-After, and isolated premium GET 200. Bodies
   parsed as JSON. Stopped the temporary server afterward and confirmed its port
   was no longer listening.

The latest source-submission README adds a configuration reference, complete config
example, route table, integration snippet and portable reviewer commands. The
submission uses an explicit source-file list, excluding local build caches, IDE
metadata and unrelated nested project scaffolds. No remote submission, repository
publication, video, PR or deployment was performed in this session.
