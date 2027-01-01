import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';

async function signIn(page: Page, path: string) {
  await page.goto(path);
  await page.getByLabel('API key').fill(process.env.GECKO_TEST_API_KEY ?? 'gecko-web-test-key');
  await page.getByRole('button', { name: 'Sign in' }).click();
}

for (const [circuit, names] of [
  ['education/boostPFC', ['IGBT.1', 'GATE.1', 'SCOPE.1', 'SIGNAL.1']],
  ['education/thyristor_RL_3ph_trafo', ['THYR.7', 'K.4', 'Lc.4']],
  ['thermal/BuckBoost_thermal', ['IGBT.1', 'Rth.5', 'Pv.1', 'TREF.1']],
] as const) {
  test('draws a catalog symbol for each component of ' + circuit, async ({ page }) => {
    await signIn(page, '/circuits');
    await page.getByLabel('Upload circuit').setInputFiles('../src/test/resources/ipes/' + circuit + '.ipes');
    for (const name of names) await expect(page.getByRole('button', { name, exact: true })).toBeVisible();
    const parts = page.getByTestId('schematic-component');
    await expect(parts.filter({ has: page.locator('path') })).toHaveCount(await parts.count());
  });
}

test('draws the saved number of scope inputs and names the kind of a source', async ({ page }) => {
  await signIn(page, '/circuits');
  await page.getByLabel('Upload circuit').setInputFiles('../src/test/resources/ipes/education/boostPFC.ipes');
  const scope = page.getByRole('button', { name: 'SCOPE.1', exact: true });
  await expect(scope.getByTestId('schematic-terminal')).toHaveCount(15);
  await expect(page.getByRole('button', { name: 'SIGNAL.1', exact: true })).toContainText('TRI');
});

test('draws the MOSFET symbol', async ({ page }) => {
  // No circuit file of the repository has a MOSFET. Thus, change the type of the switch.
  await page.route('**/api/v1/circuits/*/components', async (route) => {
    const response = await route.fetch();
    const model = await response.json();
    model.components.find((part: { name: string }) => part.name === 'S.1').type = 28;
    await route.fulfill({ response, json: model });
  });
  await signIn(page, '/circuits');
  await page.getByLabel('Upload circuit').setInputFiles('../src/test/resources/ipes/education/buck_simple.ipes');
  await expect(page.getByRole('button', { name: 'S.1', exact: true }).locator('path')).toHaveCount(12);
});

test('draws draft wires at the points that the server saves', async ({ page }) => {
  await signIn(page, '/circuits/new');
  const grid = page.getByLabel('Schematic drawing grid');
  for (const [label, x, y] of [['Transformer', 8, 10], ['Resistor', 16, 10], ['Ground', 4, 16]] as const) {
    await page.getByRole('button', { name: label, exact: true }).click();
    const point = await grid.evaluate((node, [px, py]) => {
      const screen = new DOMPoint(px, py).matrixTransform((node as SVGSVGElement).getScreenCTM()!);
      return { x: screen.x, y: screen.y };
    }, [x, y]);
    await page.mouse.click(point.x, point.y);
  }
  for (const [from, to] of [
    ['T1 terminal 1', 'GND3 terminal 1'], ['T1 terminal 4', 'R2 terminal 1'], ['T1 terminal 3', 'R2 terminal 2'],
  ]) {
    await page.getByRole('button', { name: from, exact: true }).click();
    await page.getByRole('button', { name: to, exact: true }).click();
  }
  const wires = page.getByTestId('draft-wire');
  await expect(wires).toHaveCount(3);
  const drawn = await wires.evaluateAll((lines) => lines.map((line) => line.getAttribute('points')));
  const reopened = page.waitForResponse('**/api/v1/circuits/*/components');
  await page.getByRole('button', { name: 'Save circuit', exact: true }).click();
  const { connections } = await (await reopened).json() as { connections: { domain: string; points: number[][] }[] };
  const saved = connections.filter(({ domain }) => domain === 'LK').map(({ points }) => points.map((point) => point.join()).join(' '));
  expect(saved).toEqual(drawn);
});
