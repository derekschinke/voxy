"""Compare the published audit with a clean candidate's public surfaces. Requires Java 25."""
import csv
import json
import re
import subprocess as sp
import sys
import tempfile
from collections import Counter
from pathlib import Path

kit = Path(sys.argv[1]).resolve()
out = Path('docs/parity')
upstream = '1db539c05e86e9d655f4ba4af1a349ef239c938f'
base = 'dfcd3742c700a5efc67758771d47fea1388a8bd6'
client = 'src/main/java/me/cortex/voxy/client/'


def read(name):
    with open(kit / (name + '.csv'), encoding='utf-8-sig', newline='') as f:
        return list(csv.DictReader(f))


def source(rev, path):
    return sp.check_output(['git', 'show', rev + ':' + path], text=True)


def csvout(name, rows):
    with (out / name).open('w', encoding='utf-8', newline='') as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0]), lineterminator='\n')
        w.writeheader()
        w.writerows(rows)


with tempfile.TemporaryDirectory() as tmp:
    sp.check_call(['javac', '-d', tmp, kit / 'SourceIndex.java'])
    index = sp.check_output(['java', '-cp', tmp, 'SourceIndex', Path.cwd()], text=True)
decl = {}
properties = {}
for line in index.splitlines():
    kind, owner, name, path, num = line.split('\t')
    if kind == 'property':
        properties.setdefault(owner, []).append(path + '#L' + num)
    else:
        decl[kind, owner, name.replace('me.cortex.voxy.client.core.gl.GlBuffer', 'GlBuffer')] = path + '#L' + num

def disposition(owner, name):
    simple = owner.split('.')[-1]
    if simple == 'DebugEntries':
        if name.startswith('onRebuild'):
            return ('Generic change', '26.4 requires ResourceKey. Map and List still erase to the original types.')
        return ('Game API change', 'The 26.4 debug registry uses ResourceKey. The field descriptor changed.')
    if simple == 'IrisUtil':
        return ('Runtime query', 'Call supportsOpenGlShaders or usesPackFragments after backend selection.')
    if simple == 'IrisVoxyRenderPipelineData':
        return ('Dynamic targets', 'IntSupplier arrays follow Iris buffer swaps. An int array can become stale.')
    if simple == 'CustomUniformsAccessor':
        return ('Iris internals', 'The private Iris location map accessor is gone. PackUniforms and pipeline data resolve uniforms.')
    if name.startswith('INSTANCE'):
        return ('Lazy initialization', 'An eager GL singleton may run with no GL context. Resolve the active stream or index buffer lazily.')
    if simple == 'UploadStream':
        if name.startswith('alignUp('):
            return ('Inherited static', 'Static alignment is available from AbstractUploadStream with the same parameters.')
        return ('Instance method', 'Use the selected stream for device alignment. The old invokestatic call is incompatible.')
    if simple in {'ColumnStreamedBoundStore','StreamedBoundStore','IBoundStore'}:
        return ('Backend interface', 'IDeviceBuffer supports non-GL storage. Returning GlBuffer would misrepresent the Vulkan path.')
    if simple == 'Viewport':
        return ('Backend interface', 'IRenderList represents the active rendering API. The previous GL return descriptor changed.')
    if simple in {'AbstractSectionRenderer','ModelBakerySubsystem'}:
        return ('Backend interface', 'IModelStore admits Vulkan storage. An unconditional concrete GL field or return is unsafe.')
    raise ValueError((owner, name))


rows = []
for r in read('declarations'):
    if r['Presence'] != 'Upstream only':
        continue
    key = r['Kind'], r['Owner'], r['Source signature']
    found = decl.get(key)
    state, note = ('Restored declaration', 'Source index match. See LegacyInterfaceTest, MemoryCopyTest and ModelIdentityTest for executed subsets.') if found else disposition(*key[1:])
    rows.append(dict(kind=key[0], owner=key[1], declaration=key[2], result=state,
                     reference=r['Upstream URL'], candidate=found or '', explanation=note))
assert len(rows) == 58
csvout('declarations.csv', rows)
print('58 upstream-only declarations:', dict(Counter(r['result'] for r in rows)))
props = read('properties')
prop_set = lambda side: {r['Name'] for r in props if r['Side'] == side}
p0, p1 = prop_set('Upstream'), prop_set('Fork')
csvout('properties.csv', [dict(name=k, upstream=k in p0, baseline=k in p1, candidate=k in properties,
                                locations=' '.join(properties.get(k, []))) for k in sorted(p0 | p1 | properties.keys())])
print('Property names:', len(p0), len(p1), len(properties), 'removed from fork:', sorted(p1 - properties.keys()))
settings = {}
commands = {}
for revision in (upstream, base, 'HEAD'):
    cfg = source(revision, client+'config/VoxyConfig.java')
    settings[revision] = dict(re.findall(r'^    public (?:boolean|float|String|int) (\w+)([^;\n]*);$', cfg, re.M))
    src = source(revision, client+'VoxyCommands.java') + source(revision, client+'VoxyClient.java')
    commands[revision] = re.findall(r'ClientCommands\.(literal|argument)\("([^"]+)"', src)
print('Defaults:', settings['HEAD'])
print('Compared with upstream:', {k:(v, settings['HEAD'].get(k)) for k,v in settings[upstream].items() if settings['HEAD'].get(k)!=v})
print('Command and argument occurrences:', commands['HEAD'])
assert not Counter(commands[upstream]) - Counter(commands['HEAD'])
assert not Counter(commands[base]) - Counter(commands['HEAD'])
assert not settings[upstream].keys() - settings['HEAD'].keys()
lang = json.loads(Path('src/main/resources/assets/voxy/lang/en_us.json').read_text())
literal_keys = {k for p in Path('src/main/java').rglob('*.java')
                for k in re.findall(r'\btranslatable\("(voxy\.[^"]+)"\s*[,)]', p.read_text())}
print('Literal translation keys:', len(literal_keys), 'missing:', sorted(literal_keys - lang.keys()))
mixins = set()
for cfg in Path('src/main/resources').glob('*.mixins.json'):
    data = json.loads(cfg.read_text())
    for group in ['client','mixins','server']:
        for name in data.get(group, []):
            mixins.add(name)
            assert Path('src/main/java', (data['package']+'.'+name).replace('.','/')+'.java').is_file()
oldmix = {r['Registration'] for r in read('mixins') if r['Fork URL']}
print('Registered mixins:', len(mixins), 'missing:', sorted(oldmix - mixins))
assert not oldmix - mixins
