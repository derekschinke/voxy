"""Build a standalone filterable reader for the integrated case matrix."""
import csv
import json
import sys
from pathlib import Path

data=Path(__file__).resolve().parents[2]/'docs/parity/windows-water'
def read(file):
    with (data/file).open(encoding='utf-8',newline='') as stream:
        return list(csv.DictReader(stream))
features={row['ID']:row for row in read('features.csv')}
cases=read('cases.csv')
assert len(features)==333 and len(cases)==3996
template="""<!doctype html><html lang="en"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Voxy · evidence by case</title>
<style>
body{font:16px/1.5 system-ui;background:#10181d;color:#e1eaf0;margin:3vw auto;width:min(94vw,1180px)}
h1{font-size:clamp(22px,4vw,35px);margin:.2em 0}small,output,dt{color:#79dbc9}
header{position:sticky;top:0;background:#10181d;padding:.6em 0;display:flex;flex-wrap:wrap;gap:.6em}
input,select,button{font:inherit;background:#1c3341;border:1px solid #49616e;border-radius:5px;
padding:.45em;color:white;max-width:100%}input{flex:1}button,summary{cursor:pointer}
summary{padding:.8em 0;display:grid;grid-template-columns:2fr 1fr 1fr;gap:1em}
summary:hover{color:#79dbc9}details{border-bottom:1px solid #34464f}
details[open]{background:#192934;padding:0 1em}dd{margin:0 0 1em;overflow-wrap:anywhere}
nav{display:flex;gap:1em;align-items:center;margin:1em 0}
@media(max-width:700px){summary{grid-template-columns:1fr;gap:.1em}}
</style>
<small>VOXY · MINECRAFT 26.4 · 4c553891</small><h1>Evidence by case</h1>
<p>333 features across 3,996 cases. Select a row for its scope and remaining checks.
Repeated evidence keys refer to the same test. Windows CPU terrain runs are separate from Apple results.</p>
<header><input type="search" id="query" aria-label="Search" placeholder="Search features, observations or IDs">
<select id="Renderer" aria-label="Renderer"></select><select id="Iris" aria-label="Iris"></select>
<select id="Status" aria-label="Status"></select></header>
<nav><button id="back">Previous</button><output id="count"></output><button id="next">Next</button></nav>
<main id="rows"></main>
<script>
const cases=CASES,features=FEATURES,el=id=>document.getElementById(id), size=40
const filters=['Renderer','Iris','Status']
let start=0
function add(parent,tag,value){
 const item=document.createElement(tag)
 item.textContent=value
 parent.appendChild(item)
 return item
}
function update(index){
 const q=el('query').value.trim().toLowerCase()
 const hits=cases.filter(r=>filters.every(k=>!el(k).value||el(k).value===r[k])
    &&Object.values(r).join(' ').toLowerCase().includes(q))
 start=index
 el('rows').replaceChildren()
 el('count').textContent=hits.length?(start+1)+'–'+Math.min(start+size,hits.length)+' of '+hits.length:'No matches'
 el('back').disabled=start===0
 el('next').disabled=start+size>=hits.length
 for(const row of hits.slice(start,start+size)){
  const item=add(el('rows'),'details',''), head=add(item,'summary',''), f=features[row.ID]
  add(head,'strong','+  '+row.ID+' · '+row.Feature)
  add(head,'span',row.Renderer+' / '+row.Iris)
  add(head,'span',row.Status)
  const meta=add(item,'dl','')
  for(const key of ['Observed','Next or reason','Evidence key','26.3 audit','26.4 dev changes','Changes and policy','Port paths']){
   add(meta,'dt',key)
   add(meta,'dd',row[key]||f[key]||'None recorded')
  }
 }
}
for(const k of filters){
 el(k).add(new Option(k+' · all',''))
 for(const v of [...new Set(cases.map(r=>r[k]))].sort()) el(k).add(new Option(v,v))
 el(k).onchange=()=>update(0)
}
el('query').oninput=()=>update(0)
el('next').onclick=()=>update(start+size)
el('back').onclick=()=>update(start-size)
update(0)
</script></html>"""
def encode(obj):
    return json.dumps(obj).replace('<',r'\u003c')
Path(sys.argv[1]).write_text(template.replace('CASES',encode(cases)).replace('FEATURES',encode(features)),encoding='utf8')
