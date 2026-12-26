# Settle a transient with nonlinear devices to its DC start

ADR-0045 · Claude Opus 5.6 for tinix84 · 2026-12-25 · Status: Proposed · Version 0.1
Audience: Simulation Core maintainers.

**Decision:** With the DC operating point option, a circuit with nonlinear devices starts from the end of a path. The path holds the sources at time zero, starts at rest, and uses the normal electrical step with widths that increase.

## Context

Without `uic`, LTspice starts a transient at the DC operating point. The averaged converter models of [issue #228](https://github.com/tinix84/GeckoCIRCUITS/issues/228) divide by a voltage that is 0 V at rest, thus many of them have no solution near a zero start. The direct DC solve of the option supports only linear elements and ideal diodes.

## Options

| Option | Pros | Cons |
|---|---|---|
| Use the bias solve of the AC analysis | It has source steps and Gmin steps | It has its own circuit model, without the ideal switches and the CONTROL sources of a transient |
| Add the device laws to the direct DC solve | One solve | It has no aid if the Newton iteration fails |
| **Follow the circuit from rest with the normal step** | It uses the same equations as the transient. The step cut aids a difficult point | It does not find an operating point that is unstable in time. More solves are necessary |

## Decision and rationale

The path is that of [ADR-0040](0040-dc-bias-continuation.md). It uses backward Euler with a first step of 10 µs. A good step makes the next one 4 times as wide, and a failed step makes it 8 times as narrow. At a width of 1000 s, a capacitor carries almost no current and an inductor has almost no voltage. If the path does not get to its end, it starts again and accepts inexact points at all widths below the last one. A law that divides by a source of 0 V has no exact point at rest (archive cases 248 and 249). The last point is always exact, because it is the DC start. The path stores no past for a delay, thus a delay gives its present value.

A capacitor or an inductor with an initial condition other than zero keeps it, as in LTspice ([ADR-0041](0041-capacitor-initial-condition-in-ac-bias.md)). The model does not store an initial condition of zero, so that condition does not hold.

The option is off by default. The importer does not select it. The acceptance runner selects it for a circuit with native laws and without `uic`.
