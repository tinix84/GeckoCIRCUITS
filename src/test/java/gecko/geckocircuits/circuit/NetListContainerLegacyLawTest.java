package gecko.geckocircuits.circuit;

import gecko.core.ac.AcComponent;
import gecko.core.ac.AcInputOrigin;
import gecko.geckocircuits.circuit.circuitcomponents.AbstractCircuitBlockInterface;
import gecko.geckocircuits.circuit.circuitcomponents.CircuitTyp;
import gecko.geckocircuits.circuit.circuitcomponents.SubcircuitBlock;
import gecko.i18n.LangInit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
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

    static List<AcComponent.Law> lawsLegacyCannotRun() {
        return List.of(
                new AcComponent.Inductance("1m", "10m"),
                new AcComponent.Controlled("2", false),
                new AcComponent.Transconductance("1m"),
                new AcComponent.IdealDiode("d", "0.5", "1m", "1Meg", AcInputOrigin.LEGACY),
                new AcComponent.ExponentialDiode("d", "1e-14", "1", "0", "0"),
                new AcComponent.ExponentialDiode("d", "1e-14", "1", "0", "0", true),
                new AcComponent.Bipolar("q", false, "1", Map.of()),
                new AcComponent.Mosfet("m", false, "1u", "1u", Map.of()),
                new AcComponent.Behavioural("V(in)", false),
                new AcComponent.Charge("1u*x"));
    }

    @ParameterizedTest
    @MethodSource("lawsLegacyCannotRun")
    void legacyBackendRefusesEveryLawThatDoesNotAdmitIt(AcComponent.Law law) {
        var block = (AbstractCircuitBlockInterface) (switch (law) {
            case AcComponent.Inductance inductance -> CircuitTyp.LK_L;
            case AcComponent.Charge charge -> CircuitTyp.LK_C;
            default -> CircuitTyp.LK_R;
        }).getTypeInfo().fabric();
        ((AbstractBlockInterface) block).setAcComponentWithoutUndo(new AcComponent("X1", List.of(), false, law));
        var error = assertThrows(IllegalArgumentException.class,
                () -> NetListContainer.requireLegacySourceSupport(List.of(block)));
        assertEquals(law.refusal(AcComponent.RunMode.LEGACY, block.getStringID()), error.getMessage());
        block.setCircuitEnabled(Enabled.DISABLED);
        NetListContainer.requireLegacySourceSupport(List.of(block));
    }

    @Test
    void legacyBackendIgnoresALawInsideADisabledSubcircuit() {
        LangInit.initEnglish();
        var subcircuit = new SubcircuitBlock();
        var block = (AbstractCircuitBlockInterface) CircuitTyp.LK_C.getTypeInfo().fabric();
        ((AbstractBlockInterface) block).setAcComponentWithoutUndo(new AcComponent("C1", List.of(), false, new AcComponent.Charge("1u*x")));
        block._parentCircuitSheet = subcircuit._myCircuitSheet;
        assertThrows(IllegalArgumentException.class, () -> NetListContainer.requireLegacySourceSupport(List.of(block)));
        // The editor command disables only the outer block.
        subcircuit._isEnabled.setValueWithoutUndo(Enabled.DISABLED);
        assertEquals(Enabled.ENABLED, block.isCircuitEnabled());
        NetListContainer.requireLegacySourceSupport(List.of(block));
    }

    @Test
    void legacyBackendAcceptsEveryLawThatAdmitsIt() {
        for (var law : List.of(new AcComponent.Passive("1k"), new AcComponent.Voltage("1", "", "1", "0"),
                new AcComponent.Current("1", "1", "0"))) {
            var block = (AbstractCircuitBlockInterface) CircuitTyp.LK_R.getTypeInfo().fabric();
            ((AbstractBlockInterface) block).setAcComponentWithoutUndo(new AcComponent("X1", List.of(), false, law));
            NetListContainer.requireLegacySourceSupport(List.of(block));
        }
    }
}
