import {createServer} from 'node:http'
import {spawn} from 'node:child_process'
import {randomUUID, createHash} from 'node:crypto'
import {appendFileSync, readFileSync, writeFileSync, existsSync, mkdirSync, renameSync} from 'node:fs'
import {gzipSync, gunzipSync} from 'node:zlib'
import {fileURLToPath} from 'node:url'
import {parseEnv} from 'node:util'
import {once} from 'node:events'

process.chdir(fileURLToPath(new URL('.',import.meta.url)))
const phase=process.argv[2], live=process.argv.includes('--live')
if(!['baseline','tune','test','agent','compare','fact','serial','replay'].includes(phase)) throw Error('invalid phase')
if(live && ['tune','replay'].includes(phase)) throw Error('Offline only')
const root='results', cache=root+'/cache', ledger=root+'/calls.jsonl'
mkdirSync(cache,{recursive:true})
const read=file=>readFileSync(file,'utf8')
const token=randomUUID()
const cfg=live ? parseEnv(read('../.env')) : {}
const chat='deepseek-ai/DeepSeek-V4.1-Flash', embed='BAAI/bge-m3'
if(live && (!cfg.SILICONFLOW_API_KEY || cfg.LLM_MODEL!==chat || cfg.EMBEDDING_MODEL!==embed ||
  cfg.LLM_ENABLE_THINKING!=='false' || cfg.SILICONFLOW_BASE_URL!=='https://api.siliconflow.cn/v1')) throw Error('Check model config')
const history=existsSync(ledger)?read(ledger).trim().split('\n').filter(Boolean).map(x=>JSON.parse(x)):[]
let count=history.filter(x=>x.event==='start'&&x.kind==='chat').length
if(live && existsSync(root+'/complete.json')) throw Error('Archived experiment. Use replay without --live.')
const log=x=>appendFileSync(ledger,JSON.stringify({time:new Date(),phase,...x})+'\n',{flush:true})
const pending=new Map()
let failed=false, hits=0
async function send(id,kind,path,body,file) {
  if(!live || failed) throw Error('offline cache miss '+id)
  if(count>=100) throw Error('100 LLM limit')
  // Exclusive durable reservation also protects against concurrent launchers.
  if(kind==='chat') writeFileSync(root+'/slot-'+(++count)+'.txt',id,{flag:'wx',flush:true})
  const task=read(root+'/.task.tmp').trim()
  log({event:'start',id,kind,task,model:body.model})
  const start=performance.now()
  const res=await fetch(cfg.SILICONFLOW_BASE_URL+path,{method:'POST',redirect:'error',
    headers:{Authorization:'Bearer '+cfg.SILICONFLOW_API_KEY,'Content-Type':'application/json'},
    signal:AbortSignal.timeout(110000),body:JSON.stringify(body)})
  if(!res.ok) throw Error('HTTP '+res.status)
  const result=await res.json()
  const ms=Math.round(performance.now()-start)
  delete result.id
  delete result.system_fingerprint
  if(kind==='chat') result.id='eval-'+id
  const raw=JSON.stringify(result)
  writeFileSync(file+'.tmp',gzipSync(raw),{flush:true})
  renameSync(file+'.tmp',file)
  log({event:'end',kind,id,task,ms,usage:result.usage})
  console.log(task,kind,ms,'ms',result.usage?.total_tokens,'tokens, LLM',count)
  return raw
}
const server=createServer(async(req,res)=>{
  try {
    const kind=req.url==='/embeddings'?'embedding':req.url==='/chat/completions'?'chat':null
    if(!kind||req.method!=='POST'||req.headers.authorization!=='Bearer '+token) return res.writeHead(403).end()
    let data=''
    req.setEncoding('utf8')
    for await(const chunk of req) data+=chunk
    const body=JSON.parse(data)
    if(body.model!==(kind==='chat'?chat:embed)) throw Error('model mismatch')
    // An independent timed serial Map must not be served the parallel result.
    const task=read(root+'/.task.tmp').trim()
    // FactChecker inserts today's date. Only replay the original dated fixture.
    if(!live && /^F\d+$/.test(task)) {
      for(const msg of body.messages) msg.content=msg.content.replace(/今天是\d{4}-\d{2}-\d{2}/g,'今天是2026-12-15')
    }
    const salt=task.endsWith('-serial')?'serial:':''
    const id=createHash('sha256').update(salt+JSON.stringify(body)).digest('hex')
    const file=cache+'/'+id+'.json.gz'
    let raw
    if(existsSync(file)){
      raw=gunzipSync(readFileSync(file))
      hits++
    }else{
      if(!pending.has(id)) pending.set(id,send(id,kind,req.url,body,file))
      raw=await pending.get(id)
    }
    res.writeHead(200,{'Content-Type':'application/json'}).end(raw)
  }catch(e){
    failed=true
    console.error(e.message)
    res.writeHead(500).end()
  }
})
server.listen(0,'127.0.0.1')
await once(server,'listening')
const win=process.platform==='win32'
const child=spawn(win?'cmd.exe':'sh',win?['/d','/c','mvnw.cmd -o -Dtest=PhaseSixTest test']:['mvnw','-o','-Dtest=PhaseSixTest','test'],{
  cwd:'../server',stdio:'inherit',env:{...process.env,EVAL_PHASE:phase,EVAL_TOKEN:token,EVAL_PORT:server.address().port}})
const [code]=await once(child,'exit')
server.close()
await Promise.allSettled(pending.values())
console.log({hits,count,failed})
process.exitCode=failed?1:code??1
