import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, expect, test, vi } from 'vitest';
import { api } from './api/client';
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
