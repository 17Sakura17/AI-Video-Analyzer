// Integration test for the local pipeline. All three model APIs use fixed
// responses, never the real key. The normal API on 9090 is left untouched.
import { fileURLToPath } from 'node:url'
import {createServer} from 'node:http'
import {spawn} from 'node:child_process'
import {once} from 'node:events'
import {readFile,open} from 'node:fs/promises'
import {parseEnv} from 'node:util'
import {setTimeout as sleep} from 'node:timers/promises'
import assert from 'node:assert/strict'
const cfg = parseEnv(await readFile('.env','utf8'))
const tools = process.env.AI_VIDEO_ANALYZER_TOOLS || fileURLToPath(new URL('../../AI-Video-Analyzer-tools', import.meta.url))
const claim = '太阳能电池板可以将阳光转化为电能。'
const calls = new Set()
function reply(endpoint,bytes) {
  if (endpoint === '/v1/audio/transcriptions' && bytes.length > 5000) {
    calls.add('audio')
    return {text:claim}
  }
  if (endpoint === '/v1/embeddings') {
    calls.add('embedding')
    return {data:[{index:0,embedding:[1,0,0,0]}]}
  }
  if (endpoint !== '/v1/chat/completions') throw Error('Unexpected request')
  const {messages,model} = JSON.parse(bytes)
  const input = messages.at(-1).content
  const outputs = {
    strategy:{strategy:'PEC',sources:['ASR','OCR']},
    segmentSummary:{segmentSummary:claim,keywords:['太阳能']},
    semanticQuery:{semanticQuery:'太阳能',keywords:['太阳能'],visualKeywords:['SOLAR']},
    understoodGoal:{understoodGoal:'说明太阳能转换过程',tasks:['识别能量的来源及去向']},
    missingRequirements:{passed:true,feedback:[],missingRequirements:[],unsupportedClaims:[],requiredTimestamps:[]},
    timestampMs:{title:'本地接口测试',conclusions:[claim],evidence:[{timestampMs:0,source:'ASR',claim,content:claim}],suggestions:['回看视频开头。']}
  }
  const field = input.startsWith('你是 Video Agent 的 Critic') ? 'missingRequirements'
    : input.startsWith('你是 Video Agent 的 Executor') ? 'timestampMs'
    : input.startsWith('你是 Video Agent 的 Planner') ? 'understoodGoal'
    : Object.keys(outputs).find(k=>input.includes('"'+k+'"'))
  if (!field) throw Error('Unrecognized prompt')
  calls.add(field)
  if(input.includes('SOLAR ENERGY')) calls.add('ocr')
  return {id:'chatcmpl-fixture',object:'chat.completion',created:Math.floor(Date.now()/1000),model,
    choices:[{index:0,message:{role:'assistant',content:JSON.stringify(outputs[field])},finish_reason:'stop'}],
    usage:{prompt_tokens:100,completion_tokens:50,total_tokens:150}}
}
const gateway = createServer(async(req,res)=>{
  try {
    if(req.headers.authorization !== 'Bearer local-fixture-only') throw Error()
    const chunks=[]
    for await(const chunk of req) chunks.push(chunk)
    const body=reply(req.url,Buffer.concat(chunks))
    res.writeHead(200,{'Content-Type':'application/json'})
    res.end(JSON.stringify(body))
  }catch {res.writeHead(400);res.end()}
})
const logfile=await open(tools+'/offline-api.log','w')
let api
try {
  gateway.listen(0,'127.0.0.1')
  await once(gateway,'listening')
  const local='http://127.0.0.1:'+gateway.address().port+'/v1'
  const env={...process.env,...cfg,SERVER_ADDRESS:'127.0.0.1',SERVER_PORT:'19090',
    SILICONFLOW_API_KEY:'local-fixture-only',SILICONFLOW_BASE_URL:local,ASR_URL:local+'/audio/transcriptions',
    QDRANT_COLLECTION:'ai_video_analyzer_offline_check',ROCKETMQ_ANALYSIS_TOPIC:'ai-video-analyzer-offline-check',
    ROCKETMQ_ANALYSIS_DEAD_TOPIC:'ai-video-analyzer-offline-dead',ROCKETMQ_ANALYSIS_GROUP:'offline-consumer',
    ROCKETMQ_IMPORT_TOPIC:'ai-video-analyzer-offline-import',ROCKETMQ_IMPORT_GROUP:'offline-import-consumer',
    ROCKETMQ_PRODUCER_GROUP:'offline-producer',REDIS_DATABASE:'14'}
  delete env.MYSQL_ROOT_PASSWORD
  api=spawn(tools+'/jdk-21.0.13.1+2/bin/java.exe',['-Xms96m','-Xmx640m','-Dfile.encoding=UTF-8','-jar','target/AI-Video-Analyzer.jar'],
    {cwd:'server',env,stdio:['ignore',logfile.fd,logfile.fd],windowsHide:true})
  for(let i=0;i<90;i++){
    assert.equal(api.exitCode,null,'Fixture API exited')
    if(await fetch('http://127.0.0.1:19090/health').then(r=>r.ok).catch(()=>false)) break
    await sleep(1000)
  }
  const test=spawn(process.execPath,['scripts/windows-smoke.mjs','--models','--fixture'],{stdio:'inherit',windowsHide:true,timeout:240000})
  const [code]=await once(test,'exit')
  console.log('Fixed model responses and observed inputs:',[...calls])
  assert.equal(code,0)
  const collection=await fetch('http://127.0.0.1:6333/collections/ai_video_analyzer_offline_check',{headers:{'api-key':cfg.QDRANT_API_KEY}})
  const data=await collection.json()
  assert.ok(data.result?.points_count>0)
  console.log('Qdrant fixture points:',data.result.points_count)
  for(const key of ['audio','ocr','embedding','strategy','understoodGoal','timestampMs','missingRequirements']) assert.ok(calls.has(key),key)
} finally {
  if(api?.exitCode===null) api.kill()
  gateway.close()
  gateway.closeAllConnections()
  await logfile.close()
}
