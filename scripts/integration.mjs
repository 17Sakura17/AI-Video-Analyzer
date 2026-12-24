// Run only against scripts/compose.integration.yml. No .env files or external AI calls.
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { spawn, execFileSync } from 'node:child_process'
import { createWriteStream, readFileSync, writeFileSync, mkdirSync } from 'node:fs'
import { resolve } from 'node:path'
import { once } from 'node:events'
import { randomUUID } from 'node:crypto'
import { setTimeout as pause } from 'node:timers/promises'

const base = 'http://127.0.0.1:29090'
const fixture = 'http://127.0.0.1:29091'
const claim = '【视频原文】太阳能可以发电'
const quote = '太阳能可以发电'
const calls = {}
const collection = 'it_' + randomUUID().replaceAll('-', '')
async function vectorRequest(path, body) {
  const response = await fetch('http://127.0.0.1:26333/collections/'+collection+'/points/'+path,{
    method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(body), signal:AbortSignal.timeout(5000)
  })
  assert.equal(response.ok, true, 'Test Qdrant '+path)
  return (await response.json()).result
}
async function points(mediaId) {
  const result = await vectorRequest('scroll', {limit:10, with_payload:true,
    filter:{must:[{key:'mediaId',match:{value:mediaId}}]}})
  return result.points.map(point => point.id).sort()
}
const count = name => { calls[name] = (calls[name] || 0) + 1 }
function reply(prompt) {
  if (prompt.includes('只做路由')) {
    count('route')
    const input = prompt.split('输入 ').at(-1)
    const strategy = input.includes('比较') ? 'MAP_REDUCE' : input.includes('总结') ? 'PEC' : 'STUFF'
    const sources = input.includes('画面') ? ['ASR','OCR'] : input.includes('评论') ? ['ASR','COMMENT'] : ['ASR']
    return {strategy, sources}
  }
  if (prompt.includes('统一') && prompt.includes('共同点、冲突') || prompt.includes('共用的 1 至'))
    return {dimensions:['能源用途']}
  if (prompt.includes('独立提取这一部')) {
    count('map')
    const ref = prompt.split('用户目标及 VideoContext：').at(-1).match(/"ref":"(V\d+E\d+)"/)?.[1]
    count(ref)
    if (ref === 'V3E1' && calls[ref] === 1) return null // One invalid model reply forces real MQ redelivery.
    return {points:[{dimension:'能源用途',view:quote,ref}]}
  }
  if (prompt.includes('逐段绑定全部')) {
    count('reduce')
    return { sections:[{heading:'能源用途', text:'视频1、视频2与视频3均提到太阳能发电', refs:['V1E1','V2E1','V3E1']}] }
  }
  if (prompt.includes('逐段核对完整') || prompt.includes('的 Critic') || prompt.includes('unsupportedClaims')) {
    count('critic')
    return { passed:true,feedback:[],unsupported:[],missingRequirements:[],unsupportedClaims:[],requiredTimestamps:[] }
  }
  if (prompt.includes('understoodGoal') && !prompt.includes('的 Executor')) {
    count('planner')
    return {understoodGoal:'总结太阳能',tasks:['说明太阳能的用途']}
  }
  if (prompt.includes('的 Executor')) {
    count('answer')
    if (/SOLAR\s+POWER/i.test(prompt)) count('ocrEvidence')
    return {title:'太阳能',conclusions:[claim],evidence:[{source:'ASR',timestampMs:0,claim,content:quote}],suggestions:[]}
  }
  if (prompt.includes('semanticQuery')) return { semanticQuery:'太阳能',keywords:['太阳能'],visualKeywords:[] }
  return {segmentSummary:quote,keywords:['太阳能']}
}

