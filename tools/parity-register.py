"""Reconcile audit IDs and pinned source references, then render the working register."""
import csv
import json
from collections import Counter
from pathlib import Path
import subprocess
import sys

kit = Path(sys.argv[1])
dest = Path('docs/parity')
up = '1db539c05e86e9d655f4ba4af1a349ef239c938f'
fork = 'dfcd3742c700a5efc67758771d47fea1388a8bd6'
hardware = 'Requires hardware verification'
external = 'Blocked by external dependency'
partial = 'Implemented, verification pending'
need = 'Implementation required'
pending = 'Pending'
investigate = 'Investigating'
statuses = {hardware, external, partial, need, pending, investigate, 'Confirmed equivalent',
            'Verified equivalent', 'Verified improvement', 'Architecturally constrained'}
backends = ['desktop-gl', 'apple-gl41', 'native-vulkan', 'moltenvk']
iris = ['absent', 'off', 'active']


def git(*args):
    return subprocess.check_output(['git', *args], text=True).strip()


def audit(name):
    with (kit / (name + '.csv')).open(encoding='utf-8-sig', newline='') as f:
        return list(csv.DictReader(f))


def paths(row, side, ref):
    result = []
    for url in row['Related ' + side + ' source'].splitlines():
        name = url.split('/' + ref + '/')[-1]
        assert name.split('#')[0] in trees[ref], name
        result.append(name)
    return result


def read_tree(ref):
    return {line.split('\t', 1)[1]:line.split()[2] for line in git('ls-tree', '-r', ref).splitlines()}


trees = {ref:read_tree(ref) for ref in [up, fork]}
for row in audit('files'):
    for side, ref in [('Upstream', up), ('Fork', fork)]:
        assert row[side + ' Git blob'] == trees[ref].get(row['Path'], ''), row
for row in audit('properties'):
    ref = up if row['Side'] == 'Upstream' else fork
    assert row['Path'] in trees[ref]
rows = audit('features')
assert Counter(row['Assessment'] for row in rows) == dict(Retained=91, Changed=118, Limited=58, Added=33, Open=8)
plans = {
 'bu': 'Build a clean JAR and inspect metadata, nested dependencies and entry points. Launch Fabric with the specified dependency versions.',
 'co': 'Apply, reset and reload from a disposable profile. Compare persisted values, visible controls, command results and logs with the reference.',
 'in': 'Join, leave and rejoin a disposable world. Exercise the named integration and check callbacks, paths, isolation and cleanup.',
 'da': 'Feed identical generated sections into both revisions. Compare decoded voxels, mappings and references after close and reopen, including failure paths.',
 'mo': 'Bake the same block states and resource pack. Compare visible faces, atlas samples, light and tint across an adjoining section pair and a moving camera.',
 're': 'Replay the same camera and distance sequence. Check visible IDs, depth, screenshots, frame times and resource counts before and after teardown.',
 'ir': 'Run with an absent, disabled and active pack. Reload and switch packs. Verify bindings, shader logs, depth and frame captures in each dimension.'}
changes = json.loads((dest / 'changes.json').read_text())
entries = {}
for r in rows:
    key = r['ID']
    assert key not in entries
    assessment = r['Assessment']
    problem = r['Fork 26.4'] if assessment in ['Limited', 'Open', 'Changed'] else (
        'Fork extension. Preserve during testing.' if assessment == 'Added' else 'No difference identified by the original audit. Active path needs verification.')
    entries[key] = dict(area=r['Area'], topic=r['Topic'], feature=r['Feature'], assessment=assessment,
                        upstream=r['Upstream 26.3'], baseline=r['Fork 26.4'], discrepancy=problem,
                        originalEvidence=r['Evidence and limits'], upstreamSource=paths(r, 'upstream', up),
                        forkSource=paths(r, 'fork', fork), history=[])
assert len(entries) == 308
for new in changes['additional']:
    assert new['id'] not in entries
    entries[new['id']] = dict(new, assessment='New finding', history=[])
for change in changes['updates']:
    assert change['status'] in statuses
    assert git('rev-parse', change['commit'] + '^{commit}').startswith(change['commit'])
    for key in change['ids'].split():
        entries[key]['history'].append({k:v for k,v in change.items() if k != 'ids'})
for key, row in entries.items():
    row['acceptance'] = row['feature'] + '. ' + plans[row.get('category', key[:2])]
    row['cases'] = {}
    for backend in backends:
        states = {}
        for mode in iris:
            state = investigate if row['assessment'] in ['Changed', 'Open'] else pending
            if row['assessment'] == 'Limited':
                state = need
            if key in changes['gl41Only'] and backend != 'apple-gl41':
                state = hardware
            if key in changes['vulkanOnly'] and backend not in backends[2:]:
                state = hardware
            if key in changes['external']:
                state = external
            for update in row['history']:
                if backend in update.get('backends', backends) and mode in update.get('iris', iris):
                    state = update['status']
            if mode != 'active' and key.startswith('ir') and key not in ['ir01','ir05','ir06','ir07','ir08']:
                state = hardware
            states[mode] = state
        row['cases'][backend] = states
    row['remaining'] = changes['limits'].get(key, row['originalEvidence'] if row['assessment']=='Limited' else row['acceptance'])
    row['next'] = changes['actions'].get(key, row['acceptance'])
    row['runtime'] = 'See runtime index. Standalone tests in history do not cover a game frame.'
report = dict(upstream=up, baseline=fork, evidenceRoot='../verification-26.4/parity-implementation',
              runtime=changes['runtime'], assessments=entries)
(dest / 'register.json').write_text(json.dumps(report, indent=2, ensure_ascii=False) + '\n')
print(len(entries), 'assessments,', len(entries)*12, 'backend and Iris cases')
print('Rows with scoped changes or findings:', sum(bool(r['history']) for r in entries.values()))
