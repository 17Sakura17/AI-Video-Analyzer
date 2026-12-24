import assert from 'node:assert/strict'
import fs from 'node:fs'
import {fileURLToPath} from 'node:url'
process.chdir(fileURLToPath(new URL('.',import.meta.url)))
export const read=name=>fs.readFileSync(name,'utf8')
export const load=name=>JSON.parse(read('results/'+name+'.json'))
export const questions=read('questions.txt').trim().split(/\r?\n/).filter(x=>!x.startsWith('#')).map(x=>{
  const [id,video,text,answer,keys,agent]=x.split('|')
  return {id,video,text,answer,gold:keys.split(' '),agent}
})
export const mean=a=>a.reduce((x,y)=>x+y,0)/a.length
export function score(order,gold,k){
  assert.equal(new Set(order).size,order.length)
  assert.ok(gold.length&&new Set(gold).size===gold.length)
  const found=order.slice(0,k).map((x,i)=>gold.includes(x)?i+1:0).filter(Boolean)
  return [found.length/gold.length,found.length?1/found[0]:0,Number(found.length>0)]
}
assert.deepEqual(score(['x','y','a','b'],['b','a'],3),[.5,1/3,1])
assert.deepEqual(score([],['a'],5),[0,0,0])
assert.throws(()=>score(['a','a'],['a'],3))
assert.equal(new Set(questions.map(q=>q.id)).size,40)
const videos=s=>new Set(questions.filter(q=>q.id.startsWith(s)).map(q=>q.video))
assert.equal(videos('D').intersection(videos('T')).size,0)
export function metrics(phase){
  const trials=load(phase)
  const result={}
  for(const group of new Set(trials.map(x=>x.group))){
    const rows=trials.filter(x=>x.group===group).map(r=>{
      const q=questions.find(q=>q.id===r.id)
      assert.equal(q.id[0],phase==='test'?'T':'D')
      const items=load('sources-'+q.video)
      for(const key of [...r.order,...q.gold]) assert.equal(items[key].mediaId,+q.video)
      return {id:q.id,gold:q.gold,order:r.order,values:[3,5].flatMap(k=>score(r.order,q.gold,k))}
    })
    assert.equal(rows.length,20)
    assert.equal(new Set(rows.map(r=>r.id)).size,20)
    result[group]={rows,avg:rows[0].values.map((_,i)=>mean(rows.map(x=>x.values[i])))}
  }
  return result
}
if(process.argv[2] && process.argv[1].endsWith('metrics.mjs')){
  for(const [g,{avg,rows}] of Object.entries(metrics(process.argv[2]))){
    console.log(g,avg.map(v=>v.toFixed(4)).join(' '),rows.filter(r=>r.values[0]<1).map(x=>x.id).join(' '))
  }
}
