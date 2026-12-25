package gecko.core.ac;

import gecko.core.io.CircuitFileParser;
import gecko.core.io.CircuitFileWriter;
import gecko.core.io.importer.ImportChoices;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import gecko.core.io.importer.SpiceImporter;
import java.io.ByteArrayInputStream;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class NativeBipolarAcTest {
    private static final String COMMON_EMITTER = """
            * Mirrored common-emitter stage with an ideal bias source
            Vcc supply 0 %s5
            Vb base 0 %s0.65 AC 1
            R1 supply out 1k
            Q1 out base 0 local area=%s
            .model local %s (Is=1e-14 Bf=300 Br=4 Cje=8p Cjc=4p Tf=350p)
            .ac dec 10 1k 10Meg
            """;

    @Test
    void bipolarImportIsOptInAndKeepsCollectorBaseEmitterOrderAcrossSave() throws Exception {
        String deck = COMMON_EMITTER.formatted("", "", "1", "NPN");
        var off = new SpiceImporter().convert(deck, "bjt.cir");
        assertTrue(off.getImportIssues().stream().anyMatch(issue -> issue.code().equals("UNSUPPORTED_ELEMENT")));

        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BIPOLAR_TRANSISTORS)).convert(deck, "bjt.cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        var saved = new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(model)), "bjt.ipes");
        var transistor = saved.getCircuitComponents().stream().filter(component -> component.getName().equals("Q1"))
                .findFirst().orElseThrow().getAcComponent();
        assertEquals(java.util.List.of(1, 2, 3), transistor.spiceOrders());
        var bipolar = assertInstanceOf(AcComponent.Bipolar.class, transistor.law());
        assertFalse(bipolar.pnp());
        assertEquals("8p", bipolar.parameters().get("cje"));
        assertEquals(1, saved.getCircuitComponents().stream().filter(component -> component.getName().equals("Q1"))
                .findFirst().orElseThrow().getNumericParameters()[6]);
        double gm = 1e-14 * Math.exp(.65 / .025864925786328215) / .025864925786328215;
        assertEquals(-1000 * gm, output(new AcExecutionPlan(saved).execute()).real(), 1e-4);
    }

    @Test
    void aGroundedSubstrateKeepsTheSavedPnpSymbolPolarity() throws Exception {
        String deck = COMMON_EMITTER.formatted("-", "-", "1", "PNP").replace("base 0 local", "base 0 0 local");
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BIPOLAR_TRANSISTORS)).convert(deck, "pnp.cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        var saved = new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(model)), "pnp.ipes");
        var component = saved.getCircuitComponents().stream().filter(item -> item.getName().equals("Q1")).findFirst().orElseThrow();
        var bipolar = assertInstanceOf(AcComponent.Bipolar.class, component.getAcComponent().law());
        assertTrue(bipolar.pnp());
        assertEquals(0, component.getNumericParameters()[6]);
        assertTrue(output(new AcExecutionPlan(saved).execute()).real() < 0);
        var unsupported = new SpiceImporter(ImportChoices.of(OptInLaw.BIPOLAR_TRANSISTORS)).convert(deck.replace("base 0 0 local", "base 0 substrate local"),
                "pnp-floating-substrate.cir");
        assertTrue(unsupported.getImportIssues().stream().anyMatch(issue -> issue.component().equals("Q1")));
    }

    @Test
    void mirroredPolarityAndAreaPreserveTheExpectedGain() {
        var converter = new SpiceImporter(ImportChoices.of(OptInLaw.BIPOLAR_TRANSISTORS));
        var npn = output(new AcExecutionPlan(converter.convert(COMMON_EMITTER.formatted("", "", "1", "NPN"),
                "npn.cir")).execute());
        var pnp = output(new AcExecutionPlan(converter.convert(COMMON_EMITTER.formatted("-", "-", "1", "PNP"),
                "pnp.cir")).execute());
        var doubled = output(new AcExecutionPlan(converter.convert(COMMON_EMITTER.formatted("", "", "2", "NPN"),
                "npn2.cir")).execute());
        assertEquals(npn.real(), pnp.real(), 1e-8);
        assertEquals(npn.imaginary(), pnp.imaginary(), 1e-8);
        assertEquals(2 * npn.real(), doubled.real(), 1e-7);
        assertTrue(Math.abs(doubled.imaginary()) > Math.abs(npn.imaginary()));
    }

    @Test
    void bipolarJacobianMatchesTerminalCurrentDifferencesAndConservesCurrent() {
        var law = new AcComponent.Bipolar("test", false, "3", Map.of("is", "1e-14", "bf", "300",
                "vaf", "100", "ikf", ".4", "cje", "8p", "tf", "350p", "ise", "1e-13", "var", "9"));
        var model = BipolarJunction.from(law, Map.of());
        double be = .73, bc = -.4, step = 1e-7;
        var point = model.at(be, bc);
        assertEquals(0, java.util.Arrays.stream(point.current()).sum(), 1e-16);
        for (int terminal = 0; terminal < 3; terminal++) {
            double dBe = (model.at(be + step, bc).current()[terminal] - model.at(be - step, bc).current()[terminal]) / (2 * step);
            double dBc = (model.at(be, bc + step).current()[terminal] - model.at(be, bc - step).current()[terminal]) / (2 * step);
            assertEquals(dBe, point.dBe()[terminal], 1e-9);
            assertEquals(dBc, point.dBc()[terminal], 1e-10);
        }
    }

    /** LTspice 26.1.1 gives the same base current for these cards. C2 is a second name of Ise. */
    @ParameterizedTest
    @CsvSource({"ise, .99, .99", "ise, 1, 1e-10", "ise, 30, 3e-9", "c2, 30, 3e-9", "c2, 2e-4, 2e-4"})
    void readsALargeLeakageAsARatioToTheSaturationCurrent(String name, String value, String amperes) {
        var ratio = BipolarJunction.from(new AcComponent.Bipolar("test", false, "1", Map.of("is", "1e-10", name, value)), Map.of());
        var current = BipolarJunction.from(new AcComponent.Bipolar("test", false, "1", Map.of("is", "1e-10")), Map.of());
        double leakage = Double.parseDouble(amperes) * Math.expm1(.3 / 1.5 / (1.380649e-23 * 300.15 / 1.602176634e-19));
        double base = ratio.at(.3, -5).current()[1] - current.at(.3, -5).current()[1];
        assertEquals(leakage, base, 1e-6 * leakage);
    }

    /** Collector and base values of LTspice 26.1.1 at DC and 1 MHz, with area 2 and ideal bias sources. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        tl431 | .7 | 5 | .055462077260017395 | .000346042332239449 | .8491297715266649 | -.0007477973752053488 | .006840399990827195 | .0017107425440682552
        tl431 | .7 | .05 | -.027082955464720726 | .06941284984350204 | -2.3897486713855116 | -1.438509648351816 | 3.1788451016257016 | 1.576454004997062
        q2219 | .7 | 5 | .01645752787590027 | 9.028302156366408e-05 | .6095912875694856 | -.006479792833476814 | .0032080143107410253 | .002071924162735094
        q2219 | .7 | .05 | .011232954449951649 | .0005178348579289512 | .34232507610400414 | -.08875407528946887 | .02615232228202069 | .029472893328674546
        q3055 | .45 | 5 | .8852337002754211 | .01749385893344879 | .7321190504821485 | -3.7976789323564613 | 2.396613873206613 | .3616330688594589
        q3055 | .45 | .05 | .31489303708076477 | .06490927934646606 | -1.0263084866599734 | -.44436167030346974 | 2.3664508659885177 | .1574629869653274
        tip32 | .7 | 5 | .9271506071090698 | .009127991273999214 | 3.10862422249629 | -7.052542513779078 | 1.516554937744814 | .5641020959294769
        tip32 | .7 | .05 | .12775039672851562 | .07832779735326767 | .7933402124964971 | -.31465989505851627 | 1.1738630903197729 | .19349950495026202
        """)
    void solvesTheFullGummelPoonCard(String card, double base, double collector, double icDc, double ibDc,
                                     double icReal, double icImaginary, double ibReal, double ibImaginary) {
        String deck = "VB b 0 " + base + " AC 1\nVC c 0 " + collector + "\nQ1 c b 0 " + card + " area=2\n.model " + card + " npn("
                + CARDS.get(card) + ")\n.ac dec 1 1k 1Meg\n.end\n";
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BIPOLAR_TRANSISTORS)).convert(deck, card + ".cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        var result = new AcExecutionPlan(model).execute();
        near(new Complex(icReal, icImaginary), sourceCurrent(result, "VC"));
        near(new Complex(ibReal, ibImaginary), sourceCurrent(result, "VB"));
        // LTspice writes the bias in single precision.
        var law = BipolarJunction.from((AcComponent.Bipolar) model.getCircuitComponents().getLast().getAcComponent().law(), Map.of());
        double[] series = law.seriesResistance();
        double be = base - ibDc * series[1] - (icDc + ibDc) * series[2];
        double bc = base - ibDc * series[1] - collector + icDc * series[0];
        assertEquals(icDc, law.at(be, bc).current()[0], 2e-4 * Math.abs(icDc));
        assertEquals(ibDc, law.at(be, bc).current()[1], 2e-4 * ibDc);
    }

    @Test
    void refusesAGummelPoonParameterThatTheLawDoesNotHave() {
        for (String parameter : new String[]{"rbm=1", "cjs=1p", "fc=.4", "mje=1", "ikf=1 ik=1"}) {
            var model = new SpiceImporter(ImportChoices.of(OptInLaw.BIPOLAR_TRANSISTORS)).convert(
                    "VB b 0 .7 AC 1\nVC c 0 5\nQ1 c b 0 q\n.model q npn(" + parameter + ")\n.ac dec 1 1k 1Meg\n.end\n", "refuse.cir");
            assertTrue(model.getImportIssues().stream().anyMatch(issue -> issue.component().equals("Q1")), parameter);
        }
    }

    private static final Map<String, String> CARDS = Map.of(
            "tl431", "IS=2.48E-13 VAF=101.7 BF=400 IKF=0.0334 NE=1.5243 ISE=2.113E-12 IKR=0.02 ISC=5.00E-12 NC=1.1 NR=1 BR=10 "
                    + "RC=0.5 CJC=3.50E-12 FC=0.5 MJC=0.25 VJC=0.7 CJE=4.50E-12 MJE=0.33 VJE=0.75 TF=2.80E-10 ITF=0.4 VTF=2 XTF=10 RE=1 TR=8.00E-07",
            "q2219", "Is=14.34f Xti=3 Eg=1.11 Vaf=74.03 Bf=255.9 Ne=1.307 Ise=14.34f Ikf=.2847 Xtb=1.5 Br=6.092 Nc=2 Isc=0 Ikr=0 Rc=1 "
                    + "Cjc=7.306p Mjc=.3416 Vjc=.75 Fc=.5 Cje=22.01p Mje=.377 Vje=.75 Tr=46.91n Tf=411.1p Itf=.6 Vtf=1.7 Xtf=3 Rb=10",
            "q3055", "Bf=73 Br=2.66 Rb=.81 Rc=.0856 Re=.000856 CJC=1000P PC=.75 MC=.33 Tr=.5703U Is=2.37E-8 CJE=415P PE=.75 ME=.5 TF=99.52N NE=1.26 IK=1",
            "tip32", "IS=1.8111E-12 BF=526.98 VAF=100 IKF=.95034 ISE=68.670E-12 NE=1.5279 BR=1.1294 VAR=100 IKR=.15869 ISC=409.26E-9 "
                    + "NC=2.4218 NK=.67037 RB=1.1330 RC=.10309 CJE=127.09E-12 VJE=.61862 MJE=.38312 CJC=73.799E-12 VJC=.35 MJC=.34523 "
                    + "TF=32.165E-9 XTF=4.4358 VTF=13.187 ITF=16.008 TR=10.000E-9");

    private static void near(Complex expected, Complex actual) {
        assertTrue(expected.subtract(actual).abs() <= 1e-3 * expected.abs(), expected + " " + actual);
    }

    /** @return the last current that the source supplies, which is the current into the transistor terminal */
    private static Complex sourceCurrent(AcResult result, String source) {
        return result.currents().stream().filter(trace -> trace.instance().equals(source))
                .findFirst().orElseThrow().currentA().getLast().scale(-1);
    }

    private static Complex output(AcResult result) {
        return result.groups().stream().filter(trace -> trace.members().contains(new AcResult.Member("Q1", 1)))
                .findFirst().orElseThrow().voltageV().getFirst();
    }
}
