package gecko.core.io.importer;

import gecko.core.io.SpicePorts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A SPICE subcircuit of a library, written as an LTspice sheet. Each element becomes its stock symbol, with a flag on
 * each pin. The import then has one path for a child sheet and for a library subcircuit.
 */
record SubcircuitSheet(String name, List<String> formals, String schematic) {
    /** A constant substrate capacitance. A card with Mjs keeps its parameters, thus the transistor law refuses it. */
    private static final Pattern SUBSTRATE = Pattern.compile("(?i)\\bCjs\\s*=\\s*([^\\s)]+)(?!.*\\bMjs\\b)(?<!\\bMjs\\b.{0,999})");
    private static final Pattern NODE = Pattern.compile("[A-Za-z0-9_.$:+#-]+");

    /** Reads the statements of a library. A comment is not a statement, and a + continues a statement. */
    private static List<String> statements(String library) {
        var result = new ArrayList<String>();
        for (String raw : library.split("\\R")) {
            String text = raw.split(";", 2)[0].strip().replace('μ', 'µ');
            if (text.isEmpty() || text.startsWith("*")) continue;
            if (text.startsWith("+") && !result.isEmpty()) result.add(result.removeLast() + " " + text.substring(1).strip());
            else result.add(text);
        }
        return result;
    }

    /** Reads the subcircuits that the library defines. A library with a statement outside a subcircuit is refused. */
    static List<String> names(String library) {
        var names = new ArrayList<String>();
        boolean inside = false;
        for (String statement : statements(library)) {
            String word = statement.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
            if (word.equals(".subckt")) {
                if (inside) throw new IllegalArgumentException("A subcircuit in a subcircuit is unsupported.");
                String[] fields = statement.split("\\s+");
                if (fields.length < 3) throw new IllegalArgumentException("Require a subcircuit name and its nodes.");
                names.add(fields[1].toLowerCase(Locale.ROOT));
                inside = true;
            } else if (word.equals(".ends")) {
                inside = false;
            } else if (!inside && !word.equals(".end")) {
                throw new IllegalArgumentException("A library statement outside a subcircuit is unsupported: " + statement);
            }
        }
        return names;
    }

    static SubcircuitSheet read(String library, String name) {
        List<String> formals = null;
        var statements = statements(library);
        var sheet = new StringBuilder("Version 4\nSHEET 1 880 680\n");
        int place = 0;
        for (String statement : statements) {
            String[] fields = statement.split("\\s+");
            String word = fields[0].toLowerCase(Locale.ROOT);
            if (formals == null) {
                if (word.equals(".subckt") && fields[1].equalsIgnoreCase(name)) {
                    formals = List.copyOf(Arrays.asList(fields).subList(2, fields.length));
                    if (!formals.stream().allMatch(node -> NODE.matcher(node).matches())) {
                        // ponytail: no default parameters. Write them as .param cards if a library needs them.
                        throw new IllegalArgumentException("Default parameters of a subcircuit are unsupported: " + statement);
                    }
                    // An expression can be the only reader of a node, thus each node has a flag of its own.
                    for (int i = 0; i < formals.size(); i++) {
                        sheet.append("FLAG ").append(400 * i).append(" -400 ").append(formals.get(i)).append('\n');
                    }
                }
                continue;
            }
            if (word.equals(".ends")) return new SubcircuitSheet(name, formals, sheet.toString());
            place += 400;
            if (word.startsWith(".")) {
                // A transistor writes its substrate capacitance as a capacitor.
                sheet.append("TEXT ").append(place).append(" 0 Left 2 !")
                        .append(word.equals(".model") ? SUBSTRATE.matcher(statement).replaceFirst("") : statement).append('\n');
            } else if (word.startsWith("q")) {
                transistor(sheet, place, statement, statements);
            } else {
                element(sheet, place, statement);
            }
        }
        throw new IllegalArgumentException("Require a complete subcircuit " + name + ".");
    }

