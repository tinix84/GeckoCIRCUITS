# Report a bad run setting in the core and refuse it on the desktop

ADR-0035 · Claude Opus 5.6 for tinix84 · 2026-12-23 · Status: Proposed · Version 0.1
Audience: Simulation Core, desktop and REST maintainers.

**Decision:** One core module reads and checks the run settings of a Circuit file. When a value is bad, the core opens the file and records a finding, and the desktop refuses the file.

## Context

The run settings of a Circuit file are:

- the stop time, the output start and the pause time
- the time step
- the marker to use the initial conditions (UIC)
- the pre-calculation time and its time step
- the solver.

Before this decision, the core parser and the desktop reader each had their own keys, defaults and checks. The result of a bad value depended on the setting and on the reader: a finding, a parse error, a refusal, or a default with no message.

The two readers have different users. A REST or batch user can read a finding and can replace a bad time step, duration or solver in the request. A desktop user sees only the values in the dialog. The next save writes these values into the file.

## Options

| Option | Pros | Cons |
|---|---|---|
| Both refuse the file | One behavior | A REST user cannot inspect or repair the file. A bad transient setting blocks an AC analysis |
| Both open the file with a finding | One behavior | The desktop shows a default as if the file contained it, and a save overwrites the original value |
| **The core reports, the desktop refuses** | Each user gets a safe result from the same check | The two readers differ on purpose |

## Decision and rationale

The check is the same for both readers. A value is bad in these cases:

- A number is not finite.
- The output start is negative.
- The UIC marker occurs more than once, or is not 0 or 1.
- The solver number is not known.

A missing setting is not bad and gets its default.

The core replaces a bad value with a value that is safe to inspect and records `INVALID_SETTING` with the key, the line and the parameter path. The finding blocks a transient run. It does not block an AC analysis, which does not use these settings ([ADR-0020](0020-native-linear-ac-analysis.md)). A valid time step, duration or solver in the request removes the related finding ([ADR-0001](0001-circuit-preparation-admission.md)).

The desktop refuses the file before it changes the open document. The message names the setting and the line. An import of components does not check the run settings, because it does not use them.

An output start after the stop time is not a bad value in the core, because a request can set a longer stop time. Circuit preparation checks it, and the core writer refuses to save it. The desktop has no such request and refuses it on open and on save.

## Consequences

- A bad or repeated UIC marker no longer stops the core parser.
- A bad pause time, pre-calculation time or pre-calculation time step is no longer replaced with no message.
- A Circuit file that the desktop opened with a wrong default before is now refused. The user must correct the line in the file.
- A new run setting gets its key, default and check in one place.

## Status

Proposed by Claude Opus 5.6 for tinix84 for issue [#239](https://github.com/tinix84/GeckoCIRCUITS/issues/239). No review is claimed.
