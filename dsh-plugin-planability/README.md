# dsh-plugin-planability

DSH（DeepSeek Harness）插件：让 **Planability 手机/电脑端** 与 **DSH 会话** 共享同一项目文件夹里的“记忆经验、个人画像与交接”，实现跨软件 agent 连续性。

不移植 Planability 的任何其他功能，只做跨软件共享层：

- 当 DSH 会话的工作目录位于 Planability 项目下（向上能找到 `项目数据/项目记忆`）时，自动把以下内容注入会话上下文：
  - 个人画像 `项目记忆/画像.md`
  - 最近场景 `项目记忆/场景.md`
  - 当前交接（`type: handoff` 的记忆，排最前）
  - 记忆索引（本项目 + 上层全局记忆，标注失效条目）
  - 最近会话：手机端 Planability 的 `当前会话/*/对话.md` 尾部 + 共享会话纪要尾部
- 提供工具：
  - `planability_memory_list` / `planability_memory_search` / `planability_memory_read` / `planability_memory_add`
  - `planability_handoff_write`：写一条 `type: handoff` 的新记忆（Planability 下个会话常驻显示）
  - `planability_recent_sessions` / `planability_recent_session_read`：看最近会话镜像与纪要尾部
- 自动纪要：监听 DSH `session/event`，把每轮用户/助手文字滚动写入
  `项目数据/项目文件/会话纪要/dsh-<sessionId>.md`，供手机/电脑/其他 DSH 会话接续。
- 新增记忆/交接写成 `项目数据/项目记忆/<slug>.md`（不覆盖已有文件/MEMORY.md），
  经同步回到手机后由 Planability App 的 `MemoryFiles.adoptStray` 自动收养进记忆库。

## 目录约定

- 绑定真实文件夹的项目：`<项目根>/项目数据/项目记忆/*.md`
- 未绑定项目：`<项目目录>/项目记忆/*.md`
- 上层全局记忆：项目根的祖先目录里同构的 `项目数据/项目记忆`（只读并入索引）

## 安装

作为 bundle 安装到 DSH profile（示例）：

```sh
dsh plugin --profile desktop add ./dsh-plugin-planability
```

或手动把本目录链接到 `%APPDATA%\dsh-desktop\harness\profiles\desktop\node_modules\dsh-plugin-planability`，
并在该 profile 的 `package.json` 的 `dsh.profile.bundles` 末尾加入 `dsh-plugin-planability`。

## 测试

```sh
node --test test/memory.test.mjs test/plugin.test.mjs
```
