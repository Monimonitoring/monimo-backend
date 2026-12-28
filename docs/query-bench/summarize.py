import csv, sys, statistics as st
from collections import defaultdict
def load(p):
    g = defaultdict(list)
    for r in csv.DictReader(open(p), delimiter='\t'):
        g[r['name']].append(r)
    return g
def p95(xs):
    xs = sorted(xs); return xs[min(len(xs) - 1, int(round(0.95 * (len(xs) - 1))))]
files = sys.argv[1:]
gs = [load(f) for f in files]
print('name\t' + '\t'.join(f'{f.split("/")[-1][:-4]}: api_p50 / ch_max(ms) / read_rows / status' for f in files))
for k in gs[0]:
    cells = []
    for g in gs:
        v = g.get(k)
        if not v: cells.append('-'); continue
        cells.append(f"{st.median(int(x['api_ms']) for x in v):.0f} / {max(int(x['ch_ms']) for x in v)} / {int(v[-1]['read_rows']):,} / {','.join(sorted(set(x['status'] for x in v)))}")
    print(k + '\t' + '\t'.join(cells))
