/*  This file is part of GeckoCIRCUITS. Copyright (C) ETH Zurich, Gecko-Simulations AG
 *
 *  GeckoCIRCUITS is free software: you can redistribute it and/or modify it under
 *  the terms of the GNU General Public License as published by the Free Software
 *  Foundation, either version 3 of the License, or (at your option) any later version.
 *
 *  GeckoCIRCUITS is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 *  without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR
 *  PURPOSE.  See the GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License along with
 *  GeckoCIRCUITS.  If not, see <http://www.gnu.org/licenses/>.
 */
package gecko.geckocircuits.circuit;

import gecko.core.io.RunSettings;
import gecko.geckocircuits.allg.SolverType;
import gecko.modelviewcontrol.ModelMVC;

public class SolverSettings {

    public ModelMVC<SolverType> SOLVER_TYPE =
            new ModelMVC<SolverType>(SolverType.SOLVER_BE, "solver");
    public final ModelMVC<Double> _T_pre = new ModelMVC<Double>(-100e-3, "pre-calculation time");
    public final ModelMVC<Double> _dt_pre = new ModelMVC<Double>(100e-9, "pre-calculation stepwidth");

    public final ModelMVC<Double> dt = new ModelMVC<Double>(0.1e-6, "simulation stepwidth dt");
    public final ModelMVC<Double> _tDURATION = new ModelMVC<Double>(20e-3, "simulation time");
    public final ModelMVC<Double> outputStartTime = new ModelMVC<>(0.0, "output start time");
    public final ModelMVC<Boolean> transientUic = new ModelMVC<>(false, "transient use initial conditions");
    public final ModelMVC<Double> _tPAUSE = new ModelMVC<Double>(-1.0, "simulation pause time");

    public double _dt_ALT;  // Merken der alten Werten nach einer Aenderung in 'DialogSimParameter'
    // flag used for solver start
    public boolean inPreCalculationMode = false;

    /** Returns the values that a Circuit file stores. */
    public RunSettings toRunSettings() {
        return new RunSettings(_tDURATION.getValue(), outputStartTime.getValue(), transientUic.getValue(), dt.getValue(),
                _tPAUSE.getValue(), _T_pre.getValue(), _dt_pre.getValue(), SOLVER_TYPE.getValue().toCore());
    }

    /** Replaces the values with those of a Circuit file. The change has no undo step. */
    public void apply(RunSettings saved) {
        _tDURATION.setValueWithoutUndo(saved.duration());
        outputStartTime.setValueWithoutUndo(saved.outputStartTime());
        transientUic.setValueWithoutUndo(saved.transientUic());
        dt.setValueWithoutUndo(saved.timeStep());
        _tPAUSE.setValueWithoutUndo(saved.pauseTime());
        _T_pre.setValueWithoutUndo(saved.preSimulationTime());
        _dt_pre.setValueWithoutUndo(saved.preSimulationTimeStep());
        SOLVER_TYPE.setValueWithoutUndo(SolverType.getFromOldGeckoIndex(saved.solver().getOldGeckoIndex()));
    }
}
