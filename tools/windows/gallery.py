"""Build a local offline viewer from the original PNGs, checking each against its manifest."""
import base64
import json
import sys
from pathlib import Path
from compare import sha

repo = Path(__file__).resolve().parents[2]
runs = repo.parent / 'runs'
profiles = {}
for stem in ('views', 'final-ocean-gl', 'final-ocean-vk', 'ref-b-ocean', 'switch-final',
             'switch-cpu', 'integrated-views', 'integrated-gl-tour','integrated-vk-tour',
             'integrated-ocean', 'integrated-switch', 'integrated-cpu-switch'):
    profiles.update(json.loads((repo/'docs/parity'/f'windows-{stem}.json').read_text()))

images = {}
rows = []
def pair(group, left, right, prefix='tour'):
    for label, b in profiles[right]['views'].items():
        a = profiles[left]['views'][label]
        if a.get('dimensions') != b.get('dimensions'):
            continue
        for name, entry in ((left, a), (right, b)):
            path = runs/name/'screenshots'/f'{prefix}-{label}.png'
            digest = entry['sha256']
            if sha(path) != digest:
                raise ValueError(path)
            if digest not in images:
                images[digest] = base64.b64encode(path.read_bytes()).decode('ascii')
        count = b.get('pixels_gt32', b.get('gt32_vs_first'))
        note = 'No upstream shader control' if count is None else f'{count:,} pixels above 32'
        if a.get('pose') != b.get('pose'):
            note += ' · pose, weather or chunk counts differ'
        rows.append([group+' / '+right+' / '+label, left, right, a['sha256'], b['sha256'], note])

for target in ['water-vkpolicy','water-glpolicy','water-gl','water-vk','water-cpu','water-validation']:
    pair('4c553891 · 8 → 2 → 8', 'ref2', target, 'check')
pair('4c553891 · shoreline', 'ref-ocean', 'water-ocean')
pair('4c553891 · Iris', 'water-gl-switch', 'water-vk-switch')
pair('4c553891 · Iris', 'water-gl-switch', 'water-cpu-switch')
for target in ['water-opengl-tour','water-vulkan-tour']:
    pair('4c553891 · extended tour', 'ref-tour', target)
for target in ['final-policy', 'final-vkpolicy', 'final-gl', 'final-vk', 'final-cpu',
               'final-cpu-default', 'ref3', 'final-nvidium']:
    pair('8 → 2 → 8', 'ref2', target, 'check')
for target in ['ref-b-ocean', 'final-ocean-gl', 'final-ocean-vk']:
    pair('Shoreline', 'ref-ocean', target)
for target in ['final-vk-switch', 'final-cpu-switch']:
    pair('Iris', 'final-gl-switch', target)

html = """<!doctype html><html lang="en"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Voxy · native comparisons</title>
<style>
body{background:#11181c;color:#ecf5f9;font:16px system-ui;margin:3vw auto;width:min(94vw,1150px)}
h1{font-size:clamp(22px,4vw,37px);margin:.4em 0}
small,output{color:#7bdbc6}select,button{border:1px solid #536772;background:#203340;color:white;
font:inherit;border-radius:6px;padding:.55em;min-width:0}select{flex:1}
nav,header{display:flex;justify-content:space-between;gap:.5em;margin:1em 0;flex-wrap:wrap}
figure{position:relative;margin:0}img{width:100%;display:block}#b{position:absolute;inset:0}
input{width:100%;accent-color:#64e5cd}pre{white-space:pre-wrap;overflow-wrap:anywhere;color:#aabec9}
</style>
<small>RTX 5090 &nbsp; / &nbsp; MINECRAFT 26.4 &nbsp; / &nbsp; 4c553891 + earlier e759e726 trials</small>
<h1>Voxy capture comparison</h1>
<nav><button id="prev" aria-label="Previous">←</button><select id="scene" aria-label="Scene"></select>
<button id="next" aria-label="Next">→</button></nav>
<header><b id="left"></b><output id="note"></output><b id="right"></b></header>
<figure><img id="a" alt="Left capture"><img id="b" alt="Right capture"></figure>
<input id="split" aria-label="Split position" type="range" value="50">
<p>Drag to compare original PNGs. Counts use the largest absolute RGB channel difference.
Unprefixed comparisons use e759e726. The extended tour includes newly generated terrain.
Iris compares two port renderers.</p>
<details><summary>PNG SHA-256</summary><pre id="hash"></pre></details>
<script>
const rows=ROWS, images=IMAGES, el=id=>document.getElementById(id), menu=el('scene')
rows.forEach(([title],i)=>menu.add(new Option(title,i)))
function show(i){
 menu.selectedIndex=(i+rows.length)%rows.length
 const [,l,r,a,b,n]=rows[menu.selectedIndex]
 el('left').textContent=l
 el('right').textContent=r
 el('note').textContent=n
 el('hash').textContent=[a,b].join(String.fromCharCode(10))
 el('a').src='data:image/png;base64,'+images[a]
 el('b').src='data:image/png;base64,'+images[b]
}
menu.onchange=()=>show(menu.selectedIndex)
el('prev').onclick=()=>show(menu.selectedIndex-1)
el('next').onclick=()=>show(menu.selectedIndex+1)
el('split').oninput=()=>el('b').style.clipPath='inset(0 0 0 '+el('split').value+'%)'
el('split').oninput()
show(0)
</script></html>"""
Path(sys.argv[1]).write_text(html.replace('ROWS', json.dumps(rows)).replace('IMAGES', json.dumps(images)),
                            encoding='utf-8')
print(len(rows), 'pairs from', len(images), 'distinct PNGs')
