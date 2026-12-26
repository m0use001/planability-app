import fs from 'node:fs'
import path from 'node:path'

export const DATA_DIR_NAME = '项目数据'
export const MEMORY_DIR_NAME = '项目记忆'
export const FILES_DIR_NAME = '项目文件'
export const CURRENT_SESSIONS_DIR = '当前会话'
export const ARCHIVED_SESSIONS_DIR = '已归档会话'
export const SESSION_NOTES_DIR = '会话纪要'
export const DIGEST_FILE = '对话.md'

/** App 自己维护的生成物，永远不当作普通记忆条目，也不允许被本插件写入。 */
export const GENERATED = new Set(['MEMORY.md', '场景.md', '画像.md'])

const MAX_INDEX_CHARS = 8000
const MAX_READ_CHARS = 20000
const MAX_PERSONA_CHARS = 3500
const MAX_SCENE_CHARS = 2000
const MAX_RECENT_CHARS = 1200
const MAX_DIGEST_CHARS = 24000

function isDir(p) {
  try {
    return fs.statSync(p).isDirectory()
  } catch {
    return false
  }
}

function isFile(p) {
  try {
    return fs.statSync(p).isFile()
  } catch {
    return false
  }
}

/**
 * 在 root 内拼一个文件名/子路径，并强制校验结果没有越出 root。
 * 所有由目录扫描或模型参数派生的路径都必须经过这里。
 */
export function safeChild(root, name) {
  const base = path.resolve(root)
  const raw = String(name ?? '')
  if (!raw || raw.includes('/') || raw.includes('\\')) {
    throw new Error(`非法文件名：${raw}`)
  }
  const target = path.resolve(base, raw)
  const rel = path.relative(base, target)
  if (rel === '..' || rel.startsWith(`..${path.sep}`) || path.isAbsolute(rel)) {
    throw new Error(`路径越界：${raw}`)
  }
  return target
}

function findProjectAt(startDir) {
  if (!startDir || typeof startDir !== 'string') return null
  let dir
  try {
    dir = path.resolve(startDir)
  } catch {
    return null
  }
  while (true) {
    const candidates = [
      { dataDir: safeChild(dir, DATA_DIR_NAME), root: dir },
      { dataDir: dir, root: dir },
    ]
    for (const c of candidates) {
      const memoryDir = safeChild(c.dataDir, MEMORY_DIR_NAME)
      if (isDir(memoryDir)) {
        const isBound = path.basename(c.dataDir) === DATA_DIR_NAME
        const root = isBound ? path.dirname(c.dataDir) : c.root
        return {
          root,
          dataDir: c.dataDir,
          memoryDir,
          filesDir: safeChild(c.dataDir, FILES_DIR_NAME),
        }
      }
    }
    const parent = path.dirname(dir)
    if (parent === dir) return null
    dir = parent
  }
}

/**
 * 从起始目录向上找 Planability 项目数据容器。
 *
 * 绑定真实文件夹的项目：<root>/项目数据/项目记忆
 * 未绑定项目（app 自建）：<root>/项目记忆（<root> 本身就是数据容器）
 */
export function resolveProject(startDir) {
  return findProjectAt(startDir)
}

/** 项目上层的“全局/未分类”记忆目录（Planability 项目会话可见全局记忆）。 */
export function resolveGlobalProject(project) {
  if (!project?.root) return null
  const parent = path.dirname(project.root)
  if (parent === project.root) return null
  const g = findProjectAt(parent)
  if (!g || g.memoryDir === project.memoryDir) return null
  return g
}

