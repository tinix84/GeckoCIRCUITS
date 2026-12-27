package gecko.core.ac;

import gecko.core.circuit.circuitcomponents.CircuitTypCore;
import gecko.core.io.CircuitModel;
import gecko.core.io.ScalarParameterBindings;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Reads the native coupling block: the identifiers of two inductors and a coefficient. */
public final class InductorCoupling {
    /** The saved token with the identifiers of the two coupled inductors. */
    public static final String REFERENCES = "coupledReferenceID[]";

    private InductorCoupling() { }

    public static boolean is(CircuitModel.ComponentData component) {
        return component.getType() == CircuitTypCore.LK_M.getTypeNumber();
    }

    static List<Long> windings(CircuitModel.ComponentData coupling) {
        String saved = coupling.getImportTokens().getOrDefault(REFERENCES, "").strip();
        var identifiers = saved.isEmpty() ? List.<Long>of()
                : Arrays.stream(saved.split("\\s+")).map(Long::valueOf).toList();
        if (identifiers.size() != 2) {
            throw new IllegalArgumentException("Require two coupled inductors on " + coupling.getName() + ".");
        }
        return identifiers;
    }

    static double coefficient(CircuitModel.ComponentData coupling, Map<String, String> scope) {
        double[] values = ScalarParameterBindings.values(coupling.getType(), coupling.getNumericParameters(),
                coupling.getScalarBindings(), scope);
        if (values.length == 0) throw new IllegalArgumentException("Require a coupling coefficient on " + coupling.getName() + ".");
        return requireCoefficient(values[0], coupling.getName());
    }

    public static double requireCoefficient(double value, String name) {
        if (!(Math.abs(value) <= 1)) {
            throw new IllegalArgumentException("Require a coupling coefficient from -1 to 1 on " + name + ".");
        }
        return value;
    }
}
