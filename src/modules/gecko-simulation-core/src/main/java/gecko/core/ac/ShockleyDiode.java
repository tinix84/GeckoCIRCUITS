package gecko.core.ac;

/** Evaluation of a Shockley junction at the nominal LTspice temperature of 27 °C. */
public record ShockleyDiode(double saturationCurrent, double emissionCoefficient, double resistance, double transitTime,
                     double junctionCapacitance, double junctionPotential, double gradingCoefficient,
                     double breakdownVoltage, double breakdownCurrent, double gmin,
                     double kneeCurrent, double recombinationCurrent, double recombinationCoefficient,
                     double breakdownCoefficient, double lowBreakdownCurrent, double lowBreakdownCoefficient) implements BiasDiode {
    ShockleyDiode(double saturationCurrent, double emissionCoefficient, double resistance, double transitTime) {
        this(saturationCurrent, emissionCoefficient, resistance, transitTime, 0, 1, 0.5, Double.POSITIVE_INFINITY, 1e-10, GMIN,
                Double.POSITIVE_INFINITY, 0, 2, 1, 0, 1);
    }
    private static final double THERMAL_VOLTAGE = 1.380649e-23 * 300.15 / 1.602176634e-19;
    static final double GMIN = 1e-12; // S, the LTspice default

    public ShockleyDiode {
        if (!(saturationCurrent > 0 && Double.isFinite(saturationCurrent)
                && emissionCoefficient * THERMAL_VOLTAGE > 0 && Double.isFinite(emissionCoefficient)
                && resistance >= 0 && Double.isFinite(resistance)
                && transitTime >= 0 && Double.isFinite(transitTime)
                && junctionCapacitance >= 0 && Double.isFinite(junctionCapacitance)
                && junctionPotential > 0 && Double.isFinite(junctionPotential)
                && gradingCoefficient >= 0 && gradingCoefficient <= 1
                && breakdownVoltage > 0 && breakdownCurrent > 0 && Double.isFinite(breakdownCurrent)
                && gmin >= 0 && Double.isFinite(gmin) && kneeCurrent > 0
                && recombinationCurrent >= 0 && Double.isFinite(recombinationCurrent)
                && recombinationCoefficient > 0 && Double.isFinite(recombinationCoefficient)
                && breakdownCoefficient > 0 && Double.isFinite(breakdownCoefficient)
                && lowBreakdownCurrent >= 0 && Double.isFinite(lowBreakdownCurrent)
                && lowBreakdownCoefficient > 0 && Double.isFinite(lowBreakdownCoefficient))) {
            throw new IllegalArgumentException("Require finite exponential diode parameters with positive Is and N.");
        }
    }

    record Point(double current, double junctionConductance, double seriesResistance, double chargeSlope, double gmin)
            implements BiasDiode.Point {
        @Override public double conductance() {
            double slope = junctionConductance + gmin;
            return slope / (1 + seriesResistance * slope);
        }

        @Override public Complex admittance(Complex s) {
            var junction = new Complex(junctionConductance + gmin, 0).add(s.scale(chargeSlope));
            return junction.divide(Complex.ONE.add(junction.scale(seriesResistance)));
        }
    }

    @Override public Point at(double voltage) {
        double scale = emissionCoefficient * THERMAL_VOLTAGE;
        double junctionVoltage = voltage;
        if (resistance > 0 && voltage != 0) {
            // The residual is monotonic. The series drop puts the junction between zero and the terminal voltage.
            double low = Math.min(voltage, 0);
            double high = Math.max(voltage, 0);
            for (int i = 0; i < 96; i++) {
                junctionVoltage = low + (high - low) / 2;
                if (junctionVoltage == low || junctionVoltage == high) break;
                double error = Math.fma(resistance, current(junctionVoltage, scale), junctionVoltage) - voltage;
                if (error == 0) break;
                if (error > 0) high = junctionVoltage;
                else low = junctionVoltage;
            }
        }
        double current = current(junctionVoltage, scale);
        double conductance = conductance(junctionVoltage, scale);
        if (!Double.isFinite(current) || !Double.isFinite(conductance)) {
            throw new IllegalArgumentException("The exponential diode trial exceeds the numerical range.");
        }
        double capacitance = depletion(junctionCapacitance, junctionVoltage, junctionPotential, gradingCoefficient);
        return new Point(current, conductance, resistance, transitTime * conductance + capacitance, gmin);
    }

    /**
     * LTspice conducts Ibv exp(-(V + BV) / Vt) in breakdown (Nbv = 1). This law omits it, so it is valid only while
     * that conductance stays below 1e-6 of Gmin. The terminal voltage bounds the junction's reverse voltage.
     */
    boolean breaksDown(double voltage) {
        return breakdownCurrent / THERMAL_VOLTAGE * Math.exp(-(voltage + breakdownVoltage) / THERMAL_VOLTAGE) > 1e-6 * gmin;
    }

    @Override public boolean forward(double voltage) { return voltage > 0; }

    @Override public void checkBias(double voltage, String instance) {
        if (breaksDown(voltage)) {
            throw new IllegalArgumentException("The exponential diode " + instance
                    + " reaches reverse breakdown at its DC bias, which the AC law does not model.");
        }
    }

    static double depletion(double capacitance, double voltage, double potential, double exponent) {
        if (capacitance == 0) return 0;
        double normalized = voltage / potential;
        if (normalized < 0.5) return capacitance / Math.pow(1 - normalized, exponent);
        return capacitance * (0.5 + (normalized - 0.5) * exponent) / Math.pow(0.5, 1 + exponent);
    }

    /** Terminal current and charge for the linearization of one transient trial. */
    public record TransientPoint(double current, double conductance, double junctionVoltage,
                                 double charge, double chargeCurrent) { }

    /**
     * Evaluate a series resistor and a junction with a Backward Euler or trapezoidal charge history. The static law
     * and the charge are those of {@link #at}, and the transient law also conducts in reverse breakdown.
     */
    public TransientPoint transientAt(double terminalVoltage, double historyWeight, double oldCharge, double oldChargeCurrent) {
        double scale = emissionCoefficient * THERMAL_VOLTAGE;
        double history = Math.fma(historyWeight, oldCharge, oldChargeCurrent);
        double junction = terminalVoltage;
        if (resistance > 0) {
            // Without junction current or charge, this expression bounds the junction on the far side of zero.
            double bound = Math.fma(resistance, history, terminalVoltage) / (1 + resistance * gmin);
            double low = Math.min(0, bound), high = Math.max(0, bound), change = high - low;
            junction = low + change / 2;
            for (int i = 0; i < 200; i++) {
                double residual = Math.fma(resistance, transientCurrent(junction, scale) + historyWeight * charge(junction, scale)
                        - history, junction) - terminalVoltage;
                if (residual == 0) break;
                // Only a forward current overflows to a value that is not a number.
                if (residual < 0) low = junction;
                else high = junction;
                double next = junction - residual / Math.fma(resistance, transientSlope(junction, scale, historyWeight), 1);
                if (!(next > low && next < high) || Math.abs(next - junction) > change / 2) next = low + (high - low) / 2;
                change = Math.abs(next - junction);
                junction = next;
                if (change <= Math.ulp(junction) || next == low || next == high) break;
            }
        }
        double charge = charge(junction, scale);
        double chargeCurrent = Math.fma(historyWeight, charge - oldCharge, -oldChargeCurrent);
        double current = transientCurrent(junction, scale) + chargeCurrent;
        double tangent = transientSlope(junction, scale, historyWeight);
        double conductance = tangent / Math.fma(resistance, tangent, 1);
        if (!(Double.isFinite(current) && Double.isFinite(conductance) && Double.isFinite(charge)
                && Double.isFinite(chargeCurrent))) {
            throw new IllegalArgumentException("The transient exponential diode trial exceeds the numerical range.");
        }
        return new TransientPoint(current, conductance, junction, charge, chargeCurrent);
    }

    private double transientCurrent(double voltage, double scale) {
        return current(voltage, scale) - breakdown(voltage, breakdownCurrent, breakdownCoefficient)
                - breakdown(voltage, lowBreakdownCurrent, lowBreakdownCoefficient);
    }

    private double transientSlope(double voltage, double scale, double historyWeight) {
        double conductance = conductance(voltage, scale);
        double capacitance = depletion(junctionCapacitance, voltage, junctionPotential, gradingCoefficient);
        return conductance + gmin
                + breakdown(voltage, breakdownCurrent, breakdownCoefficient) / (breakdownCoefficient * THERMAL_VOLTAGE)
                + breakdown(voltage, lowBreakdownCurrent, lowBreakdownCoefficient) / (lowBreakdownCoefficient * THERMAL_VOLTAGE)
                + historyWeight * Math.fma(transitTime, conductance, capacitance);
    }

    /** The magnitude of one reverse breakdown current: Ibv with Nbv, or Ibvl with Nbvl. */
    private double breakdown(double voltage, double current, double coefficient) {
        return Double.isInfinite(breakdownVoltage) || current == 0 ? 0
                : current * Math.exp(-(voltage + breakdownVoltage) / (coefficient * THERMAL_VOLTAGE));
    }

    /** The diffusion charge and the depletion charge. Their slope is the charge slope of {@link #at}. */
    private double charge(double voltage, double scale) {
        double diffusion = transitTime == 0 ? 0 : transitTime * transport(voltage, scale);
        if (junctionCapacitance == 0) return diffusion;
        double normalized = Math.min(voltage / junctionPotential, 0.5), rest = 1 - gradingCoefficient;
        double depletion = rest == 0 ? -Math.log1p(-normalized) : -Math.expm1(rest * Math.log1p(-normalized)) / rest;
        double excess = voltage / junctionPotential - 0.5;
        if (excess > 0) depletion += excess * (0.5 + excess * gradingCoefficient / 2) / Math.pow(0.5, 1 + gradingCoefficient);
        return Math.fma(junctionCapacitance * junctionPotential, depletion, diffusion);
    }

    private double current(double voltage, double scale) {
        return transport(voltage, scale) + gmin * voltage;
    }

    /** The diffusion current and the recombination current. */
    private double transport(double voltage, double scale) {
        double diffusion = saturationCurrent * Math.expm1(voltage / scale);
        double transport = diffusion * knee(diffusion);
        return recombinationCurrent == 0 ? transport : transport + recombinationCurrent
                * Math.expm1(voltage / recombinationScale()) * Math.pow(generation(voltage), gradingCoefficient / 2);
    }

    /** The slope of {@link #current} without Gmin. */
    private double conductance(double voltage, double scale) {
        double diffusion = saturationCurrent * Math.expm1(voltage / scale);
        double slope = saturationCurrent * Math.exp(voltage / scale) / scale;
        if (diffusion > 0 && kneeCurrent < Double.POSITIVE_INFINITY) slope *= knee(diffusion) * (1 - diffusion / (kneeCurrent + diffusion) / 2);
        if (recombinationCurrent == 0) return slope;
        double generation = generation(voltage), factor = Math.pow(generation, gradingCoefficient / 2);
        return slope + recombinationCurrent * factor * (Math.exp(voltage / recombinationScale()) / recombinationScale()
                - Math.expm1(voltage / recombinationScale()) * gradingCoefficient * (1 - voltage / junctionPotential)
                / junctionPotential / generation);
    }

    /** The PSpice high-injection factor of the forward diffusion current. */
    private double knee(double diffusion) {
        return diffusion > 0 && kneeCurrent < Double.POSITIVE_INFINITY ? 1 / Math.sqrt(1 + diffusion / kneeCurrent) : 1;
    }

    private double recombinationScale() { return recombinationCoefficient * THERMAL_VOLTAGE; }

    /** The PSpice width term of the space charge that generates the recombination current. */
    private double generation(double voltage) {
        double width = 1 - voltage / junctionPotential;
        return width * width + 0.005;
    }
}