    /** Writes a transistor. Its optional substrate node is in brackets, and the default is ground. */
    private static void transistor(StringBuilder sheet, int place, String statement, List<String> statements) {
        var fields = new ArrayList<>(List.of(statement.split("\\s+")));
        String substrate = fields.size() > 4 && fields.get(4).matches("\\[.+]") ? fields.remove(4).replaceAll("[\\[\\]]", "") : "0";
        if (fields.size() != 5 || !fields.subList(1, 4).stream().allMatch(node -> NODE.matcher(node).matches())
                || !NODE.matcher(substrate).matches()) {
            throw new IllegalArgumentException("Unsupported subcircuit element: " + statement);
        }
        // ponytail: the first card with this name in the library. Limit it to the subcircuit if a library repeats a name.
        String card = statements.stream().filter(line -> line.matches("(?i)\\.model\\s+" + Pattern.quote(fields.get(4))
                + "\\s+(NPN|PNP)\\b.*")).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Require a local NPN or PNP model: " + statement));
        String symbol = card.split("[\\s(]+")[2].toLowerCase(Locale.ROOT);
        place(sheet, place, SpicePorts.BJT, symbol, fields.subList(0, 4), fields.get(4));
        var capacitance = SUBSTRATE.matcher(card);
        if (!capacitance.find()) return;
        // Without Mjs the capacitance is constant. LTspice puts its default Gmin across the junction.
        place(sheet, place + 200, SpicePorts.CAP, "cap", List.of("Cjs_" + fields.getFirst(), fields.get(1), substrate),
                capacitance.group(1) + " Rpar=1T");
    }

    private static void element(StringBuilder sheet, int place, String statement) {
        char letter = Character.toUpperCase(statement.charAt(0));
        int nodes = letter == 'E' || letter == 'G' ? 4 : 2;
        String[] fields = statement.split("\\s+", nodes + 2);
        if (fields.length < nodes + 2 || !Arrays.stream(fields, 1, nodes + 1).allMatch(node -> NODE.matcher(node).matches())) {
            throw new IllegalArgumentException("Unsupported subcircuit element: " + statement);
        }
        String value = fields[nodes + 1];
        String symbol = switch (letter) {
            case 'R' -> "res";
            case 'C' -> "cap";
            case 'L' -> "ind";
            case 'V' -> "voltage";
            case 'I' -> "current";
            case 'D' -> "diode";
            case 'E' -> "e";
            case 'G' -> "g";
            case 'F' -> "f";
            case 'H' -> "h";
            case 'B' -> value.matches("(?i)I\\s*=.*") ? "bi" : "bv";
            default -> throw new IllegalArgumentException("Unsupported subcircuit element: " + statement);
        };
        var type = switch (letter) {
            case 'B' -> symbol.equals("bi") ? SpicePorts.CURRENT : SpicePorts.VOLTAGE;
            case 'F' -> SpicePorts.CURRENT;
            case 'H' -> SpicePorts.VOLTAGE;
            default -> SpicePorts.valueOf(symbol.toUpperCase(Locale.ROOT));
        };
        place(sheet, place, type, symbol, Arrays.asList(fields).subList(0, nodes + 1), value);
    }

    /** Writes a symbol, and a flag with the node name on each pin. The first name is the instance name. */
    private static void place(StringBuilder sheet, int place, SpicePorts type, String symbol, List<String> names, String value) {
        var pins = LtspiceImporter.sourcePins(type, symbol);
        for (int i = 1; i < names.size(); i++) {
            sheet.append("FLAG ").append(place + pins.get(i - 1).x()).append(' ').append(400 + pins.get(i - 1).y())
                    .append(' ').append(names.get(i)).append('\n');
        }
        sheet.append("SYMBOL ").append(symbol).append(' ').append(place).append(" 400 R0\nSYMATTR InstName ").append(names.getFirst())
                .append("\nSYMATTR Value ").append(value).append('\n');
    }
}
