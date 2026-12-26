import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { apply, inject, name } from '../index.js'

function fakeCtx(projectRoot) {
  const registered = new Map()
  const listeners = new Map()
  let contextDef = null
  const ctx = {
    get(service) {
      if (service === 'workingDirectory') {
        return { get: () => projectRoot }
      }
      return undefined
    },
    systemPrompt: {
      context(def) {
        contextDef = def
        return () => {}
      },
    },
    tools: {
      register(def) {
        registered.set(def.name, def)
        return () => {}
      },
    },
    on(event, handler) {
      const arr = listeners.get(event) ?? []
      arr.push(handler)
      listeners.set(event, arr)
      return () => {}
    },
  }
  return {
    ctx,
    registered,
    listeners,
    get contextDef() { return contextDef },
  }
}

function setupProject() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'planability-plugin-ctx-'))
  const memoryDir = path.join(root, '项目数据', '项目记忆')
  const curDir = path.join(root, '项目数据', '当前会话')
  fs.mkdirSync(memoryDir, { recursive: true })
  fs.mkdirSync(curDir, { recursive: true })
  fs.writeFileSync(path.join(memoryDir, 'MEMORY.md'), '# 项目记忆（自动生成）\n')
  fs.writeFileSync(path.join(memoryDir, '画像.md'), '---\nversion: 1\n---\n\n偏好中文讲解。\n')
  fs.writeFileSync(path.join(memoryDir, 'seed-mem.md'), [
    '---',
    'name: seed-mem',
    'description: 已有记忆',
    'type: project',
    'status: active',
    '---',
    '',
    '这是一条种子记忆。',
    '',
  ].join('\n'))
  const sdir = path.join(curDir, '新对话__1')
  fs.mkdirSync(sdir, { recursive: true })
  fs.writeFileSync(path.join(sdir, '对话.md'), '# 新对话\n\n用户：继续讲循环。\n')
  return { root, memoryDir }
}

test('plugin declares expected name/inject and registers context + tools + session listener', () => {
  assert.equal(name, 'planability-memory')
  assert.deepEqual(inject, ['systemPrompt', 'tools'])
  const { root } = setupProject()
  const f = fakeCtx(root)
  apply(f.ctx)
  assert.equal(f.contextDef.name, 'planability:memory')
  assert.equal(f.contextDef.interpolate, false)
  assert.deepEqual([...f.registered.keys()].sort(), [
    'planability_handoff_write',
    'planability_memory_add',
    'planability_memory_list',
    'planability_memory_read',
    'planability_memory_search',
    'planability_recent_session_read',
    'planability_recent_sessions',
  ])
  assert.equal(f.listeners.get('session/event')?.length, 1)
})

test('context text is workspace-aware and tools operate on session cwd', async () => {
  const { root, memoryDir } = setupProject()
  const f = fakeCtx(root)
  apply(f.ctx)

  const agent = { session: { id: 's1' } }
  const text = f.contextDef.text({ agent })
  assert.match(text, /Planability 共享记忆与连续性/)
  assert.match(text, /偏好中文讲解/)
  assert.match(text, /seed-mem/)
  assert.match(text, /新对话__1/)

  // 非 Planability 工作区返回空串，不注入上下文
  const other = fakeCtx(path.join(os.tmpdir(), 'not-a-planability-project-xyz'))
  apply(other.ctx)
  assert.equal(other.contextDef.text({ agent }), '')

  const exec = { agent }
  const list = await f.registered.get('planability_memory_list').execute({}, exec)
  assert.match(list, /seed-mem/)
  const search = await f.registered.get('planability_memory_search').execute({ query: '种子' }, exec)
  assert.match(search, /seed-mem/)
  const read = await f.registered.get('planability_memory_read').execute({ key: 'seed-mem' }, exec)
  assert.match(read, /这是一条种子记忆/)
  const added = await f.registered.get('planability_memory_add').execute({
    name: 'dsh-write-1222',
    description: '由 DSH 写入',
    body: '通过插件工具新增的经验。',
  }, exec)
  assert.match(added, /已写入记忆/)
  assert.ok(fs.existsSync(path.join(memoryDir, 'dsh-write-1222.md')))

  const handoff = await f.registered.get('planability_handoff_write').execute({
    summary: '下一步：补 HW6 边界测试。',
  }, exec)
  assert.match(handoff, /已写入记忆/)
  const list2 = await f.registered.get('planability_memory_list').execute({}, exec)
  assert.match(list2, /下一步：补 HW6 边界测试/)
  assert.match(f.contextDef.text({ agent }), /dsh-write-1222/)

  // 最近会话 + 尾部读取
  const recent = await f.registered.get('planability_recent_sessions').execute({}, exec)
  assert.match(recent, /新对话__1/)
  const tail = await f.registered.get('planability_recent_session_read').execute({ name: '新对话__1' }, exec)
  assert.match(tail, /继续讲循环/)

  // session/event 自动写 DSH 会话纪要
  const session = { id: 'session-test-1' }
  for (const handler of f.listeners.get('session/event')) {
    handler(session, {
      type: 'user/message',
      data: { content: [{ type: 'text', text: '请记一下：我偏好先结论后原理' }] },
    })
    handler(session, {
      type: 'assistant/message',
      data: { message: { content: [{ type: 'text', text: '明白，之后的讲解都先给结论代码。' }] } },
    })
  }
  const digestFile = path.join(root, '项目数据', '项目文件', '会话纪要', 'dsh-session-test-1.md')
  assert.ok(fs.existsSync(digestFile))
  const digest = fs.readFileSync(digestFile, 'utf8')
  assert.match(digest, /先结论后原理/)
  assert.match(digest, /先给结论代码/)

  // 不在 Planability 项目里的工具调用应报错
  await assert.rejects(
    () => other.registered.get('planability_memory_list').execute({}, { agent }),
    /不是 Planability 项目/,
  )
})
