// SPIKE ONLY. Runs the WASM build in Node and compares result files with the Golden references.
// Node 24 needs the flag --experimental-wasm-exnref for the TeaVM 0.17.0 module.
//   node spike.cjs run <wasmDir> <ipesDir> <goldenDir> <outFile> <repeats> [nameFilter]
//   node spike.cjs probe <wasmDir>
//   node spike.cjs compare <goldenDir> <resultFile> [<otherResultFile>]
const fs = require("fs");
const path = require("path");

function goldens(goldenDir) {
  return fs.readdirSync(goldenDir).filter(f => f.endsWith(".golden.csv")).sort().map(file => {
    const lines = fs.readFileSync(path.join(goldenDir, file), "utf8").split("\n").map(l => l.trim());
    const params = lines.find(l => l.startsWith("# tEnd=")).split(/\s+/);
    const rows = lines.filter(l => l && !l.startsWith("#") && !l.startsWith("scope_name,")).map(l => l.split(","));
    return { name: file.replace(".golden.csv", ""), tEnd: Number(params[1].slice(5)), dt: Number(params[2].slice(3)), rows };
  });
}

async function run(wasmDir, ipesDir, goldenDir, outFile, repeats, nameFilter) {
  const t0 = performance.now();
  require(path.resolve(wasmDir, "classes.wasm-runtime.js"));
  const teavm = await TeaVM.wasmGC.load(path.resolve(wasmDir, "classes.wasm"), { nodejs: true });
  const loadMs = performance.now() - t0;
  let out = `# node=${process.version} loadMs=${loadMs} processMsAtLoadStart=${t0}\n`;
  for (const golden of goldens(goldenDir)) {
    if (nameFilter && !golden.name.includes(nameFilter)) continue;
    const bytes = new Int8Array(fs.readFileSync(path.join(ipesDir, golden.name + ".ipes")));
    for (let repeat = 0; repeat < Number(repeats); repeat++) {
      const before = performance.now();
      const result = teavm.exports.run(bytes, golden.name, golden.tEnd, golden.dt);
      out += `## ${golden.name} ${repeat} wallMs=${performance.now() - before} sinceMainMs=${performance.now()}\n${result}`;
    }
  }
  const memory = process.memoryUsage();
  out += `# rssMiB=${memory.rss / 1048576} heapUsedMiB=${memory.heapUsed / 1048576} externalMiB=${memory.external / 1048576}\n`;
  fs.writeFileSync(outFile, out);
}

// Returns Map(circuit -> list of repeats {times, hash, channels Map("scope,port" -> double[]), error}).
function readResults(file) {
  const results = new Map();
  let current = null;
  for (const line of fs.readFileSync(file, "utf8").split("\n")) {
    if (line.startsWith("## ")) {
      const [, name] = line.split(" ");
      current = { times: {}, channels: new Map(), wallMs: Number(/wallMs=(\S+)/.exec(line)[1]) };
      if (!results.has(name)) results.set(name, []);
      results.get(name).push(current);
    } else if (line.startsWith("T ")) {
      for (const pair of line.slice(2).split(" ")) current.times[pair.split("=")[0]] = pair.split("=")[1];
    } else if (line.startsWith("H ")) {
      current.hash = line.slice(2);
    } else if (line.startsWith("C ")) {
      const parts = line.slice(2).split(",");
      const view = new DataView(new ArrayBuffer(8));
      current.channels.set(parts[0] + "," + parts[1], parts.slice(2).map(hex => {
        view.setBigUint64(0, BigInt("0x" + hex));
        return view.getFloat64(0);
      }));
    } else if (line.startsWith("E ")) {
      current.error = line.slice(2);
    }
  }
  return results;
}

