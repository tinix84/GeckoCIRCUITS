# Solve coupled inductors with branch currents in AC analysis

ADR-0038 · Claude Opus 5.6 for tinix84 · 2026-12-25 · Status: Proposed · Version 0.1
Audience: Simulation Core and desktop maintainers.

**Decision:** The import converts a SPICE `K` statement to the native coupling block `LK_M`. AC analysis solves each coupled inductor with a branch current and adds the mutual impedance between the two current rows.

## Context

Some AC schematics of the archive in [issue #159](https://github.com/tinix84/GeckoCIRCUITS/issues/159) couple two inductors with a `K` statement. The native document already has a coupling block with two inductor references and a coefficient. AC analysis stamps an inductor as an admittance, which has no value for a zero-ohm inductor at DC.

A probe of LTspice 26.1.1 gave these rules:

- The first SPICE terminal of an inductor is its dotted end.
- A coupled inductor without `Rser` has a series resistance of 0 Ω. An inductor without a coupling has 1 mΩ.
- An explicit `Rser` also applies to a coupled inductor.

## Options

| Option | Pros | Cons |
|---|---|---|
| Invert the inductance matrix and stamp admittances | No new unknowns | A coefficient of 1 and a zero-ohm winding at DC have no inverse |
| Replace the pair with an equivalent T circuit | No new stamp | It needs an internal node and a common terminal, and it can have a negative inductance |
| **Add a current row for each coupled inductor** | The equations stay valid at DC, for zero ohm and for a coefficient of 1 | One more unknown for each winding |

## Decision and rationale

Each coupled inductor has the row `V1 - V2 - (R + sL) I = 0`. A coupling adds `-sM` to the two cross terms, with `M = k √(L1 L2)`. An inductor without a coupling keeps its admittance stamp.

The coefficient is scalar binding slot 0 of the coupling block. Thus a change of a parameter in the desktop changes the coefficient. The coefficient must be from -1 to 1.

The coupling block refers to its inductors by native identifier. At import, a coupled inductor without `Rser` gets an explicit resistance of 0 Ω.

## Consequences

- The import refuses a `K` statement in a child sheet, in a transient analysis, and with more than two inductors.
- The desktop shows the imported coupling block, but its winding lists show only the inductor type `Lc`. An imported AC inductor has the type `L`.
- The native document format does not change.

## Status

Proposed by Claude Opus 5.6 on 2026-12-25 for issue [#159](https://github.com/tinix84/GeckoCIRCUITS/issues/159). No review is claimed.
