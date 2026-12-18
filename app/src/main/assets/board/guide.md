# 看板指南

看板显示在聊天旁边，有三种形态：输入框上方的实时状态条（dock）、从状态条向上拖出的小画板（tray），以及全屏聚焦画面。所有面板共用一份 state JSON；看板上所有可见文字都用对话所用的语言书写。

## 优先使用高层工具

尽量用预置、实体和状态条工具，不要手写大段组件 JSON 或 HTML：

- `board_preset_list(category?, query?)` 和 `board_preset_inspect(id)`：查找可复用的预置（`dock`、`tray`、`card`、`image`、`map`、`skin`、`icon-pack`、`blueprint`），查看参数槽位。
- `board_preset_apply(presetId, panelId?, title?, params?, flags?, overrideState?)`：用预置生成面板；套用视觉皮肤（`skin.*`）时不动数据；也可以初始化蓝图。
- `board_dock_configure(presetId?, style?, height?, interactive?, header?, params?)`：设置聊天状态条（`dockStyle`：`card`/`pill`/`glass`/`bare`；`dockHeight`：`"auto"` 或 `26..220`）。
- `board_entity_upsert(entities)` 和 `board_relation_upsert(relations)`：在 `state._entities` 里维护统一的实体资料（`actor`、`location`、`item`、`event`、`concept`、`group`），在 `state._relations` 里维护关系。点实体标签或卡片会打开它的完整资料。头像 `avatar` 可填 `asset:<名称>`、HTTP(S) 图片地址或 base64 图片 data URI。base64 图片会存入看板。地图底图 `bgImage` 也支持 HTTP(S) 图片。离线预览和离线导出不加载外链，需要离线查看时请引用已上传的 `asset:` 图片。
- `board_asset_list(includeIcons?, iconPackId?)`：查看真实上传的 `asset:<名称>` 图片和离线 `core-map-v1/*` 矢量图标编号。不要编造不存在的 `asset:` 名称；还没有图片时用 `image.pending_slot`，用户可在看板上点击槽位直接触发实时 AI 生图并自动写回 `asset:` 资产。
- `board_preview_snapshot(mode?, panelIds?, widthPx?, maxHeightPx?)`：仅在当前维护模型具备视觉理解能力时可用，将草稿离线渲染为低分辨率预览缩略图供视觉自检（如排版拥挤、对比度或图例遮挡）；受防剧透与当前视角约束，不会泄露隐藏情报。
- `board_map_canvas`、`board_map_units`、`board_map_query`：建立和编辑方格、六边形与自由画布地图，管理战争迷雾、单位与路径，查询地形与寻路。

## 地图画板（`version: 2`）

需要空间布局、室内平面、区域探索、开放场地或路线导览时，使用 v2 地图（支持方格 `square`、六边形 `hex` 与自由矢量画布 `free`，内置 `map.grid_floorplan`、`map.hex_region`、`map.micro_sketch`、`map.open_nodes`、`map.free_canvas` 五套预置）。地形存在面板内容里，单位默认存在 `state._map_units.<panelId>`，旧版百分比地图依然兼容。

