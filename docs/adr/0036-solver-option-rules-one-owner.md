# Check the solver options once, in Circuit preparation

ADR-0036 · Claude Opus 5.6 for tinix84 · 2026-12-23 · Status: Proposed · Version 0.1
Audience: Simulation Core and REST maintainers.

**Decision:** One immutable value holds the solver options and goes to the solver. One module holds their rules. Circuit preparation applies the rules, and execution does not check the options again.

## Context

The solver options are the opt-in features of [ADR-0016](0016-zero-crossing-event-location.md), [ADR-0017](0017-periodic-steady-state.md), [ADR-0018](0018-adaptive-electrical-step.md), [ADR-0021](0021-sparse-numerical-compatibility.md) and [ADR-0024](0024-control-subsystem-sample-clocks.md), and the start from the DC operating point. Before this decision, the solver settings held a second copy of each option. A new option had to pass through each copy.

The rules for valid combinations were in Circuit preparation, in the timing helper and in the electrical time step. They did not agree. For a circuit with a transient semiconductor law, preparation refused a hierarchy and a periodic steady state, and the electrical time step did not. The two messages were also different.

## Options

| Option | Pros | Cons |
|---|---|---|
| Keep the checks in preparation and in execution, with shared rules | A caller that does not prepare gets a refusal | Two places decide when the rules apply. The periodic search checks the CONTROL chain two times |
| Check only in execution | One place | A user gets the refusal after the job starts, against [ADR-0001](0001-circuit-preparation-admission.md) |
| **Check only in preparation** | One place, and each finding has a parameter path | An internal caller that does not prepare gets no refusal |

## Decision and rationale

`SolverFeatures` holds the options and their defaults. `SolverSettingsCore` holds the solver, the timing and one `SolverFeatures` value. A caller starts with `SolverFeatures.none()` and names each option that it sets.

`SolverOptionRules` holds each rule: the range of an option, the combinations that cannot run together, and the options that a circuit does not support. Where the old rules did not agree, the condition and the message of preparation apply.

The public way to open a Simulation session takes a Prepared circuit, and preparation gives a Prepared circuit only when it finds no error ([ADR-0002](0002-circuit-preparation-interface.md)). Thus a second check in the session cannot find a new error for a public caller.

An engine run without a Circuit file has no preparation. The engine applies the rules that need no circuit before it starts such a run.

## Consequences

- A new option needs one component and one `with` method in `SolverFeatures`, its rule in `SolverOptionRules`, and its use in the solver. The builder of `SimulationConfig` also needs a method if a Java caller must set the option.
- A test that opens a session directly from a circuit model gets no refusal for a bad option. A test of a refusal uses the preparation interface or `SolverOptionRules`.
- The meaning, the defaults and the numerical results of the options do not change.
- A run with a Circuit file and an invalid step or duration now fails with the message of preparation. Before, the engine failed first with its own message.
- A run without a Circuit file uses the same rules and messages as preparation. When several settings are invalid, the first message can be different from before.
- The session still turns on the DC start for a periodic steady-state search. This is part of the search ([ADR-0017](0017-periodic-steady-state.md)), not a rule.

## Status

Proposed by Claude Opus 5.6 on 2026-12-23 for issue [#238](https://github.com/tinix84/GeckoCIRCUITS/issues/238). No review is claimed.
