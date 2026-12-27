# Import the stock digital gates as behavioural sources

ADR-0044 · Claude Opus 5.6 for tinix84 · 2026-12-25 · Status: Proposed · Version 0.1
Audience: Simulation Core maintainers and independent reviewers.

**Decision:** The LTspice import writes each connected output of the stock gates `and`, `or`, `xor` and `buf` as one behavioural current source ([ADR-0033](0033-native-behavioural-source.md)). The gate delay uses a new function `delay(x, t)` of the behavioural law.

## Context

The transient schematics of the M6 archive use these four gates for the drive logic. The importer read each gate as a hierarchical block and refused it.

A probe circuit in LTspice 26.1.1 gave these rules [S, High]:

- An output is an ideal level behind 1 Ω. The default levels are 1 V and 0 V.
- An input is true at or above `Ref`, relative to the common pin. The default of `Ref` is the middle of the two levels.
- LTspice connects an open pin to the net of the common pin, and it does not use an input on that net. An open common pin connects to ground.
- `Td` moves the output by a constant time.

## Options

| Option | Pros | Cons | Effort |
|---|---|---|---|
| CONTROL logic blocks and a signal-controlled source | The blocks exist | The output is two steps late. A child sheet cannot contain CONTROL blocks | Medium |
| A new gate law in the core | A gate stays one component | A new saved form, editor and solver path | High |
| **A behavioural current source for each output** | No new law, saved form or solver path. It operates in a child sheet | One gate with two outputs becomes two components. The drawing does not show the gate symbol | Low |

## Decision and rationale

The source is `I = V(q,com) - if(logic, Vhigh, Vlow)`, which is the level behind 1 Ω as a Norton source. It adds no node and no branch current. The import puts the sources in a column to the right of the drawing and connects them with net labels. It gives a label to each gate net that has none.

`delay(x, t)` keeps the committed values of its argument and interpolates between them. A delay that is shorter than the step uses a part of the present value, with the correct derivative. Before the first step, the function returns its argument, but with UIC it returns 0. LTspice 26.1.1 starts a delayed gate in the same way.

The import refuses all other gate parameters, for example `Trise`, and all other symbols of the `Digital` folder.

### Other parts of a transient circuit

The same law also carries these parts, because a child sheet cannot contain CONTROL blocks:

| Part | Law |
|---|---|
| Waveform source in a child sheet, and a long sine source on the root sheet | `time` with a pulse, sine or piecewise-linear function. A zero edge time is one tenth of the pulse width. A period is not less than the sum of the edges and the width. Both rules are from LTspice 26.1.1 [S, High] |
| Switch in a child sheet | `I = V(p,n) * if(schmitt(control, on, off), 1/Ron, 1/Roff)`. `schmitt()` keeps its state between solver steps |
| Lossless transmission line | Two voltage sources. Each source has Z0 in series with the wave that left the other port `Td` before |
| Ideal diode with `Vrev` | A current source with three linear segments |

`Rser` of an inductor or capacitor becomes one resistor and one internal node. A model card of the root sheet is also valid in each child sheet.

A diode card with an ideal parameter does not use its exponential parameters, as in LTspice. The exponential transient law accepts `Nbv`, `Ibvl` and `Nbvl`. The import ignores `Vp` and records a note, because `Vp` changes only the shape of the reverse recovery.

`AcExecutionPlan` refuses a law with `time`, `delay()` or `schmitt()`.

## Consequences

- The option for behavioural sources also admits the gates.
- An output changes at the end of a solver step. The time error of an edge is at most one step. [#206](https://github.com/tinix84/GeckoCIRCUITS/issues/206) owns the comparison of switching edges.
- The delay time does not limit the step.

## Status

Proposed by Claude Opus 5.6 on 2026-12-25 for issue [#228](https://github.com/tinix84/GeckoCIRCUITS/issues/228). No review is claimed.
