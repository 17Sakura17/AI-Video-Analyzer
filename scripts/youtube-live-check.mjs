// Explicit, opt-in live test. Creates one isolated local user and one reference.
// The server owns the YouTube credential. This script never reads .env.
import { randomBytes } from 'node:crypto'
import { setTimeout as sleep } from 'node:timers/promises'
import assert from 'node:assert/strict'

const base = 'http://127.0.0.1:5173'
const videoId = 'dQw4w9WgXcQ'
const expected = 100
const url = 'https://www.youtube.com/watch?v=' + videoId
let token

async function request(path, body) {
  const headers = token ? { Authorization: 'Bearer ' + token } : {}
  if (typeof body === 'string') headers['Content-Type'] = 'application/json'
  const response = await fetch(base + path, {
    method: body ? 'POST' : 'GET', headers, body,
    redirect: 'error', signal: AbortSignal.timeout(15000)
  })
  const name = path.split('?')[0]
  if (!response.ok) throw Error(name + ' HTTP ' + response.status)
  const result = await response.json()
  if (result.code !== 0) throw Error(name + ' code ' + result.code)
  return result.data
}

async function readSnapshot(id) {
  const path = '/media/source?id=' + id
  let detail
  for (let i = 0; i < 90; i++) {
    detail = await request(path + '&limit=10')
    if (!['NEW', 'PENDING'].includes(detail.status)) break
    await sleep(1000)
  }
  console.log('Snapshot', id, detail.status, detail.commentStatus)
  assert.equal(detail.status, 'OK')
  assert.equal(detail.commentStatus, 'OK')
  assert.equal(detail.platformVideoId, videoId)
  assert.equal(detail.originalUrl, url)
  const { title, description, author, publishedAtMs } = detail.video
  assert.ok(title && description && author && publishedAtMs > 0)
  console.log(title, author, new Date(publishedAtMs).toISOString(), 'description length', description.length)
  const ids = new Set()
  let pages = 0
  while (true) {
    pages++
    assert.ok(detail.comments.length > 0 && detail.comments.length <= 10)
    for (const c of detail.comments) {
      assert.ok(c.commentId && c.content.trim() && c.publishedAtMs > 0 && Number.isInteger(c.likeCount))
      assert.ok(!ids.has(c.commentId), 'Duplicate comment ID')
      ids.add(c.commentId)
    }
    assert.ok(ids.size <= expected)
    if (!detail.hasMore) break
    detail = await request(path + '&limit=10&offset=' + ids.size)
  }
  assert.equal(ids.size, expected)
  assert.equal((await request(path + '&limit=1&offset=' + expected)).comments.length, 0)
  console.log('UI API pages', pages, 'unique comments', ids.size, 'limit verified')
  return ids
}

async function run() {
  assert.equal(await request('/health'), 'UP')
  const user = JSON.stringify({ username: 'yt' + randomBytes(8).toString('hex'),
    nickname: 'YouTube live test', password: randomBytes(24).toString('hex') + 'Yt1!' })
  await request('/user/register', user)
  token = (await request('/user/login', user)).token
  assert.ok(token)
  let receipt = await request('/media/upload-url', new URLSearchParams({ url, importType: 'REFERENCE' }))
  for (let i = 0; !receipt.media && i < 120; i++) {
    assert.notEqual(receipt.event?.state, 'FAILED', receipt.event?.message)
    await sleep(1000)
    receipt = await request('/media/imports/' + encodeURIComponent(receipt.importTaskId))
  }
  const item = receipt.media
  assert.ok(item, 'Timed out waiting for reference import')
  assert.equal(item.status, 'REFERENCE')
  assert.equal(item.sourcePlatform, 'YOUTUBE')
  const first = await readSnapshot(item.id)
  if (process.argv.includes('--refresh')) {
    await sleep(31000)
    await request('/media/source/refresh?id=' + item.id, new URLSearchParams())
    const second = await readSnapshot(item.id)
    console.log('IDs present in both snapshots', [...second].filter(id => first.has(id)).length)
  }
}

try {
  await run()
} finally {
  if (token) await request('/user/logout', new URLSearchParams())
}
