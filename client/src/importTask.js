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
        progress(state.event.message)
      } catch {
        if (active()) progress('正在重新连接导入任务')
      } finally { checking = false }
    }
    timer = setInterval(poll, 5000)
    streams.start(id, 'import', '', path + '/events', event => {
      if (!active()) return finish()
      progress(event.message)
      if (done.has(event.state)) return poll()
    }, (error, attempt, terminal) => terminal ? finish(null, error) : poll())
    if (done.has(receipt.event?.state)) poll()
  })
}
