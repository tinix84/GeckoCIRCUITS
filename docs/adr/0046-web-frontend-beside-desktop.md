# Replace the desktop with a web frontend in steps, and run user code in the backend

ADR-0046 · Claude Fable 5.2 and Claude Opus 5.6 for tinix84 · 2026-12-25, changed 2026-12-29 · Status: Proposed · Version 0.7
Audience: Simulation Core, REST and frontend maintainers.

**Decision:** A web frontend replaces the desktop in steps. Until then, the two exist side by side. The Simulation core runs on a JVM, and the browser is a client of the REST API. The web editor reads and writes the circuit model of the core. It gets each symbol and each parameter from one Component catalog in the core. Local mode comes first, and it uses the same technology as hosted mode. The backend compiles the C blocks. It runs C blocks and Python scripts in processes that are separate from the simulator.

## Context

[ADR-0013](0013-gui-free-simulation-core.md) keeps the desktop as the primary tool and rejects a browser UI as its replacement. The owner now wants a web interface for power electronics. Its editor and its oscilloscope must work like the desktop: the three Simulation domains on one sheet, CONTROL blocks, SCOPE blocks, and switches with gate signals.

[BetterSPICE](https://bspicesim.com/) is the reference for the web experience. Its engine runs in the browser and simulates while the user draws. Its parts are SPICE parts, not the components of GeckoCIRCUITS.

Four facts limit the choice:

- The desktop draws each symbol with paint code, and it declares each parameter in a Swing class. No other frontend can read them.
- The Simulation core reads most parameters by their position in an array. It has a list of named settings only for CONTROL blocks.
- The desktop gives a circuit to the Core backend as circuit text, and the core has a headless writer for that text ([ADR-0019](0019-headless-circuit-import-writer.md)). The circuit model of the core holds positions, orientations and wire points.
- The Simulation session can run, pause, step, extend and give bounded observations ([ADR-0007](0007-local-simulation-session.md), [ADR-0010](0010-pull-based-frontend-single-owner-session.md)). The REST API runs Simulation jobs, which give results only after the run ends.

A first web application draws a small set of parts with one value for each part. It sends a draft contract that is not the circuit model of the core. That contract cannot hold a gate signal, a CONTROL block or a thermal component.

C blocks and scripts are necessary for the owner. A C block runs the control code of a digital signal processor (DSP) in the simulation. The present state is:

- The native C block of the desktop loads a library that the user compiled before, through the Java Native Interface (JNI). The library runs in the process of the simulator, so a crash of the library stops the simulator.
- The Java block and GeckoSCRIPT compile Java source text in the desktop process. GeckoSCRIPT controls the desktop application.
- The Simulation core supports none of the three. It has the classes that load a native library, but no CONTROL block uses them. Headless readiness refuses such a circuit.

[SIMBA](https://www.simba.io/) is the reference for user code. Its [C Code block](https://aesim-tech.github.io/simba-doc/c_code/overview) holds C source text with the functions `initialize`, `calculate_outputs` and `terminate`. SIMBA compiles the text with GCC when the simulation starts. Its [Python package](https://pypi.org/project/aesim.simba/) runs the engine without the desktop application. Its documentation also says that a runtime error in the C code will likely crash SIMBA.

## Options

| Option | Pros | Cons |
|---|---|---|
| Keep only the desktop | No new work | No browser use for teaching or for a hosted service |
| Show the Swing desktop in the browser through a remote display | All desktop features immediately | One JVM and one display for each user. The desktop shares static state, so users cannot share a process |
| Run the Simulation core in the browser | No server. Results while the user draws. Circuit files stay on the user's machine. A spike shows that the default transient path compiles to WebAssembly (see "Evidence from the spike") | Measured only for the default transient path and only in Node, not in a browser. The optional native solver ([ADR-0014](0014-java-solver-with-optional-native-sparse.md)) is not available. The compiler has a less accurate `expm1`, and the diode and transistor laws use `expm1`. A second runtime needs its own check against the Golden references. Accounts, a shared library and grading need a server in each case |
| **Browser client of the REST API, with the Simulation core on a JVM** | One engine for the desktop, REST and the web. The pull model of ADR-0010 is already an HTTP model | A server or a local process is necessary. A live display has the delay of one poll |

For user code, the options are:

| Option | Pros | Cons |
|---|---|---|
| Keep user code in the desktop only | No new work | The web frontend cannot replace the desktop |
| Run user code in the browser | The server runs no user code | The engine is on the JVM, so each control sample needs a network round trip. The browser needs a C compiler |
| Load the compiled code into the process of the simulator, as the desktop does | Fastest call | A fault in the user code stops the simulator and all its sessions |
| **Compile in the backend and run in a separate worker process** | A fault stops only one session. The operating system can limit the worker | Each control sample crosses a process boundary. The cost depends on the exchange method (see "Evidence from the worker measurement") |

For the script language, the options are:

| Option | Pros | Cons |
|---|---|---|
| Java, as GeckoSCRIPT uses | The language of the existing scripts stays | GeckoSCRIPT controls the desktop application, so its operations need a new implementation in each case. The backend must compile each script |
| **Python through the REST API** | One interface for scripts in local mode and hosted mode. The repository already has a smoke test for a Python client that is generated from the OpenAPI contract. The numerical packages of Python are available | The existing GeckoSCRIPT scripts need a rewrite. The machine that runs the script needs a Python interpreter |

## Decision and rationale

1. **The web frontend replaces the desktop in steps.** The desktop stays until the web frontend can open, edit and run each circuit that the desktop can, with C blocks and scripts. This decision sets no date for the removal. A later ADR removes the desktop.
2. **The Simulation core runs on a JVM, and the browser does no numerical work.** Thus the Golden references ([ADR-0011](0011-numerical-reference-compatibility.md)) check one engine for all frontends.
3. **One JAR has two modes, and local mode comes first.** In local mode, the user's machine runs the REST API on the loopback address and serves the web page. In hosted mode, a server runs the REST API for many users. The two modes use the same technology: the same JAR, the same REST API and the same browser client. Local mode has no second engine and no desktop wrapper. Thus the work for local mode is also work for hosted mode. Hosted mode adds only the rules of decision 9 and the limits on sessions.
4. **The web editor uses the circuit model of the core.** The REST API sends the circuit model as JSON and accepts it as JSON. The headless writer of ADR-0019 stores it as a Circuit file. A Circuit file from the web opens in the desktop, and a Circuit file from the desktop opens in the web. The draft contract of the first web application gets no new feature.
5. **One Component catalog in the core holds the facts of each component type as data.** For each type, the catalog holds the Simulation domain, the terminals and their positions, the parameters and the symbol geometry. Each parameter has a name, a unit, a default and its position in the saved array. The web frontend draws and edits from the catalog. Circuit preparation uses the parameter names of the catalog. The desktop keeps its paint code until its removal, because a change to the catalog has no use in a frontend that goes away.
6. **A live run uses the Simulation session.** The REST API gets a session resource with run, pause, continue, step, extend and close. The browser pulls the status and bounded observations, as ADR-0010 specifies for each frontend. For a long waveform, the server sends the minimum and the maximum of each display column, not each sample. Simulation jobs and Batches stay for automation.
7. **The web frontend uses only the Core backend.** If Headless readiness refuses a circuit, the web frontend shows the diagnostics, and the user can open the circuit in the desktop while the desktop exists. The REST API never starts the Legacy backend.
8. **The backend compiles and runs user code in a worker process.** The browser only edits the source text and shows the compiler messages. Each Simulation session with user code has its own worker. A fault or an endless loop in the worker ends that session with a diagnostic, and the simulator continues. [ADR-0025](0025-fmi-co-simulation-process.md) already uses one child process for each instance.
   - **C block:** the Circuit file holds the source text. The block has one function for the start, one for each control sample and one for the end. The engine calls it at the samples of its CONTROL subsystem ([ADR-0024](0024-control-subsystem-sample-clocks.md)). Thus the sample clock can represent the control interrupt of a DSP.
   - **Exchange of samples:** the engine and the C block worker exchange the values of each control sample through shared memory, and each side waits actively for the other. Pipes, as in ADR-0025, are too slow for this exchange on the measured machine. While the simulation is paused, the worker sleeps. The engine stops the wait if the worker ends or if a time limit passes.
   - **C compiler:** in local mode, the user installs the compiler. The local installation does not include one, because each operating system needs its own compiler package with its own license and updates. If the backend finds no compiler, a circuit with a C block gets a diagnostic that names the missing compiler. A circuit without a C block runs as usual.
   - **Scripts:** the script language is Python. A script runs in a worker and is a client of the REST API, so it has no other interface to the simulator. It has no access to the frontend.
   - **Hosted mode:** user code stays off until the worker runs in an isolated sandbox with limits on time, memory, files and network. Without the sandbox, user code on a shared server is remote code execution. In local mode, the user runs their own code on their own machine.
   - **MATLAB and Simulink links:** they are not part of this decision.
9. **Hosted mode does not start without authentication.** Each circuit, session and result has one owner, and the REST API checks the owner on each request. Local mode accepts connections only from the loopback address.

The catalog is first in the sequence of work. Without it, each frontend has its own copy of the symbols, the terminal positions and the parameter names. The first web application already has such a copy.

The engine in the browser stays possible, and a spike shows that it is feasible for the default transient path. This does not change the decision. The spike did not run a browser, the AC analysis, the importers or the thermal network. Each hosted feature that has accounts needs the server in each case. The circuit JSON and the catalog apply to the engine in the browser without change, so the sequence of work stays the same.

### Evidence from the spike

A spike on 2026-12-27 compiled the default transient path of the core with TeaVM 0.17.0 (WebAssembly GC) and ran the education circuits in Node 24. All results are measured (M) on one machine, and no second person checked them.

- The path compiled after one source change: a SHA-256 digest in plain Java, because the class library of TeaVM has no `MessageDigest`. The path needs no file access, no executor and no native code (M, from the build).
- The recorded samples of the WebAssembly run and of a JVM run are the same bit for bit when the JVM does not use the math intrinsics of HotSpot (M).
- The run step is about 1.4 times slower than on the JVM. The range is 1.2 to 2.0 for the long thyristor circuits (M, 3 repeats).
- The module is about 1.8 MB, and about 0.6 MB with gzip. The cold start in Node is about 0.3 s (M).
- TeaVM computes `expm1(x)` as `exp(x) - 1`. For x = 1e-10 the relative error is about 8e-8, and for x below 1e-17 the result is 0 (M, probe). The education circuits do not use `expm1`. The effect on a circuit with a Shockley diode is not verified.
- Not verified: a run in a browser, the browser versions that accept the module, a Web Worker for the blocking run, and each path other than the default transient.

### Evidence from the worker measurement

A measurement on 2026-12-29 sent 8 input values to a C controller and got 4 output values back. The controller was a current controller in dq coordinates. The caller was a Java 21 program, not the Simulation core. The machine was Ubuntu in WSL2 on an AMD Ryzen AI 9 HX PRO 370, and three other programs used one CPU thread each. All values in the table are measured (M). They are the range over the repeats and over three pauses between the calls (0, 37 and 184 µs).

| Exchange method | Repeats | Median of one call | Mean of one call |
|---|---|---|---|
| Library in the process of the simulator (JNI) | 3 | 0.2 to 1.3 µs | 0.2 to 4.1 µs |
| Worker, shared memory, active wait | 3 | 0.4 to 1.3 µs | 0.7 to 30 µs |
| Worker, pipes, both processes on one CPU thread | 2 | 11 to 32 µs | 14 to 117 µs |
| Worker, pipes | 5 | 189 to 233 µs | 206 to 469 µs |
| Worker, Unix domain socket | 2 | 118 to 305 µs | 139 to 410 µs |

- The outputs of JNI, pipes and shared memory are the same bit for bit (M).
- Two C programs without Java need 181 to 214 µs through pipes, and 9 to 10 µs on one CPU thread (M). Thus Java does not cause the cost. The probable cause is the time to wake a second CPU thread in the virtual machine (confidence: Medium).
- Example: 1 s of simulated time, a step of 1 µs and a control sample rate of 20 kHz. The engine needs about 3.7 s, from the 3.7 µs for each step in the spike. The 20 000 calls add about 4 to 9 s with pipes and less than 1 s with shared memory (C, from the means).
- Not verified: Windows, Linux without a virtual machine, more than one session at the same time, and a run with the Simulation core.

## Consequences

- The last sentence of ADR-0013 no longer applies: a browser UI is accepted, and it replaces the desktop later. The other decisions of ADR-0013 stay.
- The REST contract gets three new parts: the circuit model, the catalog and the session resource. The OpenAPI snapshot changes with each part.
- The web frontend does not simulate while the user draws. The user starts each run. The display of a live run is at most one poll behind the Simulation session.
- The web frontend runs fewer circuits than the desktop while the Core backend supports fewer components. Each such gap is a gap of the Simulation core, not of the web frontend.
- The first release of the web frontend needs no authentication, no owner check and no session limit, because local mode has one user. Hosted mode cannot start before these three parts exist.
- A Simulation session holds memory on the server until it closes. Hosted mode needs a limit on sessions for each user and a rule that closes an idle session.
- The Golden reference test of the education circuits starts the desktop. The web frontend uses the Core backend without the desktop, so it needs the same check through the Core backend alone.
- The Simulation core needs a C block and an interface to the worker. This is work in the core, and it does not depend on the web editor.
- A C block that is compiled for the host uses the arithmetic of the host. For example, `int` has 16 bits on a TI C2000 and 32 bits on a PC. The simulation shows the control algorithm, not the exact arithmetic or the execution time of the DSP. Code with fixed-width types such as `int32_t` decreases this difference.
- The active wait uses one more CPU thread for each running session with a C block. Hosted mode must include this in its limit on sessions.
- To run a C block in local mode, the user must install a C compiler first. On Windows this is usually an additional step.
- The user's machine needs a Python interpreter to run scripts in local mode.
- The web frontend does not run GeckoSCRIPT source. A user must write each existing script again in Python.
- While the desktop keeps its paint code, a test must compare the catalog with the desktop for each component type.
- `CONTEXT.md` needs the terms "Web frontend", "Component catalog", "Hosted mode", "Local mode", "C block" and "Worker process".

## Open points

The owner must confirm the proposals that "Status" lists. The time of one call to the worker is not measured on Windows. The exchange method must be measured there before the C block is implemented.

## Status

Proposed by Claude Fable 5.2 on 2026-12-25 after a read-only review of the repository. The owner decided the sequence of the two modes on 2026-12-25. Version 0.3 adds the evidence from the spike of 2026-12-27. On 2026-12-29 the owner decided that the web frontend replaces the desktop, and that C blocks and scripts are necessary and belong in the backend. The worker process, the C block interface and the rule for hosted mode are proposals of version 0.4. The exchange through shared memory is a proposal of version 0.7, after the worker measurement. Later on 2026-12-29 the owner decided that scripts use Python through the REST API (version 0.5), and that the user installs the C compiler in local mode (version 0.6). No issue is linked. No review is claimed.
