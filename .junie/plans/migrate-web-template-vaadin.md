---
sessionId: session-261219-232101-1htd
---

# Requirements

### Overview & Goals
Replace only the generated `web` template's JTE/raw `HttpServer` application with a Java 17-compatible Vaadin Flow application served by directly embedded Tomcat. Generated projects continue to use jnew's native `restore`, `build`, and `run` workflow and SHA-256 lock/cache verification.

### Scope
- Generate a Vaadin `@Route` view containing a welcome heading, server-side counter, and increment button using Vaadin event listeners.
- Remove JTE-specific project files/declarations and raw HTTP handlers from generated web projects.
- Keep `console` and `library` behavior, existing dependency security, fail-closed staging cleanup, and the no-Maven/Gradle constraint unchanged.
- Pin exact Vaadin and Tomcat versions only after verifying their Java/Servlet compatibility and the full Maven Central POM graph with jnew's resolver.

### Acceptance Criteria
- `jnew new web`, `jnew restore`, `jnew build`, and `jnew run` work from a clean generated project using no Maven/Gradle executable.
- The embedded server is local-only by default, serves the Vaadin root route, and the counter responds to a Vaadin button event.
- The default project has no JTE imports/dependency, no raw `HttpServer`, and no required Node/npm frontend build step; startup is tested with Node unavailable.
- Vaadin and container artifacts are locked and hash-verified; console/library template regressions remain clear.

# Technical Design

### Current Implementation
- `src/ProjectGenerator.java` owns template discovery/generation; `writeWeb()` currently emits `Main.java` using `com.sun.net.httpserver.HttpServer`, JTE imports, `index.kte`, CSS/JS assets, and JTE dependencies in generated `jnew.json`.
- `src/ProjectBuilder.java` resolves a `DependencyManager.StagedClassPath`, verifies staged JARs, and passes the dependency paths to direct `javac`; it stages project resources into `build` after compilation.
- `src/ProjectRunner.java` builds and launches the detected main class with verified dependency JARs. Existing lock, cache, ZIP/JAR checks, and fail-closed staging cleanup must remain in force.
- `src/DependencyManager.java` resolves fixed versions from Central, includes `compile`/`runtime` dependency scopes, rejects unsupported/malformed POM features, and does not apply Maven BOM imports or managed versions. `tests/WebTemplateRegressionChecks.java` currently asserts JTE/raw-HTTP behavior and runs generated projects against real HTTP requests.

### Key Decisions
- Use direct embedded Tomcat rather than Vaadin Boot, Spring, or raw HTTP, following the selected architecture. Candidate compatibility baseline: Vaadin 24.10.7 (Java 17 line) with Tomcat 10.1.x (Jakarta Servlet 6.0); verify exact artifact versions and published POM requirements before pinning the generated configuration.
- Prefer Vaadin's standard component bundle and built-in components only. Verify the default frontend bundle works without Node/npm or a Maven/Gradle frontend plugin; do not generate custom frontend assets that silently introduce a Node build requirement.
- Keep the native resolver and lock model. First prove the selected root dependencies and complete transitive closure resolve under current strict rules; if metadata support is a blocker, add only the narrow, tested capability required for this graph and retain fail-closed rejection for other unsupported Maven features.

### Proposed Changes
Generate a small `Main` bootstrap that configures embedded Tomcat and registers Vaadin's supported servlet initialization and route discovery; bind to loopback by default and retain configurable port behavior where compatible with the existing template. Generate a separate beginner-friendly `@Route` view with Vaadin layout, heading, counter component, and `Button.addClickListener`; keep count state on the server and update the component from the event. Replace JTE dependency declarations with the verified Vaadin/container coordinates. Do not alter the shared compiler/runtime classpath architecture unless a clean integration test demonstrates a concrete gap.

### Architecture Diagram
```mermaid
graph LR
  A[jnew new web] --> B[Generated Vaadin sources]
  B --> C[jnew restore]
  C --> D[Locked verified cache JARs]
  D --> E[jnew build and run]
  E --> F[Main bootstrap]
  F --> G[Embedded Tomcat]
  G --> H[Vaadin servlet and route]
  H --> I[Counter view and event]
```

