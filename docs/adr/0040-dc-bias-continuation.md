# Settle a difficult AC bias from rest

ADR-0040 · Claude Opus 5.6 for tinix84 · 2026-12-25 · Status: Proposed · Version 0.1
Audience: Simulation Core maintainers.

**Decision:** When the direct Newton solve and source stepping do not find the bias of a circuit with behavioural sources, follow the inductors and capacitors of the circuit from rest with steps that increase. If that path does not settle, use Gmin stepping. The direct solve starts at a point where each law is finite.

## Context

The averaged converter models of the archive in [issue #230](https://github.com/tinix84/GeckoCIRCUITS/issues/230) stopped in the bias solve for two reasons.

- A law such as `1/V(period)` is not finite at the start vector of 0 V. As measured in LTspice 26.1.1, `x/0` has the value ±1e200, `0/0` is 0, and the solve continues.
- Source stepping ([ADR-0033](0033-native-behavioural-source.md)) scales the independent sources. The limits of a duty cycle are constants in a law, thus the circuit is not simple at the source fraction 0.

LTspice uses Gmin stepping or source stepping for the second group.

## Options

| Option | Pros | Cons |
|---|---|---|
| Gmin stepping alone | LTspice uses it | It fails in LTspice for some of these circuits, which then use source stepping |
| Scale the behavioural sources also | Small change | The duty limits become inconsistent, and the path goes through circuits that have no meaning |
| **A pseudo-transient of the circuit, then Gmin stepping** | A converter that is stable gets to its operating point. The path has a physical meaning | An operating point that is unstable in time is not found. More solves are necessary |

## Decision and rationale

Each step is an implicit Euler step. An inductor keeps its current and a capacitor keeps its voltage. A state that does not change is a DC solution for each step size, thus the path has no effect on the result. The path only gives the start vector of a last direct solve, and that solve keeps the accuracy limits of all other bias solves.

A loop of behavioural sources stores no energy, and a model can have a pole in such a loop. For this reason, each behavioural source follows its law with a lag of 1 µs. The first step is 10 µs, so that it can jump across a pole near 0 V. During the path, a law that is not finite keeps its last value.

The sequence is: direct solve, source stepping, pseudo-transient with descending Newton steps, Gmin stepping, pseudo-transient with full Newton steps. A circuit that has a bias with the first two methods gives the same result as before.

Gmin stepping connects a conductance from each node to ground and decreases it from 1 S to zero. It is necessary for a circuit that does not settle in time, for example one with an operating point that is unstable. The last solve has no such conductance.

A limiter in a loop with a high gain makes the Newton solve jump between the two limits, because a comparison that changes its result takes the full step ([ADR-0033](0033-native-behavioural-source.md)). A limiter is continuous, thus a smaller step also reduces the residual. In the pseudo-transient, such a smaller step comes first. The other methods keep the rule of ADR-0033, because a law can also have a real discontinuity.

If a law is not finite at the start vector, it has the value 0 for one linear solve. Then the direct solve starts.

## Consequences

- A circuit that no method solves reports the failure of the direct solve.
- A circuit with bipolar transistors uses source stepping first and then this path. Its Newton solve is the damped solve of the transistor bias.
- The transistor solve ignores the rounding of the linear terms in its residual, as the diode solve does. A resistance of 1 µΩ at 20 V has a rounding of a few nanoamperes, and no step can reduce it.
- At a solution, the diode solve also ignores the rounding of the tangents of the laws. A diode at 500 V has the same limit.

## Status

Proposed by Claude Opus 5.6 on 2026-12-25 for issue [#230](https://github.com/tinix84/GeckoCIRCUITS/issues/230). No review is claimed.
