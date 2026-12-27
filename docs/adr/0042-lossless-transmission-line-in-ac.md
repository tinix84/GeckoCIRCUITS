# Solve a lossless transmission line with two current rows in AC analysis

ADR-0042 · Claude Opus 5.6 for tinix84 · 2026-12-25 · Status: Proposed · Version 0.1
Audience: Simulation Core and desktop maintainers.

**Decision:** The native document gets the element `LK_TLINE` with the parameters `Z0` and `Td`. AC analysis solves each port as a branch with the equations of Branin. The transient refuses the element.

## Context

Some AC schematics of the archive in [issue #229](https://github.com/tinix84/GeckoCIRCUITS/issues/229) use the stock symbol `tline.asy` as an ideal delay. The line has four terminals, and the two return terminals can have different potentials.

A probe of LTspice 26.1.1 confirmed the two-port equations of a lossless line. It also gave the names of the pin currents: `Ia` and `Ib` go into ports 1 and 2, and `Ic` and `Id` are their negatives.

## Options

| Option | Pros | Cons |
|---|---|---|
| Stamp the admittance matrix of the line | No new unknowns | The matrix has no value at DC and at each half wavelength |
| Replace the line with a Laplace source and a resistor | No new element | It is correct only for one direction and a matched end |
| **Add a current row for each port** | The equations stay valid at DC and at each frequency | Two more unknowns for each line |

## Decision and rationale

The rows are `V1 = Z0 I1 + e^(-s Td) (V2 + Z0 I2)` and the same equation with the ports exchanged. `V` is the voltage between the two terminals of a port. `I` is the current into its first terminal.

At DC, the two rows give `V1 = V2` and `I1 = -I2`. Thus the line connects its ports for the bias of a nonlinear circuit.

A row can now contain the current of a different row. The plan keeps this term in `CurrentSense`.

## Consequences

- The import accepts only `Z0` and `Td`, and the two values must be positive. It refuses `F`, `NL` and `IC`.
- A transient with a line stops at import. A transient needs a history of the port values.
- The import creates the element. The component palette of the desktop does not show it.
- An older program version cannot open a file that contains the element.

## Status

Proposed by Claude Opus 5.6 on 2026-12-25 for issue [#229](https://github.com/tinix84/GeckoCIRCUITS/issues/229). No review is claimed.
