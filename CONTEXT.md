# GeckoCIRCUITS Simulation

This context defines electrical simulation, control signals, and tracked simulation work.

## Language

**Electrical time step**:
The electrical solution of one interval, with converged values and a history update.
A Grid step holds one Electrical time step, or several Electrical sub-steps when events are located or the step adapts.
_Avoid_: Solver iteration, CONTROL step

**Grid step**:
One interval between two published times of the simulation time grid. It publishes results, probe values and one recorded row once, at its grid time.
_Avoid_: Sub-step, solver iteration

**Electrical sub-step**:
A part of a Grid step that ends at a Located event, at the end of an accepted LTE-controlled width, or at the grid time. It commits one electrical history update.
_Avoid_: Extra recorded row, CONTROL step

**Local truncation error (LTE)**:
The error one electrical step adds to the solution when it starts from the exact previous state. An adaptive step keeps an estimate of it below a tolerance.
_Avoid_: Global error, solver residual

**Located event**:
A diode, thyristor or IGBT conduction change with a time inside a Grid step.
_Avoid_: Gate edge, CONTROL threshold crossing

**DC operating point**:
The electrical state with every capacitor open, every inductor shorted, sources at their t=0 value and switches in their initial gate state. An opt-in start state that replaces the configured initial states.
_Avoid_: Steady state, periodic steady state, startup transient

**AC bias**:
The DC solution at which an AC analysis linearises its nonlinear laws. The AC analysis calculates it with the DC value of each source. A transient run does not use it.
_Avoid_: DC operating point (the start state of a transient run), initial state

**Periodic steady state**:
The state in which the physical electrical and CONTROL state at the end of one period repeats within a tolerance. It covers the electrical histories, switch states, held CONTROL values and the private state of CONTROL blocks, not only the outputs. It does not cover the numerical state of the step control. An opt-in search runs before the main phase.
_Avoid_: DC operating point, settled output, startup transient

**CONTROL runtime**:
The assembled control calculation chain for one simulation run, including its electrical probes, gate signals, and SCOPE inputs.
_Avoid_: Control service, individual calculator

**SCOPE sample**:
The ordered signal values observed at one simulation time for a configured SCOPE.
_Avoid_: Electrical trace, complete simulation result

**Simulation job**:
A tracked request to run one circuit simulation, from submission to its final result or cancellation.
_Avoid_: Engine, batch

**Batch**:
A group of simulation jobs for one circuit with different parameter values and a shared concurrency limit.
_Avoid_: Simulation job, parameter set

**Circuit snapshot**:
An independent circuit state captured for a Simulation job or as the common starting state for a Batch.
Later changes to the stored circuit do not change it.
_Avoid_: Live circuit, source filename

**Headless readiness**:
The result of checking whether a circuit has valid settings, supported simulation behavior, and the required topology for the headless engine.
Readiness does not guarantee numerical convergence.
_Avoid_: Successful simulation, parse success

**Circuit preparation**:
Resolution of a circuit's effective configuration and its Headless readiness.
_Avoid_: File parsing, metadata validation

**Prepared circuit**:
An execution-ready circuit description with fixed configuration values and solver settings.
Each run has independent electrical and CONTROL state.
_Avoid_: Live engine, stored circuit ID

**Solver options**:
The opt-in features of one run that a Circuit file does not describe, such as zero-crossing location or the periodic steady-state search. Each option is off by default. Circuit preparation refuses an invalid option or combination.
_Avoid_: Solver settings, feature flags

**Simulation session**:
The independent numerical state, CONTROL state, and recordings retained while one prepared circuit executes.
A session can retain its state after a Simulation segment ends.
_Avoid_: Simulation job, frontend controller

**Simulation segment**:
A requested interval of simulation within a Simulation session.
A later segment can continue from the last committed state.
_Avoid_: Session lifetime, new simulation

**Committed step**:
One Grid step with its completed electrical and CONTROL calculation and its recorded sample, when logging is enabled. An Electrical sub-step, or a CONTROL value held between samples, is not a Committed step.
_Avoid_: Partial solve, display update

**Circuit file**:
A saved circuit in the `.ipes` format: its components, connections, parameters, and simulation settings.
_Avoid_: Model file, netlist

