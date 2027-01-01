import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, expect, test, vi } from 'vitest';
import { api } from './api/client';
import { findType } from './catalog';
import type { ComponentType } from './catalog';
import { CircuitSchematic } from './CircuitSchematic';

const source = (prefix: string, content: string): ComponentType => ({
  group: 'CONTROL', type: 4, prefix, parameters: [],
  terminals: [{ x: 2, y: 0, output: true, hidden: false, label: '' }],
  shapes: [{ filled: true, paint: 'background', width: 0, path: 'M-1.5 -0.5L1.5 -0.5L1.5 0.5Z' }],
  texts: [{ centered: true, x: 0, y: -0.1, content }],
});
const catalog: ComponentType[] = [
  {
    group: 'CIRCUIT', type: 4, prefix: 'U', texts: [{ centered: false, x: 1, y: 0, content: '10.0' }],
    parameters: [{ name: 'dcValue', defaultValue: '10.0' }],
    terminals: [{ x: 0, y: -2, hidden: false }, { x: 0, y: 0, hidden: true }],
    shapes: [{ filled: false, paint: 'foreground', width: 0.0625, path: 'M0 2L0 -2' }],
  },
  source('SIGNAL', 'RECT'), source('FILE', 'FILE'), source('RANDOM', 'RAND'),
  {
    group: 'CONTROL', type: 5, prefix: 'SCOPE', texts: [],
    parameters: [{ name: 'tn', symbol: 'numberInputTerminals', defaultValue: '2' }],
    terminals: [{ x: -2, y: 0 }, { x: -2, y: 1 }],
    shapes: ['M-2 0L0 0', 'M-2 1L0 1', 'M-0.5 -0.5L0.5 -0.5L0.5 1.5L-0.5 1.5L-0.5 -0.5Z']
      .map((path) => ({ filled: false, paint: 'foreground', width: 0.0625, path })),
  },
];
const parts = [
  { type: 4, domain: 'circuit' as const, name: 'Vs', position: [5, 5], orientation: 502 },
  { type: 4, domain: 'control' as const, name: 'Triangle', position: [12, 5], orientation: 503 },
  { type: 999, domain: 'thermal' as const, name: 'Unknown', position: [20, 5], orientation: 503 },
];

afterEach(() => { cleanup(); vi.restoreAllMocks(); });

const schematic = <CircuitSchematic components={parts} connections={[]} onSelect={() => undefined} />;
const failed = { error: {}, response: new Response(null, { status: 503 }) };
const loaded = { data: catalog, response: new Response(null, { status: 200 }) };


// The application keeps a loaded catalog, so the failure is first.
test('reports a catalog that does not load and keeps the components', async () => {
  vi.spyOn(api, 'GET').mockResolvedValue(failed as never);
  render(schematic);
  expect((await screen.findByRole('alert')).textContent).toContain('Could not load the component catalog (HTTP 503)');
  expect(screen.getByRole('button', { name: 'Vs' })).toBeTruthy();
});

test('tries again, draws each component from its group and type, and keeps the catalog', async () => {
  const get = vi.spyOn(api, 'GET').mockResolvedValue(loaded as never);
  const view = render(schematic);
  const voltage = await screen.findByRole('button', { name: 'Vs' });
  expect(voltage.querySelector('path')?.getAttribute('d')).toBe('M0 2L0 -2');
  expect(voltage.querySelector('g')?.getAttribute('transform')).toBe('rotate(-90)');
  expect(voltage.querySelectorAll('circle')).toHaveLength(1);
  expect(voltage.textContent).toBe('Vs');
  expect(screen.getByRole('button', { name: 'Triangle' }).textContent).toBe('SIGNALTriangle');
  expect(screen.getByRole('button', { name: 'Unknown' }).querySelector('path')).toBeNull();
  view.unmount();
  render(schematic);
  expect(await screen.findByRole('button', { name: 'Vs' })).toBeTruthy();
  expect(get).toHaveBeenCalledTimes(1);
});

test.each([
  [400, 'SINE'], [401, 'TRI'], [404, 'RECT'], [405, 'RAND'], [406, 'FILE'], [undefined, 'SIGNAL'],
])('shows the subtype %s of a CONTROL source as %s', (subtype, text) => {
  const type = findType(catalog, { domain: 'control', type: 4, parameters: { subtype } as never });
  expect(type?.texts?.[0].content).toBe(text);
});

test.each([
  [1, ['M-2 0L0 0', 'M-0.5 -0.5L0.5 -0.5L0.5 0.5L-0.5 0.5L-0.5 -0.5Z']],
  [3, ['M-2 0L0 0', 'M-2 1L0 1', 'M-2 2L0 2', 'M-0.5 -0.5L0.5 -0.5L0.5 2.5L-0.5 2.5L-0.5 -0.5Z']],
  // A circuit file without saved terminals gives 0. Then the block has the default inputs.
  [0, ['M-2 0L0 0', 'M-2 1L0 1', 'M-0.5 -0.5L0.5 -0.5L0.5 1.5L-0.5 1.5L-0.5 -0.5Z']],
])('draws a scope with %i saved inputs', (inputs, paths) => {
  const type = findType(catalog, { domain: 'control', type: 5, inputs });
  expect(type?.shapes?.map(({ path }) => path)).toEqual(paths);
  expect(type?.terminals?.map(({ x, y }) => [x, y])).toEqual(Array.from({ length: inputs || 2 }, (_, y) => [-2, y]));
});
