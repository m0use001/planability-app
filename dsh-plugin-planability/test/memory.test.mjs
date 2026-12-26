import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import {
  addHandoff,
  addMemory,
  appendSessionDigest,
  buildContextText,
  listMemories,
  loadEntries,
  parseFrontmatter,
  readMemory,
  readRecentSession,
  recentSessionsText,
  resolveProject,
  searchMemories,
  slugify,
} from '../memory.js'

function makeBoundProject(withExtras = false) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'planability-plugin-'))
  const dataDir = path.join(root, '项目数据')
  const memoryDir = path.join(dataDir, '项目记忆')
  const filesDir = path.join(dataDir, '项目文件')
  const curDir = path.join(dataDir, '当前会话')
  fs.mkdirSync(memoryDir, { recursive: true })
  fs.mkdirSync(filesDir, { recursive: true })
  fs.mkdirSync(curDir, { recursive: true })
  fs.writeFileSync(path.join(memoryDir, 'MEMORY.md'), '# 项目记忆（自动生成）\n')
  fs.writeFileSync(path.join(memoryDir, 'python-dict-range-1104.md'), [
    '---',
    'name: python-dict-range-1104',
    'description: dict 区间取值易错点',
    'type: project',
    'importance: 2',
    'status: active',
    'updatedAt: 2026-11-04 10:00',
    '---',
    '',
    'range 右端不包含；切片越界不报错。',
    '',
  ].join('\n'))
  fs.writeFileSync(path.join(memoryDir, 'old-setup.md'), [
    '---',
    'name: old-setup',
    'description: 旧环境设定',
    'type: project',
    'status: invalid',
    '---',
    '',
    '旧设定，已作废。',
    '',
  ].join('\n'))
  if (withExtras) {
    fs.writeFileSync(path.join(memoryDir, '画像.md'), [
      '---',
      'version: 1',
      'updatedAt: 2026-12-21 19:48',
      '---',
      '',
      '## 基础锚点',
      '大一在读；偏好先给结论代码再讲原理。',
      '',
    ].join('\n'))
    fs.writeFileSync(path.join(memoryDir, '场景.md'), '# 项目场景\n\n## 学 Python 基础（heat 5）\n讲 dict 和 range。\n')
    fs.writeFileSync(path.join(memoryDir, 'handoff-current.md'), [
      '---',
      'name: handoff-current',
      'description: 正在整理作业错误库，下一步补齐根因讲解。',
      'type: handoff',
      'importance: 3',
      'status: active',
      '---',
      '',
      '正在整理作业错误库，下一步补齐根因讲解。',
      '',
    ].join('\n'))
    const sdir = path.join(curDir, '新对话__283')
    fs.mkdirSync(sdir, { recursive: true })
    fs.writeFileSync(path.join(sdir, '对话.md'), '# 新对话\n\n## 用户 · 10-29 10:30\n继续讲 dataclass\n\n## AI · 10-29 10:31\n好的，先看类变量。\n')
  }
  return { root, dataDir, memoryDir, filesDir, curDir }
}

test('resolveProject finds bound project from root and nested dirs', () => {
  const { root, dataDir, memoryDir, filesDir } = makeBoundProject()
  const fromRoot = resolveProject(root)
  assert.equal(fromRoot.memoryDir, memoryDir)
  assert.equal(fromRoot.dataDir, dataDir)
  assert.equal(fromRoot.filesDir, filesDir)
  const nested = path.join(filesDir, '子目录')
  fs.mkdirSync(nested, { recursive: true })
  assert.equal(resolveProject(nested).memoryDir, memoryDir)
  assert.equal(resolveProject(path.join(os.tmpdir(), 'no-such-planability-dir-xyz')), null)
})

test('resolveProject supports unbound project layout', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'planability-unbound-'))
  const memoryDir = path.join(root, '项目记忆')
  fs.mkdirSync(memoryDir, { recursive: true })
  const p = resolveProject(root)
  assert.equal(p.memoryDir, memoryDir)
  assert.equal(p.dataDir, root)
})

test('buildContextText indexes memories, persona, scene, handoff and recent session', () => {
  const { root } = makeBoundProject(true)
  const text = buildContextText(resolveProject(root))
  assert.match(text, /Planability 共享记忆与连续性/)
  assert.match(text, /个人画像/)
  assert.match(text, /大一在读/)
  assert.match(text, /最近场景/)
  assert.match(text, /当前交接/)
  assert.match(text, /正在整理作业错误库/)
  assert.match(text, /python-dict-range-1104/)
  assert.match(text, /已失效·勿用.*old-setup/)
  assert.match(text, /最近会话/)
  assert.match(text, /新对话__283/)
  assert.match(text, /继续讲 dataclass/)
  // MEMORY.md 作为生成物不应出现在索引条目里（规则文案里的提及不算）
  assert.doesNotMatch(text, /（MEMORY\.md）/)
  // handoff 排在最前
  assert.ok(text.indexOf('handoff-current') < text.indexOf('python-dict-range-1104'))
})

