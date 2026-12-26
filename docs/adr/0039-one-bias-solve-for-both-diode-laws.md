# Solve ideal and exponential diodes in one AC bias

ADR-0039 · Claude Opus 5.6 for tinix84 · 2026-12-25 · Status: Proposed · Version 0.1
Audience: Simulation Core maintainers.

**Decision:** The Newton solve of the AC bias evaluates both diode laws. An ideal diode is a piecewise-linear law with two segments. A circuit with only one or two ideal diodes keeps its direct solution.

## Context

AC analysis had two bias solves. The first one tried each combination of on and off for a maximum of two ideal diodes. The second one was a Newton iteration for exponential diodes and behavioural sources ([ADR-0033](0033-native-behavioural-source.md)). A circuit could not use both. The averaged models of the archive in [issue #213](https://github.com/tinix84/GeckoCIRCUITS/issues/213) use an operational amplifier with ideal clamp diodes, a default exponential diode, and behavioural sources in one circuit.

## Options

| Option | Pros | Cons |
|---|---|---|
| Try each combination of ideal segments around the Newton solve | Finds an ambiguous operating point | The cost doubles with each diode |
| Replace an ideal diode with a steep exponential law | One law | The result is not the law of the schematic |
| **Evaluate the ideal law in the Newton solve** | One solve for all laws, and no limit on the number of diodes | It finds one operating point and does not search for a second one |

## Decision and rationale

The current of an ideal diode is continuous, and its slope is constant in each segment. Thus a Newton step in the correct segment is exact. A full step that changes a segment is a jump, and the solve accepts it, as for a comparison in a behavioural source.

If the solved voltage is at the threshold, the slope is not defined and the solve stops with an error. This rule applies to both solves.

## Consequences

- Circuits with more than two ideal diodes, or with both diode laws, get an AC result.
- For these circuits, the solve does not report an ambiguous operating point.
- A circuit with one or two ideal diodes and no other nonlinear device gives the same result as before.

## Status

Proposed by Claude Opus 5.6 on 2026-12-25 for issue [#213](https://github.com/tinix84/GeckoCIRCUITS/issues/213). No review is claimed.
