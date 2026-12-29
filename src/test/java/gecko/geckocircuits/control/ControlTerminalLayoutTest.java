package gecko.geckocircuits.control;

import gecko.core.io.CircuitTopology.Side;
import gecko.core.simulation.ControlBlockDescriptor;
import gecko.geckocircuits.circuit.AbstractTerminal;
import gecko.geckocircuits.circuit.TerminalRelativePosition;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;

/** The core resolves unlabelled saved connections from its own copy of the desktop terminal positions. */
class ControlTerminalLayoutTest {
    static Stream<ControlTyp> supportedTypes() {
        // A SCOPE block needs the desktop window. RegressionTest covers its connections.
        return Stream.of(ControlTyp.values()).filter(type -> type != ControlTyp.C_SCOPE
                && ControlBlockDescriptor.find(type.getTypeNumber()) != null);
    }

    @ParameterizedTest
    @MethodSource("supportedTypes")
    void coreUsesTheDesktopTerminalPositions(ControlTyp type) {
        var block = (RegelBlock) type.getTypeInfo().fabric();
        if (block instanceof ReglerProbe probe) probe.setOutputTerminalNumber(3);
        assertLayout(type, block);
    }

    @ParameterizedTest
    @EnumSource(value = ControlTyp.class, names = {"C_SIGNALSOURCE", "C_HYS", "C_LIMIT"})
    void coreUsesTheDesktopPositionsOfExternalInputs(ControlTyp type) {
        var block = (RegelBlock) type.getTypeInfo().fabric();
        int folded = block.XIN.size();
        ((ControlInputTwoTerminalStateable) block).setExpanded();
        assertTrue(block.XIN.size() > folded);
        assertLayout(type, block);
    }

    private static void assertLayout(ControlTyp type, RegelBlock block) {
        assertFalse(block.XIN.isEmpty() && block.YOUT.isEmpty(), "The block must have a terminal to compare");
        assertSide(type, Side.INPUT, block.XIN);
        assertSide(type, Side.OUTPUT, block.YOUT);
    }

    private static void assertSide(ControlTyp type, Side side, List<AbstractTerminal> terminals) {
        var descriptor = ControlBlockDescriptor.find(type.getTypeNumber());
        for (int port = 0; port < terminals.size(); port++) {
            var terminal = (TerminalRelativePosition) terminals.get(port);
            assertArrayEquals(new int[] {terminal.getRelativeX(), terminal.getRelativeY()},
                    descriptor.terminalOffset(side, port), type + " " + side + " " + port);
        }
    }
}
