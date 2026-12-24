import { apiRequest } from './api.js'
import { isTerminalStatus } from './taskEventsPolicy.js'

// 终态事件不含完整答案。只重读一次原任务，持续断网时把恢复入口留给用户。
export async function readLibraryJob(library, id, key, active) {
  const path = '/media/libraries/' + library + '/jobs/' + id
  for (let attempt = 0; active(); attempt++) {
    try {
      const response = await apiRequest(path)
      if (response.ok) return await response.json()
      const error = new Error((await response.text()) || '读取分析任务失败')
      error.status = response.status
      throw error
    } catch (error) {
      if (!active()) return
      if ([403, 404, 410].includes(error.status) && sessionStorage.getItem(key) === id) {
        sessionStorage.removeItem(key)
      }
      if (attempt || isTerminalStatus(error.status)) throw error
    }
  }
}
