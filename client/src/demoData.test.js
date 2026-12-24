import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { lesson, alternative, stamp, demoSearch, demoAnswer, DEMO_RESULT } from './demoData.js'

test('两部教学短片使用独立本地资源，讲稿与报告引用都在各自片内', () => {
  assert.notEqual(lesson.src, alternative.src)
  for (const film of [lesson, alternative]) {
    const bytes = readFileSync(new URL('../public' + film.src, import.meta.url))
    assert.equal(bytes.toString('ascii', 4, 8), 'ftyp')
    assert.equal(
      readFileSync(new URL('../public' + film.poster, import.meta.url)).toString('ascii', 8, 12),
      'WEBP'
    )
    assert.equal(film.chapters[0].at, 0)
    film.chapters.forEach(({ at, voice }, index) => {
      assert.ok(at < film.duration && voice)
      if (index) assert.ok(at > film.chapters[index - 1].at)
    })
  }
  const labels = new Set(lesson.chapters.map((c) => stamp(c.at)))
  const used = new Set([...DEMO_RESULT.matchAll(/\[(\d+:\d+)\]/g)].map((m) => m[1]))
  assert.deepEqual(used, labels)
  assert.equal(stamp(3671), '01:01:11')
})

test('外部资料没有伪造时间点，按用户勾选的来源检索', () => {
  const notes = demoSearch('十年', ['TITLE', 'DESCRIPTION', 'COMMENT'])
  assert.deepEqual(
    notes.map((x) => x.source),
    ['TITLE', 'DESCRIPTION', 'COMMENT']
  )
  assert.ok(notes.every((n) => n.startMs === null && n.endMs === null))
  assert.equal(demoSearch('累计投入', ['OCR'])[0].startMs, 24_000)
  assert.equal(demoSearch('1,000', ['ASR'])[0].startMs, 12_000)
  assert.deepEqual(demoSearch('保证', ['ASR']), [])
  assert.deepEqual(demoSearch(' ？ '), [])
})

test('不同追问引用不同片段，明确示例评论与未知问题的边界', () => {
  for (const [query, result] of [
    ['每月投入多少？', /00:12/],
    ['本金怎么算？', /00:24/],
    ['市值会低于本金吗？', /00:36/],
    ['缺哪些生活开支数据？', /00:48/],
    ['观众在担心什么？', /示例评论/],
    ['哪家公司？', /超出了/]
  ])
    assert.match(demoAnswer(query), result)
})
