package gecko.core.ac;

/** A diode law that the nonlinear DC bias solve evaluates at a trial voltage. */
interface BiasDiode {
    /** The current and the slope at one voltage. The slope is also the small-signal law. */
    interface Point {
        double current();
        double conductance();
        Complex admittance(Complex s);
    }

    Point at(double voltage);

    boolean forward(double voltage);

    /** @throws IllegalArgumentException if the AC law is not valid at the solved bias */
    void checkBias(double voltage, String instance);
}
