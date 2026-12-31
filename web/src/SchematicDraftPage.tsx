import { useMemo, useRef, useState } from 'react';
import type { DragEvent, PointerEvent } from 'react';
import { Alert, Button, Chip, LinearProgress, MenuItem, Paper, Stack, TextField, Typography } from '@mui/material';
import { useNavigate } from 'react-router-dom';
import { api, requireData } from './api/client';
import type { components } from './api/schema';
import { errorMessage } from './errors';
import { ComponentSymbol, useCatalog, visibleTerminals } from './catalog';
import type { ComponentType } from './catalog';

type Request = components['schemas']['SchematicDraftRequest'];
type Part = NonNullable<Request['parts']>[number];
type Wire = NonNullable<Request['wires']>[number];
type Terminal = NonNullable<Wire['from']>;
type Kind = NonNullable<Part['kind']>;
type Point = [number, number];

// `symbol` is the prefix of an electrical type in the Component catalog.
// `ports` gives the catalog terminal of each draft port, if the draft contract has a different order.
const palette: Record<Kind, {
  label: string; prefix: string; value: number; unit: string; symbol: string; ports?: number[];
}> = {
  RESISTOR: { label: 'Resistor', prefix: 'R', value: 1000, unit: 'Resistance (Ω)', symbol: 'R' },
  INDUCTOR: { label: 'Inductor', prefix: 'L', value: 0.001, unit: 'Inductance (H)', symbol: 'L' },
  CAPACITOR: { label: 'Capacitor', prefix: 'C', value: 0.000001, unit: 'Capacitance (F)', symbol: 'C' },
  VOLTAGE_SOURCE: { label: 'Voltage source', prefix: 'V', value: 5, unit: 'Voltage (V)', symbol: 'U' },
  CURRENT_SOURCE: { label: 'Current source', prefix: 'I', value: 0.005, unit: 'Current (A)', symbol: 'I' },
  DIODE: { label: 'Diode', prefix: 'D', value: 0, unit: '', symbol: 'D' },
  SWITCH: { label: 'Switch', prefix: 'S', value: 1, unit: 'State (0 open, 1 closed)', symbol: 'S' },
  TRANSFORMER: {
    label: 'Transformer', prefix: 'T', value: 2, unit: 'Turns ratio', symbol: 'Trans', ports: [1, 0, 3, 2],
  },
  // The catalog has no ground. All grounds are one net, as for a global terminal.
  GROUND: { label: 'Ground', prefix: 'GND', value: 0, unit: '', symbol: 'CKT_GLOBAL' },
};

type Drawing = { type: ComponentType; ports: Point[] };
type Drawings = Record<Kind, Drawing>;

function drawingsFrom(catalog: ComponentType[]) {
  return Object.fromEntries(Object.entries(palette).map(([kind, { symbol, ports }]) => {
    const type = catalog.find(({ group, prefix }) => group === 'CIRCUIT' && prefix === symbol)!;
    const terminals = visibleTerminals(type).map(({ x, y }): Point => [x, y]);
    return [kind, { type, ports: ports?.map((terminal) => terminals[terminal]) ?? terminals }];
  })) as Drawings;
}

function portPoint(drawings: Drawings, part: Part, port: number): Point {
  const [dx, dy] = drawings[part.kind!].ports[port];
  return [(part.x ?? 0) + dx, (part.y ?? 0) + dy];
}

function wirePoints(drawings: Drawings, wire: Wire, parts: Map<string | undefined, Part>): Point[] {
  const first = parts.get(wire.from?.part);
  const second = parts.get(wire.to?.part);
  if (!first || !second || wire.from?.port === undefined || wire.to?.port === undefined) return [];
  const from = portPoint(drawings, first, wire.from.port);
  const to = portPoint(drawings, second, wire.to.port);
  return from[0] === to[0] || from[1] === to[1] ? [from, to] : [from, [to[0], from[1]], to];
}

