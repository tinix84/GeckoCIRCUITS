"""Spike #162: census of behavioural expressions (B elements, E/G Value=) in the archive netlists.

Usage: python3 census.py NETLIST_ROOT TIERS_JSON OUT_JSON
Counts features per unique expression and per analysis row of tiers.json that carries a B source in tier A or B.
"""
from collections import Counter
import json
from pathlib import Path
import re
import sys

FEATURES = {
    'if': r'\bif\s*\(', 'limit': r'\blimit\s*\(', 'min_max': r'\b(min|max)\s*\(', 'abs': r'\babs\s*\(',
    'sqrt': r'\bsqrt\s*\(', 'exp_log': r'\b(exp|ln|log|log10)\s*\(', 'pow': r'\*\*|\bpow\s*\(|\bpwr\s*\(',
    'trig': r'\b(sin|cos|tan|asin|acos|atan|atan2)\s*\(', 'hyperbolic': r'\b(sinh|cosh|tanh)\s*\(',
    'table': r'\btable\s*\(|table\s*=', 'delay': r'\b(delay|absdelay)\s*\(', 'ddt': r'\bddt\s*\(',
    'idt': r'\b(idt|sdt|idtmod)\s*\(', 'time': r'\btime\b', 'step_ramp': r'\b(u|uramp|u2)\s*\(',
    'sign_round': r'\b(sgn|sign|floor|ceil|int|round)\s*\(', 'random': r'\b(rand|random|white|flat|gauss)\s*\(',
    'compare': r'[<>]', 'boolean': r'[&|!]', 'current_ref': r'\bi\s*\(', 'voltage_ref': r'\bv\s*\(',
}
# CONTROL blocks in ControlBlockDescriptor cover all of these except table and random sources.
NOT_CONTROL = {'table', 'random'}


def degree(text):
    """Polynomial degree of an expression in its V()/I() signals; 99 when not polynomial (functions, divisions)."""
    tokens = re.findall(r'\{[^{}]*\}|[vi]\s*\([^()]*\)|\d+\.?\d*(?:e[-+]?\d+)?[a-z]*|\w+|\*\*|[-+*/(),<>=!&|]', text.lower())
    pos = 0

    def peek():
        return tokens[pos] if pos < len(tokens) else ''

    def take():
        nonlocal pos
        pos += 1
        return tokens[pos - 1]

    def expr():
        d = term()
        while peek() in ('+', '-'):
            take()
            d = max(d, term())
        while peek() and peek() in '<>=!&|':
            take()
            d = 99 if max(d, term()) else 0
        return d

    def term():
        d = power()
        while peek() in ('*', '/'):
            op, right = take(), power()
            d = d + right if op == '*' else (99 if right else d)
        return d

    def power():
        d = unary()
        if peek() == '**':
            take()
            e = unary()
            d = 99 if d or e else 0
        return d

    def unary():
        while peek() in ('+', '-', '!'):
            take()
        return atom()

    def atom():
        token = take()
        if token.startswith('{'):
            return 99 if re.search(r'\b[vi]\s*\(', token) else 0
        if re.match(r'[vi]\s*\(', token):
            return 1
        if token == '(':
            d = expr()
            take()
            return d
        if re.match(r'[a-z_]\w*$', token) and peek() == '(':
            take()
            args = [expr()]
            while peek() == ',':
                take()
                args.append(expr())
            take()
            return 99 if any(args) else 0
        return 0

    try:
        return expr()
    except IndexError:
        return 99


def expressions(netlist):
    """Yield (subckt, element, kind, expression) for B elements and E/G Value= elements."""
    lines, subckt = [], ''
    for raw in netlist.splitlines():
        if raw.startswith('+') and lines:
            lines[-1] += ' ' + raw[1:]
        else:
            lines.append(raw)
    for line in lines:
        line = line.split(';')[0].strip()
        low = line.lower()
        if low.startswith('.subckt'):
            subckt = line.split()[1]
        elif low.startswith('.ends'):
            subckt = ''
        elif low[:1] == 'b':
            match = re.search(r'\b([vi])\s*=\s*(.*)$', line, re.I)
            if match:
                yield subckt, line.split()[0], 'B' + match.group(1).upper(), match.group(2).strip()
        elif low[:1] in 'eg' and re.search(r'\bvalue\s*=', low):
            yield subckt, line.split()[0], low[0].upper() + '_value', re.search(r'value\s*=\s*(.*)$', line, re.I).group(1).strip()


def classify(expression):
    body = re.split(r'\s+(?:rpar|tripdv|tripdt|ic)\s*=', expression, flags=re.I)[0]
    body = body[1:-1] if body.startswith('{') and body.endswith('}') else body
    found = {name for name, pattern in FEATURES.items() if re.search(pattern, body, re.I)}
    d = degree(body)
    found.add('linear' if d <= 1 else 'nonlinear')
    if found & NOT_CONTROL:
        found.add('not_control_expressible')
    return sorted(found)


def main(root, tiers, out):
    root, rows = Path(root), json.loads(Path(tiers).read_text())['rows']
    unique, per_file = {}, {}
    for path in sorted(root.rglob('*.net')):
        items = list(expressions(path.read_text(encoding='utf-8', errors='replace')))
        per_file[str(path.relative_to(root).with_suffix('.asc'))] = items
        for subckt, element, kind, expression in items:
            unique.setdefault((kind, expression), classify(expression))
    feature_unique = Counter(f for (kind, _), features in unique.items() if kind.startswith('B') for f in features)
    feature_unique['_unique_B_expressions'] = sum(1 for kind, _ in unique if kind.startswith('B'))
    feature_unique['_unique_EG_value_expressions'] = sum(1 for kind, _ in unique if not kind.startswith('B'))
    selected = [row for row in rows if row['b_source'] and row['tier'] in ('A', 'B')]
    by_type, per_row = Counter(row['type'] for row in selected), Counter()
    flags = Counter()
    for row in selected:
        items = per_file.get(row['path'], [])
        bs = [classify(e) for _, _, k, e in items if k.startswith('B')]
        allb = [classify(e) for _, _, k, e in items]
        for feature in set(f for c in bs for f in c):
            per_row[feature] += 1
        if not bs:
            flags['b_not_in_netlist_text (library subckt)'] += 1
        elif all('linear' in c for c in bs):
            flags['every_B_linear'] += 1
        if allb and all('linear' in c for c in allb):
            flags['every_B_and_EG_value_linear'] += 1
        if any('current_ref' in c for c in bs):
            flags['some_B_references_current'] += 1
        kind = ('every_B_linear' if bs and all('linear' in c for c in bs)
                else 'has_B_if_or_compare' if any('compare' in c for c in bs) else 'B_nonlinear_continuous_only')
        flags[f'{row["type"]}: {kind}'] += 1
    result = dict(unique_expressions=len(unique), unique_by_feature=dict(feature_unique.most_common()),
                  analyses_with_b_tier_ab=len(selected), by_analysis_type=dict(by_type),
                  analyses_by_b_feature=dict(per_row.most_common()), analysis_flags=dict(flags))
    Path(out).write_text(json.dumps(result, indent=2))
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    assert degree('V(1,2)*{ratio}') == 1 and degree('I(VIC)*V(D)') == 2 and degree('IF(V(a)>0,1,0)') == 99
    assert degree('(V(Va)-2*V(Vb))/3') == 1 and degree('V(a)/V(b)') == 99 and degree('-sqrt(3)*(V(b)-V(c))/3') == 1
    main(*sys.argv[1:4])
