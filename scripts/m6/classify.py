"""M6 tier inventory (#199): assign each declared analysis of the pinned archive to Tier A, B or C.

Expands every schematic of the archive (block .asc behind .asy symbols, .lib/.sub subcircuits, .model
cards), records which device kinds the expanded circuit contains, and applies the tier rule of #48:

  C  the circuit holds a MOSFET or JFET, a BJT outside `.ac`, or a vendor semiconductor subcircuit
  A  any other `.ac` analysis
  B  any other `.tran`, `.fra` or `.dc` analysis

Static only, no simulation. Writes tiers.csv beside this script; `accept.py --ids A|B|C` reads it.

  python3 -B scripts/m6/classify.py           write tiers.csv and print the totals
  python3 -B scripts/m6/classify.py --check   compare with the committed tiers.csv, write nothing
"""
import argparse
import collections
import csv
import io
import json
import re
import sys
import tempfile
import zipfile
from pathlib import Path

TIERS = Path(__file__).with_name('tiers.csv')
COLUMNS = ['id', 'analysis_index', 'tier', 'type', 'path', 'analysis', 'deciding_element', 'kinds']
STOCK_FILES = ('cmp/standard.dio', 'cmp/standard.bjt', 'cmp/standard.mos', 'cmp/standard.jft', 'sub/PC817.sub',
               'sym/Optos/PC817A.asy', 'sym/Contrib/Toshiba/lvmos/T2N7002AK_G0_00.asy')

# Diode .model parameters. PHYSICAL is the issue's definition of "non-ideal".
PHYSICAL = {'is', 'n', 'tt', 'cjo', 'bv', 'rs'}
IDEAL = {'vfwd', 'ron', 'roff', 'vrev', 'rrev', 'ilimit', 'revilimit', 'epsilon', 'revepsilon'}
# Stock LTspice symbol (lower-case basename) -> SPICE element letter.
STOCK = {
    'res': 'R', 'res2': 'R', 'cap': 'C', 'polcap': 'C', 'ind': 'L', 'ind2': 'L',
    'voltage': 'V', 'current': 'I', 'fra': 'FRA', 'fraprobe': 'FRA',
    'diode': 'D', 'zener': 'D', 'schottky': 'D', 'led': 'D', 'varactor': 'D',
    'npn': 'Q', 'pnp': 'Q', 'npn2': 'Q', 'pnp2': 'Q', 'npn3': 'Q', 'pnp4': 'Q', 'lpnp': 'Q',
    'nmos': 'M', 'pmos': 'M', 'nmos4': 'M', 'pmos4': 'M', 'njf': 'J', 'pjf': 'J',
    'sw': 'S', 'csw': 'W', 'bv': 'B', 'bi': 'B', 'bi2': 'B',
    'e': 'E', 'e2': 'E', 'epoly': 'E', 'g': 'G', 'g2': 'G', 'gpoly': 'G', 'h': 'H', 'f': 'F',
    'tline': 'T', 'ltline': 'O',
}
DIGITAL_DIR = 'digital'

# Kinds reported per schematic, in display order.
KINDS = ['diode_ideal', 'diode_nonideal', 'bjt', 'mosfet', 'jfet', 'vswitch', 'cswitch',
         'b_source', 'e_linear', 'g_linear', 'h_linear', 'f_linear', 'eg_value', 'eg_laplace',
         'eg_table', 'poly', 'coupled_k', 'ind2', 'digital', 'tline', 'vendor_subckt']


def read_text(path):
    b = Path(path).read_bytes()
    if b[:2] == b'\xff\xfe' or (len(b) > 1 and b[1] == 0):
        return b.decode('utf-16le', errors='replace').lstrip('﻿')
    if b[:3] == b'\xef\xbb\xbf':
        return b[3:].decode('utf-8', errors='replace')
    try:
        return b.decode('utf-8')
    except UnicodeDecodeError:
        return b.decode('latin-1')


def spice_lines(text):
    """SPICE text -> logical lines: '+' continuations joined, comments dropped."""
    out = []
    for raw in text.replace('\r', '').split('\n'):
        s = raw.strip()
        if not s or s[0] == '*':
            continue
        if s[0] == ';':
            continue
        s = re.split(r"\s;", s, maxsplit=1)[0].strip()
        if s[0] == '+' and out:
            out[-1] += ' ' + s[1:].strip()
        else:
            out.append(s)
    return out


