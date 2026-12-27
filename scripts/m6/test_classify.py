"""Tier classifier tests on a small synthetic archive, plus the committed table."""

from collections import Counter
import csv
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase, main

import accept
from classify import COLUMNS, TIERS, diode_class, inventory, parse_model

NESTED = {
    'outer.asy': 'Version 4\nSymbolType BLOCK\n',
    'inner.asy': 'Version 4\nSymbolType BLOCK\n',
    'root.asc': 'Version 4\nSYMBOL outer 0 0 R0\nSYMATTR InstName X1\nTEXT 0 0 Left 2 !.ac dec 10 1 1k\n'
                'TEXT 0 0 Left 2 !.tran 1m\n',
    'outer.asc': 'Version 4\nSYMBOL TOF\\\\Subcircuits\\\\inner 0 0 R0\nSYMATTR InstName X2\n',
}


class ClassifyTest(TestCase):
    def rows(self, element):
        """Tier rows of an .ac and a .tran analysis whose deciding element sits two block levels deep."""
        with TemporaryDirectory() as folder:
            for name, text in {**NESTED, 'inner.asc': 'Version 4\n' + element}.items():
                (Path(folder) / name).write_text(text)
            rows, unresolved = inventory(folder, None, [
                dict(id='001', archive_path='root.asc', original_analyses=['.ac dec 10 1 1k', '.tran 1m'])])
        self.assertEqual(unresolved, [])
        return [(row['type'], row['tier'], row['deciding_element']) for row in rows]

    def test_one_physical_parameter_makes_a_diode_nonideal(self):
        self.assertEqual(diode_class({'n': '2'}), 'nonideal')
        self.assertEqual(diode_class({'vfwd': '1m'}), 'ideal')
        self.assertEqual(diode_class({}), 'nonideal')
        self.assertEqual(diode_class(parse_model('.model DX D(N=1.5 Vfwd=1)')[2]), 'nonideal')

    def test_nested_devices_decide_the_tier_per_analysis(self):
        symbol = 'SYMBOL {} 0 0 R0\nSYMATTR InstName {}\n'
        self.assertEqual(self.rows(symbol.format('nmos', 'M1')),
                         [(kind, 'C', 'MOSFET: X1/X2/M1 (NMOS)') for kind in ('.ac', '.tran')])
        self.assertEqual(self.rows(symbol.format('npn', 'Q1')),
                         [('.ac', 'A', ''), ('.tran', 'C', 'BJT outside .ac: X1/X2/Q1 (NPN)')])
        self.assertEqual(self.rows(symbol.format('res', 'R1')), [('.ac', 'A', ''), ('.tran', 'B', '')])

    def test_committed_table_matches_the_totals_of_the_epic(self):
        with TIERS.open(newline='', encoding='utf-8') as stream:
            rows = list(csv.DictReader(stream))
        self.assertEqual(list(rows[0]), COLUMNS)
        self.assertEqual(Counter(row['tier'] for row in rows), dict(A=122, B=104, C=153))

    def test_batch_command_selects_a_tier(self):
        inventory_rows = [dict(id=f'{number:03d}', original_analyses=['.tran 1m']) for number in range(1, 468)]
        self.assertEqual(len(accept.select(inventory_rows, 'tran', 'B')), 94)


if __name__ == '__main__':
    main()
