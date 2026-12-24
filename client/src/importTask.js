import { apiRequest } from './api.js'
import { isTerminalStatus } from './taskEventsPolicy.js'

const done = new Set(['COMPLETED', 'PARTIAL', 'FAILED'])

// SSE carries no media details. Re-read the owned record on completion and after connection loss.
export function waitForImport(receipt, streams, active, progress) {
  const id = receipt.importTaskId
  const path = '/media/imports/' + encodeURIComponent(id)
  return new Promise((resolve, reject) => {
    let timer
    let checking = false
    let closed = false
    const finish = (media, error) => {
      if (closed) return
      closed = true
      clearInterval(timer)
      streams.stop(id, 'import', '')
      if (error) reject(error)
      else resolve(media)
    }
    const poll = async () => {
      if (closed || checking) return
      if (!active()) return finish()
      checking = true
      try {
        const response = await apiRequest(path)
        if (!active()) return finish()
        if (!response.ok) {
          if (isTerminalStatus(response.status)) finish(null, new Error(await response.text()))
          return
        }
        const state = await response.json()
        if (!active()) return finish()
        if (state.event.state === 'FAILED') return finish(null, new Error(state.event.message))
        if (state.media) return finish(state.media)
        progress(state.event.message, state.cancellable)
      } catch {
        if (active()) progress('正在重新连接导入任务')
      } finally { checking = false }
    }
    timer = setInterval(poll, 5000)
    streams.start(id, 'import', '', path + '/events', event => {
      if (!active()) return finish()
      progress(event.message, event.stage === 'DOWNLOAD_SAVING' || done.has(event.state) ? false : undefined)
      if (done.has(event.state)) return poll()
    }, (error, attempt, terminal) => terminal ? finish(null, error) : poll())
    if (done.has(receipt.event?.state)) poll()
  })
}

export async function cancelImport(id) {
  const response = await apiRequest('/media/imports/' + encodeURIComponent(id), { method: 'DELETE' })
  if (!response.ok) throw new Error((await response.text()) || '取消下载失败，请稍后重试')
}

export function importMessage(message = '') {
  if (message === '下载已取消') return message
  if (message.includes('今日下载流量额度不足')) return message + '，请在北京时间次日零点后重试。'
  if (message.includes('当前用户待处理下载任务已达上限')) return message + '，请等待已有任务完成。'
  if (message.includes('下载请求过于频繁') || message.includes('系统下载任务繁忙')) return message
  if (message.includes('Unsupported URL')) return '不支持该平台链接'
  return '导入失败，' + (message || '请稍后重试')
}
