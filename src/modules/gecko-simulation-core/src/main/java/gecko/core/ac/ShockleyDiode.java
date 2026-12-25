package gecko.core.ac;

/** Evaluation of a Shockley junction at the nominal LTspice temperature of 27 °C. */
public record ShockleyDiode(double saturationCurrent, double emissionCoefficient, double resistance, double transitTime,
                     double junctionCapacitance, double junctionPotential, double gradingCoefficient,
                     double breakdownVoltage, double breakdownCurrent, double gmin) implements BiasDiode {
    ShockleyDiode(double saturationCurrent, double emissionCoefficient, double resistance, double transitTime) {
        this(saturationCurrent, emissionCoefficient, resistance, transitTime, 0, 1, 0.5, Double.POSITIVE_INFINITY, 1e-10, GMIN);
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
                && gmin >= 0 && Double.isFinite(gmin))) {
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
        double conductance = saturationCurrent * Math.exp(junctionVoltage / scale) / scale;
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

    /** Evaluate a series resistor and a junction with a Backward Euler or trapezoidal charge history. */
    public TransientPoint transientAt(double terminalVoltage, double historyWeight, double oldCharge, double oldChargeCurrent) {
        double scale = emissionCoefficient * THERMAL_VOLTAGE;
        double history = Math.fma(historyWeight, oldCharge, oldChargeCurrent);
        double transportScale = Math.fma(historyWeight, transitTime, 1);
        double junction = terminalVoltage;
        if (resistance > 0) {
            // With zero exponential current, this expression bounds the junction on the far side of zero.
            double bound = Math.fma(resistance, history, terminalVoltage) / (1 + resistance * gmin);
            double low = Math.min(0, bound), high = Math.max(0, bound);
            for (int i = 0; i < 96; i++) {
                junction = low + (high - low) / 2;
                if (junction == low || junction == high) break;
                double ampere = transportScale * saturationCurrent * Math.expm1(junction / scale) + gmin * junction - history;
                double residual = Math.fma(resistance, ampere, junction) - terminalVoltage;
                if (residual == 0) break;
                if (residual > 0) high = junction;
                else low = junction;
            }
        }
        double transport = saturationCurrent * Math.expm1(junction / scale);
        double charge = transitTime * transport;
        double chargeCurrent = Math.fma(historyWeight, charge - oldCharge, -oldChargeCurrent);
        double current = transport + gmin * junction + chargeCurrent;
        double tangent = transportScale * saturationCurrent * Math.exp(junction / scale) / scale + gmin;
        double conductance = tangent / Math.fma(resistance, tangent, 1);
        if (!(Double.isFinite(current) && Double.isFinite(conductance) && Double.isFinite(charge)
                && Double.isFinite(chargeCurrent))) {
            throw new IllegalArgumentException("The transient exponential diode trial exceeds the numerical range.");
        }
        return new TransientPoint(current, conductance, junction, charge, chargeCurrent);
    }

    private double current(double voltage, double scale) {
        return saturationCurrent * Math.expm1(voltage / scale) + gmin * voltage;
    }
}
