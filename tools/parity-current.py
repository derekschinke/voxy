"""Refresh the case index from the immutable audit, two Git trees and a tested package.

The result labels below are authored for this review. Never carry them forward to
another JAR just because its sources have the same names.
"""
import argparse
import collections
import csv
import hashlib
import io
import itertools
import json
from pathlib import Path
import re
import subprocess
import zipfile

base = Path(__file__).resolve().parents[1]
docs = base / 'docs/parity'


def check(value, message):
    if not value:
        raise SystemExit(message)


def rows(file):
    with (docs / file).open(newline='', encoding='utf-8') as handle:
        return list(csv.DictReader(handle))


def tree(revision):
    data = subprocess.check_output(['git', 'ls-tree', '-r', '-z', revision], cwd=base)
    return {path: header.split()[2] for header, path in
            (entry.split('\t', 1) for entry in data.decode().split('\0') if entry)}


def ids(ranges):
    for word in ranges.split():
        area, start, end = re.fullmatch(r'([a-z]+)(\d+)(?:-(\d+))?', word).groups()
        for i in range(int(start), int(end or start) + 1):
            yield f'{area}{i:02d}'


def key(row):
    return row['ID'], row['Renderer'], row['Iris']


catalog = {}
def group(ranges, result, reference, followup):
    for name in ids(ranges):
        check(name not in catalog, 'Overlap at ' + name)
        catalog[name] = result, reference, followup


# The same CPU observation is repeated across rows so that filtering by backend
# preserves it. Each is a single finding and has no associated native GPU pass.
paired = 'Paired data matched'
unit = 'Scoped local test'
game = 'Local client test'
device = 'Native comparison open'
outside = 'External environment needed'
policy = 'Behavior differs'
absent = 'No working upstream feature'
report = 'current-results.md'
model = 'equivalence-checks.md'
settings = 'config-checks.md'
storage = 'storage-checks.md'
network = 'multiplayer-checks.md'

group('bu01-10 bu12-13 bu16-17 bu19', unit, report,
      'Run the package on other target platforms and with the lowest supported dependency set.')
group('bu11 da43-44', unit, 'software-checks.md', 'Check platform packaging and processor discovery on the target OS and architecture.')
group('bu18', outside, report, 'Hosted Actions and its published artifacts require a hosted run.')
group('bu14 da39 in32-33', game, 'chunky-checks.md',
      'Repeat recovery on other platforms and compatible Chunky versions. Normal shutdown and injected callback errors were tested.')
group('bu15', unit, report, 'Smoke checks only. Compare throughput under controlled, matched loads.')
group('co01 co04-09 co11-15 in06 in30 in34', game, settings, 'Compare UI, scheduling and visible effects on native targets.')
group('co02-03', policy, report, 'Default recovery protects the original. The 26.3 reset behavior is opt-in. Check platform permissions.')
group('co10', device, report, 'All 1,015 distance settings checked on CPU. Measure actual native residency and movement at high distances.')
group('co17', paired, settings, 'Only en_us is packaged. Verify fallback layout at additional UI scales.')
group('co16 in21 da18-19 x06', unit, storage, 'Check the deployment storage configuration on a copy of its cache.')
group('co18-30', game, report, 'Exercise permissions and path handling in the target client environment.')
group('co31', absent, settings, 'Neither version registers the proposed shortcuts. Debug switches were compared separately.')
group('co32-34 co36-55 re47-49 da47', device, 'diagnostics.md', 'Exercise applicable debug and device options on the target driver.')
group('co35 in04', unit, settings, 'Repeat lock contention on the target filesystem.')
group('in01-03 in05 in07-10', unit, report, 'Repeat startup, failure recovery, travel and disconnect on target devices.')
group('in12-14 in16-20', unit, network, 'Verify against an authenticated service, live proxy or Realm as applicable.')
group('in11 da40 da29 da33', absent, 'storage.md', 'Outside the functioning reference surface. Do not count as a parity pass.')
group('in15', policy, network, 'World ID from a configured server report or a manual identity is required when the address is unchanged.')
group('x13 in36-37', game, settings, 'Test remote recordings and existing external replay archives.')
group('in22-23 in25-29', device, 'terrain-checks.md', 'Compare observed mesh arrival, visibility, fade and unload in game.')
group('in24', game, settings, 'Repeat Bobby cache ingestion on a live server.')
group('in35', unit, storage, 'Check additional modded palettes with matching registries.')
group('in31 x21 x23 x25', device, report, 'Repeat Apple linking, pack draw and teardown with the current JAR.')
group('in38-39', unit, 'software-checks.md', 'Confirm viewport and draw behavior on VR or NVIDIA hardware. Local checks cover dispatch and injection.')
group('in44', unit, 'software-checks.md', 'Confirm behavior with compatible mods installed in a client.')
group('in40-42', game, settings, 'Compare first exported frames against the native capture after teleport and reload.')
group('in43 re36', device, 'vulkan-checks.md', 'Check real submission, timing and image completeness during recording.')
group('in45-46 da46', unit, settings, 'Test callers that consume the changed platform types.')
group('in47', unit, report, 'Upstream and previous port member checks passed. Verify external consumers and runtime backend selection.')
group('da01-03 da07-09 da14-17 da20-22 da25-28 da30-32 da34-38 da41-42 da45 x04-05 x10',
      unit, storage, 'Check deployment-specific stores, data versions and shutdown sequences on copied data.')
