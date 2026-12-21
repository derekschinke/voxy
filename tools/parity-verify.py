"""Check the register, evidence references, JAR identity and designated client runs."""
import csv
import hashlib
import json
import re
import subprocess
import sys
import zipfile
from pathlib import Path

root = Path('docs/parity')
reg = json.loads((root / 'register.json').read_text())
evidence = Path(reg['evidenceRoot'])
current = reg['candidate']
jar = Path(sys.argv[1])
entries = reg['assessments']
summary = json.loads((root / 'changes.json').read_text())
assert current == summary['candidate']


def require_evidence(path):
    p = Path(path)
    if not path.startswith(('docs/', 'src/')):
        p = evidence / p
    assert p.is_file() and p.stat().st_size, p


def rows(p):
    with p.open(encoding='utf-8-sig', newline='') as f:
        return list(csv.DictReader(f))


original = rows(evidence / 'Voxy-evidence/features.csv')
assert len(original) == 308
for r in original:
    q = entries[r['ID']]
    assert (r['Assessment'],r['Upstream 26.3'],r['Fork 26.4']) == (q['assessment'],q['upstream'],q['baseline'])
catalog = rows(root / 'cases.csv')
seen = set()
for item in catalog:
    key, renderer, mode = item['ID'], item['Renderer'], item['Iris']
    assert entries[key]['cases'][renderer][mode] == item['Disposition']
    seen.add((key, renderer, mode))
assert len(seen) == len(catalog) == len(entries) * 12
for key, row in entries.items():
    assert row['currentSource'] and row['next'] and row['remaining'] and row['review']['test'], key
    for p in row['currentSource']:
        assert Path(p).is_file(), (key,p)
    for change in row['history'] + [row['review']]:
        require_evidence(change['evidence'])
for r in reg['runtime']['softwareProfiles'].values():
    for run in r:
        require_evidence('runtime/'+run+'/client.log')
assert len(rows(root/'declarations.csv')) == 58
print(len(original), 'original IDs,', len(entries)-len(original), 'new findings,', len(seen), 'distinct cases')
print('PASS source paths, reviewed evidence and original assessment text')
build = (evidence / summary['packageLog']).read_text()
digest = hashlib.sha256(jar.read_bytes()).hexdigest()
assert digest + ' ' + jar.name in build and 'nested libraries for ' + current in build
with zipfile.ZipFile(jar) as z:
    meta = json.loads(z.read('fabric.mod.json'))
    assert meta['custom']['commit'] == current and z.testzip() is None
    assert not any('vktest/' in name or 'TestDriver' in name for name in z.namelist())
assert not subprocess.check_output(['git','diff','--name-only',current,'HEAD','--','src','build.gradle','gradle.properties'])
print('PASS release archive', digest, meta['custom']['commit'])
for run in sys.argv[2:]:
    p = evidence / 'runtime' / run
    assert digest + '  game/mods/voxy.jar' in (p / 'inputs.sha256').read_text(), run
    assert (p/'status.txt').read_text().strip() == '0', run
    log = (p/'client.log').read_text()
    assert 'Test finished. Quitting the game.' in log and 'Instance shutdown' in log
    assert 'context released' in log and 'llvmpipe' in log
    assert not re.search('GL_INVALID_|VUID-|Validation Error|type=ERROR|/(ERROR|FATAL)\\]|could not prepare Iris terrain', log, re.I)
    assert re.findall(r'expect:(\w+)', (p/'test.steps').read_text()) == re.findall(r'\[ShaderCheck\] Verified (\w+) in ',log)
    pngs = list((p/'screenshots').glob('*.png'))
    assert pngs and all(f.stat().st_size > 0 for f in pngs)
    print('PASS', run, len(pngs), 'frames, matching jar, client, renderer and clean shutdown')
