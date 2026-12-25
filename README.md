# Rikkihub

Rikkihub 是一个原生 Android AI 聊天客户端，基于开源项目 [RikkaHub](https://github.com/rikkahub/rikkahub) 二次开发。

本项目独立维护，与 RikkaHub 官方及原作者无关，也未获得其认可。使用本版本遇到问题，请在[本仓库的 Issues](https://github.com/nicolasmetter576-lang/rikkihub/issues) 反馈。

## 来源与修改声明

- **原项目**：[RikkaHub](https://github.com/rikkahub/rikkahub)，作者 [re-ovo](https://github.com/re-ovo) 及 RikkaHub 贡献者，以 [GNU AGPL-3.0](https://github.com/rikkahub/rikkahub/blob/master/LICENSE) 许可证发布。
- **基线**：RikkaHub 官方 2.5.1 版本的源码。
- **修改**：自 2026 年 9 月起由 [nicolasmetter576-lang](https://github.com/nicolasmetter576-lang) 修改，修改内容见下文“与 RikkaHub 的主要区别”；完整修改记录见本仓库的提交历史。
- 包名改为 `me.rerere.rikkihub`，应用名改为 Rikkihub 系列，可以与官方 RikkaHub 同时安装。

## 与 RikkaHub 的主要区别

在 RikkaHub 原有功能的基础上，本项目主要增加或修改了以下内容：

- **对话、批注与检索**：边读回复边长按选字「批注」（支持自定义批注选项并随草稿持久保存）与就地「翻译」选中的词、句、段；手机与网页双向互传草稿（含引用、附件与编辑状态，对端非空时可选合并或替换并支持找回）；消息分页检索与长回复分段索引定位；图片默认发原图、超限按批询问并支持抹掉照片信息；工作区文件链接与图片原位预览；聊天快捷消息（点闪电插入、长按管理）；重答后找回原问答、按版本新建分支；「上下文管理」与动态「上下文构成」预览。
- **读写外观、阅读与写作工具**：暖炭、青墨、米纸三套读写外观（可自定义纸色、字色、纸纹与背景图，分场景应用并分享方案）；阅读模式；Android 平板分栏模式（聊天与便签、稿件或预览分栏联动，钉选资料跨对话查看且改稿写回原文件）；写作辅助工具包括「推敲」（按词、句、段三档生成改写候选，一键替换并可撤销）、「再造」与「去八股」（确定性规则扫描与分批精修）；便签贴入常驻已选清单。
- **翻译与悬浮窗**：独立翻译页支持点历史、用作输入、粘贴与清空一键撤销，并跨进程保留未清空的原文草稿；工作区 Markdown 选区翻译支持预览双语或仅译文；提供悬浮球与悬浮窗（悬浮聊天、悬浮翻译与「上次译文」提示、截图识图翻译）。
- **提供商、登录与请求控制**：除 OpenAI、Google / Vertex AI、Claude 外，新增 Codex（含对话生图）、ChatGPT 登录（SIWC）、Devin、Antigravity 云端账号池（多账户轮询）与本机 Antigravity CLI 统一提供商；多 API Key 凭证池轮换；首次选择对话模型配置引导、提供商搜索（忽略首尾空格）与无障碍 / 键盘排序；Claude Code 请求形态开关、Prompt 缓存保活、长请求保活与网络心跳开关；新增 DuckDuckGo 等多种联网搜索服务。
- **工作区与命令行代理**：支持「标准」与「Freehand」两种工作区模式；手机内置共享 / 独立 Linux 环境（PRoot 强杀零进程残留）、持久终端与顶栏 CLI 代理会话；SSH / SFTP 远程工作区、「转为本地 / 同步回电脑」与局域网工作区同步；工具调用并行执行与审批、工作目录限定、压缩包解压、文件管理与编辑器自动保存；Freehand 支持工作稿整理、一键撤销 / 恢复原文，以及可选的「告诉模型上下文用量」开关（默认关闭）。
- **三模式协作与看板**：支持三种协作模式：
  - **Solo**：普通助手模式，直接和当前助手聊天。
  - **Fusion**：配备拥有独立历史的专属助手，可同步查资料或后台跟进。
  - **Trine**：由总管协调多位专家分工执行并汇总结果。
  - 另提供统一专家库、任务与成果库、项目与留言板，通用子代理默认关闭并在助手工具与对话协作设置中分级控制；内置可视化看板，支持多组件、皮肤、地图聚焦与迷雾、总管维护与导出。
- **助手配置、提示词与酒馆兼容**：助手系统提示词支持「条目列表 / 整篇合并」切换、条目排序与单独开关，并提供动态组装预览；自定义提示词模板与条目离开保存保护；内置「配置 RikkiHub」技能（按助手勾选，在原对话直接修改设置并支持原回复撤销）与内置「RikkiHub 使用指南」技能；原生兼容 SillyTavern 1.19 生态（角色卡、世界书、正则、宏、骰子与酒馆助手脚本）；Markdown 记忆库、记忆整理与可撤销的摘要压缩模板。
- **内嵌 Web 端**：局域网浏览器连接手机即可管理助手、提供商、扩展、技能、记忆、工作区、存储、看板与协作，提供独立翻译页、边读边批注、与手机互传草稿、工作区 CLI 切换、压缩历史与收藏，支持专注模式与编辑器字体 / 排版设置，并可开启 HTTPS 与访问密码。
- **其他**：每日可选自动检查 GitHub 更新、系统分享选助手明示切换，以及若干稳定性修复与界面调整。

## 构建

### 环境要求

- JDK 21
- Android SDK：`compileSdk` 37（`platforms;android-37.0`）、`build-tools;37.0.0`、`cmake;3.22.1`、`ndk;28.2.13676358`
- Node.js 20.19 或更高版本，pnpm 10 或更高版本（用于构建内嵌 Web 前端；CI 环境使用 Node.js 24 与 pnpm 11.7.0）
- 环境变量建议：若编译时遇到 Kotlin 编译器栈深限制，设置 `JAVA_TOOL_OPTIONS=-Xss8m`

### 准备

```bash
git clone https://github.com/nicolasmetter576-lang/rikkihub.git
cd rikkihub
(cd web-ui && pnpm install --frozen-lockfile)
```

还需要准备以下文件。它们包含私人配置，已被 `.gitignore` 忽略，**不要提交到仓库**：

- `app/google-services.json`：从你自己的 Firebase 项目下载。
- `local.properties`：写入 `sdk.dir`；构建 release 版本时还要写入签名配置：

  ```properties
  sdk.dir=/path/to/Android/Sdk
  storeFile=release.keystore
  storePassword=...
  keyAlias=...
  keyPassword=...
  ```

### 打包

| 命令 | 应用名 | applicationId |
|---|---|---|
| `./gradlew :app:assembleRelease` | RikkiRana | `me.rerere.rikkihub` |
| `./gradlew :app:assembleDebug` | RikkiUmi | `me.rerere.rikkihub.debug` |

`./gradlew :app:assembleRelease` 默认产出 `arm64-v8a`、`x86_64` 与 `universal` 三个正式包。

## 许可证

本项目以 [GNU Affero General Public License v3.0](LICENSE)（AGPL-3.0）发布，与原项目 RikkaHub 相同。

```
Rikkihub — a modified version of RikkaHub
Copyright (C) re-ovo and RikkaHub contributors
Copyright (C) 2026 nicolasmetter576-lang (modifications)

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU Affero General Public License as published
by the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU Affero General Public License for more details.

You should have received a copy of the GNU Affero General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.
```

根据 AGPL-3.0：如果你分发本项目的 APK，或让他人通过网络使用本项目（例如内嵌 Web 端），需要向这些用户提供对应的完整源代码。