def parse_model(line):
    """'.model NAME TYPE(params)' -> (name_lower, type_lower, {param_lower: value})."""
    m = re.match(r'\.model\s+(\S+)\s+([A-Za-z]+)\s*(.*)', line, re.I)
    if not m:
        return None
    params = {k.lower(): v for k, v in re.findall(r'(\w+)\s*=\s*(\{[^}]*\}|[^\s,()]+)', m.group(3))}
    return m.group(1).lower(), m.group(2).lower(), params


class Library:
    """A .lib/.sub file: top-level models and subcircuit bodies (logical lines)."""

    def __init__(self, path):
        self.path = Path(path)
        text = read_text(path)
        self.encrypted = 'LTspice Encrypted File' in text[:200]
        self.models, self.subckts = {}, {}
        cur = None
        for s in spice_lines(text):
            low = s.lower()
            if low.startswith('.subckt'):
                cur = s.split()[1].lower()
                self.subckts[cur] = {'lines': [], 'models': {}}
            elif low.startswith('.ends'):
                cur = None
            elif low.startswith('.model'):
                pm = parse_model(s)
                if pm:
                    (self.subckts[cur]['models'] if cur else self.models)[pm[0]] = pm[1:]
            elif cur:
                self.subckts[cur]['lines'].append(s)


class Asc:
    def __init__(self, path):
        self.path = Path(path)
        self.symbols, self.directives = [], []
        cur = None
        for line in read_text(path).replace('\r', '').split('\n'):
            if line.startswith('SYMBOL '):
                parts = line.split(' ')
                cur = {'symbol': ' '.join(parts[1:-3]), 'attrs': {}}
                self.symbols.append(cur)
            elif line.startswith('SYMATTR ') and cur is not None:
                k, _, v = line[8:].partition(' ')
                cur['attrs'][k] = v
            elif re.match(r'TEXT -?\d+ -?\d+ \S+ \S+ !', line):
                body = line.split(' !', 1)[1]
                self.directives += spice_lines(body.replace('\\n', '\n'))
        self.models = {}
        self.libs = []
        self.elements = []  # element lines written as text directives (K statements, ...)
        for s in self.directives:
            low = s.lower()
            if low.startswith('.model'):
                pm = parse_model(s)
                if pm:
                    self.models[pm[0]] = pm[1:]
            elif re.match(r'\.(lib|inc|include)\s', low):
                self.libs.append(s.split(None, 1)[1].strip().strip('"'))
            elif s[0].isalpha():
                self.elements.append(s)

    def analyses(self):
        return [s for s in self.directives if re.match(r'\.(tran|ac|fra|dc|op|noise|tf)\b', s, re.I)]


def parse_asy(path):
    attrs = {}
    for line in read_text(path).replace('\r', '').split('\n'):
        if line.startswith('SymbolType '):
            attrs['SymbolType'] = line.split()[1]
        elif line.startswith('SYMATTR '):
            k, _, v = line[8:].partition(' ')
            attrs[k] = v
    return attrs


class Archive:
    """Case-insensitive index of an extracted archive plus stock LTspice files."""

    def __init__(self, src, stock):
        self.src = Path(src)
        files = [p for p in self.src.rglob('*') if p.is_file()]
        self.asy = {p.stem.lower(): p for p in files if p.suffix.lower() == '.asy'}
        self.asc_by_stem = {p.stem.lower(): p for p in files if p.suffix.lower() == '.asc'}
        self.lib_by_name = collections.defaultdict(list)
        for p in files:
            if p.suffix.lower() in ('.lib', '.sub', '.inc'):
                self.lib_by_name[p.name.lower()].append(p)
        stock_files = [Path(stock) / name for name in STOCK_FILES] if stock else []
        for p in stock_files:
            if p.suffix == '.sub':
                self.lib_by_name[p.name.lower()].append(p)
        self.stock_asy = {p.stem.lower(): p for p in stock_files if p.suffix == '.asy'}
        self._asc, self._lib = {}, {}
        self.stock_models = {}
        for p in stock_files:
            if p.name.startswith('standard.'):
                self.stock_models.update(Library(p).models)

    def asc(self, path):
        if path not in self._asc:
            self._asc[path] = Asc(path)
        return self._asc[path]

    def lib(self, path):
        if path not in self._lib:
            self._lib[path] = Library(path)
        return self._lib[path]

    def resolve_lib(self, ref, here):
        """Resolve a .lib/.include reference; returns (path or None, how)."""
        ref = ref.replace('\\\\', '\\').replace('\\', '/')
        for base in (here.parent, self.src):
            cand = (base / ref)
            parts, p = cand.parts, Path(cand.parts[0])
            ok = True
            for part in parts[1:]:  # case-insensitive walk
                if part == '..':
                    p = p.parent
                    continue
                hit = [c for c in p.iterdir() if c.name.lower() == part.lower()] if p.is_dir() else []
                if not hit:
                    ok = False
                    break
                p = hit[0]
            if ok and p.is_file():
                return p, 'relative'
        hits = self.lib_by_name.get(Path(ref).name.lower(), [])
        if hits:
            return hits[0], 'basename'
        return None, 'missing'


