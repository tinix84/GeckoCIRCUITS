package gecko.core.simulation;

import gecko.core.ac.AcComponent;
import gecko.core.ac.BehaviouralProbes;
import gecko.core.ac.MosfetModel;
import gecko.core.ac.ShockleyDiode;
import gecko.core.allg.SolverType;
import gecko.core.circuit.SourceType;
import gecko.core.circuit.circuitcomponents.CircuitTypCore;
import gecko.core.circuit.netlist.CircuitNetlist;
import gecko.core.circuit.netlist.INetList;
import gecko.core.io.CircuitModel;
import gecko.core.io.importer.SpiceValue;
import gecko.core.math.DampedNewton;
import gecko.core.simulation.solver.MatrixSolver;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalInt;

/**
 * Solves selected nonlinear transient devices and behavioural sources (ADR-0033) in one Newton iteration,
 * and retains only accepted charge history.
 */
final class TransientSemiconductors {
    static final class Nonconvergence extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        Nonconvergence(String message) { super(message); }

        Nonconvergence(double time, double step, double residual, RuntimeException unsolved) {
            super("The transient semiconductor solve did not converge at " + time + " s with step " + step + " s and residual " + residual + "."
                    + (unsolved == null ? "" : " A linear solve failed: " + unsolved.getMessage()), unsolved);
        }
    }

    /** What the netlist stamps for a selected device: an open branch, so the iteration owns the whole law. */
    private static final double[] DEVICE_PLACEHOLDER = AcComponent.openDeviceParameters();

    /**
     * The largest residual, in ampere or volt, of a solution that no further step improves. The limit increases with
     * the largest voltage or source current above 1, because the rounding error does.
     */
    private static final double ROUNDING_RESIDUAL = 1e-10;
    /**
     * The largest value that increases the rounding limit. A law such as 1/v(x) near 0 V gives values above 1e50, and a
     * limit in proportion to them accepts each trial as a solution (archive case 025).
     */
    private static final double LARGEST_ROUNDED = 1e5;
    /** Whether the limit of {@link #LARGEST_ROUNDED} is off, for a point on the path to the DC start that is not a result. */
    private boolean lenient;

    private record Device(int element, int gate, ShockleyDiode diode, MosfetModel mosfet) {
        double gateVoltage(double[] potential, int source) {
            return gate < 0 ? 0 : potential[gate] - potential[source];
        }
    }

    /**
     * A behavioural source. A voltage source owns the branch row {@code row}; a current source has row -1 and flows
     * from x to y through the source, as in SPICE.
     */
    private record Source(int element, int row, SpiceValue.Behaviour law, BehaviouralProbes probes, DelayHistory history) {
        SpiceValue.Behaviour.Point at(double[] potential) {
            return law.at(probes.values(row -> potential[row]), history);
        }

        /** The stamped linear model {@code J u - offset} at a solution. */
        double linear(double[] slopes, double offset, double[] potential) {
            double value = -offset;
            double[] values = probes.values(row -> potential[row]);
            for (int k = 0; k < values.length; k++) value = Math.fma(slopes[k], values[k], value);
            return value;
        }
    }

    private record Point(double current, double conductance, double gateSlope, double junctionVoltage,
                         double charge, double chargeCurrent) { }
    /** The device and source laws at one trial solution. */
    private record Laws(Point[] points, SpiceValue.Behaviour.Point[] sourcePoints) { }
    /** The linear models currently stamped into the solver, which the residual corrects to the true laws. */
    private record Stamped(double[] conductances, double[] gateSlopes, double[] offsets, double[][] sourceSlopes,
                           double[] sourceOffsets) { }
    private final List<Device> devices;
    private final List<Source> sources;
    private final double[][] placeholders;
    private final double[] charge;
    private final double[] chargeCurrent;

    private TransientSemiconductors(List<Device> devices, List<Source> sources, double[][] placeholders) {
        this.devices = List.copyOf(devices);
        this.sources = List.copyOf(sources);
        this.placeholders = placeholders;
        charge = new double[devices.size()];
        chargeCurrent = new double[devices.size()];
    }

    static TransientSemiconductors from(CircuitModel model, CircuitNetlist netlist) {
        var devices = new ArrayList<Device>();
        var sources = new ArrayList<Source>();
        double[][] placeholders = new double[netlist.getElementCount()][];
        for (var component : model.getCircuitComponents()) {
            if (component.getAcComponent() == null) continue;
            var law = component.getAcComponent().law();
            int index = netlist.getElementIndexByName(component.getName());
            if (index < 0) continue;
            if (law instanceof AcComponent.ExponentialDiode diode && diode.transientLaw()) {
                if (netlist.getType(index) != CircuitTypCore.LK_D) {
                    throw new IllegalArgumentException("The exponential diode law requires a diode element.");
                }
                devices.add(new Device(index, -1, diode.evaluate(model.lawScope(component)), null));
                placeholders[index] = DEVICE_PLACEHOLDER;
            } else if (law instanceof AcComponent.Mosfet mosfet) {
                int gate = netlist.getMosfetGateNode(index);
                if (gate < 0 || netlist.getType(index) != CircuitTypCore.LK_MOSFET) {
                    throw new IllegalArgumentException("The Level 1 MOSFET law requires an electrical gate.");
                }
                devices.add(new Device(index, netlist.getNumericalNode(gate), null,
                        mosfet.evaluate(model.lawScope(component))));
                placeholders[index] = DEVICE_PLACEHOLDER;
            } else if (law instanceof AcComponent.Behavioural behavioural) {
                sources.add(source(model, netlist, component, index, behavioural));
                // A 0 V or 0 A DC source: the iteration stamps the whole law.
                placeholders[index] = new double[21];
                placeholders[index][0] = SourceType.QUELLE_DC;
            }
        }
        return devices.isEmpty() && sources.isEmpty() ? null : new TransientSemiconductors(devices, sources, placeholders);
    }

    private static Source source(CircuitModel model, CircuitNetlist netlist,
            CircuitModel.ComponentData component, int element, AcComponent.Behavioural law) {
        String name = component.getName();
        CircuitTypCore type = netlist.getType(element);
        if (type != (law.current() ? CircuitTypCore.LK_I : CircuitTypCore.LK_U)) {
            throw new IllegalArgumentException("The behavioural law of " + name + " requires a "
                    + (law.current() ? "current" : "voltage") + " source element.");
        }
        var compiled = law.compile(model.lawScope(component));
        var probes = BehaviouralProbes.resolve(name, compiled.probes(), new BehaviouralProbes.Rows() {
            @Override public int ground() { return netlist.getNumericalNode(0); }

            @Override public OptionalInt node(String label) {
                var node = TransientSemiconductors.node(model, netlist, label);
                return node.isEmpty() ? node : OptionalInt.of(netlist.getNumericalNode(node.getAsInt()));
            }

            @Override public OptionalInt current(String source) { return currentRow(netlist, source); }
        });
        int row = law.current() ? -1 : netlist.getNodeMax() + netlist.getVoltageSourceNumber(element);
        return new Source(element, row, compiled, probes,
                compiled.transientOnly() ? new DelayHistory(compiled.delays(), model.isTransientUic()) : null);
    }

    /** Finds the public node of a SPICE name, without regard to case, through the terminal labels and aliases of the flat circuit. */
    private static OptionalInt node(CircuitModel model, CircuitNetlist netlist, String label) {
        for (var component : model.getCircuitComponents()) {
            int element = netlist.getElementIndexByName(component.getName());
            if (element < 0) continue;
            for (String terminal : component.getTerminalXLabels()) {
                if (label.equalsIgnoreCase(terminal)) return OptionalInt.of(netlist.getNodeX(element));
            }
            for (String terminal : component.getTerminalYLabels()) {
                if (label.equalsIgnoreCase(terminal)) return OptionalInt.of(netlist.getNodeY(element));
            }
            // A part that the importer places by its drawing has the names of its nets only as aliases.
            var aliases = component.getAcComponent() == null ? List.<String>of() : component.getAcComponent().aliases();
            if (aliases.size() < 2) continue;
            if (label.equalsIgnoreCase(aliases.get(0))) return OptionalInt.of(netlist.getNodeX(element));
            if (label.equalsIgnoreCase(aliases.get(1))) return OptionalInt.of(netlist.getNodeY(element));
        }
        return OptionalInt.empty();
    }

    private static OptionalInt currentRow(CircuitNetlist netlist, String name) {
        for (var entry : netlist.getComponentNameToIndex().entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name) && netlist.getType(entry.getValue()) == CircuitTypCore.LK_U) {
                return OptionalInt.of(netlist.getNodeMax() + netlist.getVoltageSourceNumber(entry.getValue()));
            }
        }
        return OptionalInt.empty();
    }

    boolean includes(int element) {
        return placeholders[element] != null;
    }

    /** @return the parameters the netlist stamps for a selected element, or null for an unselected one */
    double[] placeholder(int element) {
        return placeholders[element];
    }

    void solve(MatrixSolver solver, INetList netlist, double width, double time) {
        for (var source : sources) if (source.history != null) source.history.solveAt(time);
        solver.buildMatrixA(netlist, width, time, false);
        solver.buildVectorB(netlist, width, time, false);
        double[] rhs = solver.getb().clone();
        var stamped = new Stamped(new double[devices.size()], new double[devices.size()], new double[devices.size()],
                new double[sources.size()][], new double[sources.size()]);
        for (int i = 0; i < devices.size(); i++) {
            stamped.conductances[i] = 1 / netlist.getParameter(devices.get(i).element)[0];
        }
        for (int i = 0; i < sources.size(); i++) stamped.sourceSlopes[i] = new double[sources.get(i).probes.plus().length];
        var unsolved = new RuntimeException[1];
        var problem = new DampedNewton.Problem<Laws>() {
            @Override public DampedNewton.Trial<Laws> evaluate(double[] potential) {
                return TransientSemiconductors.this.evaluate(solver, netlist, width, rhs, stamped, potential);
            }

            @Override public double[] step(DampedNewton.Trial<Laws> trial) {
                System.arraycopy(rhs, 0, solver.getb(), 0, rhs.length);
                for (int i = 0; i < devices.size(); i++) stampDevice(solver, netlist, i, trial, stamped);
                for (int i = 0; i < sources.size(); i++) stampSource(solver, netlist, i, trial, stamped);
                solver.setMatrixChanged();
                try {
                    solver.solve();
                } catch (RuntimeException singular) {
                    // The slopes at one trial can make the matrix singular. A smaller time step can avoid this trial.
                    unsolved[0] = singular;
                    return null;
                }
                return solver.getP();
            }

            @Override public boolean converged(DampedNewton.Trial<Laws> trial, double[] next) {
                return (trial.error() <= 1e-12 || atRoundingLimit(trial))
                        && solutionConverged(netlist.getNodeMax(), trial.solution(), next);
            }
        };
        DampedNewton.Trial<Laws> start;
        try {
            start = problem.evaluate(solver.getPALT().clone());
        } catch (IllegalArgumentException outOfRange) {
            if (sources.isEmpty()) throw outOfRange;
            // A law that is not finite at the last solution, such as 1/v(x) from 0 V, starts from the sources set to zero.
            solver.solve();
            start = problem.evaluate(solver.getP().clone());
        }
        var result = DampedNewton.solveInTurn(problem, start, this::atRoundingLimit);
        if (result.status() != DampedNewton.Status.CONVERGED) throw new Nonconvergence(time, width, result.last().error(), unsolved[0]);
        System.arraycopy(result.last().solution(), 0, solver.getP(), 0, rhs.length);
    }

    void setLenient(boolean lenient) {
        this.lenient = lenient;
    }

    /** No smaller step reduces a residual at the rounding limit, as at a node with only the leakage of open diodes. */
    private boolean atRoundingLimit(DampedNewton.Trial<Laws> trial) {
        double largest = 1;
        for (double value : trial.solution()) largest = Math.max(largest, Math.abs(value));
        return trial.error() <= ROUNDING_RESIDUAL * (lenient ? largest : Math.min(largest, LARGEST_ROUNDED));
    }

    /** Replaces the stamped linear model of one device with its tangent at the trial solution. */
    private void stampDevice(MatrixSolver solver, INetList netlist, int index, DampedNewton.Trial<Laws> trial,
            Stamped stamped) {
        var device = devices.get(index);
        int x = netlist.getNodeX(device.element), y = netlist.getNodeY(device.element);
        var point = trial.state().points[index];
        double next = point.conductance();
        stampConductance(solver, x, y, next - stamped.conductances[index]);
        stamped.conductances[index] = next;
        if (device.gate >= 0) {
            stampGate(solver, x, y, device.gate, point.gateSlope() - stamped.gateSlopes[index]);
            stamped.gateSlopes[index] = point.gateSlope();
        }
        double terminal = trial.solution()[x] - trial.solution()[y];
        double offset = Math.fma(point.conductance(), terminal,
                Math.fma(stamped.gateSlopes[index], device.gateVoltage(trial.solution(), y), -point.current()));
        stamped.offsets[index] = offset;
        solver.getb()[x] += offset;
        solver.getb()[y] -= offset;
    }

    /** Replaces the stamped linear model of one source with its tangent at the trial solution. */
    private void stampSource(MatrixSolver solver, INetList netlist, int index, DampedNewton.Trial<Laws> trial,
            Stamped stamped) {
        var source = sources.get(index);
        var point = trial.state().sourcePoints[index];
        double[] old = stamped.sourceSlopes[index], slopes = point.gradient();
        int x = netlist.getNodeX(source.element), y = netlist.getNodeY(source.element);
        for (int k = 0; k < slopes.length; k++) {
            double change = slopes[k] - old[k];
            for (int column : new int[]{source.probes.plus()[k], source.probes.minus()[k]}) {
                if (column == BehaviouralProbes.NONE) continue;
                if (source.row >= 0) {
                    solver.addCoefficient(source.row, column, -change);
                } else {
                    solver.addCoefficient(x, column, change);
                    solver.addCoefficient(y, column, -change);
                }
                change = -change;
            }
        }
        stamped.sourceSlopes[index] = slopes;
        double offset = source.linear(slopes, 0, trial.solution()) - point.value();
        stamped.sourceOffsets[index] = offset;
        if (source.row >= 0) {
            solver.getb()[source.row] -= offset;
        } else {
            solver.getb()[x] += offset;
            solver.getb()[y] -= offset;
        }
    }

    private DampedNewton.Trial<Laws> evaluate(MatrixSolver solver, INetList netlist, double width, double[] rhs,
            Stamped stamped, double[] potential) {
        double[] residual = solver.residual(potential);
        var points = new Point[devices.size()];
        for (int i = 0; i < points.length; i++) {
            var device = devices.get(i);
            int x = netlist.getNodeX(device.element), y = netlist.getNodeY(device.element);
            double terminal = potential[x] - potential[y];
            double gateVoltage = device.gateVoltage(potential, y);
            points[i] = point(i, solver, width, terminal, gateVoltage);
            double predicted = Math.fma(stamped.conductances[i], terminal,
                    Math.fma(stamped.gateSlopes[i], gateVoltage, -stamped.offsets[i]));
            double difference = points[i].current() - predicted;
            residual[x] += difference;
            residual[y] -= difference;
        }
        var sourcePoints = new SpiceValue.Behaviour.Point[sources.size()];
        for (int i = 0; i < sourcePoints.length; i++) {
            var source = sources.get(i);
            sourcePoints[i] = source.at(potential);
            double difference = sourcePoints[i].value()
                    - source.linear(stamped.sourceSlopes[i], stamped.sourceOffsets[i], potential);
            if (source.row >= 0) {
                residual[source.row] -= difference;
            } else {
                residual[netlist.getNodeX(source.element)] += difference;
                residual[netlist.getNodeY(source.element)] -= difference;
            }
        }
        // A stiff row, such as one through a 1 uOhm resistor, cannot round below a few ulps of its largest terms.
        double[] scale = solver.residualScale(potential);
        double maximum = 0;
        for (int row = netlist.usesWireReference() ? 1 : 0; row < rhs.length; row++) {
            maximum = Math.max(maximum, Math.abs(residual[row]) / Math.max(Math.max(1, Math.abs(rhs[row])), 1e-2 * scale[row]));
        }
        long[] outcomes = Arrays.stream(sourcePoints).mapToLong(SpiceValue.Behaviour.Point::branches).toArray();
        return new DampedNewton.Trial<>(potential, maximum, outcomes, new Laws(points, sourcePoints));
    }

    private static boolean solutionConverged(int voltageRows, double[] previous, double[] next) {
        for (int row = 0; row < previous.length; row++) {
            double floor = row < voltageRows ? 1e-10 : 1e-12;
            if (!(Math.abs(next[row] - previous[row]) <= floor + 1e-9 * Math.abs(previous[row]))) return false;
        }
        return true;
    }

    private Point point(int index, MatrixSolver solver, double width, double terminal, double gate) {
        var device = devices.get(index);
        if (device.mosfet != null) {
            var point = device.mosfet.at(terminal, gate);
            return new Point(point.current(), point.drainSlope(), point.gateSlope(), terminal, 0, 0);
        }
        boolean trap = solver.getSolverType() == SolverType.SOLVER_TRZ;
        var point = device.diode.transientAt(terminal, (trap ? 2 : 1) / width, charge[index], trap ? chargeCurrent[index] : 0);
        return new Point(point.current(), point.conductance(), 0, point.junctionVoltage(), point.charge(), point.chargeCurrent());
    }

    void commit(MatrixSolver solver, INetList netlist, double width, double time, double[] currents) {
        commitAtRest(solver, netlist, width, currents);
        for (var source : sources) {
            if (source.history == null) continue;
            source.history.solveAt(time);
            source.history.commit(time, source.law.kept(source.probes.values(row -> solver.getP()[row]), source.history));
        }
    }

    /** Commits charges and currents without the past of a delay. A delay without a past gives its present argument. */
    void commitAtRest(MatrixSolver solver, INetList netlist, double width, double[] currents) {
        for (int i = 0; i < devices.size(); i++) {
            int element = devices.get(i).element;
            int source = netlist.getNodeY(element);
            double terminal = solver.getP()[netlist.getNodeX(element)] - solver.getP()[source];
            var point = point(i, solver, width, terminal, devices.get(i).gateVoltage(solver.getP(), source));
            currents[element] = point.current();
            charge[i] = point.charge();
            chargeCurrent[i] = point.chargeCurrent();
        }
        for (var source : sources) {
            if (source.row < 0) currents[source.element] = source.at(solver.getP()).value();
        }
    }

    double adaptiveError(MatrixSolver used, MatrixSolver companion, INetList netlist, double width, double tolerance) {
        double worst = 0;
        for (int i = 0; i < devices.size(); i++) {
            int element = devices.get(i).element, x = netlist.getNodeX(element), y = netlist.getNodeY(element);
            var device = devices.get(i);
            var primary = point(i, used, width, used.getP()[x] - used.getP()[y], device.gateVoltage(used.getP(), y));
            var alternate = point(i, companion, width, companion.getP()[x] - companion.getP()[y],
                    device.gateVoltage(companion.getP(), y));
            if (device.mosfet != null) {
                double currentScale = 1e-9 + tolerance * Math.max(Math.abs(primary.current()), Math.abs(alternate.current()));
                worst = Math.max(worst, Math.abs(primary.current() - alternate.current()) / currentScale);
                continue;
            }
            double scale = 1e-6 + tolerance * Math.max(Math.abs(primary.junctionVoltage()), Math.abs(alternate.junctionVoltage()));
            worst = Math.max(worst, Math.abs(primary.junctionVoltage() - alternate.junctionVoltage()) / scale);
            double chargeCurrentScale = 1e-9 + tolerance * Math.max(Math.abs(primary.chargeCurrent()), Math.abs(chargeCurrent[i]));
            worst = Math.max(worst, Math.abs(primary.chargeCurrent() - alternate.chargeCurrent()) / chargeCurrentScale);
        }
        return worst;
    }

    private static void stampGate(MatrixSolver solver, int drain, int source, int gate, double value) {
        solver.addCoefficient(drain, gate, value);
        solver.addCoefficient(drain, source, -value);
        solver.addCoefficient(source, gate, -value);
        solver.addCoefficient(source, source, value);
    }

    private static void stampConductance(MatrixSolver solver, int x, int y, double value) {
        solver.addCoefficient(x, x, value);
        solver.addCoefficient(y, y, value);
        solver.addCoefficient(x, y, -value);
        solver.addCoefficient(y, x, -value);
    }
}