group('da23-24', paired, storage, 'Cross-version section and mapping comparison only. Check other platforms and existing deployments.')
group('da04-06 da10 da12 mo17', paired, model, 'Matched CPU fixture scope only. Check additional modded inputs.')
group('da13', paired, model, 'Default block and biome choices match. Optional voxy.waterFirstMip changes 143,595 of 196,608 cases. Test modded fluids separately.')
group('da11', policy, report, '26.3 lighting matched with voxy.upstreamRendering. Existing caches retain previously written data.')
group('mo13-14 mo32', unit, model, 'Compare cutouts and animation on native hardware with real resource packs.')
group('da48-65 x11', unit, storage, 'Repeat with external saves, tool versions, corrupt data and modded registries as applicable.')
group('re01-35 re37-46 x01 x03 x08-09 x12 x14 x18-20 x24', device, 'terrain-checks.md',
      'Measure native visibility, correctness and timing with matched scenes.')
group('mo01-12 mo15-16 mo18-31 mo33-38 x07 x22', device, model,
      'Compare matched geometry, materials and lighting in game on the target driver.')
group('ir01-35 x02 x15-17', device, 'shader-checks.md',
      'Use a compatible Iris and Sodium combination and compare the relevant shader behavior.')


def index(jar, revision, sha):
    audit = json.loads((docs / 'register.json').read_text())
    features = audit['assessments']
    check(features.keys() == catalog.keys(), f'ID differences: {features.keys() ^ catalog.keys()}')
    original, current = tree(audit['upstream']), tree(revision)
    baseline = rows('cases.csv')
    ordered = {key(row): row for row in rows('ordered-cases.csv')}
    renderers = ['desktop-gl', 'apple-gl41', 'native-vulkan', 'moltenvk']
    expected = set(itertools.product(features, renderers, ['absent', 'off', 'active']))
    check(len(expected) == len(baseline) == 3996 and set(map(key, baseline)) == expected, 'Incomplete case grid')
    check(len(ordered) == 46 and ordered.keys() == {key(r) for r in baseline
          if r['Disposition'] == 'Implementation required'}, 'Unexpected ordered case set')
    with zipfile.ZipFile(jar) as archive:
        check(json.loads(archive.read('fabric.mod.json'))['custom']['commit'] == revision, 'Wrong embedded commit')
        check(archive.testzip() is None, 'Corrupt package')
    check(hashlib.sha256(jar.read_bytes()).hexdigest() == sha, 'Unexpected package digest')
    counts = collections.Counter()
    output = io.StringIO(newline='')
    writer = csv.writer(output, lineterminator='\n')
    writer.writerow(['ID', 'Feature', 'Renderer', 'Iris', 'Reviewed revision', 'Scope of finding',
                     'Evidence guide', 'Remaining check', 'Ordered checkpoint', 'Original disposition',
                     'Same path and bytes', 'Changed or new paths', 'Paths no longer present'])
    for row in baseline:
        name, renderer, iris = key(row)
        assessment = features[name]
        paths = set(assessment['currentSource']) | set(assessment.get('upstreamSource', [])) | set(assessment['forkSource'])
        same = sum(p in current and current[p] == original.get(p) for p in paths)
        missing = sum(p not in current for p in paths)
        result, evidence, followup = catalog[name]
        earlier = ordered.get(key(row), {})
        if earlier:
            followup = earlier['Remaining check']
        if renderer in ('native-vulkan', 'moltenvk') and result == device:
            evidence = 'vulkan-checks.md'
            if name == 'ir25' and iris == 'active':
                followup = 'Check native Vulkan depth exports, the Photon ocean edge and matched upstream reflections.'
            if name in set(ids('mo13-14 re09 re22 re30-32')):
                evidence = 'vulkan-terrain-checks.md'
        if name.startswith('ir') and iris != 'active':
            followup = 'Verify the inactive integration stays isolated. Pack behavior is assessed in active rows.'
        if name == 'co10':
            evidence = report
            followup = catalog[name][2]
        if name in ('mo37', 'ir31') and iris == 'active':
            evidence = 'shader-checks.md'
            followup = 'Compare distant water, depth and reflections against the matched native pack route.'
        if name in ('re43', 'x02') and renderer in ('desktop-gl', 'apple-gl41') and iris != 'active':
            evidence = 'shader-checks.md'
            followup = 'Check the native fog range and short-distance wall with the pack inactive. Compare the optional unstretched range.'
        if name in ('re20', 're21', 'x12') and renderer != 'apple-gl41':
            evidence = 'pressure-checks.md'
        if name in ('re38', 're40', 'ir26', 'in43') and renderer in ('native-vulkan', 'moltenvk'):
            evidence = 'vulkan-checks.md'
        if name in ('ir05', 'ir09', 'ir35') and renderer in ('apple-gl41', 'desktop-gl') and iris == 'active':
            evidence = 'iris-fallback-checks.md'
            followup = 'Verify patched and unpatched packs on the native driver. The 26.3 shader-on reference needs compatible dependencies.'
        if name in ('re09', 're40', 'mo13', 'mo14') and renderer == 'apple-gl41' and iris != 'active':
            evidence = 'gl41.md'
        if name in ('in36', 'in37', 'x13'):
            evidence = 'software-checks.md'
        check((docs / evidence).is_file(), 'Missing ' + evidence)
        counts[result] += 1
        writer.writerow([name, row['Feature'], renderer, iris, revision[:8], result, evidence, followup,
                         earlier.get('Status', ''), row['Disposition'], same, len(paths)-same-missing, missing])
    print('333 features, 3996 unique combinations and 46 ordered outcomes reconciled')
    for label, count in sorted(counts.items()):
        print(label, count)
    return output.getvalue()


