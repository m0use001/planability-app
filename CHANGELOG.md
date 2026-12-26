# Changelog

Before 1.0.0 the project had no version tags; internal iterations advanced
through working versions v1–v77. Semantic versioning starts at 1.0.0.

## [1.4.0] — 2026-12-26

### AI chat and Markdown
- Fixed code blocks written inside numbered lists (indented fences): the
  fenced-code splitter now recognises leading indentation, dedents the block
  by the opening fence's indent, and feeds a top-level fence to the renderer,
  so C++ and other list-nested code blocks render as highlighted code cards
  instead of raw backtick text. Added `FenceSegmentsTest`.
- Local/OpenAI-compatible chat requests now send an explicit `max_tokens` for
  local endpoints and report `finish_reason=length` when generation hits the
  output cap, instead of silently truncating half an answer and claiming
  `stop`. Reasoning output is separated from answers via `reasoning_content`
  with a `no_answer` finish reason when a thinking-only reply never produces
  an answer.
- Prefix-cache observability: per-request system/history hash ledger entries
  distinguish a changed system prefix from history rewrites; in-context cache
  hit percentage and a stable head-anchored history budget keep long
  conversations from re-prefilling the entire prefix every turn.
- Assistant-hub pending drafts are labelled as drafts (not existing todos or
  schedules) in both the injected context and `pending_query` output, so the
  model does not present unreviewed drafts as today's todos.

### On-device model support
- Unified thinking profiles (off / low / medium / high / ultra) backed by an
  explicit per-model context window used by the history budget, plus a
  local-model catalog for GGUF models, greedy sampling by default, and
  token-level stream handling with finish frames.

### Streaming and UI
- Streaming frame-rate stabilisation (stable callbacks, memoised Markdown
  segments, bounded scroll) and batch undo / pending-item editing refinements.

## [1.3.0] — 2026-12-06

### AI chat and Markdown
- Fixed structural LaTeX containing CJK text: Chinese annotations stay inside the
  formula instead of being displaced onto separate labels or causing stray line
  breaks. Added focused regression coverage for CJK subscripts and annotations.
- Unclosed SVG/HTML code fences now fail closed into their respective visual
  cards instead of swallowing the rest of the message as source code.
- Markdown tables, expanded reasoning, process chains and tool results render
  in full without fixed-height inner scrolling or output truncation. Horizontal
  table scrolling keeps clearance above its indicator.
- SVG previews adapt to their available size; duplicate untimed todo entries on
  the home screen are consolidated.

### Streaming scroll stability
- Fixed auto-follow twitching during long streaming responses. Following now
  clamps only the remaining pixels instead of top-aligning the last item and
  jumping back; final settling uses the same path.
- Replaced `scrollBy(Float.MAX_VALUE)` with a bounded clamp constant. The old
  value saturated to `Int.MAX_VALUE`, overflowed offset arithmetic and could
  reset the list anchor to the top.
- Added recovery when the list anchor is unexpectedly reset during streaming,
  plus per-frame scroll diagnostics for verifying regressions on-device.

## [1.2.0] — 2026-12-03

### Repeated todos — per-day instance model (root fix)
- Rebuilt repeated-todo tracking on a **per-day instance model**: the series
  template no longer rolls its date forward; each occurrence is an independent
  day's fact. This eliminates the long-standing "multi-day check-in" bugs where
  a single day's completion flipped between 0%/100% and disagreed across views.
- Completion weight follows the **actual percent** you set (15% counts as 15%,
  never a full check). Daily progress is set with a slider sheet — no more
  forced "check-in time" input.
- Plan page shows **one row per series**, expandable into a per-day breakdown
  with real per-day %, done/late/missed states; the "overdue" badge now counts
  only real overdue instances (no phantom counts).
- Deleting or splitting a single occurrence no longer shifts the whole series.
- AI `data_history` completion stats are computed from instances, consistent
  with the rest of the app.

### Special plans
- Plans are first-class entities: create a plan, attach todos/schedules, track
  goals and status, with AI read/write sync and a plan-change ledger.
- Habit identity merges the same habit across series segments for unified stats.

### AI chat
- Visual component cards in conversations: image / SVG / interactive HTML
  sandbox cards (strict sandbox: no network, files or storage).
