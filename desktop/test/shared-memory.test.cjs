/* Cross-software shared project memory (phone / PC / DSH) — PC side.
 *
 * Contract asserted here: the PC agent reads and writes the SAME files the phone's
 * MemoryFiles and the DSH plugin use, inside the bound project folder. Writes are
 * append-only new slugs; existing files and MEMORY.md are never touched.
 *
 * Run: npm run test:sharedmem
 */
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');

const LOG = path.join(os.tmpdir(), 'pcb-shared-mem-test.txt');
const out = [];
let failed = 0;
function check(name, cond) {
  out.push((cond ? 'PASS' : 'FAIL') + '  ' + name);
  if (!cond) { failed++; }
}
const flush = () => { try { fs.writeFileSync(LOG, out.join('\n')); } catch { } };
process.on('exit', flush);

const S = require(path.join(__dirname, '..', '.test', 'src', 'main', 'ai', 'shared-memory.js'));

function makeProject() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-shared-mem-'));
  const mem = path.join(root, '项目数据', '项目记忆');
  const cur = path.join(root, '项目数据', '当前会话');
  const notes = path.join(root, '项目数据', '项目文件', '会话纪要');
  fs.mkdirSync(mem, { recursive: true });
  fs.mkdirSync(cur, { recursive: true });
  fs.mkdirSync(notes, { recursive: true });
  fs.writeFileSync(path.join(mem, 'MEMORY.md'), '# 自动生成\n');
  fs.writeFileSync(path.join(mem, '画像.md'), '---\nversion: 1\n---\n\n偏好先给结论代码再讲原理。\n');
  fs.writeFileSync(path.join(mem, '场景.md'), '# 场景\n\n## Python 基础（heat 3）\n讲 dict。\n');
  fs.writeFileSync(path.join(mem, 'handoff-current.md'), [
    '---', 'name: handoff-current', 'description: 正在整理错误库，下一步讲 HW6。',
    'type: handoff', 'status: active', '---', '', '正在整理错误库，下一步讲 HW6。', '',
  ].join('\n'));
  fs.writeFileSync(path.join(mem, 'seed-mem.md'), [
    '---', 'name: seed-mem', 'description: 用户偏好中文讲解', 'type: project', 'status: active',
    '---', '', '用户偏好中文讲解，先结论后代码。', '',
  ].join('\n'));
  const sdir = path.join(cur, '新对话__283');
  fs.mkdirSync(sdir, { recursive: true });
  fs.writeFileSync(path.join(sdir, '对话.md'), '# 新对话\n\n用户：继续讲 dataclass\n');
  fs.writeFileSync(path.join(notes, 'dsh-session-abc.md'), '# DSH 会话纪要\n\n助手：InitVar 是特殊字段。\n');
  return { root, mem };
}

(async () => {
  const { root, mem } = makeProject();
  const p = S.resolveSharedProject(root);
  check('detect bound project data dir', !!p && p.memoryDir === mem);

  const block = S.renderSharedMemoryBlock(root);
  check('block contains project root', block.includes(root));
  check('block contains persona', block.includes('先给结论代码再讲原理'));
  check('block contains scene', block.includes('讲 dict'));
  check('block contains handoff first', block.indexOf('handoff-current') < block.indexOf('seed-mem'));
  check('block contains memory index', block.includes('seed-mem'));
  check('block contains recent Planability session', block.includes('新对话__283'));
  check('block contains shared DSH note', block.includes('dsh-session-abc'));
  check('non-project root yields empty block', S.renderSharedMemoryBlock(os.tmpdir()) === '');

  const tools = S.createSharedMemoryTools(async () => root);
  const names = tools.map(t => t.name).sort();
  check('6 shared tools registered', JSON.stringify(names) === JSON.stringify([
    'shared_handoff_write', 'shared_memory_add', 'shared_memory_list',
    'shared_memory_read', 'shared_memory_search', 'shared_recent_sessions',
  ].sort()));

  const list = await tools.find(t => t.name === 'shared_memory_list').invoke({});
  check('list sees adopted memory', list.includes('seed-mem'));
  const search = await tools.find(t => t.name === 'shared_memory_search').invoke({ query: '中文讲解' });
  check('search hits memory', search.includes('seed-mem'));
  const read = await tools.find(t => t.name === 'shared_memory_read').invoke({ key: 'seed-mem' });
  check('read returns body', read.includes('先结论后代码'));

  const added = await tools.find(t => t.name === 'shared_memory_add').invoke({
    name: 'pc-write-1223', description: 'PC 端写入的经验', body: 'PC 和手机共享同一条记忆。', type: 'project',
  });
  check('add wrote new file', added.includes('已写入共享记忆') && fs.existsSync(path.join(mem, 'pc-write-1223.md')));
  const newText = fs.readFileSync(path.join(mem, 'pc-write-1223.md'), 'utf8');
  check('new file has adoptable frontmatter', /^---\nname: pc-write-1223\n/.test(newText) && newText.includes('importance: 1') && newText.includes('status: active'));
  let dupRejected = false;
  try { await tools.find(t => t.name === 'shared_memory_add').invoke({ name: 'seed-mem', description: 'x', body: 'y' }); }
  catch { dupRejected = true; }
  check('duplicate name rejected', dupRejected);

  const handoff = await tools.find(t => t.name === 'shared_handoff_write').invoke({ summary: '下一步：补 HW6 边界测试。' });
  check('handoff written', handoff.includes('已写入共享记忆'));
  const hFiles = fs.readdirSync(mem).filter(n => n.startsWith('dsh-handoff-pc-'));
  check('handoff file typed correctly', hFiles.length === 1 && fs.readFileSync(path.join(mem, hFiles[0]), 'utf8').includes('type: handoff'));
  check('MEMORY.md untouched', fs.readFileSync(path.join(mem, 'MEMORY.md'), 'utf8') === '# 自动生成\n');

  await tools.find(t => t.name === 'shared_memory_add').invoke({ name: '../../evil', description: 'x', body: 'y' });
  // Path-like names must be slugified INSIDE the memory dir, never create a file above it.
  check('traversal name stays inside memory dir', fs.existsSync(path.join(mem, '_.._evil.md')) && !fs.existsSync(path.join(root, 'evil.md')));

  const none = S.createSharedMemoryTools(async () => os.tmpdir());
  let noProjectRejected = false;
  try { await none[0].invoke({}); } catch { noProjectRejected = true; }
  check('tools reject non-project workspace', noProjectRejected);

  out.push(failed === 0 ? '\nALL PASS' : `\n${failed} FAILED`);
  flush();
  process.exit(failed === 0 ? 0 : 1);
})().catch(e => {
  out.push('THREW ' + (e && e.stack || e));
  flush();
  process.exit(1);
});