def verify_evidence(folder, pin):
    """Check the archived files listed by the current review, including the exact JAR."""
    root = folder.resolve(strict=True)
    files = json.loads((docs / 'current-evidence.json').read_text())
    artifact = 'follow-up/closure/combined/' + pin['filename']
    check(files.get(artifact) == pin['sha256'], 'Evidence has the wrong JAR or no JAR')
    for name, expected in files.items():
        path = (root / name).resolve()
        check(path.is_relative_to(root) and path.is_file(), 'Missing or invalid evidence path ' + name)
        sha = hashlib.sha256()
        with path.open('rb') as stream:
            for block in iter(lambda: stream.read(1024 * 1024), b''):
                sha.update(block)
        check(sha.hexdigest() == expected, 'Evidence checksum mismatch for ' + name)
    print(f'Checked {len(files)} archived files against the evidence manifest')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('jar', type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--write', action='store_true')
    mode.add_argument('--evidence-root', type=Path, help='Also verify the files under the parity-implementation directory')
    args = parser.parse_args()
    pin = json.loads((docs / 'current-package.json').read_text())
    content = index(args.jar, pin['revision'], pin['sha256'])
    target = docs / 'current-cases.csv'
    if args.write:
        target.write_bytes(content.encode())
    else:
        check(target.read_bytes() == content.encode(), 'Case list changed')
        if args.evidence_root:
            verify_evidence(args.evidence_root, pin)