- **建图、改地形与战争迷雾（`board_map_canvas`）**：`action` 支持 `init`（新建或替换地图）、`paint`（修改单个图层的 `rules`/`cells`/`edges`/`vectors`/`zones`，网格 `cells`/`edges` 传 `erase: true` 会写入 `null` 擦除规则层，`clear: true` 则移除稀疏覆写恢复规则值）、`fog`（开启/关闭、重置、揭开或遮盖迷雾，普通视角下宿主会物理隐藏迷雾内地形与单位，GM 视角半透显示）、`grid`（改行列数、画布范围或形态，自动将越界单位移回界内）、`layer_add` / `layer_remove`、`layer_switch`。
- **自由矢量画布（`grid.type = "free"`）**：通过 `worldBounds`（宽高 `120..2400`）定义画布范围，用世界坐标 `[x, y]` 放置 `vectors`（支持 `polygon`、`polyline`、`bezier`、`ellipse`、`rect`，线宽字段用 `strokeWidth`）和多边形/矩形/圆形 `zones`。`board_map_units` 在自由画布上支持浮点 `at: [x, y]`、`zone` 自动落点及 `smooth` 平滑路径。
- **每轮只动单位与子地图（`board_map_units`）**：地形定好后不要反复重写，日常位置变化直接调用 `board_map_units` 传 `upsert`（支持 `at`、`zone`、`childMap`，只写要改的字段，`null` 清除该字段）、`remove`、`paths`、`current`（焦点单位）或 `layer`。标注或实体可设置 `childMap`（同面板图层编号字符串，或 `{panelId?, layerId}` 对象），图层可设置 `parent` 用于面包屑回退。面板带有 `userLocked=true` 时不能改动面板内容，但 `state` 里的单位和显示图层仍可更新；带有 `terrainLocked=true` 时地图地形结构被锁定，同时放行 `action="fog"`、`action="layer_switch"` 与单位更新。
- **自检查询（`board_map_query`）**：`kind="describe"` 查看图层、地形锁、迷雾统计、区域、门状态、自由图元和单位位置（不超过 600 格的方格图会附带字符画）；`kind="path"` 计算网格步行路线或自由画布直线障碍；`kind="near"` 查找半径内的单位与区域。
- **网格规则（`rules`，按顺序绘制，后写覆盖先写）**：网格坐标统一写 `[列, 行]`（从 0 开始），支持 `rect_fill`、`cells_fill`（支持 `cells` / `from,to` / `disk`）、`cells_clear`、`rect_border`、`region_border`（支持 `outerOnly`、`openings`）、`edge_line`（仅方格，坐标是网格线交点）、`edge_clear_rect`。单边可用 `between: [[列,行],[列,行]]` 或 `cell_edge: {cell:[列,行], side}`（方格 `N/E/S/W`，尖顶六边形 `E/SE/SW/W/NW/NE`，平顶 `SE/S/SW/NW/N/NE`）。
- **边线预设**：`wall_thick`、`wall`、`wall_half`（低墙可越过）、`dashed`、`dotted`、`glass`、`door_open`、`door_closed`、`door_locked`、`fence`、`river_bank`、`hidden`。
- **填色与纹理**：语义填色令牌 `surface-low`、`surface-2`、`accent-soft`、`info-soft`、`ok-soft`、`warn-soft`、`danger-soft`、`muted-soft`（或 `#RRGGBB`）；纹理 `solid`、`hatch`、`crosshatch`（不可通行障碍）、`dots`、`water`、`wood`、`tile`、`foliage`、`stairs`、`shadow`。
- **上限**：网格每图层 `2..80` 列/行且总格数 ≤ 3600，`rules ≤ 120`、`cells ≤ 800`、`edges ≤ 800`；自由画布 `vectors ≤ 160`、单图元顶点 `≤ 64`、总顶点 `≤ 1200`、迷雾图形 `≤ 120`；`zones ≤ 48`、每图层单位 `≤ 60`（单位数组 ≤ 24 KB），最多 8 个图层；整张面板 ≤ 64 KB。

## 底层操作（`board_apply`）

需要更新任意 state、给主模型留备注或编写自定义面板时，用 `board_apply` 传入一组原子操作（JSON 数组）：

