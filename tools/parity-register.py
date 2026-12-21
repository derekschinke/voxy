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
for review in changes['reviews']:
    for key in review['ids'].split():
        assert 'review' not in entries[key], key
        entries[key]['review'] = {k:v for k,v in review.items() if k != 'ids'}
assert all('review' in row for row in list(entries.values())[:308])
candidate = changes['candidate']
assert git('rev-parse', candidate) == candidate
candidate_tree = read_tree(candidate)
for change in changes['updates']:
    assert change['status'] in statuses
    assert git('rev-parse', change['commit'] + '^{commit}').startswith(change['commit'])
    for key in change['ids'].split():
        entries[key]['history'].append({k:v for k,v in change.items() if k != 'ids'})
for key, row in entries.items():
    if 'review' not in row:
        recent = row['history'][-1]
        row['review'] = dict(test=recent['test'], evidence=recent['evidence'],
            next=plans[row.get('category', key[:2])])
    review = row['review']
    row['acceptance'] = row['feature'] + '. ' + review['test']
    row['next'] = changes['actions'].get(key, review['next'])
    row['remaining'] = changes['limits'].get(key, review['next'])
    row['referenceRevision'] = up
    row['candidateRevision'] = candidate
    row['current'] = row['history'][-1]['current'] if row['history'] else row['baseline']
    row['currentSource'] = [p.split('#')[0] for p in row['forkSource'] if p.split('#')[0] in candidate_tree]
    row['changedFiles'] = [p for p in row['currentSource'] if trees[fork].get(p) != candidate_tree[p]]
    row['associatedCommits'] = list(dict.fromkeys(u['commit'] for u in row['history'])) or [fork[:8]]
    row['runtime'] = review['evidence']
    row['cases'] = {}
    row['scope'] = 'All four renderers and Iris states'
    if key in changes['gl41Only']:
        row['scope'] = 'Specific difference on the CPU path. Other renderers are comparison controls.'
    if key in changes['vulkanOnly']:
        row['scope'] = 'Specific difference on the Vulkan path. GL paths are comparison controls.'
    if key.startswith('ir') and key not in ['ir01','ir05','ir06','ir07','ir08']:
        row['scope'] += '. Active packs exercise this behavior. Absent and off are fallback controls.'
    for backend in backends:
        states = {}
        for mode in iris:
            state = investigate
            if row['assessment'] == 'Limited':
                state = need
            if key in changes['gl41Only'] and backend != 'apple-gl41':
                state = investigate
            if key in changes['vulkanOnly'] and backend not in backends[2:]:
                state = investigate
            for update in row['history']:
                if backend in update.get('backends', backends) and mode in update.get('iris', iris):
                    state = update['status']
            state = changes.get('caseOverrides', {}).get(key, {}).get(backend, state)
            if mode != 'active' and key.startswith('ir') and key not in ['ir01','ir05','ir06','ir07','ir08']:
                state = investigate
            if key in changes['external']:
                state = external
            # A live device is a separate gate from implementation or a standalone pass.
            if state == investigate and backend != 'desktop-gl' and key.startswith(('re','mo','ir')):
                state = hardware
            if key == 'ir18' and backend == 'apple-gl41' and mode == 'active':
                state = 'Architecturally constrained'
            states[mode] = state
        row['cases'][backend] = states
    assert all(state in statuses for modes in row['cases'].values() for state in modes.values())

report = dict(upstream=up, baseline=fork, candidate=candidate,
              evidenceRoot='../verification-26.4/parity-implementation', runtime=changes['runtime'],
              assessments=entries)
(dest / 'register.json').write_text(json.dumps(report, indent=2, ensure_ascii=False) + '\n')
with (dest/'cases.csv').open('w', encoding='utf-8', newline='') as f:
    w = csv.writer(f, lineterminator='\n')
    w.writerow(['ID','Feature','Renderer','Iris','Disposition','Commits','Evidence','Remaining check'])
    for key, row in entries.items():
        for backend, modes in row['cases'].items():
            for mode, state in modes.items():
                scoped = [u for u in row['history'] if backend in u.get('backends', backends)
                          and mode in u.get('iris',iris)]
                w.writerow([key,row['feature'],backend,mode,state,
                            ' '.join(dict.fromkeys(u['commit'] for u in scoped)) or fork[:8],
                            '; '.join(dict.fromkeys([row['runtime']] + [u['evidence'] for u in scoped])),
                            row['remaining']])
with (dest/'features.md').open('w', encoding='utf-8') as f:
    f.write('# Feature index for the 26.4 candidate\n\n')
    f.write('Use the ID to find the twelve renderer and Iris dispositions in [cases.csv](cases.csv). '
            'The [register](register.json) holds the reference, original behavior, scoped revision history and remaining checks. '
            'A row can have several distinct backend changes. The summary shows the latest recorded observation.\n')
    area = None
    for key,row in entries.items():
        if area != row.get('area','Additional findings'):
            area = row.get('area','Additional findings')
            f.write('\n## ' + area + '\n\n| ID | Feature | Current observation | Evidence |\n| --- | --- | --- | --- |\n')
        def clean(s):
            return s.replace('|','\\|').replace('\n',' ').replace(chr(8212),', ').replace(chr(8230),'')
        evidence = row['history'][-1]['evidence'] if row['history'] else row['runtime']
        link = evidence.removeprefix('docs/parity/') if evidence.startswith('docs/parity/') else '../../../verification-26.4/parity-implementation/' + evidence
        f.write('| ' + key + ' | ' + clean(row['feature']) + ' | ' + clean(row['current']) + ' | [' + Path(evidence).name + '](' + link + ') |\n')
print(len(entries), 'assessments,', len(entries)*12, 'backend and Iris cases')
print('Rows with scoped changes or findings:', sum(bool(r['history']) for r in entries.values()))
print(Counter(s for r in entries.values() for modes in r['cases'].values() for s in modes.values()))