def diode_class(params):
    """'ideal' for LTspice's piecewise-linear diode, else 'nonideal' (an empty card is a default Shockley diode)."""
    return 'ideal' if set(params) & IDEAL and not set(params) & PHYSICAL else 'nonideal'


def eg_form(text):
    low = text.lower()
    for pat, form in ((r'\blaplace\s*=', 'eg_laplace'), (r'\bfreq\s*[=(]', 'eg_laplace'),
                      (r'\btable\s*[=(]', 'eg_table'), (r'\bvalue\s*=', 'eg_value'), (r'\bpoly\s*\(', 'poly')):
        if re.search(pat, low):
            return form
    return None


class Result:
    def __init__(self):
        self.counts = collections.Counter()
        self.examples = {}
        self.unresolved = []

    def add(self, kind, where, n=1):
        self.counts[kind] += n
        self.examples.setdefault(kind, where)


class Expander:
    """Expands one root into device counts. Same element rules for .asc and .net input."""

    def __init__(self, archive):
        self.ar = archive

    # --- model lookup -------------------------------------------------
    def find_model(self, name, scopes, libs):
        n = name.lower()
        for sc in scopes:
            if n in sc:
                return sc[n], 'local'
        for lib in libs:
            if n in lib.models:
                return lib.models[n], 'lib'
        if n in self.ar.stock_models:
            return self.ar.stock_models[n], 'stock'
        return None, None

    # --- one SPICE element --------------------------------------------
    def element(self, res, letter, name, model, text, scopes, libs, where, depth):
        letter = letter.upper()
        if letter == 'D':
            card, src = self.find_model(model, scopes, libs)
            if card is None:
                if model.lower() == 'd':
                    card, src = ('d', {}), 'default'
                else:
                    res.unresolved.append(f'diode model {model} ({where})')
                    res.add('diode_nonideal', where)
                    return
            cls = diode_class(card[1])
            res.add('diode_' + cls, f'{where} ({model})')
        elif letter == 'Q':
            res.add('bjt', f'{where} ({model})')
        elif letter == 'M':
            res.add('mosfet', f'{where} ({model})')
        elif letter == 'J':
            res.add('jfet', f'{where} ({model})')
        elif letter == 'S':
            res.add('vswitch', where)
        elif letter == 'W':
            res.add('cswitch', where)
        elif letter == 'B':
            res.add('b_source', where)
        elif letter in 'EGHF':
            form = eg_form(text)
            res.add(form or f'{letter.lower()}_linear', where)
        elif letter == 'K':
            res.add('coupled_k', where)
        elif letter == 'A':
            res.add('digital', where)
        elif letter in 'TO':
            res.add('tline', where)
        elif letter in 'RCLVI@' or letter == 'FRA':  # '@' is LTspice's FRA probe element
            pass
        else:
            res.unresolved.append(f'element letter {letter} ({where})')

    # --- library subcircuit -------------------------------------------
    def lib_subckt(self, res, sub, libs, where, depth, semiconductor_hint, seen):
        sub_l = sub.lower()
        for lib in libs:
            if sub_l in lib.subckts:
                break
        else:
            enc = [lib for lib in libs if lib.encrypted]
            hint = f' (encrypted {", ".join(l.path.name for l in enc)})' if enc else ''
            res.unresolved.append(f'subcircuit {sub}{hint} ({where})')
            if semiconductor_hint:
                res.add('vendor_subckt', f'{where} ({sub}, unresolved)')
                if semiconductor_hint == 'mosfet':
                    res.add('mosfet', f'{where} ({sub}, by symbol)')
            return
        if semiconductor_hint == 'mosfet':
            res.add('vendor_subckt', f'{where} ({sub} in {lib.path.name})')
        body = lib.subckts[sub_l]
        self.spice_block(res, body['lines'], [body['models'], lib.models], libs,
                         where, depth + 1, {}, seen | {sub_l}, lib_ctx=lib)

    # --- generic SPICE lines (lib subckts and .net files) ---------------
    def spice_block(self, res, lines, scopes, libs, where, depth, local_subckts, seen, lib_ctx=None):
        for s in lines:
            if s[0] == '.':
                continue
            toks = s.split()
            name = toks[0]
            letter = name[0].upper()
            w = f'{where}/{name}' if where else name
            if letter == 'X':
                pre = re.split(r'\s+params:', s, maxsplit=1, flags=re.I)[0].split()
                args = [t for t in pre[1:] if '=' not in t]
                sub = args[-1].lower() if args else ''
                if sub in seen:
                    continue
                if sub in local_subckts:
                    body = local_subckts[sub]
                    self.spice_block(res, body['lines'], [body['models']] + scopes, libs, w,
                                     depth + 1, local_subckts, seen | {sub})
                elif lib_ctx is not None and sub in lib_ctx.subckts:
                    body = lib_ctx.subckts[sub]
                    self.spice_block(res, body['lines'], [body['models']] + scopes, libs, w,
                                     depth + 1, {}, seen | {sub}, lib_ctx)
                else:
                    self.lib_subckt(res, sub, libs, w, depth, 'subckt', seen)
                continue
            if letter == 'D':
                model = toks[3] if len(toks) > 3 else 'D'
            elif letter == 'Q':
                cands = [t for t in toks[4:] if '=' not in t and not t.startswith('[')]
                model = cands[0] if cands else '?'
            elif letter in 'MJ':
                model = [t for t in toks[1:] if '=' not in t][-1]
            else:
                model = ''
            self.element(res, letter, name, model, ' '.join(toks[3:]), scopes, libs, w, depth)

    # --- .asc hierarchy ------------------------------------------------
    def asc(self, res, path, scopes, libs, where, depth, seen):
        a = self.ar.asc(path)
        libs = list(libs)
        for ref in a.libs:
            p, how = self.ar.resolve_lib(ref, path)
            if p is None:
                res.unresolved.append(f'.lib {ref} ({path.name})')
                continue
            lb = self.ar.lib(p)
            if lb not in libs:
                libs.append(lb)
        scopes = [a.models] + scopes
        for s in a.elements:
            toks = s.split()
            model = toks[3] if len(toks) > 3 else ''
            self.element(res, toks[0][0], toks[0], model, ' '.join(toks[3:]), scopes, libs,
                         f'{where}/{toks[0]}' if where else toks[0], depth)
        for sym in a.symbols:
            self.symbol(res, sym, path, scopes, libs, where, depth, seen)

    def symbol(self, res, sym, path, scopes, libs, where, depth, seen):
        raw = sym['symbol'].replace('\\\\', '\\')
        parts = raw.split('\\')
        base = parts[-1].lower()
        inst = sym['attrs'].get('InstName', '?')
        w = f'{where}/{inst}' if where else inst
        if base in self.ar.asy:  # author symbol
            asy = parse_asy(self.ar.asy[base])
            attrs = {**asy, **sym['attrs']}
            blk = self.ar.asc_by_stem.get(base)
            if asy.get('SymbolType') == 'BLOCK' and blk is not None:
                if base in seen:
                    res.unresolved.append(f'recursive block {base} ({w})')
                    return
                self.asc(res, blk, scopes, libs, w, depth + 1, seen | {base})
                return
            sub = attrs.get('Value', '').split()[0] if attrs.get('Value') else base
            desc = (asy.get('Description', '') + ' ' + base).lower()
            hint = 'mosfet' if 'mosfet' in desc else None
            self.lib_subckt(res, sub, libs, w, depth, hint, seen)
            return
        if base in self.ar.stock_asy:  # stock CELL with its own model file (PC817A, T2N7002AK)
            asy = parse_asy(self.ar.stock_asy[base])
            attrs = {**asy, **sym['attrs']}
            extra = list(libs)
            mf = attrs.get('SpiceModel') or attrs.get('ModelFile')
            if mf:
                p, _ = self.ar.resolve_lib(mf, path)
                if p is not None:
                    extra.append(self.ar.lib(p))
            sub = (attrs.get('Value2') or attrs.get('Value', base)).split()[0]
            lvmos = 'mos' in raw.lower()
            if not (mf and self.ar.resolve_lib(mf, path)[0]):
                res.unresolved.append(f'stock vendor model {raw} -> {mf} not available ({w})')
                res.add('vendor_subckt', f'{w} ({sub}, unresolved)')
                if lvmos:
                    res.add('mosfet', f'{w} ({sub}, by stock folder {parts[-2] if len(parts) > 1 else ""})')
                return
            self.lib_subckt(res, sub, extra, w, depth, None, seen)
            return
        if len(parts) > 1 and parts[-2].lower() == DIGITAL_DIR:
            res.add('digital', w)
            return
        letter = STOCK.get(base)
        if letter is None:
            res.unresolved.append(f'symbol {raw} ({w})')
            return
        attrs = sym['attrs']
        if attrs.get('Prefix', '').upper() == 'X':  # stock MOS symbol bound to a vendor subcircuit
            self.lib_subckt(res, attrs.get('Value', '?').split()[0], libs, w, depth,
                            'mosfet' if letter == 'M' else 'subckt', seen)
            return
        if base == 'ind2':
            res.add('ind2', w)
        value = attrs.get('Value', '')
        if letter == 'D':
            model = value.split()[0] if value.strip() else 'D'
        elif letter in 'QMJ':
            model = value.split()[0] if value.strip() else base.upper()
        else:
            model = ''
        text = ' '.join(attrs.get(k, '') for k in ('Value', 'Value2', 'SpiceLine', 'SpiceLine2'))
        self.element(res, letter, inst, model, text, scopes, libs, w, depth)


