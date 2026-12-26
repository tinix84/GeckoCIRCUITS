# Resolve block parameters with the scope rules of LTspice

ADR-0037 · Claude Opus 5.6 for tinix84 · 2026-12-25 · Status: Proposed · Version 0.1
Audience: Simulation Core and desktop maintainers.

**Decision:** A child sheet reads a root parameter when its block call does not set that parameter. The import removes a block parameter that the child sheet does not read, and records it as a conversion note.

## Context

[ADR-0022](0022-native-asc-hierarchy.md) requires an explicit override for each input that a child sheet reads. It refuses an override that the definition does not know. LTspice accepts both. In LTspice, a root `.param` is visible in each child sheet, and an unused parameter on a block call has no effect. Some schematics of the archive in [issue #210](https://github.com/tinix84/GeckoCIRCUITS/issues/210) use these rules.

## Options

| Option | Pros | Cons |
|---|---|---|
| Keep the strict rules | A spelling error in an override always stops the import | Valid LTspice schematics do not import |
| Ignore an unknown override each time a scope is evaluated | One change in one method | A spelling error in a desktop edit gives no message |
| **Remove an unused override at import, with a note** | The native document stays strict, and the user sees what the import ignored | The native document does not keep the removed expression as a parameter |

For an input that a call does not set, a second choice was the scope of the caller. LTspice makes only root parameters global, thus a name of an intermediate sheet stays invisible.

## Decision and rationale

The value of a name in a child sheet comes from the first of these that exists:

1. The override on the block call, evaluated in the scope of the caller.
2. The `.param` declaration of the child sheet, evaluated in the child scope.
3. The root parameter, evaluated in the root scope.

Rule 3 applies only to a required input, which is a name that the child sheet reads and does not declare. If no rule gives a value, the import stops with the source line of the first use.

A conversion note is an import issue that does not stop execution. Its code is `UNUSED_PARAMETER_OVERRIDE`. The native file keeps the note, and preparation shows it as a warning. An import profile that requires a complete import accepts notes.

## Consequences

- A change of a root parameter in the desktop can change a value in a child sheet that has no override for it.
- A native file that an earlier version refused because of a missing input can now open, if the root declares the name.
- A spelling error in an LTspice block parameter gives a note and not an error, if the child sheet has a default or a root parameter for the correct name.
- The native document format does not change.

## Status

Proposed by Claude Opus 5.6 on 2026-12-25 for issue [#210](https://github.com/tinix84/GeckoCIRCUITS/issues/210). No review is claimed.
