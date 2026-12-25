package gecko.core.io.importer;

import gecko.core.ac.AcInputOrigin;
import gecko.core.io.CircuitFileWriter;
import gecko.core.io.CircuitModel;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;
import java.util.stream.Collectors;

/** Command-line circuit conversion. Diagnostics use one structured JSON object per line. */
public final class Main {
    private Main() { }

    public static void main(String[] args) { System.exit(run(args, System.out, System.err)); }

    /** Returns zero for a complete import, two for a partial import, or one for an input/output error. */
    public static int run(String[] args, PrintStream output, PrintStream errors) {
        var laws = EnumSet.noneOf(OptInLaw.class);
        int length = args.length;
        while (length > 2) {
            var law = OptInLaw.find(args[length - 1]);
            if (law.isEmpty()) break;
            laws.add(law.get());
            length--;
        }
        if (length != args.length) args = Arrays.copyOf(args, length);
        boolean ascOptions = args.length >= 4 && args.length % 2 == 0 && args[2].equals("--symbols")
                && args[0].toLowerCase(Locale.ROOT).endsWith(".asc");
        if (args.length != 2 && !ascOptions) {
            errors.println("Usage: gecko.core.io.importer.Main <input.cir|input.asc|input.plecs> <output.ipes>"
                    + " [--symbols <stock-symbol-directory> [--source-root <source-directory>]... [--profile <id>]"
                    + " [--model-cards <file>] [--diode-library <file>] [--bipolar-library <file>]]"
                    + Arrays.stream(OptInLaw.values()).map(law -> " [" + law.flag() + "]").collect(Collectors.joining()));
            return 1;
        }
        try {
            Path input = Path.of(args[0]);
            String inputName = input.toString();
            String lowerName = inputName.toLowerCase(Locale.ROOT);
            CircuitModel model;
            if (lowerName.endsWith(".asc")) {
                var sourceRoots = new java.util.ArrayList<Path>();
                Path modelCards = null;
                Path diodeLibrary = null;
                Path bipolarLibrary = null;
                AcInputOrigin origin = AcInputOrigin.UNSELECTED_ASC;
                for (int i = 4; i < args.length; i += 2) {
                    switch (args[i]) {
                        case "--source-root" -> sourceRoots.add(Path.of(args[i + 1]));
                        case "--model-cards" -> {
                            if (modelCards != null) throw new IllegalArgumentException("Select one semiconductor model file.");
                            modelCards = Path.of(args[i + 1]);
                        }
                        case "--diode-library" -> {
                            if (diodeLibrary != null) throw new IllegalArgumentException("Select one diode model library.");
                            diodeLibrary = Path.of(args[i + 1]);
                        }
                        case "--bipolar-library" -> {
                            if (bipolarLibrary != null) throw new IllegalArgumentException("Select one bipolar model library.");
                            bipolarLibrary = Path.of(args[i + 1]);
                        }
                        case "--profile" -> {
                            if (origin.tested()) throw new IllegalArgumentException("Select one ASC import profile.");
                            origin = AcInputOrigin.selectProfile(args[i + 1]);
                        }
                        default -> throw new IllegalArgumentException("Unknown import option " + args[i]);
                    }
                }
                var importer = new LtspiceImporter(new ImportChoices(laws, modelCards, diodeLibrary, bipolarLibrary));
                model = args.length == 2 ? importer.convert(input)
                        : importer.convert(input, Path.of(args[3]), sourceRoots, origin);
            } else {
                String source = Files.readString(input, StandardCharsets.UTF_8);
                var choices = new ImportChoices(laws, null, null);
                if (!lowerName.endsWith(".cir")) choices.refuseTransistors();
                if (lowerName.endsWith(".plecs")) {
                    model = new PlecsImporter().convert(source, inputName);
                    choices.requireUse(model);
                } else {
                    model = new SpiceImporter(choices).convert(source, inputName);
                }
            }
            new CircuitFileWriter().write(model, Path.of(args[1]));
            for (var issue : model.getImportIssues()) output.println("{\"code\":" + json(issue.code())
                    + ",\"domain\":" + json(issue.domain()) + ",\"component\":" + json(issue.component())
                    + ",\"message\":" + json(issue.message()) + ",\"sourceLocation\":" + json(issue.sourceLocation())
                    + ",\"unsupported\":" + issue.unsupported() + ",\"parameterPath\":" + json(issue.parameterPath()) + "}");
            return model.getImportIssues().stream().allMatch(gecko.core.io.ImportIssue::note) ? 0 : 2;
        } catch (IOException | IllegalArgumentException | ArithmeticException error) {
            errors.println("{\"code\":\"CONVERSION_FAILED\",\"message\":" + json(error.getMessage()) + "}");
            return 1;
        }
    }

    public static String json(String value) {
        if (value == null) return "null";
        var result = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') result.append('\\').append(c);
            else if (c < 32) result.append(String.format("\\u%04x", (int) c));
            else result.append(c);
        }
        return result.append('"').toString();
    }
}
