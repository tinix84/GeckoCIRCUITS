# Let each device law state its own facts

ADR-0034 · Claude Opus 5.6 for tinix84 · 2026-12-23 · Status: Proposed · Version 0.1
Audience: Simulation Core and desktop maintainers.

**Decision:** Each device law states its name, terminal count, saved form, validation, native slots, run modes and label through methods of the sealed law interface. Callers ask the law.

## Context

The facts about one device law were spread over the codec, the importer, circuit preparation, the Legacy guard and the desktop editors. A new law had to change all of them. The compiler reports a missed pattern switch, but it does not report a missed `instanceof` test. Refusals used `instanceof` tests.

Three laws had no refusal on the Legacy backend. An imported AC inductor lost its series resistance, an imported AC bipolar transistor ran as the native ideal transistor, and a charge-defined capacitor ran with its saved 0 F. A test at the Legacy guard confirmed each case [S, High].

## Options

| Option | Pros | Cons |
|---|---|---|
| Keep the facts with the callers and add the missing refusals | Smallest change | The next law can miss a refusal again |
| A descriptor table with one row for each law, like the CONTROL block descriptors | Same pattern as CONTROL | A missing row fails at run time |
| **Abstract methods on the sealed law interface** | A law that does not state a fact does not compile | The law type grows |

## Decision and rationale

CONTROL blocks have only integer types, so a table is the only place for their facts. Device laws already have a sealed set of types, so the compiler can check them. Reading a saved law starts from a tag and not from a type. For this one direction a table from tag to reader stays, next to the laws, and the contract test covers it.

A law states the run modes that admit it: AC analysis, a transient on the Core backend, and a transient on the Legacy backend. It does not state solver or start-mode limits, because these belong to the device iteration ([ADR-0029](0029-shockley-diode.md), [ADR-0030](0030-native-transistor-laws.md), [ADR-0033](0033-native-behavioural-source.md)). One method builds the refusal text from the run modes.

The label text is a fact of the law and not of the window. The core has its own number formatter, so the label adds no GUI import ([ADR-0013](0013-gui-free-simulation-core.md)).

These parts stay with their callers: the AC matrix stamps, the Swing editors, the SPICE line parsing, and the refusal of piecewise linear sources, which is not a device law.

## Consequences

- The Legacy backend refuses the three laws above. A circuit that ran with a wrong device now stops with a message.
- Saved tags and field order are part of the law. The contract test pins them, because existing Circuit files depend on them.
- A new law needs its record, its saved tag, an AC stamp and an editor. The compiler reports each missing part, except the tag. The contract test reports a missing tag. A law that admits the Core transient also needs its device iteration and its solver limits in circuit preparation. The compiler does not report these two.

## Status

Proposed by Claude Opus 5.6 on 2026-12-23 for issue [#243](https://github.com/tinix84/GeckoCIRCUITS/issues/243). No review is claimed.
