import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { readLibraryJob } from './libraryJob.js'
import { partialNotice } from './taskEventsPolicy.js'

const key = 'library:last:1:2'
const read = (active = () => true) => readLibraryJob(2, 'job', key, active)

beforeEach(() => {
  globalThis.localStorage = { getItem: () => 'token' }
  const saved = new Map([[key, 'job']])
  globalThis.sessionStorage = { getItem: k => saved.get(k), removeItem: k => saved.delete(k) }
})

test('a transient detail failure retries only GET on the same library job and keeps partial answers', async () => {
  const requests = []
  globalThis.fetch = async (url, options) => {
    requests.push([url, options.method || 'GET'])
    if (requests.length === 1) return new Response('temporary', { status: 503 })
    return Response.json({ event: { state: 'PARTIAL', message: '缺少评论' }, answer: '可展示的内容' })
  }
  const job = await read()
  assert.deepEqual(requests, Array(2).fill(['/media/libraries/2/jobs/job', 'GET']))
  assert.equal(sessionStorage.getItem(key), 'job')
  assert.equal(job.answer, '可展示的内容')
  assert.equal(partialNotice(job.event), '部分完成 · 缺少评论')
  assert.equal(partialNotice({ state: 'COMPLETED', message: '部分完成' }), '')
})

test('continued network failure retains job ID, confirmed absence clears it and switching stops recovery', async () => {
  let tries = 0
  globalThis.fetch = async () => { tries++; throw new Error('offline') }
  await assert.rejects(read())
  assert.equal(tries, 2)
  assert.equal(sessionStorage.getItem(key), 'job')
  let active = true
  globalThis.fetch = async () => {
    tries++
    active = false
    return new Response('missing', { status: 404 })
  }
  await read(() => active)
  assert.equal(sessionStorage.getItem(key), 'job')
  await assert.rejects(read(), { status: 404 })
  assert.equal(tries, 4)
  assert.equal(sessionStorage.getItem(key), undefined)
})
