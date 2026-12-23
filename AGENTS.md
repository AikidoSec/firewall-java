# AGENTS.md

Zen by Aikido for Java. `agent/` is the Java agent (Byte Buddy wrappers in `agent/src/main/java/dev/aikido/agent/wrappers`).
`agent_api/` holds the core logic (context, collectors, vulnerability detection, background reporting, config storage).

## Development

- Any JDK 17+ works for building (CI tests 17 to 27). Main code compiles with `--release 16`, so JDK APIs newer than that fail at build time.
- Format with `./gradlew spotlessApply` before committing. CI runs `./gradlew spotlessCheck` (palantir-java-format, ratcheted, so only changed files are checked).
- Run a single test: `AIKIDO_TOKEN=token ./gradlew :agent_api:test --tests 'ClassName'`. Full suite: `make test`. It needs the DBs (`sample-apps/databases`, `docker compose up`) and the mock core (`make mock_init`).
- `make test` uses both `dist/agent.jar` and `dist/agent_api.jar`. Run `make build` first to refresh both.
- Build jars: `make build`. Fetch the zen-internals WASM: `make wasm`.
- Dependencies are locked. After changing dependencies, refresh with `./gradlew <task> --write-locks` and commit the `gradle.lockfile` changes.
- Dependency upgrades can also require updates to `gradle/verification-metadata.xml`. Use `./gradlew --write-verification-metadata pgp,sha256 --dry-run <task>` to generate a candidate, then review it and keep new signing trust scoped to the upgraded coordinates and versions.
- When trusting a new dependency signer, include its verified public key in both Gradle verification keyrings. A warm Gradle key cache can hide missing keys; validate with a fresh key cache and key servers disabled in a scratch checkout.
- Add tests for every new wrapper or behavior, and cover each framework variant (javax/jakarta, Spring MVC/WebFlux, Javalin).

## Code style

These issues come up most often in review:

- Comments should explain *why*. Don't write comments that restate the code below them.
- Don't mix `&&` and `||` on one line, and don't nest ternaries. Use guard clauses, separate `if`s or a named boolean.
- Give methods names that say what they do. Avoid vague names like `check*`, `handle`, `try*` when the method returns a decision or has side effects.
- Never swallow exceptions silently. Log them, or add a comment saying why they're ignored. The agent must still never break the host app.

## Correctness pitfalls

- **Byte Buddy advice**: signatures must match the target exactly (no `@Advice.Return` on `void` methods, correct argument order). Verify on every supported library version. Keep type matchers broad enough to cover older versions. Avoid reflection in hot paths.
- **Tomcat form parsing**: Tomcat can retain decoded parameters after a parse failure. Inspect the retained values while preserving Tomcat's return values and exceptions.
- **Consistency**: give the same feature the same semantics across servlet, Javalin and WebFlux (for example, method restrictions and body limits). Match the behavior of the other Zen agents (Node, Go, Python, etc.) unless there's a reason not to.

## Docs

- Per-framework docs (`docs/*.md`) should mention limitations and setup only. Don't list internal coverage details that other Zen agents don't document.

## Keeping this file useful

If you learn something that isn't written here and would have led you to the answer faster or without being pointed to it (a command, a gotcha, a convention), add it to this file. Keep it short and general, not specific to a single PR.