const fake = createServer(async (req,res) => {
  const parts = []
  for await (const chunk of req) parts.push(chunk)
  res.setHeader('content-type','application/json')
  const send = data => res.end(JSON.stringify(data))
  if (req.url.endsWith('transcriptions')) {
    count('asr')
    return send({text:quote + '，这是本次实验的结论。'})
  }
  const body = JSON.parse(Buffer.concat(parts))
  if (req.url.endsWith('embeddings')) {
    count('embedding')
    return send({data:[body.input].flat().map((_,index) => ({index,embedding:Array(1024).fill(0.03125)}))})
  }
  const content = JSON.stringify(reply(body.messages.at(-1).content))
  send({id:'test',model:'fixture',created:1,object:'chat.completion',usage:{prompt_tokens:30,completion_tokens:20,total_tokens:50},
    choices:[{index:0,message:{role:'assistant',content},finish_reason:'stop'}]})
})
await new Promise((ok,fail) => fake.once('error',fail).listen(29091,'127.0.0.1',ok))
const env = Object.fromEntries(Object.entries(process.env).filter(([name]) =>
  /^(PATH|JAVA_HOME|HOME|USERPROFILE|WINDIR|SystemRoot|TEMP|TMP|APPDATA|LOCALAPPDATA|TESSDATA_PREFIX|COMSPEC)$/i.test(name)))
Object.assign(env,{
  DB_URL:'jdbc:mysql://127.0.0.1:23306/ai_video_analyzer_it?useSSL=false&allowPublicKeyRetrieval=true',
  DB_USERNAME:'test', DB_PASSWORD:'test-only', REDIS_HOST:'127.0.0.1', REDIS_PORT:'26379', REDIS_PASSWORD:'test-only',
  MINIO_ENDPOINT:'http://127.0.0.1:29000',MINIO_ACCESS_KEY:'test-user',MINIO_SECRET_KEY:'test-only',
  QDRANT_URL:'http://127.0.0.1:26333',QDRANT_COLLECTION:collection,ROCKETMQ_NAME_SERVER:'127.0.0.1:29876',
  SERVER_PORT:'29090',SILICONFLOW_API_KEY:'local-test',SILICONFLOW_BASE_URL:fixture+'/v1',
  ASR_URL:fixture+'/transcriptions', YOUTUBE_DOWNLOAD_APPROVED:'false', YOUTUBE_API_KEY:''
})
if (process.argv.includes('--chunks')) {
  // Exercise the opt-in comparison using deterministic local transcripts and remote-service doubles.
  const dir = resolve('server/target/chunk-fixture')
  mkdirSync(dir, { recursive: true })
  try {
    execFileSync('ffmpeg',['-loglevel','error','-y','-f','lavfi','-i','color=blue:s=64x64:r=1:d=780',
      '-c:v','libx264',resolve(dir,'phase5.mp4')],{ windowsHide:true })
    const segments = Array.from({length:13}, (_,i) => ({startMs:i*60000,endMs:(i+1)*60000,
      transcript:quote+'。这是第'+(i+1)+'分钟的演示。',ocrTexts:[],evidenceFrames:[]}))
    writeFileSync(resolve(dir,'fixture.json'),JSON.stringify({source:'local-it',userGoal:'',segments}))
    const win = process.platform === 'win32'
    const command = win ? ['/d','/c','mvnw.cmd -o -Dtest=ChunkComparisonTest test']
      : ['mvnw','-o','-Dtest=ChunkComparisonTest','test']
    const child = spawn(win ? 'cmd.exe' : 'sh',command,{cwd:'server',windowsHide:true,stdio:'inherit',
      env:{...env,CHUNK_LIVE_FIXTURE:dir,EMBEDDING_MODEL:'fixture',LLM_MODEL:'fixture',LLM_ENABLE_THINKING:'false'}})
    const [code] = await once(child,'exit')
    assert.equal(code,0)
    assert.ok(calls.embedding > 0)
  } finally { fake.close() }
  process.exit(0)
}

const log = createWriteStream('server/target/integration.log')
const java = spawn('java',['-Xmx768m','-Dfile.encoding=UTF-8','-jar','server/target/AI-Video-Analyzer.jar'],
  {env,windowsHide:true,stdio:['ignore','pipe','pipe']})
