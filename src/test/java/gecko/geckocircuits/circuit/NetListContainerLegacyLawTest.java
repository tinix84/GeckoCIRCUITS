package gecko.geckocircuits.circuit;

import gecko.core.ac.AcComponent;
import gecko.geckocircuits.circuit.circuitcomponents.AbstractCircuitBlockInterface;
import gecko.geckocircuits.circuit.circuitcomponents.CircuitTyp;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** The Legacy backend has no behavioural law (ADR-0033), so it must refuse the source instead of running it as zero. */
class NetListContainerLegacyLawTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyBackendRefusesAnEnabledBehaviouralSource(boolean current) {
        var source = (AbstractCircuitBlockInterface) (current ? CircuitTyp.LK_I : CircuitTyp.LK_U).getTypeInfo().fabric();
        NetListContainer.requireLegacySourceSupport(List.of(source));
        ((AbstractBlockInterface) source).setAcComponentWithoutUndo(new AcComponent("B1", List.of("out", "0"), false,
                new AcComponent.Behavioural("V(in)*2", current)));
        var error = assertThrows(IllegalArgumentException.class,
                () -> NetListContainer.requireLegacySourceSupport(List.of(source)));
        assertTrue(error.getMessage().startsWith("Use the Core backend for behavioural source "), error.getMessage());
        source.setCircuitEnabled(Enabled.DISABLED);
        NetListContainer.requireLegacySourceSupport(List.of(source));
    }
}
