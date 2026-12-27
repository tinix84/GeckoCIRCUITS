# Solve behavioural sources inside the electrical step

ADR-0033 · Claude Fable 5.2 for tinix84 · 2026-11-28 · Status: Proposed · Version 0.1
Audience: Simulation Core maintainers and independent reviewers.

**Decision:** Add an opt-in behavioural source law, `V = f(...)` or `I = f(...)` of node voltages and voltage-source branch currents, and solve it in the existing nonlinear device iteration with an exact Jacobian.

## Context

186 of the 226 analyses of the M6 target contain an LTspice behavioural source. The spike [#162](https://github.com/tinix84/GeckoCIRCUITS/issues/162) measured the existing route, CONTROL blocks driving a signal-controlled source ([ADR-0008](0008-controlled-source-compatibility.md)). The source reaches the circuit two solver steps late. Archive case 438 then fails #191 by 6.3 % of peak-to-peak at the authored 100 ns step, and passes only at 12.5 ns. With a lower load the same coupling sits in a loop and diverges; a smaller step diverges sooner. AC never reads CONTROL. The same law evaluated in the same step passes at every step, at about 1 % of the limit [S, High].

The archive uses 281 distinct expressions: node voltages, branch currents, `if` with comparisons (118), `&` and `|`, `sqrt`, `abs`, trigonometric functions, `atan2` and `**`. None uses `table`, `delay`, `ddt`, `idt`, `time` or `limit` [S, High].

## Options

| Option | Pros | Cons | Effort |
|---|---|---|---|
| CONTROL blocks and a signal-controlled source | Exists | Two-step delay; loops diverge; no AC | None |
| Compensate the delay, for example by extrapolating the CONTROL output two steps | No solver change | Fixes only the phase of feed-forward use. A loop keeps its delay, extrapolation amplifies high frequencies, and an `if` cannot be extrapolated. No AC | Low |
| A second Newton loop only for behavioural sources | Independent of the diode code | Alternates with the device loop; an averaged switch with a diode loses quadratic convergence | Medium |
| **The law in the existing device iteration** | One loop for diodes, MOSFETs and sources. Same step, exact coupling, same tolerances | Discontinuous expressions need a rule in the line search | Medium |

## Decision and rationale

A behavioural source is an LK voltage or current source that carries the law `Behavioural(expression, current)`. The law is the opt-in: only the import choice for behavioural sources (`--behavioural-sources`, or its checkbox on the desktop) creates it, from a netlist `B` element or a stock `bv` or `bi` symbol. The same option maps a two-terminal `E` or `G` element written `value={f}`, which LTspice netlists from the stock `Misc\Epoly` and `Misc\Gpoly` symbols, to the voltage or current law; `Misc\Gpoly` has the output pins of `g`. Without the option these stay unsupported, with the same diagnostics as before. In a child schematic, each `{name}` of the expression binds as a required input of the definition. A circuit without the law builds no device iteration and runs the unchanged step, as for the Shockley diode ([ADR-0029](0029-shockley-diode.md)) and the MOSFET ([ADR-0030](0030-native-transistor-laws.md)).

The expression uses the `SpiceValue` grammar, extended with `v(a)`, `v(a,b)`, `i(source)`, `if(c,a,b)`, `limit(x,a,b)`, `atan2`, comparisons, `&` and `|`. As measured in LTspice, `limit` returns the middle of its three arguments, so reversed bounds need no order, and `0/0` is 0; `limit` takes the gradient of the selected argument, like `if`. Probes are valid only in a behavioural law. Scalar parameters bind once, at session start. A label resolves like a voltage probe on the same sheet; a current names a voltage source and reads its branch unknown, in the SPICE sign.

The source joins the iteration in `TransientSemiconductors`. The netlist sees a 0 V or 0 A source. Each iteration stamps the gradient into the source row, or into both KCL rows, and the value minus the gradient term into the right-hand side. The transient step and the AC bias of diodes and behavioural sources share one damped Newton iteration (`DampedNewton`). Each supplies its own equations, tolerances and limit. The bias of bipolar transistors keeps its own loop. The transient limit of 50 iterations and the adaptive halving of [ADR-0018](0018-adaptive-electrical-step.md) stay unchanged.

The residual check gains a rounding floor, for all members of the iteration. A row is scaled by the larger of 1, its right-hand side, and 1 % of the sum of its absolute terms. The authored 1 µΩ resistor of the archive's transformer model otherwise holds the residual above 10⁻¹² A by rounding alone, and a linear law never converges. The solution-change criterion is unchanged.

Derivatives are exact. The parse tree evaluates value and gradient together, in forward mode. Finite differences were rejected: across a threshold they return the jump divided by the step.

Discontinuous expressions use the gradient of the selected branch, as SPICE does. The jump itself is not a descent direction, so a full Newton step that changes any comparison result is accepted without the line search. The next iteration linearises on the new branch. A hysteresis loop therefore settles in two or three iterations. A chattering threshold exhausts the iteration limit. The adaptive step then halves; the fixed step reports nonconvergence. The threshold time is not located inside the step ([ADR-0016](0016-zero-crossing-event-location.md) locates diode-family events only). Edge timing against LTspice belongs to [#206](https://github.com/tinix84/GeckoCIRCUITS/issues/206).

The source has no state, so it adds nothing to the adaptive error estimate. The restrictions of the device iteration apply: backward Euler or trapezoidal integration, no UIC, no periodic steady state.

A step can also have no solution. In a comparator loop with a fast feedback node, neither output satisfies the equations of the full step. The solve then takes each full Newton step, because sources that read one another in a chain settle one by one and the error can increase in between. After that, it tries smaller changes first. If all of this fails, the fixed electrical step becomes two half steps, and each half step can become two again. LTspice also decreases its step there. Results and CONTROL see only the grid step. The first step has no history, so it becomes shorter and moves nearer to the initial conditions. The second-order Gear method requires equal steps, so it does not cut a step. A linear system without a finite solution is also a failed step. A residual of less than 10⁻¹⁰ A or V, or 10⁻¹⁰ of the largest voltage or source current between 1 and 10⁵, that no smaller change decreases is a solution: a node with only the leakage of open diodes cannot get below its rounding error. The upper bound of 10⁵ is necessary because a law such as `1/v(x)` near 0 V gives values above 10⁵⁰, and each trial was then a solution.

AC linearises the same law at the AC bias. The bias solve of [ADR-0020](0020-native-linear-ac-analysis.md) includes the law in its Newton iteration; when that fails, it steps the sources as LTspice does, halving a failed step. The AC matrix receives the gradient as real controlled-source coefficients. The same option admits LTspice's charge-defined capacitor `Q=f(x)` for AC only: open in the bias, then the capacitance dQ/dx at the bias, with `x` its own voltage. As measured in LTspice, other probes hold their bias values, so there is no transcapacitance; an expression that reads the capacitor's own terminals other than through `x` is rejected, since LTspice weighs such reads by rules not reproduced.

## Consequences

- Feed-forward and in-loop behavioural sources see the circuit of the same step [S, High, from the spike counterfactual].
- An expression that the archive does not use fails at import or preparation with its name.
- Out of scope: `table`, `ddt`, `idt`, DC sweep, and user functions of vendor models. [ADR-0044](0044-digital-gates-as-behavioural-sources.md) adds `time`, `delay`, `schmitt` and the digital gates.

## Status

Proposed by Claude Fable 5.2 on 2026-11-28 for issue [#205](https://github.com/tinix84/GeckoCIRCUITS/issues/205). No review is claimed.
