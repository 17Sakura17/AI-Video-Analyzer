// Uses only the generated fixture. Each run creates a new local test account.
import { fileURLToPath } from 'node:url'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { randomBytes, createHash } from 'node:crypto'

const base = process.argv.includes('--fixture') ? 'http://127.0.0.1:19090' : 'http://127.0.0.1:5173'
const tools = process.env.AI_VIDEO_ANALYZER_TOOLS || fileURLToPath(new URL('../../AI-Video-Analyzer-tools', import.meta.url))
const sample = tools + '/media-check/solar.mp4'
const withModels = process.argv.includes('--models')
const live = withModels && !process.argv.includes('--fixture')
let token
async function request(path, method='GET', body) {
  const headers = token ? {Authorization: 'Bearer ' + token} : {}
  if (typeof body === 'string') headers['Content-Type'] = 'application/json'
  const response = await fetch(base + path, {
    method, headers, body, redirect: 'error', signal: AbortSignal.timeout(190000)
  })
  const route = path.split('?')[0]
  if (!response.ok) throw Error(route + ' HTTP ' + response.status)
  const result = await response.json()
  if (result.code !== 0) throw Error(route + ' code ' + result.code)
  return result.data
}

async function watch(kind, params, initialOnly=false) {
  const res = await fetch(base + '/analysis/' + kind + '-events?' + params, {
    headers: {Authorization: 'Bearer ' + token, Accept: 'text/event-stream'},
    signal: AbortSignal.timeout(initialOnly ? 15000 : 480000), redirect: 'error'
  })
  assert.ok(res.ok && res.headers.get('content-type')?.includes('text/event-stream'))
  let buffer = ''
  for await (const text of res.body.pipeThrough(new TextDecoderStream())) {
    buffer += text
    const events = buffer.split(/\r?\n\r?\n/)
    buffer = events.pop()
    for (const block of events) {
      if (!/^event:\s*task-status/m.test(block)) continue
      const {state, stage} = JSON.parse(block.match(/^data:\s*(.*)$/m)[1])
      console.log(kind, 'SSE', state, stage)
      if (initialOnly) {
        assert.equal(state, 'NOT_STARTED')
        return
      }
      if (state === 'FAILED') throw Error(kind + ' failed')
      if (state === 'COMPLETED' || state === 'PARTIAL') {
        const status = await request('/analysis/' + kind + '-status?' + params)
        assert.ok(status.state === state && status.result?.length)
        return
      }
    }
  }
  throw Error(kind + ' SSE ended before completion')
}

async function run() {
  assert.equal(await request('/health'), 'UP')
  const original = await readFile(sample)
  assert.equal(createHash('sha256').update(original).digest('hex'),
    'f2eb2c1a3425edab3a0b04a4e4ad5880dceddb6c40a85b33f128efbab8de2380')
  // Isolate real analysis from content-hash reuse of an offline fixture.
  // A valid MP4 free box leaves all audio/video packets and timestamps intact.
  const bytes = live ? Buffer.concat([original,Buffer.from('0000001866726565','hex'),randomBytes(16)]) : original
  const size = 5 * 1024 * 1024
  const count = Math.ceil(bytes.length / size)
  assert.ok(count > 1)
  const credentials = JSON.stringify({
    username: 'smoke' + randomBytes(7).toString('hex'),
    nickname: 'Local smoke test',
    password: randomBytes(20).toString('hex') + 'Dv1!'
  })
  await request('/user/register','POST',credentials)
  const auth = await request('/user/login','POST',credentials)
  token = auth.token
  assert.ok(token)
  const uploadId = await request('/media/init-upload?filename=solar.mp4&totalChunks=' + count,'POST')
  for (let i=0; i<count; i++) {
    const form = new FormData()
    form.set('uploadId',uploadId)
    form.set('chunkIndex',String(i))
    form.set('totalChunks',String(count))
    form.set('file',new Blob([bytes.subarray(i*size,(i+1)*size)]),'solar.mp4')
    await request('/media/upload-chunk','POST',form)
    const parts = await request('/media/upload-status?' + new URLSearchParams({uploadId}))
    assert.ok(parts.includes(i) && parts.length === i+1)
  }
  const {id} = await request('/media/complete-upload?' + new URLSearchParams({uploadId}),'POST')
  const receipt = await request('/media/complete-upload?' + new URLSearchParams({uploadId}),'POST')
  assert.equal(receipt.id, id)
  assert.ok((await request('/media/list')).some(media => media.id === id))
  const url = new URL(await request('/media/playback?id=' + id))
  assert.ok(['http://localhost:9000','http://127.0.0.1:9000'].includes(url.origin))
  const video = await fetch(url,{redirect:'error', signal:AbortSignal.timeout(60000)})
  assert.ok(video.ok && bytes.equals(Buffer.from(await video.arrayBuffer())))
  console.log('Upload, resume status, merge and playback OK. Parts:',count,'Media ID:',id)
  const goal = (process.argv.includes('--fixture') ? '[offline fixture ' + id + '] ' : '') + '概括视频中的能源转换过程，注明时间戳。'
  const params = new URLSearchParams({id, goal})
  if (!withModels) {
    await watch('transcription','id=' + id,true)
    await watch('analysis',params,true)
    const single = new FormData()
    single.set('file',new Blob([bytes],{type:'video/mp4'}),'solar-direct.mp4')
    const direct = await request('/media/upload','POST',single)
    assert.ok(direct.id)
    console.log('Single upload OK. Media ID:',direct.id)
    return
  }
  // Agent analysis invokes ASR itself. Avoid billing a separate transcription.
  if (!live) {
    await request('/analysis/transcribe?id=' + id, 'POST')
    await watch('transcription','id=' + id)
  }
  params.set('taskId', (await request('/analysis/ai?' + params,'POST')).taskId)
  await watch('analysis',params)
  if (live) {
    const trace = await request('/analysis/agent-trace?' + params)
    const transcript = await request('/analysis/transcription-status?id=' + id)
    console.log('Agent counters',JSON.stringify(trace.counters))
    console.log('ASR status',transcript.state,'length',transcript.result?.length,
      'topic match',/太阳能|太阳光|光能|阳光|电能|solar/i.test(transcript.result ?? ''))
    assert.ok(trace.counters?.asrCalls && !trace.counters.asrSegmentFailures && transcript.state === 'COMPLETED')
    assert.ok(trace.counters.modelCalls > 0)
  }
  const hits = await request('/analysis/evidence-search?' + new URLSearchParams({id,query:'太阳能'}))
  assert.ok(Array.isArray(hits) && hits.length > 0)
  console.log('Evidence hits:',hits.length)
  console.log('First hit:',hits[0].startMs,'ms',hits[0].source,
    'transcript:',!!hits[0].transcript,'OCR count:',hits[0].ocrTexts?.length)
}

try { await run() }
catch (error) {
  console.error(error.name, error.message.split('\n')[0].replace(/https?:\/\/\S+/g,'[URL]'))
  process.exitCode=1
} finally {
  if (token) await request('/user/logout','POST').catch(() => console.warn('Logout failed'))
}
