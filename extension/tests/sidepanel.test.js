import assert from 'node:assert/strict'
import test from 'node:test'

// Exercise the real event handlers with only Chrome and DOM I/O replaced.
class Element {
  constructor() {
    this.value = ''
    this.hidden = true
    this.disabled = false
    this.className = ''
    this.children = []
    this.dataset = {}
    this.handlers = new Map()
    this.classList = {
      toggle: (name, enabled) => {
        const names = new Set(this.className.split(' ').filter(Boolean))
        if (enabled) names.add(name)
        else names.delete(name)
        this.className = [...names].join(' ')
      },
      add: (...names) => names.forEach(name => this.classList.toggle(name, true)),
      remove: (...names) => names.forEach(name => this.classList.toggle(name, false))
    }
  }
  addEventListener(name, handler) { this.handlers.set(name, handler) }
  replaceChildren(...children) { this.children = children }
  append(...children) { this.children.push(...children) }
}

const flush = () => new Promise(resolve => setImmediate(resolve))

test('import and analysis require separate clicks, handle 401 and reject reference-only analysis', async () => {
  for (const failAt of ['upload', 'status', 'reference', 'denied', 'cancel', 'ready', 'retry']) {
    const elements = new Map()
    const saved = new Map()
    globalThis.sessionStorage = {
      getItem: key => saved.get(key) ?? null,
      setItem: (key, value) => saved.set(key, value),
      removeItem: key => saved.delete(key)
    }
    const element = id => {
      if (!elements.has(id)) elements.set(id, new Element())
      return elements.get(id)
    }
    globalThis.document = { getElementById: element, createElement: () => new Element(),
      createDocumentFragment: () => new Element(), createTextNode: text => text }
    let token = 'expired-token'
    globalThis.chrome = {
      storage: { local: {
        get: async () => ({ authToken: token }),
        set: async values => { token = values.authToken },
        remove: async () => { token = null }
      } },
      tabs: { query: async () => [] }
    }
    const requests = []
    globalThis.fetch = async (url, options) => {
      requests.push(url)
      if (url.includes('/media/upload-url')) {
        assert.equal(options.body.get('url'), 'https://vimeo.com/1234')
        if (failAt === 'upload') return new Response('expired', { status: 401 })
        if (failAt === 'reference') return Response.json({ code: 0, message: 'success', data: { id: 7, status: 'REFERENCE' } })
        return Response.json({ code: 0, message: 'success', data: { importTaskId: 'it-1' } })
      }
      if (failAt === 'denied') return new Response('无权读取', { status: 403 })
      if (failAt === 'cancel' || (failAt === 'retry' && requests.length === 2)) {
        return new Response('temporary', { status: 503 })
      }
      if (failAt === 'ready' || failAt === 'retry') {
        if (url.includes('/media/imports/it-1')) return Response.json({ code: 0, message: 'success', data: {
          event: { state: 'COMPLETED' }, media: { id: 7, status: 'COMPLETED' }
        } })
        if (url.includes('/analysis/ai?')) return Response.json({ code: 0, message: 'success', data: { taskId: 'analysis-7' } })
        const partial = { state: 'PARTIAL', result: 'verified', message: '缺少画面证据' }
        if (url.includes('/analysis/analysis-events?')) {
          const event = failAt === 'ready' ? { state: 'PARTIAL' } : partial
          return new Response('event: task-status\ndata: ' + JSON.stringify(event) + '\n\n')
        }
        if (url.includes('/analysis/analysis-status?')) return Response.json({ code: 0, message: 'success', data: partial })
      }
      if (url.includes('/media/imports/it-1')) return new Response('expired', { status: 401 })
      throw new Error(`unexpected request: ${url}`)
    }
    await import(`../sidepanel.js?auth-case=${failAt}`)
    await flush()
    element('video-url').value = 'vimeo.com/1234'
    element('goal').value = 'summarize the video'
    const submitting = element('submit-btn').handlers.get('click')()
    if (failAt === 'cancel') {
      await flush()
      assert.equal(element('back-btn').hidden, false)
      element('back-btn').handlers.get('click')()
    }
    await submitting
    if (failAt === 'cancel' || failAt === 'denied') {
      assert.equal(requests.length, 2)
      assert.equal(element('ready-view').hidden, false)
      if (failAt === 'denied') assert.equal(element('notice').textContent, '无权读取')
      continue
    }
    if (failAt === 'ready' || failAt === 'retry') {
      assert.equal(requests.filter(url => url.includes('/media/upload-url')).length, 1)
      assert.equal(requests.filter(url => url.endsWith('/media/imports/it-1')).length, failAt === 'retry' ? 2 : 1)
      assert.equal(element('submit-btn').textContent, '提交分析')
      await element('submit-btn').handlers.get('click')()
      await flush()
      assert.equal(requests.filter(url => url.includes('/analysis/ai?')).length, 1)
      assert.ok(requests.every(url => !url.includes('mode=')))
      assert.equal(requests.filter(url => url.includes('analysis-status?') && url.includes('taskId=analysis-7')).length, failAt === 'ready' ? 1 : 0)
      assert.equal(element('result').className, 'result visible')
      assert.equal(element('top-status').textContent, '部分完成')
      assert.equal(element('status-message').textContent, '缺少画面证据')
      const before = requests.length
      elements.clear()
      await import(`../sidepanel.js?reopen=${failAt}`)
      await flush()
      assert.equal(requests.length, before + 1)
      assert.match(requests.at(-1), /analysis-status\?.*taskId=analysis-7/)
      assert.equal(element('top-status').textContent, '部分完成')
      assert.equal(element('result').className, 'result visible')
      element('back-btn').handlers.get('click')()
      assert.equal(saved.size, 0)
      continue
    }
    if (failAt === 'reference') {
      assert.equal(element('ready-view').hidden, false)
      assert.equal(element('submit-btn').disabled, false)
      assert.equal(requests.length, 1)
      continue
    }
    assert.equal(element('login-view').hidden, false)
    assert.equal(element('ready-view').hidden, true)
    assert.equal(element('running-view').hidden, true)
    assert.equal(element('submit-btn').disabled, false)
    assert.equal(element('result').className, 'result')
    assert.equal(token, null)
    assert.equal(requests.some(url => url.includes('/analysis/ai?')), false)
  }
})
