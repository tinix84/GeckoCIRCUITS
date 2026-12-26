package gecko.geckocircuits.allg;

import gecko.core.ac.AcInputOrigin;
import gecko.core.io.importer.ImportChoices;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import java.awt.Component;
import java.awt.GridLayout;
import java.io.File;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.stream.Collectors;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;

/** The options dialog of the LTspice import. Each dialog starts with all import choices off. */
record LtspiceImportOptions(AcInputOrigin origin, ImportChoices choices) {
    private static final String TESTED = "LTspice 26.1.1, Normal solver, 27 °C";
    // A schematic cannot use the Level 1 MOSFET law, so the dialog does not offer it.
    private static final Map<OptInLaw, String> LABELS = new EnumMap<>(Map.of(
            OptInLaw.EXPONENTIAL_DIODES, "Exponential diodes",
            OptInLaw.BIPOLAR_TRANSISTORS, "Bipolar transistors (AC analysis, needs a model file)",
            OptInLaw.BEHAVIOURAL_SOURCES, "Behavioural sources"));

    /**
     * Returns the selected options, or null when the user cancels.
     * @throws IllegalArgumentException if the core refuses the combination
     */
    static LtspiceImportOptions ask(Component parent, File directory) {
        var profile = new JComboBox<>(new String[]{"Unselected", TESTED});
        var laws = new EnumMap<OptInLaw, JCheckBox>(OptInLaw.class);
        LABELS.forEach((law, label) -> laws.put(law, new JCheckBox(label)));
        var modelCards = new JTextField(30);
        var diodeLibrary = new JTextField(30);
        var bipolarLibrary = new JTextField(30);
        var panel = new JPanel(new GridLayout(0, 1, 0, 4));
        var profileLabel = new JLabel("Originating AC configuration");
        profileLabel.setLabelFor(profile);
        panel.add(profileLabel);
        panel.add(profile);
        laws.values().forEach(panel::add);
        addFile(panel, "Bipolar model card file (optional)", modelCards, directory);
        addFile(panel, "Diode model library (optional)", diodeLibrary, directory);
        addFile(panel, "Bipolar model library (optional)", bipolarLibrary, directory);
        if (JOptionPane.showConfirmDialog(parent, panel, "LTspice import options",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return null;
        var selected = laws.entrySet().stream().filter(entry -> entry.getValue().isSelected())
                .map(Map.Entry::getKey).collect(Collectors.toSet());
        return new LtspiceImportOptions(TESTED.equals(profile.getSelectedItem())
                ? AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C : AcInputOrigin.UNSELECTED_ASC,
                new ImportChoices(selected, path(modelCards, directory), path(diodeLibrary, directory),
                        path(bipolarLibrary, directory)));
    }

    private static void addFile(JPanel panel, String label, JTextField field, File directory) {
        var browse = new JButton("Browse…");
        browse.getAccessibleContext().setAccessibleName("Browse: " + label);
        browse.addActionListener(event -> {
            var chooser = new JFileChooser(directory);
            chooser.setDialogTitle(label);
            if (chooser.showOpenDialog(panel) == JFileChooser.APPROVE_OPTION) field.setText(chooser.getSelectedFile().getPath());
        });
        var caption = new JLabel(label);
        caption.setLabelFor(field);
        panel.add(caption);
        var row = new JPanel(new java.awt.BorderLayout(4, 0));
        row.add(field);
        row.add(browse, java.awt.BorderLayout.EAST);
        panel.add(row);
    }

    /** A relative path starts at the folder of the schematic. */
    private static Path path(JTextField field, File directory) {
        return field.getText().isBlank() ? null : directory.toPath().resolve(field.getText().strip());
    }
}