function blockedLayout(drawings: Drawings, parts: Part[], wires: Wire[], byName: Map<string | undefined, Part>) {
  const key = (terminal?: Terminal) => terminal?.part + ':' + terminal?.port;
  const terminals = parts.flatMap((part) => drawings[part.kind!].ports.map((_, port) => ({ part: part.name, port })));
  const parents = new Map(terminals.map((terminal) => [key(terminal), key(terminal)]));
  function root(terminal: string): string {
    const parent = parents.get(terminal);
    return parent === undefined || parent === terminal ? terminal : root(parent);
  }
  for (const wire of wires) parents.set(root(key(wire.from)), root(key(wire.to)));
  const ground = new Set(parts.filter((part) => part.kind === 'GROUND')
    .map((part) => root(key({ part: part.name, port: 0 }))));
  const layout = new Map<string, string>();
  function conflicts(point: Point, terminal: Terminal | undefined) {
    const group = root(key(terminal));
    const node = ground.has(group) ? 'ground' : group;
    const position = point.join(',');
    const previous = layout.get(position);
    if (previous !== undefined && previous !== node) return true;
    layout.set(position, node);
    return false;
  }
  return terminals.some((terminal) => conflicts(portPoint(drawings, byName.get(terminal.part)!, terminal.port), terminal))
    || wires.some((wire) => wirePoints(drawings, wire, byName).some((point) => conflicts(point, wire.from)));
}

const layoutError = 'Wires or terminals on different nets share a grid point. Move a part or connect in the opposite order.';

function sameTerminal(first: Terminal | undefined, second: Terminal | undefined) {
  return Boolean(first && second && first.part === second.part && first.port === second.port);
}

const maxX = 44;
const maxY = 28;

export function SchematicDraftPage() {
  const { catalog, error } = useCatalog();
  if (error) return <Alert severity="error">{error}</Alert>;
  if (!catalog) return <LinearProgress aria-label="Loading component symbols" />;
  return <DraftEditor catalog={catalog} />;
}