**Run settings**:
The timing, start, and solver values that a Circuit file stores for a transient run.
_Avoid_: Solver options

**Simulation domain**:
One layer of a circuit with its own nodes and connections: electrical, thermal, magnetic, or CONTROL.
_Avoid_: Mode, sheet

**Core backend**:
The headless engine that runs Prepared circuits for both the desktop and the REST API.
_Avoid_: New engine, REST engine

**Legacy backend**:
The desktop simulation engine derived from the original implementation and developed after v2.02, kept as the fallback when the Core backend cannot run a circuit.
_Avoid_: Old solver, GUI engine, v2.02 release

**Golden reference**:
Results recorded from GeckoCIRCUITS v2.02 for a Circuit file, which current results must match within the agreed tolerance.
_Avoid_: Expected output, baseline snapshot

**Trace alias**:
A display name for a voltage or current trace. It has no electrical effect on the circuit.

**Definition**:
A circuit body and its formal ports and default parameters. Several occurrences can use one definition.

**Occurrence**:
One placed use of a definition with its own parameter overrides. An occurrence path identifies its sequence of enclosing block calls.

**Boundary connection**:
The connection from one ordered block pin on a parent sheet to its formal port on a child sheet.

**Port current**:
The signed current through one boundary connection. Positive current enters the child sheet through its formal port.

**Thermal network**:
The THERMAL domain of a circuit. Its node potentials are temperatures in °C and its branch currents are heat flows in W.
_Avoid_: Thermal circuit, heat model

**Loss source**:
A heat-flow source in the thermal network whose value is the power loss of one coupled electrical component.
_Avoid_: Pv chip, heat source

**CONTROL subsystem**:
The CONTROL blocks of one sheet path and of its nested sheets that have no sample period of their own. Blocks outside every configured subsystem use the global sample period.
_Avoid_: Task, rate group, sheet

**v2.02 reference trace**:
An ordered record of committed steps from an identified GeckoCIRCUITS v2.02 release, with recorded capture provenance.
_Avoid_: Current legacy baseline, unversioned golden trace

**Current legacy baseline**:
An ordered record of committed steps from an identified development revision of the Legacy backend.
_Avoid_: v2.02 reference trace, release reference

**Gate command**:
The binary switching instruction that a controlled device consumes for an electrical time step.
_Avoid_: Conduction state, later CONTROL output

**Conduction state**:
The conducting or blocking state of a switching device or diode after the electrical time step converges.
_Avoid_: Gate command, resistance value

**Signal identity**:
The circuit quantity identified by its component or connected terminals, physical unit, reference, and polarity or current direction.
_Avoid_: Matrix index, array position, unscoped wire label

**Device law**:
The constitutive relation that one imported electrical component owns, together with every fact about it: its terminals, saved form, native slots, run modes and label.
_Avoid_: Model type, component kind

**Import choice**:
A device law that an import uses only when the user selects it, or the model file that such a law reads. Every import choice is off by default.
_Avoid_: Import flag, import option

**Run mode**:
One way to solve a circuit: AC analysis, a transient on the Core backend, or a transient on the Legacy backend. A device law states the run modes that admit it.
_Avoid_: Simulation type, capability flag

**Web frontend**:
The browser application in which a user edits a circuit, runs it and views the results.
_Avoid_: Web GUI, browser engine, desktop

**Component catalog**:
The one description of each component type: its simulation domain, terminals, parameters and symbol.
_Avoid_: Component library, parts list, stored circuits

**Local mode**:
Use of the Web frontend with a backend on the user's own machine, for one user.
_Avoid_: Desktop, offline mode

**Hosted mode**:
Use of the Web frontend with a backend on a server, for many users with their own circuits and results.
_Avoid_: Cloud version, remote desktop

**C block**:
A CONTROL block whose behavior the user writes as C source text. It calculates its outputs once at each sample of its CONTROL subsystem.
_Avoid_: C-Script, native block, script

**Script**:
A user program that prepares, runs and evaluates simulations from outside the circuit.
_Avoid_: C block, GeckoSCRIPT

**Worker process**:
A process, separate from the simulator, that runs user code. A fault in it does not stop the simulator.
_Avoid_: Worker thread, simulation job
