import {
  addHandoff,
  addMemory,
  appendSessionDigest,
  buildContextText,
  listMemories,
  readMemory,
  readRecentSession,
  recentSessionsText,
  resolveProject,
  searchMemories,
} from './memory.js'

export const name = 'planability-memory'
export const inject = ['systemPrompt', 'tools']

function cwdOf(ctx, agentOrSession) {
  try {
    const wd = ctx.get ? ctx.get('workingDirectory') : undefined
    const session = agentOrSession?.session ?? agentOrSession
    const dir = wd?.get?.(session)
    if (typeof dir === 'string' && dir) return dir
  } catch {
    // ignore and fall back below
  }
  return null
}

function projectFor(ctx, agentOrSession) {
  const cwd = cwdOf(ctx, agentOrSession) ?? process.cwd()
  return resolveProject(cwd)
}

function requireProject(ctx, exec) {
  const project = projectFor(ctx, exec?.agent)
  if (!project) {
    const cwd = cwdOf(ctx, exec?.agent) ?? process.cwd()
    throw new Error(`当前工作区不是 Planability 项目：从 ${cwd} 向上找不到「项目数据/项目记忆」目录。`)
  }
  return project
}

function textTool(toolName, description, parameters, handler) {
  return {
    name: toolName,
    description,
    parameters,
    output: {
      schema: { type: 'string' },
      render: (_args, value) => [{ type: 'text', text: String(value ?? '') }],
    },
    async execute(args, exec) {
      return handler(args ?? {}, exec)
    },
  }
}

function blocksText(content) {
  if (typeof content === 'string') return content
  if (!Array.isArray(content)) return ''
  const parts = []
  for (const block of content) {
    if (!block) continue
    if (typeof block === 'string') {
      parts.push(block)
    } else if (typeof block.text === 'string' && (block.type === undefined || block.type === 'text' || block.type === 'markdown')) {
      parts.push(block.text)
    }
  }
  return parts.join('\n').trim()
}

function eventText(event) {
  const data = event?.data
  if (!data) return ''
  if (event.type === 'user/message') {
    return blocksText(data.content) || blocksText(data.message?.content)
  }
  if (event.type === 'assistant/message') {
    return blocksText(data.message?.content) || blocksText(data.content)
  }
  return ''
}