java.stdout.pipe(log)
java.stderr.pipe(log,{end:false})
async function wait(read, done, name, seconds=90) {
  for(let i=0;i<seconds*2;i++) {
    if(java.exitCode !== null) throw Error('Application stopped, see server/target/integration.log')
    const data = await read()
    if(done(data)) return data
    await pause(500)
  }
  throw Error('Timeout '+name)
}
async function call(path, method='GET', body, token, expected) {
  const headers = token ? {Authorization:'Bearer '+token} : {}
  if (typeof body === 'string') headers['Content-Type']='application/json'
  const res = await fetch(base+path,{method,headers,body,signal:AbortSignal.timeout(20000)})
  if(expected) {assert.equal(res.status,expected,path); return}
  const payload = await res.json()
  assert.equal(res.ok,true,path+' '+payload.message)
  return payload.data
}
async function login() {
  const account = JSON.stringify({username:'it'+randomUUID().slice(0,8),password:'MyLocalTest123!'})
  await call('/user/register','POST',account)
  return (await call('/user/login','POST',account)).token
}
const terminal = e => ['COMPLETED','PARTIAL','FAILED'].includes(e?.state)
try {
  await wait(() => fetch(base+'/health').then(r=>r.ok).catch(()=>false),Boolean,'startup')
  console.log('Application started')
  const token = await login()
  assert.ok(token)
  const post = (path,body) => call(path,'POST',body,token)
  const get = path => call(path,'GET',null,token)
  const other = await login()
  const ids = []
  for (const color of ['blue','red','green']) {
    const path = 'server/target/test-'+color+'.mp4'
    execFileSync('ffmpeg',['-loglevel','error','-y','-f','lavfi','-i','color='+color+':s=640x360:d=2','-f','lavfi',
      '-i','sine=frequency=440:duration=2',
      ...(color === 'blue' ? ['-vf',"drawtext=text='SOLAR POWER':font=Arial:fontsize=56:fontcolor=white:x=(w-text_w)/2:y=(h-text_h)/2"] : []),
      '-c:v','libx264','-c:a','aac','-shortest',path],{windowsHide:true})
    const bytes=readFileSync(path)
    const id=await post('/media/init-upload?filename=it.mp4&totalChunks=2')
    const merge = '/media/complete-upload?uploadId='+id
    for (let i=0;i<2;i++) {
      const data=new FormData()
      data.set('file', new Blob([i ? bytes.subarray(1024) : bytes.subarray(0,1024)]),'clip.part')
      await post('/media/upload-chunk?uploadId='+id+'&chunkIndex='+i+'&totalChunks=2',data)
      if (!i) assert.deepEqual(await get('/media/upload-status?uploadId='+id),[0])
    }
    const video = await post(merge)
    assert.equal((await post(merge)).id, video.id)
    ids.push(video.id)
  }
  console.log('Chunk resume and duplicate merge passed',ids)
  const goal = '结合画面说明太阳能的用途是什么'
  const args = new URLSearchParams({id:ids[0],goal})
  const receipts = await Promise.all(Array.from({length:6},()=>post('/analysis/ai?'+args)))
  assert.equal(new Set(receipts.map(t => t.taskId)).size,1)
  const taskId = receipts[0].taskId
  assert.ok(taskId)
  args.set('taskId',taskId)
  const status = '/analysis/analysis-status?'+args
  await call(status,'GET',null,other,403)
  const done = await wait(()=>get(status),terminal,'Stuff')
  assert.equal(done.state,'COMPLETED',done.message)
  assert.ok(done.result.includes(quote))
  assert.equal(calls.route,1)
  assert.equal(calls.answer,1)
  assert.equal(calls.critic,undefined)
  const stream=await fetch(base+'/analysis/analysis-events?'+args,{headers:{Authorization:'Bearer '+token},signal:AbortSignal.timeout(5000)})
  assert.match(await stream.text(),/COMPLETED/)
  console.log('Stuff, concurrent deduplication, ownership and SSE reconnect passed')
  assert.equal(calls.ocrEvidence, 1, 'Tesseract output must reach executor')
  const generated = await points(ids[0])
  assert.equal(generated.length, 1)
  await vectorRequest('delete?wait=true', {points:generated})
  assert.deepEqual(await points(ids[0]), [])
  const second=new URLSearchParams({id:ids[0],goal:'总结太阳能用途'})
  const deeper=await post('/analysis/ai?'+second)
  assert.notEqual(deeper.taskId,taskId)
  second.set('taskId',deeper.taskId)
  const pec=await wait(()=>get('/analysis/analysis-status?'+second),terminal,'PEC')
  assert.equal(pec.state,'COMPLETED',pec.message)
  assert.equal(calls.asr,1)
  assert.equal(calls.planner,1)
  assert.equal(calls.critic,1)
  assert.deepEqual(await points(ids[0]),generated)
  console.log('PEC, real OCR, missing Qdrant point recovery and ASR reuse passed')
  const lib = await post('/media/libraries?name=integration')
  const root = '/media/libraries/'+lib.id
  for (const id of ids) await post(root+'/members/'+id)
  const ask = mediaIds => post(root+'/jobs',JSON.stringify({mediaIds,question:'比较太阳能的用途'}))
  const task = await ask(ids)
  assert.equal((await ask([...ids].reverse())).id,task.id)
  const job = await wait(()=>get(root+'/jobs/'+task.id),j=>terminal(j.event),'Map-Reduce')
  assert.equal(job.event.state,'COMPLETED',job.event.message)
  assert.equal(job.answer.strategy,'MAP_REDUCE')
  assert.deepEqual(job.answer.evidence.map(e=>e.original.mediaId).sort(),[...ids].sort())
  assert.equal(calls.map,4)
  assert.deepEqual([calls.V1E1,calls.V2E1,calls.V3E1],[1,1,2])
  assert.equal(calls.asr,3)
  assert.equal(calls.route,3)
  assert.equal(calls.reduce,1)
  await call(root+'/jobs/'+task.id,'GET',null,other,404)
  await call(root+'/members/'+ids[2],'DELETE',null,token)
  await call(root+'/jobs/'+task.id,'GET',null,token,403)
  console.log('Map-Reduce A/B/C recovery, ownership, membership revocation and set identity passed')
  const extra = new URLSearchParams({id:ids[0],goal:'请说明语音和评论的看法'})
  extra.set('taskId',(await post('/analysis/ai?'+extra)).taskId)
  const partial = await wait(()=>get('/analysis/analysis-status?'+extra),terminal,'partial sources')
  assert.equal(partial.state,'PARTIAL',partial.message)
  assert.match(partial.result,/COMMENT.*不可用.*授权/)
  assert.equal(calls.asr,3)
  console.log('Missing comment permission reported as PARTIAL')
  const sameContent = async user => {
    const body = new FormData()
    body.set('file',new Blob([readFileSync('server/target/test-blue.mp4')],{type:'video/mp4'}),'another.mp4')
    const copy = await call('/media/upload','POST',body,user)
    assert.notEqual(copy.id,ids[0])
    const request = new URLSearchParams({id:copy.id,goal})
    const receipt = await call('/analysis/ai?'+request,'POST',null,user)
    assert.notEqual(receipt.taskId,taskId)
    request.set('taskId', receipt.taskId)
    const answer = await wait(()=>call('/analysis/analysis-status?'+request,'GET',null,user),terminal,'content ownership')
    assert.equal(answer.state,'COMPLETED', answer.message)
  }
  await sameContent(token)
  assert.equal(calls.asr,3)
  await sameContent(other)
  assert.equal(calls.asr,4)
  assert.equal(calls.route,6)
  assert.equal(calls.answer,5)
  console.log('Identical media reuses ASR within owner and re-parses across users')
  const upload = type => post('/media/upload-url?importType='+type+'&url=https://youtu.be/Abcd0123_-Z')
  const refs = await Promise.all(Array.from({length:5},()=>upload('AVAILABLE')))
  const ref = refs.find(r=>r.importTaskId)
  assert.equal(new Set(refs.map(r=>r.importTaskId).filter(Boolean)).size,1)
  assert.ok(ref.importTaskId)
  const imported = await wait(()=>get('/media/imports/'+ref.importTaskId),r=>terminal(r.event),'import')
  assert.equal(imported.media.status,'REFERENCE')
  await call('/media/imports/'+ref.importTaskId,'GET',null,other,404)
  assert.equal((await upload('AVAILABLE')).mediaId, imported.mediaId)
  await call('/analysis/ai?id='+imported.mediaId,'POST',null,token,400)
  const denied = await upload('ORIGINAL')
  const failure = await wait(()=>get('/media/imports/'+denied.importTaskId),r=>terminal(r.event),'authorization')
  assert.equal(failure.event.state,'FAILED')
  console.log('Reference import, duplicate URL and original denial passed')
} finally {
  console.log('fixture calls',calls)
  java.kill()
  fake.close()
}
