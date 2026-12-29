# Architecture decisions

| Date | Decision |
|---|---|
| 2026-11-04 | [ADR-0001: Circuit preparation admission contract](0001-circuit-preparation-admission.md) |
| 2026-11-04 | [ADR-0002: Circuit preparation interface](0002-circuit-preparation-interface.md) |
| 2026-11-07 | [ADR-0003: CONTROL dependency ordering](0003-control-dependency-ordering.md) |
| 2026-11-07 | [ADR-0004: Recorded signal analysis](0004-recorded-signal-analysis.md) |
| 2026-11-08 | [ADR-0005: Shared CONTROL delay history](0005-shared-control-delay-history.md) |
| 2026-11-09 | [ADR-0006: Scoped simulation retrieval](0006-scoped-simulation-retrieval.md) |
| 2026-11-09 | [ADR-0007: Local simulation session](0007-local-simulation-session.md) |
| 2026-11-09 | [ADR-0008: Controlled source compatibility](0008-controlled-source-compatibility.md) |
| 2026-11-12 | [ADR-0010: Pull-based frontend and single-owner session](0010-pull-based-frontend-single-owner-session.md) |
| 2026-11-13 | [ADR-0011: Numerical reference compatibility](0011-numerical-reference-compatibility.md) |
| 2026-11-17 | [ADR-0012: Isolated electrical groups](0012-isolated-electrical-groups.md) |
| 2026-02-12 | [ADR-0013: GUI-free simulation core](0013-gui-free-simulation-core.md) |
| 2026-02-05 | [ADR-0014: Java solver with optional native sparse backend](0014-java-solver-with-optional-native-sparse.md) |
| 2026-11-23 | [ADR-0015: Independent release trace provenance](0015-independent-release-trace-provenance.md) |
| 2026-11-24 | [ADR-0016: Locate diode switching inside a step with electrical sub-steps](0016-zero-crossing-event-location.md) |
| 2026-11-24 | [ADR-0017: Find periodic steady state by brute-force period iteration](0017-periodic-steady-state.md) |
| 2026-11-24 | [ADR-0018: Adapt the electrical step between fixed CONTROL grid points](0018-adaptive-electrical-step.md) |
| 2026-11-24 | [ADR-0019: Headless circuit import writer](0019-headless-circuit-import-writer.md) |
| 2026-11-24 | [ADR-0020: Native linear AC analysis](0020-native-linear-ac-analysis.md) |
| 2026-11-24 | [ADR-0021: Order the enabled LU like the dense reference or like EJML](0021-sparse-numerical-compatibility.md) |
| 2026-11-24 | [ADR-0022: Native ASC hierarchy](0022-native-asc-hierarchy.md) |
| 2026-11-24 | [ADR-0023: Run the thermal network in the core once per grid step](0023-core-thermal-network.md) |
| 2026-11-24 | [ADR-0024: Run CONTROL subsystems on their own sample clocks](0024-control-subsystem-sample-clocks.md) |
| 2026-11-24 | [ADR-0025: Run FMI co-simulation in a private Java process](0025-fmi-co-simulation-process.md) |
| 2026-11-25 | [ADR-0026: Use registered LTI platforms and course-scoped identities](0026-lti-registration-and-course-identity.md) |
| 2026-11-25 | [ADR-0027: Bind Probe outputs to electrical components](0027-bind-probe-outputs-to-electrical-components.md) |
| 2026-11-25 | [ADR-0028: Track PostgreSQL simulation replica ownership](0028-track-postgres-simulation-replica-ownership.md) |
| 2026-11-27 | [ADR-0029: Shockley diode](0029-shockley-diode.md) |
| 2026-11-27 | [ADR-0030: Native transistor laws](0030-native-transistor-laws.md) |
| 2026-11-27 | [ADR-0031: Compare the authored recording with pinned evidence](0031-authored-recording-verification.md) |
| 2026-11-27 | [ADR-0032: Native transient occurrence execution](0032-native-transient-occurrence-execution.md) |
| 2026-11-28 | [ADR-0033: Solve behavioural sources inside the electrical step](0033-native-behavioural-source.md) |
| 2026-12-23 | [ADR-0034: Let each device law state its own facts](0034-device-law-states-its-facts.md) |
| 2026-12-23 | [ADR-0035: Report a bad run setting in the core and refuse it on the desktop](0035-bad-run-settings.md) |
| 2026-12-23 | [ADR-0036: Check the solver options once, in Circuit preparation](0036-solver-option-rules-one-owner.md) |
| 2026-12-25 | [ADR-0037: Resolve block parameters with the scope rules of LTspice](0037-ltspice-parameter-scope.md) |
| 2026-12-25 | [ADR-0038: Solve coupled inductors with branch currents in AC analysis](0038-inductor-coupling-ac.md) |
| 2026-12-25 | [ADR-0039: Solve ideal and exponential diodes in one AC bias](0039-one-bias-solve-for-both-diode-laws.md) |
| 2026-12-25 | [ADR-0040: Settle a difficult AC bias from rest](0040-dc-bias-continuation.md) |
| 2026-12-25 | [ADR-0041: Hold a capacitor at its initial condition in the AC bias](0041-capacitor-initial-condition-in-ac-bias.md) |
| 2026-12-25 | [ADR-0042: Solve a lossless transmission line with two current rows in AC analysis](0042-lossless-transmission-line-in-ac.md) |
| 2026-12-25 | [ADR-0043: Flatten the detached execution copy for a transient run](0043-flat-transient-execution-copy.md) |
| 2026-12-25 | [ADR-0044: Import the stock digital gates as behavioural sources](0044-digital-gates-as-behavioural-sources.md) |
| 2026-12-25 | [ADR-0045: Settle a transient with nonlinear devices to its DC start](0045-dc-start-with-nonlinear-devices.md) |
| 2026-12-29 | [ADR-0046: Replace the desktop with a web frontend in steps, and run user code in the backend](0046-web-frontend-beside-desktop.md) |