- Fixes: streaming auto-follow sticking near the bottom; occasional crash when
  switching color schemes; formula-rendering jitter.
- Memory: de-duplicated recall noise (normalized names, full listing, prompt cap).

### Search & widgets
- Dedicated global search page: grouped, collapsible results, default scope,
  recent searches; wide-screen two-pane drawer.
- Removed the "Today" and "multi-day overview" home-screen widgets (to be
  redesigned later).

## [1.1.0] — 2026-11-27

### AI workbench
- Fix: writer/creative assistants could not delete or manage memories — their
  tool toggle defaulted to off, so the tool list was never sent to the model
  (existing cards are upgraded in place)
- Fix: memory cross-project bleed — retrieval/renaming/moving are strictly
  project-scoped; batch deletion gains a hard gate; deleted memories no longer
  linger in exports

### Architecture
- Device-specific capabilities (message capture, phone control, shell access)
  and the Minecraft cover-art pack are now **optional source sets**: the core
  app is unaffected; when absent, related entries hide themselves and tools
  stay unregistered (explicit failure instead of silent breakage)
- Data layer KMP phase 1: entities/DAOs/pure logic moved to a shared module

### UI
- Page transitions use M3 Expressive emphasized easing (no pre-jump on
  multi-page flicks); "now" line simplified to a plain thin line

### Tests
- 1768 unit tests green; guard tests skip optional-source-set assertions
  automatically when those source sets are absent

## [1.0.0] — 2026-11-22

First stable milestone: feature surface consolidated, both platforms usable,
tablet adaptation complete. Baseline of capabilities shipped in 1.0:

### AI workbench
- Multi-session chat: five thinking levels (off/adaptive/low/high/max),
  streaming, stop/regenerate, context compaction with per-turn restore
- Tool face: schedule/todo/note/memory/file/screen-time tools with risk tiers
  and an assistant-inbox draft gate (AI output is reviewed before it enters the DB)
- Layered memory (scenes/persona/entries) + semantic retrieval + dual-path FTS
  fused with RRF; invalidation instead of deletion, evidence links, conflict states
- Provider configuration, cross-window context budgeting, character-card
  persona system (macro expansion / quirk blocklist / seed greetings)
- On-device models: Qualcomm NPU (GenieX) + ONNX semantic retrieval
  (lightweight/heavyweight tiers, downloaded on demand)

### Planning
- Schedule/todo dual model; cross-platform recurrence contract; check-ins and progress
- Calendar 3-day/week/month views; drag-to-reschedule (15-min snapping,
  cross-day, recurring items locked)
- Home timeline, today overview, untimed-plan entry point, weekly report and achievements

### Notes & knowledge base
- Markdown notes, `[[wikilink]]` backlinks, tag system
- FTS + vector semantic retrieval fused; "ask the knowledge base" multi-turn
  Q&A with explicit refusal on low evidence coverage
- Formula rendering pipeline (jlatexmath): tall inline formulas promoted to
  block, direct CJK annotation rendering, underbrace/overbrace protection, gathered line breaking

### Focus / files / widgets
- Focus timer (pomodoro, duration presets, overview board)
- File hub (local folders as source of truth + Syncthing sync); docx/xlsx/pptx/
  ppt/pdf/image-OCR readers; bilingual side-by-side document & web reader
- Four home-screen widgets: today timeline, today stats, multi-day overview,
  screen-time breakdown

### Tablet & desktop
- Width breakpoints + two-pane `SplitBoard` skeleton: chat/plans/notes/files/
  memory/automation pages all get wide-screen two-pane layouts
- In-page two-pane chat, tool rows inline with message text, input area fills the pane
- Desktop contract sync (tool list / dump collections / memory format)

### Interaction details (1.0 wrap-up)
- Small fixed-set single-choice rows inside boards/cards unified into a
  dropdown chip (`SelectDropdownChip`) instead of horizontal scrolling
- Hub top segmented switcher with sliding-pill animation
- Fixed "jump to top after send": snapToBottom offset integer overflow

### Infrastructure
- Data safety: full-database AES-256-GCM encrypted backup (Android Keystore),
  install guard (snapshot/restore)
- ~1,800 unit tests, including source-structure guard tests (key layout and
  contract decisions turn tests red when reverted)
- 16 KB page alignment (onnxruntime 1.22)
