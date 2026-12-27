package gecko.core.simulation;

import java.nio.file.Files;
import java.nio.file.Path;

/** SPIKE ONLY. Runs WasmSpike.run on the JVM and writes the same result file as spike.cjs. */
public final class JvmSpike {
    private JvmSpike() { }

    /** Arguments: ipesDir goldenDir outFile repeats [nameFilter]. */
    public static void main(String[] args) throws Exception {
        long start = System.nanoTime();
        if (args[0].equals("probe")) {
            System.out.print(WasmSpike.mathProbe());
            return;
        }
        var out = new StringBuilder();
        try (var goldens = Files.list(Path.of(args[1]))) {
            for (Path golden : goldens.filter(path -> path.toString().endsWith(".golden.csv")).sorted().toList()) {
                String name = golden.getFileName().toString().replace(".golden.csv", "");
                if (args.length > 4 && !name.contains(args[4])) continue;
                String params = Files.readAllLines(golden).stream().filter(line -> line.startsWith("# tEnd=")).findFirst().orElseThrow();
                double tEnd = Double.parseDouble(params.split("\\s+")[1].substring(5));
                double dt = Double.parseDouble(params.split("\\s+")[2].substring(3));
                byte[] ipes = Files.readAllBytes(Path.of(args[0], name + ".ipes"));
                for (int repeat = 0; repeat < Integer.parseInt(args[3]); repeat++) {
                    long before = System.nanoTime();
                    String result = WasmSpike.run(ipes, name, tEnd, dt);
                    out.append("## ").append(name).append(' ').append(repeat)
                            .append(" wallMs=").append((System.nanoTime() - before) / 1e6)
                            .append(" sinceMainMs=").append((System.nanoTime() - start) / 1e6).append('\n').append(result);
                }
            }
        }
        Files.writeString(Path.of(args[2]), out);
    }
}
