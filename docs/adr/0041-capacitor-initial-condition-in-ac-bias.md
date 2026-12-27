# Hold a capacitor at its initial condition in the AC bias

ADR-0041 · Claude Opus 5.6 for tinix84 · 2026-12-25 · Status: Proposed · Version 0.1
Audience: Simulation Core maintainers.

**Decision:** An imported capacitor with `IC=` keeps this voltage in the DC bias of an AC analysis, through 1 mΩ. In the AC sweep it is a normal capacitor.

## Context

The AC import accepted `IC=` and did not use it. The averaged power factor circuits of [issue #230](https://github.com/tinix84/GeckoCIRCUITS/issues/230) set it on the output capacitor. LTspice uses the value as a constraint of the operating point. As measured in LTspice 26.1.1:

- `C1 b 0 1u IC=3` between two 1 kΩ resistors from 10 V gives V(b) = 3.000004 V, and the capacitor has a DC current of 4 mA. Thus the constraint has a series resistance of 1 mΩ.
- Archive id 251 has a DC current of 10 mA in its output capacitor. Without `IC=`, LTspice does not find an operating point.

## Options

| Option | Pros | Cons |
|---|---|---|
| Use the value only as a start vector | The bias is a true equilibrium | The bias is different from LTspice, which keeps the DC current of the capacitor |
| **Hold the voltage** | It gives the LTspice result | The bias is not an equilibrium: the capacitor has a DC current |

## Decision and rationale

The archive comparison needs the LTspice operating point. The hold is part of the imported capacitor law, because native circuits use the native initial value for the transient only. A native circuit has the same AC result as before.

## Consequences

- A saved circuit contains the new law tag `HELD_CAPACITOR_V1`. An earlier version refuses to load it.
- The component label shows the held voltage.
- The import refuses `IC=` on an AC inductor, as before.

## Status

Proposed by Claude Opus 5.6 on 2026-12-25 for issue [#230](https://github.com/tinix84/GeckoCIRCUITS/issues/230). No review is claimed.
