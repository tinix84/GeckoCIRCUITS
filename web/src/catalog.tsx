import { useEffect, useState } from 'react';
import { api, requireData } from './api/client';
import type { components } from './api/schema';
import { errorMessage } from './errors';

export type ComponentType = components['schemas']['Component'];
type ComponentInfo = components['schemas']['ComponentInfo'];

let request: Promise<ComponentType[]> | undefined;

/** Loads the Component catalog one time for the whole application. A failed request can be repeated. */
function loadCatalog() {
  request ??= api.GET('/api/v1/catalog')
    .then((result) => requireData(result, 'Could not load the component catalog'))
    .catch((cause) => {
      request = undefined;
      throw cause;
    });
  return request;
}

export function useCatalog() {
  const [state, setState] = useState<{ catalog?: ComponentType[]; error?: string }>({});
  useEffect(() => {
    let active = true;
    loadCatalog().then(
      (catalog) => { if (active) setState({ catalog }); },
      (cause) => { if (active) setState({ error: errorMessage(cause) }); },
    );
    return () => { active = false; };
  }, []);
  return state;
}

/** Finds the catalog entry of a component in a loaded circuit. The user can change its name, so the name is no key. */
export function findType(catalog: ComponentType[], { domain, type, parameters, inputs }: ComponentInfo): ComponentType | undefined {
  const group = domain === 'control' ? 'CONTROL' : 'CIRCUIT';
  const [entry, ...others] = catalog.filter((candidate) => candidate.group === group && candidate.type === type);
  if (!others.length) return entry && withInputs(entry, inputs);
  // The CONTROL sources share one number and one shape. Their subtype gives the source, and the text shows it.
  const content = sourceTexts[Number(parameters?.subtype)] ?? entry.prefix;
  return { ...entry, texts: entry.texts?.map((text) => ({ ...text, content })) };
}

/** The texts of the CONTROL sources. The core changes each saved number to one of these (`canonicalSignalSubtype`). */
const sourceTexts: Record<number, string> = { 400: 'SINE', 401: 'TRI', 404: 'RECT', 405: 'RAND', 406: 'FILE' };

/**
 * Gives a block with a variable number of inputs the number that the circuit file saves. As on the desktop, the
 * inputs start at row 0, one grid unit apart, and the part of the block below the last input moves.
 */
function withInputs(type: ComponentType, inputs?: number): ComponentType {
  const [first, ...more] = (type.terminals ?? []).filter(({ output }) => !output);
  const added = (inputs || 1) - 1 - more.length;
  if (!inputs || !added || first?.y !== 0
    || !type.parameters?.some(({ symbol }) => symbol === 'numberInputTerminals')) return type;
  const rows = Array.from({ length: inputs }, (_, y) => y);
  const lead = (y: number) => 'M' + first.x + ' ' + y + 'L0 ' + y;
  const shapes = (type.shapes ?? []).flatMap((shape) => {
    const { path = '' } = shape;
    // The body covers the leads, so the new leads take the place of the first one in the paint order.
    if (path === lead(0)) return rows.map((y) => ({ ...shape, path: lead(y) }));
    if (more.some(({ y = 0 }) => path === lead(y))) return [];
    return [{ ...shape, path: path.replace(/(-?[\d.]+) (-?[\d.]+)/g, (pair, x, y) =>
      Number(y) > more.length ? x + ' ' + (Number(y) + added) : pair) }];
  });
  const outputs = (type.terminals ?? []).filter(({ output }) => output);
  return { ...type, shapes, terminals: [...rows.map((y) => ({ ...first, y })), ...outputs] };
}

export function visibleTerminals(type?: ComponentType) {
  return (type?.terminals ?? []).filter(({ hidden }) => !hidden).map(({ x = 0, y = 0, ...terminal }) => ({ ...terminal, x, y }));
}

/** Gets the area that the user can select. The path data of the catalog has only absolute coordinate pairs. */
function bounds(type: ComponentType) {
  const minimum = [-1, -1, 1, 1];
  const values = minimum.concat((type.shapes ?? []).flatMap(({ path = '' }) => (path.match(/-?[\d.]+/g) ?? []).map(Number)));
  const xs = values.filter((_, index) => index % 2 === 0);
  const ys = values.filter((_, index) => index % 2 === 1);
  const margin = 0.15;
  const x = Math.min(...xs) - margin;
  const y = Math.min(...ys) - margin;
  return { x, y, width: Math.max(...xs) + margin - x, height: Math.max(...ys) + margin - y };
}

/** `--sheet` is the color behind the symbol, and the text color is the foreground. */
function color(paint?: string) {
  return paint === 'foreground' ? 'currentColor' : paint === 'background' ? 'var(--sheet)' : paint;
}

export function ComponentSymbol({ type }: { type: ComponentType }) {
  // A text that repeats a default value is not correct for a component with a different value.
  const defaults = new Set(type.parameters?.map(({ defaultValue }) => defaultValue));
  const texts = (type.texts ?? []).map((text) => ({ ...text, lines: (text.content ?? '').split('\n') }))
    .filter(({ lines }) => !lines.some((line) => defaults.has(line)));
  return <>
    <rect className="symbol-area" {...bounds(type)} rx=".15" />
    {type.shapes?.map(({ filled, paint, width, path }, index) => <path key={index} d={path}
      fill={filled ? color(paint) : 'none'} stroke={filled ? 'none' : color(paint)} strokeWidth={width} />)}
    {texts.map(({ centered, x, y = 0, lines }, index) => lines.map((line, row) =>
      <text key={index + '.' + row} x={x} y={y + (row - (lines.length - 1) / 2) * 0.8} fontSize=".75" fill="currentColor"
        textAnchor={centered ? 'middle' : 'start'} dominantBaseline={centered ? 'central' : undefined}>{line}</text>))}
    {visibleTerminals(type).filter(({ label }) => label).map(({ output, x, y, label }, index) =>
      <text key={index} x={x + (output ? 0.15 : -0.15)} y={y - 0.15} fontSize=".6" fill="currentColor"
        textAnchor={output ? 'start' : 'end'}>{label}</text>)}
  </>;
}
