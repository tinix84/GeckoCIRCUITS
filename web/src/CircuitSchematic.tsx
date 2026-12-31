import { useId, useMemo, useRef, useState } from 'react';
import type { PointerEvent } from 'react';
import { Alert, Button, LinearProgress, Stack } from '@mui/material';
import type { components } from './api/schema';
import { ComponentSymbol, findType, useCatalog, visibleTerminals } from './catalog';

type Component = components['schemas']['ComponentInfo'];
type Connection = components['schemas']['ConnectionInfo'];
type View = { x: number; y: number; width: number; height: number };

function extents(components: Component[], connections: Connection[]): View {
  const points = components.flatMap(({ position }) => position ? [position] : []);
  for (const wire of connections) points.push(...(wire.points ?? []));
  if (!points.length) return { x: 0, y: 0, width: 24, height: 18 };
  let minX = Infinity;
  let maxX = -Infinity;
  let minY = Infinity;
  let maxY = -Infinity;
  for (const [x, y] of points) {
    if (!Number.isFinite(x) || !Number.isFinite(y)) continue;
    minX = Math.min(minX, x);
    maxX = Math.max(maxX, x);
    minY = Math.min(minY, y);
    maxY = Math.max(maxY, y);
  }
  if (!Number.isFinite(minX)) return { x: 0, y: 0, width: 24, height: 18 };
  return { x: minX - 4, y: minY - 4, width: maxX - minX + 8, height: maxY - minY + 8 };
}

function rotation(orientation = 503) {
  return ({ 503: 0, 502: -90, 501: 180, 504: 90 } as Record<number, number>)[orientation] ?? orientation;
}

export function CircuitSchematic({ components, connections, selected, onSelect }: {
  components: Component[];
  connections: Connection[];
  selected?: number;
  onSelect: (index: number) => void;
}) {
  const { catalog, error } = useCatalog();
  const pattern = useId();
  const bounds = useMemo(() => extents(components, connections), [components, connections]);
  const [camera, setCamera] = useState<View>();
  const [grid, setGrid] = useState(true);
  const view = camera ?? bounds;
  const pan = useRef<{ point: DOMPoint; camera: View; inverse: DOMMatrix }>();

  function zoom(factor: number) {
    const width = view.width * factor;
    const height = view.height * factor;
    if (width < 3 || width > bounds.width * 4) return;
    setCamera({ width, height, x: view.x + (view.width - width) / 2, y: view.y + (view.height - height) / 2 });
  }

  function pointerDown(event: PointerEvent<SVGSVGElement>) {
    if (event.button !== 0) return;
    const matrix = event.currentTarget.getScreenCTM();
    if (!matrix) return;
    const inverse = matrix.inverse();
    pan.current = { point: new DOMPoint(event.clientX, event.clientY).matrixTransform(inverse), camera: view, inverse };
    event.currentTarget.setPointerCapture(event.pointerId);
  }

  function pointerMove(event: PointerEvent<SVGSVGElement>) {
    const drag = pan.current;
    if (!drag) return;
    const point = new DOMPoint(event.clientX, event.clientY).matrixTransform(drag.inverse);
    setCamera({ ...drag.camera, x: drag.camera.x + drag.point.x - point.x, y: drag.camera.y + drag.point.y - point.y });
  }

  if (!catalog && !error) return <LinearProgress aria-label="Loading component symbols" />;

  return <Stack spacing={1}>
    {error && <Alert severity="error">{error}</Alert>}
    <Stack direction="row" sx={{ flexWrap: 'wrap', gap: 1 }}>
      <Button onClick={() => zoom(0.8)}>Zoom in</Button>
      <Button onClick={() => zoom(1.25)}>Zoom out</Button>
      <Button onClick={() => setCamera(undefined)}>Fit schematic</Button>
      <Button aria-pressed={grid} onClick={() => setGrid((show) => !show)}>Grid</Button>
    </Stack>
    <svg className="circuit-schematic" aria-label="Circuit schematic"
      viewBox={[view.x, view.y, view.width, view.height].join(' ')}
      onPointerDown={pointerDown} onPointerMove={pointerMove}
      onPointerUp={() => { pan.current = undefined; }} onPointerCancel={() => { pan.current = undefined; }}>
      <defs>
        <pattern id={pattern} width="1" height="1" patternUnits="userSpaceOnUse">
          <circle cx="0.08" cy="0.08" r="0.04" fill="#a5bbb0" />
        </pattern>
      </defs>
      {grid && <rect x={view.x - view.width} y={view.y - view.height} width={view.width * 3}
        height={view.height * 3} fill={'url(#' + pattern + ')'} />}
      {connections.map((connection, index) => (
        <polyline key={index} data-testid="schematic-wire" fill="none" vectorEffect="non-scaling-stroke"
          stroke={connection.domain === 'CONTROL' ? '#754698' : '#556a63'} strokeWidth="1.7"
          points={(connection.points ?? []).map((pair) => pair.join(',')).join(' ')} />
      ))}
      {components.map((component, index) => {
        const [x, y] = component.position ?? [0, 0];
        const type = findType(catalog ?? [], component);
        const label = component.name ?? 'Component ' + (index + 1);
        return <g key={index} role="button" tabIndex={0} aria-label={label} aria-pressed={selected === index}
          data-testid="schematic-component" transform={'translate(' + x + ',' + y + ')'}
          className={'schematic-component' + (selected === index ? ' selected' : '')} onPointerDown={(event) => event.stopPropagation()}
          onClick={() => onSelect(index)}
          onKeyDown={(event) => {
            if (event.key === 'Enter' || event.key === ' ') {
              event.preventDefault();
              onSelect(index);
            }
          }}>
          <g transform={'rotate(' + rotation(component.orientation) + ')'}>
            {type
              ? <>
                <ComponentSymbol type={type} />
                {visibleTerminals(type).map(({ x, y }, terminal) =>
                  <circle key={terminal} data-testid="schematic-terminal" cx={x} cy={y} r=".12" fill="currentColor" />)}
              </>
              : <rect className="symbol-area" x="-1.15" y="-.75" width="2.3" height="1.5" rx=".12"
                  stroke="#487364" strokeWidth=".06" />}
          </g>
          <text x="1.12" y="-1.02" fontSize=".65" fill="#18372d">{label}</text>
        </g>;
      })}
    </svg>
  </Stack>;
}