- `{"op":"state.merge","value":{...}}`：对 state 做 JSON merge patch（`null` 删除该键）。`state.set` 替换整个 state。
- `{"op":"panel.add","id":"hud","title":"HUD","type":"component","content":{...},"dock":...,"index":0,"pinned":false,"collapsed":false,"background":false,"bare":false,"dockOnly":false,"tray":false}`：`type` 为 `component`（JSON 节点树）或 `free`（沙盒里的 HTML/CSS/JS 字符串）。
- `{"op":"panel.set","id":"hud",...}`、`{"op":"panel.replace","id":"hud","old":"原文","new":"新文","dock":false}`、`{"op":"panel.move","id":"hud","index":0}`、`{"op":"panel.remove","id":"hud"}`。
- `{"op":"theme.merge","value":{"skinId":"skin.editorial_paper","accent":"#c084fc","radius":14,"dockHeight":44,"dockStyle":"pill","trayHeight":0.48,"header":{"title":"location","subtitle":["time","weather"]}}}` 和 `theme.set`。
- `{"op":"note","text":"..."}`：附在主模型下一条用户消息上的简短备注。

限制：每个面板 64 KB，整块看板 512 KB，state 64 KB，最多 32 个面板。尊重 `userLocked=true` 的面板：不要改它的结构，改为更新 `state`。

## 组件和防剧透

- 布局与数据组件：`column`、`row`、`grid`、`card`、`list`、`tabs`、`collapse`、`text`、`bar`、`gauge`、`clock`（支持 `interactive: true` 交互点击微调）、`slots`、`stat`、`chip`、`kv`、`tags`、`timeline`、`items`、`check_item`、`icon`、`image`、`media_frame`、`button`、`map`、`secret_box`、`divider`、`html`。
- 拓展创意组件（内置 8 套声明式预设，优先用 `board_preset_apply` 套用）：
  - `artifact`（`card.artifact_showcase`，变体 `ticket`/`polaroid`/`dossier`/`clipping`/`letter`/`evidence_bag`；机密正文放 `hidden`，勿手写 `redacted`）；
  - `clock`（`card.progress_clocks`，分瓣时钟与交互微调）；
  - `graph`（`card.relation_graph`，自动基于 `_entities` + `_relations` 排布环形 `ring` 或阵营 `faction` 关系图）；
  - `messenger`（`card.comm_messenger`，支持 `chat`/`terminal`/`radio` 三套通讯器风格与多频道快捷回复）；
  - `corkboard`（`card.clue_corkboard`，红/蓝/黄悬链推理墙，支持用户拖拽整理）；
  - `radar`、`initiative`、`dice_log`（`card.stat_radar` / `card.turn_tracker`，雷达属性图、回合顺位条，以及宿主自动桥接的冻结骰子检定记录）；
  - `ambient` 与 `theme.ambient`（`rain`/`snow`/`embers`/`scanline`/`dust`/`vignette` 轻量离线氛围层，受用户开关与省电模式控制）；
  - 小画板备忘：`tray.memo_outline`（章节目标、可勾选伏笔、速查胶囊与提醒按钮）。
- 字符串支持 `{{path}}`（包括实体编号，如 `{{_entities.actor:primary.name}}`）。动作支持 `fill`（填入输入框）、`send`（直接发送；看板设置没有允许发送时改为填入）、`setState`、`nav`（`openTray`/`closeTray`/`openFocus`）、`openEntity`、`locateEntity`、`openLightbox`。`button`、`card`、`chip` 的动作可以直接写在节点上，如 `{"type":"button","label":"出发","send":"我们出发吧"}`，也可以放进 `action` 对象，如 `{"type":"button","label":"出发","action":{"send":"我们出发吧"}}`。预置里的按钮列表，条目写 `{"label":"…","fill":"…"}` 或 `{"label":"…","send":"…"}`，具体字段以 `board_preset_inspect` 的用法说明为准。
- 防剧透：隐藏设定或私密备注放进 `hidden` / `hiddenPrompt`，尚未揭示的条目标上 `hiddenEntity: true` / `hiddenItem: true`。除非开启 GM 视角，应用会把这些内容直接剔除。
- 自由面板运行在断网的沙盒 iframe 里，可用 `window.board`（`state`、`onState`、`mode`、`paused`、`onPause`、`fill`、`setState`、`copy`、`openTray`、`closeTray`、`openFocus`、`requestHeight`、`getLocal`、`setLocal`、`asset`）和 `--rk-*` CSS 变量。