def classify_asc(archive, path):
    res = Result()
    Expander(archive).asc(res, Path(path), [], [], '', 0, frozenset())
    return res


def atype(directive):
    return directive.split()[0].lower()


def tier_of(res, kind):
    c = res.counts
    if c['mosfet']:
        return 'C', 'MOSFET: ' + res.examples['mosfet']
    if c['jfet']:
        return 'C', 'JFET: ' + res.examples['jfet']
    if c['bjt'] and kind != '.ac':
        return 'C', 'BJT outside .ac: ' + res.examples['bjt']
    if c['vendor_subckt']:
        return 'C', 'vendor semiconductor subcircuit: ' + res.examples['vendor_subckt']
    return ('A' if kind == '.ac' else 'B'), ''


def kinds_present(res):
    return [k for k in KINDS if res.counts[k]]


def inventory(author, stock, records):
    """One row per declared analysis, in archive order, with the columns of tiers.csv, and what it could not resolve."""
    archive, rows, unresolved = Archive(author, stock), [], []
    for record in records:
        path = Path(author) / record['archive_path']
        own = [a for a in archive.asc(path).analyses() if atype(a) in ('.tran', '.ac', '.fra', '.dc')]
        if [a.split() for a in own] != [a.split() for a in record['original_analyses']]:
            raise ValueError(f'{record["id"]}: the schematic declares {own}, the inventory {record["original_analyses"]}')
        result = classify_asc(archive, path)
        unresolved += [f'{record["id"]} {item}' for item in sorted(set(result.unresolved))]
        for index, analysis in enumerate(record['original_analyses']):
            tier, reason = tier_of(result, atype(analysis))
            rows.append(dict(id=record['id'], analysis_index=index, tier=tier, type=atype(analysis),
                             path=record['archive_path'], analysis=analysis, deciding_element=reason,
                             kinds=' '.join(kinds_present(result))))
    return rows, unresolved


