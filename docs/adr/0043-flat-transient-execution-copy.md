# Flatten the detached execution copy for a transient run

ADR-0043 · Claude Code · 2026-12-25 · Version 1.0

**Decision** Replace the sheets of a hierarchy with flat rows in the detached execution copy of a transient run. The saved model and the prepared circuit keep the hierarchy.

## Context

[ADR-0032](0032-native-transient-occurrence-execution.md) admits a transient hierarchy only with ordinary R and C components, constant sources and root probes. Each transient law, source and start option reads the circuit through names, labels and root parameters. In a hierarchy, each of these reads needs the scope of its sheet. [Issue #209](https://github.com/tinix84/GeckoCIRCUITS/issues/209) · [Issue #159](https://github.com/tinix84/GeckoCIRCUITS/issues/159)

## Options

| Option | Advantage | Disadvantage | Effort |
|---|---|---|---|
| Make each transient reader follow the hierarchy | Keeps one form of the circuit | Each law, probe and source needs its own scope rule | High |
| Flatten the saved model | Uses the flat readers | Changes the authored names, as ADR-0032 records | Medium |
| Flatten only the detached execution copy | Uses the flat readers and keeps the saved identity | A row in a run differs from its saved component | Medium |

## Decision and rationale

Circuit preparation resolves the topology, the bindings and the overrides with the hierarchy. Then it makes the execution copy. Each row of the copy has:

- the execution name of ADR-0032, such as `X1:Xleaf:Rseries`
- one label for each electrical group, as explicit terminal data
- the evaluated numeric values
- the parameter scope of its sheet, for the expressions of its device law

The copy also replaces the names in the voltage and current probes of each behavioural source. A probe name resolves in the sheet of its source. After this step, the transient reader does not know that the circuit had sheets.

AC analysis keeps the hierarchy in its execution copy.

A circuit that starts with `uic` runs from its initial conditions. A grounded series RC circuit with fixed backward Euler also records the state at time zero, as before.

## Consequences

- A law that runs in a flat transient circuit also runs in a child sheet.
- The hierarchy still refuses thermal components, a CONTROL block on a child sheet, and a disabled component or sheet.
- ADR-0032 stays valid for the names, the overrides and the saved model. This decision replaces its rule that the execution model keeps the hierarchy.
