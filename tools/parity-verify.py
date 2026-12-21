"""Check the register, evidence references, JAR identity and designated client runs."""
import csv
import hashlib
import json
import re
import struct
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
assert not subprocess.check_output(['git','diff','--name-only',current,'--','src','build.gradle','gradle.properties'])
assert not subprocess.check_output(['git','ls-files','--others','--exclude-standard','--','src'])
print('PASS release archive', digest, meta['custom']['commit'])
profiles = reg['runtime']['softwareProfiles']
manifest = evidence / summary.get('captureLog','runtime/package-captures.csv')
images = {(r['run'],r['file']): r for r in rows(manifest)} if manifest.is_file() else {}
for run in sys.argv[2:]:
    p = evidence / 'runtime' / run
    assert digest + '  game/mods/voxy.jar' in (p / 'inputs.sha256').read_text(), run
    assert (p/'status.txt').read_text().strip() == '0', run
    log = (p/'client.log').read_text()
    assert 'Test finished. Quitting the game.' in log and 'Instance shutdown' in log
    assert 'context released' in log and 'llvmpipe' in log
    assert not re.search('GL_INVALID_|VUID-|Validation Error|type=ERROR|/(ERROR|FATAL)\\]|could not prepare Iris terrain', log, re.I)
    steps = (p/'test.steps').read_text()
    expected = re.findall(r'expect:(\w+)', steps)
    assert expected == re.findall(r'\[ShaderCheck\] Verified (\w+) in ', log), run
    cpu = 'OpenGL 4.1 with CPU terrain meshing' in log
    if cpu:
        assert not re.search(r'Voxy (?:could not load OpenGL 4\.1 pack lighting|cannot bind OpenGL 4\.1 pack targets|GL 4\.1 (?:compile|link) failure)', log), run
        assert re.search(r'OpenGL 4.1 submitted [1-9]\d* terrain faces', log), run
        assert re.search(r'OpenGL 4.1 terrain passed [1-9]\d* depth samples', log), run
    else:
        assert "with renderer 'MDICSectionRenderer'" in log, run
    if any(pack != 'off' for pack in expected):
        assert ('OpenGL 4.1 uses Iris pack lighting' if cpu else "using pipeline 'IrisVoxyRenderPipeline'") in log, run
    for profile, members in profiles.items():
        if run in members:
            assert profile.startswith('cpu-') == cpu, (profile,run)
            if profile.endswith('-absent'):
                assert 'game/mods/iris-' not in (p/'inputs.sha256').read_text(), run
            elif profile.endswith('-off'):
                assert 'off' in expected, run
            else:
                assert any(pack != 'off' for pack in expected), run
    shots = re.findall(r'shot:([a-zA-Z0-9_-]+)', steps)
    for count in re.findall(r'move:(\d+)',steps):
        shots.extend(f'move{i:02d}' for i in range(1,int(count)+1))
    pngs = {f.name:f for f in (p/'screenshots').glob('*.png')}
    assert pngs and len(shots)==len(pngs) and set(pngs)=={f'check-{s}.png' for s in shots}, run
    assert re.findall(r'frames:(\d+)',steps)==re.findall(r'Observed (\d+) rendered frames in ',log), run
    for name,f in pngs.items():
        data = f.read_bytes()
        assert data[:8]==b'\x89PNG\r\n\x1a\n' and data[-8:]==b'IEND\xaeB\x60\x82', f
        if run.startswith(('package-', 'repair-', 'face-', 'coast-face-')):
            entry = images[run,name]
            assert hashlib.sha256(data).hexdigest()==entry['sha256'], f
            assert struct.unpack('>II',data[16:24])==(int(entry['width']),int(entry['height'])), f
    print('PASS', run, len(pngs), 'frames, matching jar, client, renderer and clean shutdown')