### Risks
- Vaadin's POM graph may use BOM or inherited metadata that the intentionally limited resolver rejects; validate before committing to coordinates and make any resolver adjustment narrowly scoped.
- Embedded Vaadin route discovery and frontend startup must be proven without Spring or a build plugin. If a Node-free default is not supported by the selected artifact/configuration, stop and surface that incompatibility rather than silently invoking npm or Maven/Gradle.
- Keep runtime startup errors concise and actionable while preserving useful root-cause information for port conflicts, unsupported Java versions, and missing/incompatible artifacts.

# Testing

### Validation Approach
Replace JTE-specific assertions in `tests/WebTemplateRegressionChecks.java` with tests of the generated Vaadin application and native dependency workflow. Use temporary clean projects, an ephemeral local port, bounded process waits, and the existing local repository fixtures for deterministic resolver failures; perform a real Central restore as an integration check where network access is available.

### Key Scenarios
- Generated `Main` and route source use Vaadin, contain no JTE or `HttpServer`, and declare only pinned verified dependencies.
- Restore locks the complete Vaadin/Tomcat closure and the generated project compiles with the restored classpath; test no-dependency console and library flows unchanged.
- Launch the generated project without Node/npm, request the root route, and use a browser-level test to activate the Vaadin button and verify the displayed counter increments.
- Check loopback binding, port configuration/conflict diagnostics, startup failure output, and bounded child-process shutdown.
- Retain and run `DependencyManagementRegressionChecks` to ensure checksum, lock, resolver, and filesystem protections have not regressed.

# Delivery Steps

### ✓ Step 1: Verify and pin the Java 17 Vaadin/Tomcat dependency graph
The exact pinned Vaadin and Tomcat versions and their complete Central dependency closure are proven compatible with jnew's native resolver.
- Inspect Vaadin 24.10.x, Servlet 6.0, and Tomcat 10.1 published metadata and Java baselines; select concrete patch versions only after verification.
- Restore the candidate graph through jnew's own resolver and inspect compile/runtime scopes, parent POMs, BOMs, checksums, and artifact limits.
- Confirm the default Vaadin frontend bundle and startup do not require Node/npm or external build tooling; if required, report the incompatibility rather than adding an implicit tool invocation.
- Add focused resolver support and tests only if a concrete metadata feature in this graph is currently unsupported.

### ✓ Step 2: Generate the direct-Tomcat Vaadin web application
A newly generated web project contains a small Vaadin Flow counter app served by embedded Tomcat, with no JTE or raw HTTP server.
- Update only `src/ProjectGenerator.java` web generation: replace JTE/`HttpServer` sources and assets with a Tomcat bootstrap and Java `@Route` view.
- Declare the verified fixed Vaadin/container versions in generated `jnew.json`; preserve generated `mainClass` and the explicit `jnew restore` next step.
- Bind the server to loopback by default, preserve supported port configuration, and use Vaadin component event listeners to update server-side counter state.

### ✓ Step 3: Validate native build/run integration and user-facing failures
A clean generated project restores, compiles, and starts through jnew, with concise diagnostics for common environment and startup failures.
- Exercise `jnew restore`, `jnew build`, and `jnew run` from a newly generated project and verify every required runtime JAR is in the locked classpath.
- Ensure Vaadin/Tomcat startup errors identify missing/incompatible dependencies, unsupported Java, frontend preparation requirements, and port conflicts without dumping routine stack traces.
- Preserve verified-JAR staging, classpath construction, process termination ordering, and fail-closed cleanup behavior in `ProjectBuilder` and `ProjectRunner`.

### ✓ Step 4: Replace web regressions and document the supported workflow
Regression coverage proves the generated Vaadin route and button interaction while existing templates and dependency protections continue to pass.
- Rewrite JTE/raw-server expectations in `tests/WebTemplateRegressionChecks.java` for Vaadin source, lock contents, clean restore/build/startup, root response, and a real browser button interaction.
- Keep tests bounded and use ephemeral ports; retain console/library checks and run `DependencyManagementRegressionChecks` unchanged.
- Update `README.md` with the pinned versions, native commands, frontend/Node requirements, loopback behavior, and remaining limitations.
- Run Java 17 lint compilation, dependency/web regression suites, and clean generated-project integration on Windows and Linux/WSL where available; report exact skips and results.