// The same rule as GoldenReferenceHelper.withinTolerance with 1 % and the floor 1e-10.
function within(expected, actual) {
  if (Number.isNaN(expected) && Number.isNaN(actual)) return true;
  if (Number.isNaN(expected) || Number.isNaN(actual)) return false;
  const diff = Math.abs(expected - actual);
  if (Math.abs(expected) < 1e-10) return diff < 1e-10;
  return diff / Math.abs(expected) <= 0.01;
}

const NAMES = ["avg", "rms", "thd", "min", "max", "ripple", "klirr", "shape", "peak_peak"];

function mismatches(golden, result) {
  if (!result) return ["no result"];
  if (result.error) return ["error: " + result.error];
  const found = [];
  for (const row of golden.rows) {
    const actual = result.channels.get(row[0] + "," + row[1]);
    // The desktop writes a row of zeros for a scope port with no signal. The core lists no channel for it.
    if (!actual && row.slice(2).every(v => Number(v) === 0)) continue;
    if (!actual) { found.push(`${row[0]} port ${row[1]}: no channel`); continue; }
    for (let i = 0; i < Math.min(row.length - 2, actual.length, NAMES.length); i++) {
      const expected = Number(row[i + 2]);
      if (!within(expected, actual[i])) found.push(`${row[0]} port ${row[1]} ${NAMES[i]}: golden=${expected} actual=${actual[i]}`);
    }
  }
  return found;
}

function compare(goldenDir, fileA, fileB) {
  const a = readResults(fileA);
  const b = fileB ? readResults(fileB) : null;
  let passA = 0, passB = 0, sameHash = 0;
  const min = (runs, key) => runs ? Math.min(...runs.map(r => Number(r.times[key]))) : NaN;
  for (const golden of goldens(goldenDir)) {
    const ra = a.get(golden.name), rb = b && b.get(golden.name);
    const ma = mismatches(golden, ra && ra[0]);
    if (ma.length === 0) passA++;
    let line = `${golden.name}: A ${ma.length === 0 ? "PASS" : "FAIL(" + ma.length + ")"} steps=${ra && ra[0].times.steps}`
      + ` A.run first=${ra && Number(ra[0].times.runMs).toFixed(1)} min=${min(ra, "runMs").toFixed(1)} ms`;
    if (b) {
      const mb = mismatches(golden, rb && rb[0]);
      if (mb.length === 0) passB++;
      const same = ra && rb && ra[0].hash && ra[0].hash === rb[0].hash;
      if (same) sameHash++;
      // Largest relative difference between A and B over each characteristic of each channel.
      let worst = 0;
      if (ra && rb) for (const [key, va] of ra[0].channels) {
        const vb = rb[0].channels.get(key) || [];
        va.forEach((x, i) => { const d = Math.abs(x - vb[i]) / Math.max(Math.abs(x), 1e-300); if (d > worst && x !== vb[i]) worst = d; });
      }
      line += ` | B ${mb.length === 0 ? "PASS" : "FAIL(" + mb.length + ")"} B.run first=${rb && Number(rb[0].times.runMs).toFixed(1)}`
        + ` min=${min(rb, "runMs").toFixed(1)} ms | hash ${same ? "SAME" : "DIFF"} worstRelDiff=${worst.toExponential(2)}`;
      if (process.env.VERBOSE) mb.forEach(m => console.log("   B " + m));
    }
    console.log(line);
    if (process.env.VERBOSE) ma.forEach(m => console.log("   A " + m));
  }
  console.log(`A pass ${passA}/21` + (b ? `, B pass ${passB}/21, same sample hash ${sameHash}/21` : ""));
}

const [mode, ...rest] = process.argv.slice(2);
if (mode === "probe") {
  require(path.resolve(rest[0], "classes.wasm-runtime.js"));
  TeaVM.wasmGC.load(path.resolve(rest[0], "classes.wasm"), { nodejs: true }).then(teavm => process.stdout.write(teavm.exports.mathProbe()));
} else if (mode === "run") run(...rest).catch(error => { console.error(error); process.exit(1); });
else compare(...rest);
