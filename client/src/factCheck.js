import { apiRequest } from './api.js'

const optOut = /(?:不需要|不必|无需|不要|禁止|别|不想|请勿|不用|不)\s*(?:再|进行|做)?(?:联网|上网|查证|核查|验证|核实|事实核查|搜索)|仅依据视频|do not (?:search|verify|fact.check)/i
const explicit = [
  /联网(?:查|核|搜|验|确认|获取)|上网(?:查|搜|核)|(?:请|帮我|进行|做一次)?事实核查(?!方法|流程|教程|的步骤)/,
  /(?:核查|核实|核对|验证|查证|求证|查验|检验).{0,16}(?:事实|数据|数字|说法|真伪|真假|真实性|准确性|是否属实|可靠性|结论|信息|观点)/,
  /(?:数据|说法|事实|结论|这句话|消息|内容).{0,10}(?:属实吗|是真的吗|是否(?:属实|准确|真实|正确|过时)|准确吗|靠谱吗|进行核查|进行核实)/,
  /(?:请|帮我|麻烦)(?:再)?(?:查证|核实|核查)(?:一下|下|这|视频|其中|它|[。，！？]|$)/,
  /(?:查[询找看下]?|搜[索寻]?|获取|对照|提供|结合).{0,10}(?:最新|实时|外部|网上|现行)/,
  /fact[- ]?check|verify (?:the |these )?(?:facts?|claims?|data)|(?:search|look up|check).{0,20}(?:latest|web|online)/i
]

// Decide at submission time. Never start a paid search just by viewing a saved result.
export function wantsCheck(text, enabled = false) {
  return !optOut.test(text) && (enabled || explicit.some(rule => rule.test(text)))
}

export async function requestCheck(params, readOnly = false) {
  try {
    const response = await apiRequest('/analysis/fact-check', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ...params, readOnly }), signal: AbortSignal.timeout(38000)
    })
    if (response.ok) return await response.text()
  } catch { /* Never propagate failure into the original task stream. */ }
  return readOnly ? '' : '\n\n## 联网事实核查\n\n核查服务不可用、请求超时或原回答已变更，未完成核查。'
}
