import test from 'node:test'
import assert from 'node:assert/strict'
import { cancelImport, importMessage, waitForImport } from './importTask.js'

globalThis.localStorage = { getItem: () => null }

test('admission errors keep server reason and day boundary', () => {
  for (const reason of ['下载请求过于频繁，请稍后重试', '系统下载任务繁忙，请稍后重试', '当前用户待处理下载任务已达上限'])
    assert.ok(importMessage(reason).startsWith(reason))
  assert.match(importMessage('今日下载流量额度不足'), /北京时间次日零点/)
  assert.equal(importMessage('下载已取消'), '下载已取消')
})

test('cancellation uses owned task endpoint and exposes conflict', async () => {
  globalThis.fetch = async (path, opts) => {
    assert.equal(path, '/media/imports/a%2Fb')
    assert.equal(opts.method, 'DELETE')
    return Response.json({ code: 40900, message: '正在保存' }, { status: 409 })
  }
  await assert.rejects(cancelImport('a/b'), /正在保存/)
})

test('SSE queue updates and terminal polling keep the original import id', async () => {
  let stopped = false
  const progress = []
  const streams = {
    start(id, type, goal, path, emit) {
      assert.equal(path, '/media/imports/original/events')
      emit({ state: 'QUEUED', message: '正在排队' })
      emit({ state: 'FAILED', message: '下载失败' })
    },
    stop() { stopped = true }
  }
  globalThis.fetch = async path => {
    assert.equal(path, '/media/imports/original')
    return Response.json({ code: 0, message: 'OK', data: { event: { state: 'FAILED', message: '今日下载流量额度不足' } } })
  }
  await assert.rejects(waitForImport({ importTaskId: 'original' }, streams, () => true,
    message => progress.push(message)), /今日下载流量额度不足/)
  assert.equal(progress[0], '正在排队')
  assert.equal(stopped, true)
})