def table(rows):
    stream = io.StringIO()
    writer = csv.DictWriter(stream, COLUMNS, lineterminator='\n')
    writer.writeheader()
    writer.writerows(rows)
    return stream.getvalue()


def main():
    from accept import ARCHIVE, INVENTORY, LTSPICE_STOCK
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--check', action='store_true', help='compare with tiers.csv instead of writing it')
    parser.add_argument('--archive', type=Path, default=ARCHIVE)
    parser.add_argument('--inventory', type=Path, default=INVENTORY)
    parser.add_argument('--ltspice-stock', type=Path, default=LTSPICE_STOCK)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as author:
        with zipfile.ZipFile(args.archive) as archive:
            archive.extractall(author)
        rows, unresolved = inventory(author, args.ltspice_stock, json.loads(args.inventory.read_text(encoding='utf-8')))
    for item in unresolved:
        print('unresolved:', item)
    for tier in 'ABC':
        types = collections.Counter(row['type'] for row in rows if row['tier'] == tier)
        print(f'Tier {tier}: {sum(types.values())}', dict(sorted(types.items())))
    if args.check:
        same = TIERS.read_text(encoding='utf-8') == table(rows)
        print('tiers.csv matches' if same else 'tiers.csv differs: run classify.py and review the change')
        return 0 if same else 1
    TIERS.write_text(table(rows), encoding='utf-8')
    return 0


if __name__ == '__main__':
    sys.exit(main())