test('list/read/search work on memory directory', () => {
  const { root } = makeBoundProject()
  const p = resolveProject(root)
  assert.match(listMemories(p), /python-dict-range-1104/)
  assert.match(readMemory(p, 'python-dict-range-1104'), /切片越界不报错/)
  assert.match(searchMemories(p, '切片'), /python-dict-range-1104/)
  assert.match(searchMemories(p, '区间取值'), /python-dict-range-1104/)
  assert.match(searchMemories(p, '不存在的词'), /没有找到/)
  assert.throws(() => readMemory(p, 'nope'), /找不到记忆/)
})

test('addMemory writes a new adoptable memory file and rejects duplicates', () => {
  const { root, memoryDir } = makeBoundProject()
  const p = resolveProject(root)
  const msg = addMemory(p, {
    name: 'dsh-python-loop-1222',
    description: 'DSh 讨论过的循环要点',
    body: 'for 循环的 else 只在未 break 时执行。',
    type: 'project',
    importance: 2,
  })
  assert.match(msg, /已写入记忆/)
  const file = path.join(memoryDir, 'dsh-python-loop-1222.md')
  assert.ok(fs.existsSync(file))
  const parsed = parseFrontmatter(fs.readFileSync(file, 'utf8'))
  assert.equal(parsed.meta.name, 'dsh-python-loop-1222')
  assert.equal(parsed.meta.description, 'DSh 讨论过的循环要点')
  assert.equal(parsed.meta.type, 'project')
  assert.equal(parsed.meta.importance, '2')
  assert.match(parsed.body, /for 循环的 else/)
  assert.ok(loadEntries(p).some((e) => e.slug === 'dsh-python-loop-1222'))
  assert.throws(() => addMemory(p, { name: 'dsh-python-loop-1222', description: 'x', body: 'y' }), /已存在同名记忆/)
  assert.throws(() => addMemory(p, { name: 'python-dict-range-1104', description: 'x', body: 'y' }), /已存在同名记忆/)
  assert.throws(() => addMemory(p, { name: 'MEMORY', description: 'x', body: 'y' }), /保留文件名/)
  assert.throws(() => addMemory(p, { name: 'x', description: '', body: 'y' }), /description 不能为空/)
  assert.throws(() => addMemory(p, { name: 'x', description: 'd', body: '' }), /body 不能为空/)
})

test('addHandoff writes handoff-typed memory with concise summary', () => {
  const { root, memoryDir } = makeBoundProject()
  const p = resolveProject(root)
  const msg = addHandoff(p, { summary: '做完 HW5 错误整理；下一步做 HW6 的边界测试。', detail: '详细：HW5 三类问题已归档，HW6 需要补边界用例。' })
  assert.match(msg, /已写入记忆/)
  const files = fs.readdirSync(memoryDir).filter((n) => n.startsWith('dsh-handoff-'))
  assert.equal(files.length, 1)
  const parsed = parseFrontmatter(fs.readFileSync(path.join(memoryDir, files[0]), 'utf8'))
  assert.equal(parsed.meta.type, 'handoff')
  assert.equal(parsed.meta.importance, '3')
  assert.match(parsed.meta.description, /做完 HW5/)
  assert.throws(() => addHandoff(p, { summary: 'x'.repeat(201) }), /200 字以内/)
})

test('session digest and recent session read', () => {
  const { root } = makeBoundProject(true)
  const p = resolveProject(root)
  appendSessionDigest(p, 'session-abc', 'user', '帮我理一下 dataclass 的 InitVar')
  appendSessionDigest(p, 'session-abc', 'assistant', 'InitVar 是只能在 __post_init__ 里用的字段。')
  const digest = path.join(p.filesDir, '会话纪要', 'dsh-session-abc.md')
  assert.ok(fs.existsSync(digest))
  const text = fs.readFileSync(digest, 'utf8')
  assert.match(text, /用户 · /)
  assert.match(text, /InitVar 是只能在/)
  const recent = recentSessionsText(p)
  assert.match(recent, /dsh-session-abc/)
  assert.match(recent, /新对话__283/)
  assert.match(readRecentSession(p, 'dsh-session-abc'), /InitVar/)
  assert.match(readRecentSession(p, '新对话__283'), /继续讲 dataclass/)
  assert.throws(() => readRecentSession(p, '不存在的会话'), /找不到会话/)
})

test('slugify matches Planability safeSlug style and blocks traversal', () => {
  assert.equal(slugify('  hello world  '), 'hello-world')
  assert.equal(slugify('a/b:c'), 'a_b_c')
  assert.equal(slugify('中文 名字'), '中文-名字')
  const { root, memoryDir } = makeBoundProject()
  const p = resolveProject(root)
  addMemory(p, { name: '../../evil', description: 'd', body: 'b' })
  const written = fs.readdirSync(memoryDir).filter((n) => n.includes('evil'))
  assert.equal(written.length, 1)
  assert.ok(fs.existsSync(path.join(memoryDir, written[0])))
})