function DraftEditor({ catalog }: { catalog: ComponentType[] }) {
  const drawings = useMemo(() => drawingsFrom(catalog), [catalog]);
  const [parts, setParts] = useState<Part[]>([]);
  const [wires, setWires] = useState<Wire[]>([]);
  const [kind, setKind] = useState<Kind>();
  const [selected, setSelected] = useState('');
  const [terminal, setTerminal] = useState<Terminal>();
  const [filename, setFilename] = useState('schematic.ipes');
  const [duration, setDuration] = useState('0.005');
  const [step, setStep] = useState('0.000001');
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const board = useRef<SVGSVGElement>(null);
  const moving = useRef<{ name: string; start: Point; position: Point }>();
  const partIndex = useRef(0);
  const navigate = useNavigate();

  const activePart = parts.find(({ name }) => name === selected);
  const byName = new Map(parts.map((part) => [part.name, part]));
  const layoutBlocked = blockedLayout(drawings, parts, wires, byName);

  function coordinates(clientX: number, clientY: number): Point {
    const matrix = board.current?.getScreenCTM();
    if (!matrix) return [2, 3];
    const { x, y } = new DOMPoint(clientX, clientY).matrixTransform(matrix.inverse());
    return [Math.round(x), Math.round(y)];
  }

  function stayInGrid([x, y]: Point): Point {
    return [Math.max(2, Math.min(maxX - 2, x)), Math.max(3, Math.min(maxY - 3, y))];
  }

  function place(partKind: Kind, point: Point) {
    if (parts.length >= 64) return;
    const [x, y] = stayInGrid(point);
    const item = palette[partKind];
    const name = item.prefix + (++partIndex.current);
    setParts((current) => [...current, { kind: partKind, name, x, y, value: item.value }]);
    setSelected(name);
    setKind(undefined);
    setTerminal(undefined);
  }

  function drop(event: DragEvent<SVGSVGElement>) {
    event.preventDefault();
    if (saving) return;
    const value = event.dataTransfer.getData('application/x-gecko-part');
    if (Object.hasOwn(palette, value)) place(value as Kind, coordinates(event.clientX, event.clientY));
  }

  function connect(next: Terminal) {
    if (saving) return;
    setKind(undefined);
    if (!terminal) {
      setTerminal(next);
    } else if (sameTerminal(terminal, next)) {
      setTerminal(undefined);
    } else {
      const duplicate = wires.some(({ from, to }) =>
        (sameTerminal(from, terminal) && sameTerminal(to, next)) ||
        (sameTerminal(from, next) && sameTerminal(to, terminal)),
      );
      if (!duplicate && wires.length < 256) {
        const updated = [...wires, { from: terminal, to: next }];
        if (blockedLayout(drawings, parts, updated, byName)) setError(layoutError);
        else {
          setError('');
          setWires(updated);
        }
      }
      setTerminal(undefined);
    }
  }

  function movePart(event: PointerEvent<SVGSVGElement>) {
    if (!moving.current || saving) return;
    const { start, position, name } = moving.current;
    const [x, y] = coordinates(event.clientX, event.clientY);
    const [nextX, nextY] = stayInGrid([position[0] + x - start[0], position[1] + y - start[1]]);
    setParts((current) => current.map((part) => part.name === name ? { ...part, x: nextX, y: nextY } : part));
  }

  function removeSelected() {
    setParts((current) => current.filter(({ name }) => name !== selected));
    setWires((current) => current.filter(({ from, to }) => from?.part !== selected && to?.part !== selected));
    if (terminal?.part === selected) setTerminal(undefined);
    setSelected('');
  }

  async function save() {
    setSaving(true);
    setError('');
    try {
      const result = await api.POST('/api/v1/circuits/schematic', {
        body: { filename: filename.trim(), parts, wires, duration: Number(duration), step: Number(step) },
      });
      const circuit = requireData(result, 'Could not save the schematic');
      if (!circuit.circuitId) throw new Error('The server did not return a circuit ID.');
      navigate('/circuits/' + encodeURIComponent(circuit.circuitId));
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      setSaving(false);
    }
  }

  const ready = !layoutBlocked && /^[A-Za-z0-9][A-Za-z0-9_. -]*\.ipes$/.test(filename.trim()) &&
    parts.some(({ kind }) => kind === 'GROUND') && parts.some(({ kind }) => kind !== 'GROUND') &&
    parts.every(({ value }) => typeof value === 'number' && Number.isFinite(value)) &&
    Number(step) > 0 && Number(duration) >= Number(step);

  return <Stack spacing={2.5}>
    <Stack direction="row" sx={{ alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 2 }}>
      <Typography variant="h1">New schematic</Typography>
      <Button variant="contained" disabled={!ready || saving} onClick={() => void save()}>Save circuit</Button>
    </Stack>
    {(layoutBlocked || error) && <Alert severity="error">{layoutBlocked ? layoutError : error}</Alert>}
    <div className="editor-layout">
      <Paper variant="outlined" sx={{ p: 1.5 }}>
        <Stack spacing={1.5}>
          <Stack direction="row" sx={{ flexWrap: 'wrap', gap: 0.5 }} aria-label="Component palette">
            {(Object.entries(palette) as [Kind, (typeof palette)[Kind]][]).map(([value, item]) =>
              <Button key={value} draggable={!saving} disabled={saving} size="small"
                variant={kind === value ? 'contained' : 'outlined'} aria-pressed={kind === value}
                onClick={() => { setKind(value); setTerminal(undefined); }}
                onDragStart={(event) => event.dataTransfer.setData('application/x-gecko-part', value)}>
                {item.label}
              </Button>,
            )}
          </Stack>
          <Typography color="text.secondary">
            {kind ? 'Click the grid to place a ' + palette[kind].label.toLowerCase() + '.'
              : terminal ? 'Select the other terminal.'
              : 'Drag a component to the grid or select it and click the grid. Select two terminals to connect them.'}
          </Typography>
          <svg ref={board} className="circuit-schematic" viewBox={'0 0 ' + maxX + ' ' + maxY}
            aria-label="Schematic drawing grid" onDragOver={(event) => event.preventDefault()} onDrop={drop}
            onPointerMove={movePart} onPointerUp={() => { moving.current = undefined; }}
            onPointerCancel={() => { moving.current = undefined; }}
            onClick={(event) => {
              if (kind && !saving) place(kind, coordinates(event.clientX, event.clientY));
              else setTerminal(undefined);
            }}>
            <defs><pattern id="draw-grid" width="1" height="1" patternUnits="userSpaceOnUse">
              <circle cx="0" cy="0" r=".055" fill="#a5bbb0" />
            </pattern></defs>
            <rect width={maxX} height={maxY} fill="url(#draw-grid)" />
            {wires.map((wire, index) => (
              <polyline key={index} data-testid="draft-wire"
                points={wirePoints(drawings, wire, byName).map((point) => point.join(',')).join(' ')}
                fill="none" stroke="#38685b" strokeWidth=".14" />
            ))}
            {parts.map((part) => <g key={part.name} transform={'translate(' + part.x + ',' + part.y + ')'}>
              <g role="button" tabIndex={0} aria-label={part.name}
                className={'schematic-component' + (selected === part.name ? ' selected' : '')}
                onPointerDown={(event) => {
                  event.stopPropagation();
                  if (saving || event.button !== 0 || !part.name) return;
                  setSelected(part.name);
                  moving.current = { name: part.name, start: coordinates(event.clientX, event.clientY),
                    position: [part.x ?? 0, part.y ?? 0] };
                  board.current?.setPointerCapture(event.pointerId);
                }}
                onClick={(event) => { event.stopPropagation(); setSelected(part.name ?? ''); }}
                onKeyDown={(event) => {
                  if (event.key === 'Enter') setSelected(part.name ?? '');
                }}>
                <ComponentSymbol type={drawings[part.kind!].type} />
                <text x="1.2" y="-0.15" fontSize=".74" fill="#18372d">{part.name}</text>
              </g>
            </g>)}
            {/* The terminals are on top, because the area of a part can cover the terminals of another part. */}
            {parts.map((part) => <g key={part.name} transform={'translate(' + part.x + ',' + part.y + ')'}>
              {drawings[part.kind!].ports.map(([x, y], port) => {
                const label = part.name + ' terminal ' + (port + 1);
                const endpoint = { part: part.name, port };
                return <circle key={port} role="button" tabIndex={0} aria-label={label} cx={x} cy={y} r=".27"
                  fill={sameTerminal(terminal, endpoint) ? '#e6a731' : '#116657'}
                  onClick={(event) => { event.stopPropagation(); connect(endpoint); }}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter' || event.key === ' ') {
                      event.preventDefault();
                      connect(endpoint);
                    }
                  }} />;
              })}
            </g>)}
          </svg>
          <Stack direction="row" spacing={1} sx={{ alignItems: 'center', flexWrap: 'wrap' }}>
            <Chip label={parts.length + ' parts'} variant="outlined" />
            <Button size="small" disabled={!wires.length || saving}
              onClick={() => setWires((current) => current.slice(0, -1))}>Undo wire</Button>
            <Button size="small" color="error" disabled={!selected || saving} onClick={removeSelected}>Remove part</Button>
          </Stack>
        </Stack>
      </Paper>
      <Paper variant="outlined" sx={{ p: 2.5 }}>
        <Stack spacing={2}>
          <TextField label="Filename" size="small" value={filename} disabled={saving}
            onChange={(event) => setFilename(event.target.value)} />
          <TextField label="Duration (s)" size="small" type="number" value={duration} disabled={saving}
            slotProps={{ htmlInput: { step: 'any' } }} onChange={(event) => setDuration(event.target.value)} />
          <TextField label="Time step (s)" size="small" type="number" value={step} disabled={saving}
            slotProps={{ htmlInput: { step: 'any' } }} onChange={(event) => setStep(event.target.value)} />
          {activePart?.kind && <TextField select label="Selected part" size="small" value={selected}
            disabled={saving} onChange={(event) => setSelected(event.target.value)}>
            {parts.map(({ name }) => <MenuItem key={name} value={name}>{name}</MenuItem>)}
          </TextField>}
          {activePart?.kind && palette[activePart.kind].unit && <TextField label={palette[activePart.kind].unit}
            size="small" type="number" disabled={saving} value={activePart.value ?? ''}
            slotProps={{ htmlInput: { step: 'any' } }}
            onChange={(event) => {
              const text = event.target.value;
              setParts((current) => current.map((part) => part.name === selected
                ? { ...part, value: text === '' ? undefined : Number(text) } : part));
            }} />}
        </Stack>
      </Paper>
    </div>
  </Stack>;
}