/** 与 Planability `MemoryFiles.safeSlug` 同口径：非法文件名字符换 _，空白换 -。 */
export function slugify(raw) {
  const s = String(raw ?? '')
    .trim()
    .replace(/[\\/:*?"<>|]/g, '_')
    .replace(/\s+/g, '-')
    .replace(/^\.+/, '')
    .slice(0, 80)
  return s || `memory-${Date.now()}`
}

/** 解析 `---` frontmatter（App 的 key: value 格式），无 frontmatter 时按纯正文处理。 */
export function parseFrontmatter(text) {
  const raw = String(text ?? '').replace(/\r\n/g, '\n')
  if (!raw.startsWith('---')) return { meta: {}, body: raw.trim() }
  const end = raw.indexOf('\n---', 3)
  if (end < 0) return { meta: {}, body: raw.trim() }
  const head = raw.slice(3, end)
  const body = raw.slice(end + 4).trim()
  const meta = {}
  for (const line of head.split('\n')) {
    const i = line.indexOf(':')
    if (i <= 0) continue
    meta[line.slice(0, i).trim().toLowerCase()] = line.slice(i + 1).trim()
  }
  return { meta, body }
}

function readEntriesFrom(memoryDir, isGlobal) {
  if (!isDir(memoryDir)) return []
  let names = []
  try {
    names = fs.readdirSync(memoryDir)
  } catch {
    return []
  }
  const entries = []
  for (const fileName of names) {
    if (!fileName.toLowerCase().endsWith('.md')) continue
    if (fileName.startsWith('.')) continue
    if (GENERATED.has(fileName)) continue
    if (path.basename(fileName) !== fileName) continue
    const file = safeChild(memoryDir, fileName)
    let text = ''
    let mtimeMs = 0
    try {
      const st = fs.statSync(file)
      if (!st.isFile()) continue
      mtimeMs = st.mtimeMs
      text = fs.readFileSync(file, 'utf8')
    } catch {
      continue
    }
    const { meta, body } = parseFrontmatter(text)
    const slug = fileName.replace(/\.md$/i, '')
    const name = (meta.name || slug).trim() || slug
    const description = (meta.description || firstLine(body) || '').trim()
    if (!body && !description) continue
    entries.push({
      file,
      fileName,
      slug,
      name,
      description,
      type: (meta.type || 'project').trim() || 'project',
      importance: Number.parseInt(meta.importance || '1', 10) || 1,
      status: (meta.status || 'active').trim() || 'active',
      updatedAt: (meta.updatedat || meta.updatedAt || '').trim(),
      body,
      mtimeMs,
      text,
      global: !!isGlobal,
    })
  }
  return entries
}

function sortEntries(entries) {
  return entries.sort((a, b) => {
    const ah = a.type === 'handoff' ? 0 : 1
    const bh = b.type === 'handoff' ? 0 : 1
    if (ah !== bh) return ah - bh
    return a.slug.localeCompare(b.slug)
  })
}

/** 扫描项目记忆目录（只含本项目），跳过 App 生成物与隐藏文件。 */
export function loadEntries(project) {
  return sortEntries(readEntriesFrom(project?.memoryDir, false))
}

/** 项目记忆 + 上层全局记忆（同名时项目条目优先）。 */
export function allEntries(project) {
  const own = loadEntries(project)
  const global = resolveGlobalProject(project)
  if (!global) return own
  const seen = new Set(own.map((e) => e.name.toLowerCase()))
  const extra = readEntriesFrom(global.memoryDir, true).filter((e) => !seen.has(e.name.toLowerCase()))
  return sortEntries([...own, ...extra])
}

function firstLine(text) {
  return String(text ?? '').split('\n').find((l) => l.trim())?.trim().slice(0, 80) ?? ''
}

function clip(text, max) {
  const s = String(text ?? '').trim()
  if (s.length <= max) return s
  return `${s.slice(0, max)}…`
}

function readFixedDoc(project, fileName, maxChars) {
  if (!project) return ''
  const file = safeChild(project.memoryDir, fileName)
  if (!isFile(file)) return ''
  try {
    const { body } = parseFrontmatter(fs.readFileSync(file, 'utf8'))
    return clip(body, maxChars)
  } catch {
    return ''
  }
}

function fmtTime(ms) {
  const d = new Date(ms)
  const p = (x) => String(x).padStart(2, '0')
  return `${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

function tailText(text, maxChars) {
  const s = String(text ?? '')
  if (s.length <= maxChars) return s.trim()
  return `…${s.slice(s.length - maxChars)}`.trim()
}

function sessionsDir(project, archived) {
  return safeChild(project.dataDir, archived ? ARCHIVED_SESSIONS_DIR : CURRENT_SESSIONS_DIR)
}

/** 扫描 Planability 的会话镜像目录（当前会话/已归档会话 下的 <标题>__<id>/对话.md）。 */
export function listPlanabilitySessions(project, { includeArchived = false, limit = 5 } = {}) {
  if (!project) return []
  const dirs = [sessionsDir(project, false)]
  if (includeArchived) dirs.push(sessionsDir(project, true))
  const out = []
  for (const dir of dirs) {
    if (!isDir(dir)) continue
    let names = []
    try {
      names = fs.readdirSync(dir)
    } catch {
      continue
    }
    for (const name of names) {
      if (name.startsWith('.')) continue
      if (path.basename(name) !== name) continue
      const sdir = safeChild(dir, name)
      if (!isDir(sdir)) continue
      let mdFile
      try {
        mdFile = safeChild(sdir, DIGEST_FILE)
      } catch {
        continue
      }
      if (!isFile(mdFile)) continue
      let st
      try {
        st = fs.statSync(mdFile)
      } catch {
        continue
      }
      out.push({
        kind: 'planability',
        name,
        archived: dir === dirs[1],
        file: mdFile,
        mtimeMs: st.mtimeMs,
        size: st.size,
      })
    }
  }
  out.sort((a, b) => b.mtimeMs - a.mtimeMs)
  return out.slice(0, limit)
}

function digestDir(project) {
  return safeChild(project.filesDir, SESSION_NOTES_DIR)
}

function digestFileName(sessionId) {
  const safe = slugify(String(sessionId ?? 'session'))
  return `dsh-${safe}.md`
}

/** 扫描共享会话纪要目录（DSH 自动纪要、其他软件写的纪要）。 */
export function listSessionNotes(project, limit = 5) {
  if (!project) return []
  const dir = digestDir(project)
  if (!isDir(dir)) return []
  let names = []
  try {
    names = fs.readdirSync(dir)
  } catch {
    return []
  }
  const out = []
  for (const name of names) {
    if (!name.toLowerCase().endsWith('.md')) continue
    if (name.startsWith('.')) continue
    if (path.basename(name) !== name) continue
    const file = safeChild(dir, name)
    try {
      const st = fs.statSync(file)
      if (!st.isFile()) continue
      out.push({ kind: 'digest', name: name.replace(/\.md$/i, ''), file, mtimeMs: st.mtimeMs, size: st.size })
    } catch {
      continue
    }
  }
  out.sort((a, b) => b.mtimeMs - a.mtimeMs)
  return out.slice(0, limit)
}

function readTailFile(file, maxChars) {
  try {
    return tailText(fs.readFileSync(file, 'utf8'), maxChars)
  } catch {
    return ''
  }
}

/** 生成注入 DSH 会话的动态系统上下文。 */
export function buildContextText(project) {
  if (!project) return ''
  const entries = allEntries(project)
  const lines = []
  lines.push('## Planability 共享记忆与连续性')
  lines.push(`本工作区是 Planability 项目：${project.root}`)
  lines.push(`共享记忆目录：${project.memoryDir}`)
  lines.push('跨软件规则：手机 Planability、电脑端会话和其他 DSH 会话共用这份记忆与画像；文件经同步目录共享，不要直接改 Planability 数据库。')
  lines.push('使用方式：')
  lines.push('- 回答涉及个人背景、偏好、学习进度或历史结论时，先看下面的画像、交接和记忆索引；需要正文时调用 planability_memory_read，不确定条目时用 planability_memory_search。')
  lines.push('- 本次对话产生值得长期记住的事实、偏好或经验时，调用 planability_memory_add 新增一条记忆（它会在项目记忆目录写一个新 md 文件）；不要修改已有记忆文件或 MEMORY.md（会被 App 导出覆盖，重名会被拒绝）。')
  lines.push('- 阶段性工作收尾、或准备换到手机/别的软件继续时，调用 planability_handoff_write 写 1-3 句交接（当前进度 + 下一步）；它会成为 Planability 下一轮常驻显示的 handoff。')
  lines.push('- 新建的记忆/交接会同步回手机，Planability App 下次启动/记忆导出时自动收养为项目记忆，其他软件会话立即可读。')
  if (project.filesDir && isDir(project.filesDir)) {
    lines.push(`- 长资料在：${project.filesDir}（用文件工具直接读，不要塞进记忆条目）。`)
  }

  const persona = readFixedDoc(project, '画像.md', MAX_PERSONA_CHARS)
  if (persona) {
    lines.push('')
    lines.push('### 个人画像（项目记忆/画像.md）')
    lines.push(persona)
  }
  const scene = readFixedDoc(project, '场景.md', MAX_SCENE_CHARS)
  if (scene) {
    lines.push('')
    lines.push('### 最近场景（项目记忆/场景.md）')
    lines.push(scene)
  }

  const handoffs = entries.filter((e) => e.type === 'handoff' && e.status === 'active')
  if (handoffs.length > 0) {
    lines.push('')
    lines.push('### 当前交接（handoff，新会话先接着这里）')
    for (const h of handoffs.slice(0, 2)) {
      lines.push(`- ${h.name}（${h.global ? '全局' : '本项目'}）：${h.description || firstLine(h.body)}`)
      const detail = clip(h.body, 500)
      if (detail && detail !== h.description) lines.push(`  ${detail}`)
    }
  }

  if (entries.length === 0) {
    lines.push('')
    lines.push('共享记忆目录里暂时没有记忆条目。')
  } else {
    lines.push('')
    lines.push(`### 记忆索引（共 ${entries.length} 条；标记【已失效·勿用】/【已被取代·勿用】的不要当作现行事实）`)
    let used = lines.join('\n').length
    let shown = 0
    for (const e of entries) {
      const mark = e.status === 'superseded'
        ? '【已被取代·勿用】'
        : e.status === 'invalid'
          ? '【已失效·勿用】'
          : ''
      const scope = e.global ? '全局 · ' : ''
      const desc = (e.description || firstLine(e.body)).slice(0, 140)
      const line = `- ${mark}[${scope}${e.type}] ${e.name}（${e.slug}.md）— ${desc}`
      if (used + line.length + 1 > MAX_INDEX_CHARS && shown > 0) {
        lines.push(`- …（索引过长，还有 ${entries.length - shown} 条，请用 planability_memory_search 查找）`)
        break
      }
      lines.push(line)
      used += line.length + 1
      shown++
    }
  }

  // 最近会话：手机端 Planability 的会话镜像 + DSH/其他软件写入的会话纪要。
  const recent = []
  const mobiles = listPlanabilitySessions(project, { limit: 3 })
  const notes = listSessionNotes(project, 3)
  if (mobiles.length > 0) {
    recent.push('Planability 手机端最近会话：')
    for (const s of mobiles) {
      recent.push(`- ${s.name}（${fmtTime(s.mtimeMs)}，${s.size} 字节）`)
    }
    const tail = readTailFile(mobiles[0].file, 500)
    if (tail) {
      recent.push(`最新会话「${mobiles[0].name}」结尾：`)
      recent.push(tail)
    }
  }
  if (notes.length > 0) {
    recent.push('共享会话纪要（dsh/其他软件写入）：')
    for (const n of notes.slice(0, 3)) {
      recent.push(`- ${n.name}（${fmtTime(n.mtimeMs)}）`)
    }
    const tail = readTailFile(notes[0].file, 500)
    if (tail) {
      recent.push(`最新纪要「${notes[0].name}」结尾：`)
      recent.push(tail)
    }
  }
  if (recent.length > 0) {
    lines.push('')
    lines.push('### 最近会话（跨软件接续用）')
    lines.push(clip(recent.join('\n'), MAX_RECENT_CHARS))
  }
  return lines.join('\n')
}

function resolveEntry(project, key) {
  const raw = String(key ?? '').trim()
  if (!raw) return null
  const k = raw.toLowerCase().replace(/\.md$/i, '')
  const entries = allEntries(project)
  return entries.find((e) => e.slug.toLowerCase() === k && !e.global)
    ?? entries.find((e) => e.slug.toLowerCase() === k)
    ?? entries.find((e) => e.name.toLowerCase() === raw.toLowerCase())
    ?? null
}

function entryLine(e) {
  const mark = e.status === 'superseded'
    ? '【已被取代·勿用】'
    : e.status === 'invalid'
      ? '【已失效·勿用】'
      : ''
  const scope = e.global ? '全局 · ' : ''
  const desc = (e.description || firstLine(e.body)).slice(0, 140)
  return `- ${mark}[${scope}${e.type}] ${e.name}（${e.slug}.md）— ${desc}`
}

export function listMemories(project) {
  const entries = allEntries(project)
  if (entries.length === 0) return `项目记忆目录为空：${project.memoryDir}`
  const lines = [`项目记忆（${entries.length} 条，目录：${project.memoryDir}）：`]
  for (const e of entries) lines.push(entryLine(e))
  return lines.join('\n')
}

export function readMemory(project, key) {
  const entry = resolveEntry(project, key)
  if (!entry) {
    const entries = allEntries(project)
    const names = entries.slice(0, 12).map((e) => `${e.name}（${e.slug}.md）`).join('、')
    throw new Error(`找不到记忆「${key}」。可选：${names || '（目录为空）'}`)
  }
  const text = entry.text.length > MAX_READ_CHARS
    ? `${entry.text.slice(0, MAX_READ_CHARS)}\n…（已截断，完整文件：${entry.file}）`
    : entry.text
  return text
}

function snippetAround(text, needle) {
  const lower = text.toLowerCase()
  const i = lower.indexOf(needle.toLowerCase())
  if (i < 0) return firstLine(text)
  const start = Math.max(0, i - 60)
  const end = Math.min(text.length, i + needle.length + 140)
  return (start > 0 ? '…' : '') + text.slice(start, end).replace(/\s+/g, ' ').trim() + (end < text.length ? '…' : '')
}

export function searchMemories(project, query, limit = 5) {
  const q = String(query ?? '').trim()
  if (!q) throw new Error('query 不能为空')
  const n = Math.max(1, Math.min(20, Number.parseInt(String(limit ?? 5), 10) || 5))
  const hits = []
  for (const e of allEntries(project)) {
    const hay = `${e.name}\n${e.description}\n${e.body}`.toLowerCase()
    const needle = q.toLowerCase()
    if (!hay.includes(needle)) continue
    let score = 0
    if (e.name.toLowerCase().includes(needle)) score += 3
    if (e.description.toLowerCase().includes(needle)) score += 2
    score += hay.split(needle).length - 1
    hits.push({ e, score })
  }
  hits.sort((a, b) => b.score - a.score || a.e.slug.localeCompare(b.e.slug))
  if (hits.length === 0) return `没有找到包含「${q}」的记忆（共 ${allEntries(project).length} 条）。`
  const lines = [`搜索「${q}」命中 ${hits.length} 条，显示前 ${Math.min(n, hits.length)} 条：`]
  hits.slice(0, n).forEach(({ e }, idx) => {
    const snip = snippetAround(e.body || e.description, q)
    lines.push(`${idx + 1}. ${e.name}${e.global ? '（全局）' : ''}（${e.slug}.md）— ${(e.description || firstLine(e.body)).slice(0, 120)}`)
    if (snip) lines.push(`   ${snip}`)
  })
  return lines.join('\n')
}

function fmtStamp(d = new Date()) {
  const p = (x) => String(x).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

export function addMemory(project, args) {
  const name = String(args?.name ?? '').trim()
  const description = String(args?.description ?? '').trim().replace(/\s+/g, ' ')
  const body = String(args?.body ?? '').trim()
  if (!name) throw new Error('name 不能为空')
  if (/[\r\n]/.test(name)) throw new Error('name 不能包含换行')
  if (name.length > 80) throw new Error('name 不能超过 80 字')
  if (!description) throw new Error('description 不能为空')
  if (/[\r\n]/.test(description)) throw new Error('description 不能包含换行')
  if (!body) throw new Error('body 不能为空')
  const type = /^[A-Za-z][A-Za-z0-9_-]{0,31}$/.test(String(args?.type ?? ''))
    ? String(args.type)
    : 'project'
  let importance = Number.parseInt(String(args?.importance ?? 1), 10)
  if (!Number.isFinite(importance)) importance = 1
  importance = Math.max(1, Math.min(3, importance))

  const entries = loadEntries(project)
  const slug = slugify(name)
  if (GENERATED.has(`${slug}.md`)) {
    throw new Error(`「${name}」是 App 保留文件名，请换一个 name`)
  }
  const existing = entries.find(
    (e) => e.slug.toLowerCase() === slug.toLowerCase() || e.name.toLowerCase() === name.toLowerCase(),
  )
  if (existing) {
    throw new Error(`已存在同名记忆「${existing.name}」（${existing.slug}.md）；请换一个 name，或不要重复写入`)
  }
  const file = safeChild(project.memoryDir, `${slug}.md`)
  if (isFile(file) || fs.existsSync(file)) {
    throw new Error(`文件已存在：${file}`)
  }

  const content = [
    '---',
    `name: ${name}`,
    `description: ${description}`,
    `type: ${type}`,
    `importance: ${importance}`,
    'status: active',
    `updatedAt: ${fmtStamp()}`,
    '---',
    '',
    body,
    '',
  ].join('\n')

  fs.mkdirSync(project.memoryDir, { recursive: true })
  const tmp = safeChild(project.memoryDir, `.${slug}.md.tmp-${process.pid}-${Date.now()}`)
  try {
    fs.writeFileSync(tmp, content, 'utf8')
    fs.renameSync(tmp, file)
  } catch (e) {
    try { fs.unlinkSync(tmp) } catch {}
    throw e
  }
  return `已写入记忆：${file}\n（Planability 手机端下次启动或记忆导出时会自动收养为项目记忆；其他会话可直接读取。）`
}

/** 写一条 handoff 记忆（Planability 会话常驻首条工作层记忆；description 会进索引行）。 */
export function addHandoff(project, args) {
  const summary = String(args?.summary ?? args?.description ?? '').trim().replace(/\s+/g, ' ')
  if (!summary) throw new Error('summary 不能为空')
  if (/[\r\n]/.test(summary)) throw new Error('summary 不能包含换行')
  if (summary.length > 200) throw new Error('summary 请控制在 200 字以内（它会被截断进 Planability 每轮常驻索引）')
  const detail = String(args?.detail ?? args?.body ?? '').trim() || summary
  const now = new Date()
  const p = (x) => String(x).padStart(2, '0')
  const defaultName = `dsh-handoff-${now.getFullYear()}${p(now.getMonth() + 1)}${p(now.getDate())}-${p(now.getHours())}${p(now.getMinutes())}`
  const name = String(args?.name ?? '').trim() || defaultName
  return addMemory(project, {
    name,
    description: summary,
    body: detail,
    type: 'handoff',
    importance: 3,
  })
}

/** 列最近会话（Planability 当前会话镜像 + 共享会话纪要）。 */
export function recentSessionsText(project) {
  const lines = []
  const mobiles = listPlanabilitySessions(project, { includeArchived: true, limit: 8 })
  const notes = listSessionNotes(project, 8)
  if (mobiles.length > 0) {
    lines.push('Planability 会话镜像：')
    for (const s of mobiles) {
      lines.push(`- ${s.name}${s.archived ? '（已归档）' : ''} · ${fmtTime(s.mtimeMs)} · ${s.size} 字节`)
    }
  }
  if (notes.length > 0) {
    lines.push('共享会话纪要：')
    for (const n of notes) lines.push(`- ${n.name} · ${fmtTime(n.mtimeMs)} · ${n.size} 字节`)
  }
  return lines.join('\n') || '没有找到最近会话。'
}

/** 读取指定会话的结尾片段（按会话名/纪要名匹配，只读已知安全路径）。 */
export function readRecentSession(project, name, maxChars = 4000) {
  const raw = String(name ?? '').trim()
  if (!raw) throw new Error('name 不能为空')
  const key = raw.replace(/\.md$/i, '').toLowerCase()
  const limit = Math.max(200, Math.min(12000, Number.parseInt(String(maxChars ?? 4000), 10) || 4000))
  const mobiles = listPlanabilitySessions(project, { includeArchived: true, limit: 100 })
  const m = mobiles.find((s) => s.name.toLowerCase() === key || s.name.toLowerCase().includes(key))
  if (m) return `# ${m.name}\n${readTailFile(m.file, limit)}`
  const notes = listSessionNotes(project, 100)
  const n = notes.find((s) => s.name.toLowerCase() === key || s.name.toLowerCase().includes(key))
  if (n) return `# ${n.name}\n${readTailFile(n.file, limit)}`
  const options = [...mobiles.slice(0, 6), ...notes.slice(0, 6)].map((s) => s.name).join('、')
  throw new Error(`找不到会话「${raw}」。可选：${options || '（没有）'}`)
}

/**
 * 追加一轮 DSH 会话纪要（由 session/event 监听器调用）。
 * 写到 `项目文件/会话纪要/dsh-<sessionId>.md`，按文件末尾保留最近内容，避免无限增长。
 */
export function appendSessionDigest(project, sessionId, role, text) {
  const body = String(text ?? '').trim()
  if (!body) return
  const blockText = clip(body, 700).replace(/\n{3,}/g, '\n\n')
  if (!blockText) return
  const dir = digestDir(project)
  fs.mkdirSync(dir, { recursive: true })
  const file = safeChild(dir, digestFileName(sessionId))
  const header = `# DSH 会话纪要\n\n- session: ${sessionId}\n- 项目: ${project.root}\n\n`
  let existing = ''
  try {
    if (isFile(file)) existing = fs.readFileSync(file, 'utf8')
  } catch {
    existing = ''
  }
  const stamp = fmtStamp().slice(11)
  const label = role === 'user' ? '用户' : '助手'
  const block = `## ${label} · ${stamp}\n${blockText}\n\n`
  let content = existing.startsWith('# DSH 会话纪要') ? existing : header
  content += block
  if (content.length > MAX_DIGEST_CHARS) {
    const tail = content.slice(content.length - 16000)
    const cut = tail.indexOf('\n## ')
    content = header + (cut >= 0 ? tail.slice(cut + 1) : tail)
  }
  const tmp = safeChild(dir, `.${digestFileName(sessionId)}.tmp-${process.pid}-${Date.now()}`)
  try {
    fs.writeFileSync(tmp, content, 'utf8')
    fs.renameSync(tmp, file)
  } catch (e) {
    try { fs.unlinkSync(tmp) } catch {}
    throw e
  }
}