export function apply(ctx) {
  console.log('[planability-memory] plugin loaded')

  // 每次请求组装时按 Session 的工作目录动态注入：画像/场景/交接/记忆索引/最近会话。
  // 不在 Planability 项目里时返回空串，不产生任何消息。
  ctx.systemPrompt.context({
    name: 'planability:memory',
    order: 230,
    required: false,
    interpolate: false,
    text: (context) => {
      try {
        const target = context?.agent ?? context?.session
        return buildContextText(projectFor(ctx, target))
      } catch (e) {
        console.warn('[planability-memory] context build failed:', e?.message ?? e)
        return ''
      }
    },
  })

  // DSH 会话自动留纪要：写入 项目文件/会话纪要/dsh-<sessionId>.md，供其他软件/新会话接续。
  // 跳过 subagent 子会话（delegationDepth > 0），只记录主会话。
  ctx.on('session/event', (session, event) => {
    try {
      if (!session || !event) return
      if (event.type !== 'user/message' && event.type !== 'assistant/message') return
      const depth = session.delegationDepth ?? session.header?.delegationDepth ?? 0
      if (Number(depth) > 0) return
      const sid = session.id ?? session.sessionId
      if (!sid) return
      const project = projectFor(ctx, session)
      if (!project) return
      const text = eventText(event)
      if (!text) return
      appendSessionDigest(project, sid, event.type === 'user/message' ? 'user' : 'assistant', text)
    } catch (e) {
      console.warn('[planability-memory] session digest failed:', e?.message ?? e)
    }
  })

  ctx.tools.register(textTool(
    'planability_memory_list',
    '列出当前 Planability 项目的共享记忆条目（与手机端 Planability、电脑端会话共用，含全局记忆）。',
    { type: 'object', properties: {}, additionalProperties: false },
    (_args, exec) => listMemories(requireProject(ctx, exec)),
  ))

  ctx.tools.register(textTool(
    'planability_memory_search',
    '在当前的 Planability 项目共享记忆中按关键词搜索（名称、描述、正文）。',
    {
      type: 'object',
      properties: {
        query: { type: 'string', description: '要搜索的关键词' },
        limit: { type: 'integer', description: '最多返回条数，默认 5，最大 20' },
      },
      required: ['query'],
      additionalProperties: false,
    },
    (args, exec) => searchMemories(requireProject(ctx, exec), args.query, args.limit),
  ))

  ctx.tools.register(textTool(
    'planability_memory_read',
    '读取当前 Planability 项目里一条共享记忆的完整内容（按 name 或 slug 文件名）。',
    {
      type: 'object',
      properties: {
        key: { type: 'string', description: '记忆的 name 或 slug（文件名去掉 .md）' },
      },
      required: ['key'],
      additionalProperties: false,
    },
    (args, exec) => readMemory(requireProject(ctx, exec), args.key),
  ))

  ctx.tools.register(textTool(
    'planability_memory_add',
    '在当前 Planability 项目新增一条共享记忆：写入 项目数据/项目记忆/<slug>.md 新文件（不覆盖已有文件），手机端 Planability App 下次导出时会自动收养进记忆库，其他软件会话立即可读。当对话产生值得长期保留的事实、偏好或经验时使用。',
    {
      type: 'object',
      properties: {
        name: { type: 'string', description: '记忆名（唯一，≤80 字，会用作文件名 slug）' },
        description: { type: 'string', description: '一句话摘要（≤120 字最好）' },
        body: { type: 'string', description: '记忆正文：完整事实/结论/偏好/经验' },
        type: { type: 'string', description: '记忆类型：project / user / feedback / reference，默认 project' },
        importance: { type: 'integer', description: '重要度 1-3，默认 1' },
      },
      required: ['name', 'description', 'body'],
      additionalProperties: false,
    },
    (args, exec) => addMemory(requireProject(ctx, exec), args),
  ))

  ctx.tools.register(textTool(
    'planability_handoff_write',
    '写一条跨软件交接（handoff）：在项目记忆目录新建 type=handoff 的记忆，Planability 手机会把它当作常驻 handoff，助手端下个会话开头就知道当前进度和下一步。阶段性收尾或准备换到手机/别的软件继续时调用。',
    {
      type: 'object',
      properties: {
        summary: { type: 'string', description: '1-3 句交接摘要（当前进度 + 下一步），≤200 字，会进 Planability 每轮常驻索引' },
        detail: { type: 'string', description: '可选的更详细交接正文' },
        name: { type: 'string', description: '可选唯一记忆名，默认 dsh-handoff-年月日-时分' },
      },
      required: ['summary'],
      additionalProperties: false,
    },
    (args, exec) => addHandoff(requireProject(ctx, exec), args),
  ))

  ctx.tools.register(textTool(
    'planability_recent_sessions',
    '列出当前 Planability 项目最近的会话镜像（手机端 Planability 的 当前会话/已归档会话）和共享会话纪要（DSH/其他软件写入的 项目文件/会话纪要）。'
,
    { type: 'object', properties: {}, additionalProperties: false },
    (_args, exec) => recentSessionsText(requireProject(ctx, exec)),
  ))

  ctx.tools.register(textTool(
    'planability_recent_session_read',
    '读取一个最近会话/会话纪要的结尾片段（不传输原始会话记录，只看摘要与最近几轮）。',
    {
      type: 'object',
      properties: {
        name: { type: 'string', description: '会话名或纪要名（可用 planability_recent_sessions 查）' },
        maxChars: { type: 'integer', description: '最多读取尾部字符数，默认 4000，最大 12000' },
      },
      required: ['name'],
      additionalProperties: false,
    },
    (args, exec) => readRecentSession(requireProject(ctx, exec), args.name, args.maxChars),
  ))
}
