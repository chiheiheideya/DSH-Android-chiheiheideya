# DSH 非常规报错 · 修复方式（给模型看）

遇到下面这些报错时，**先新开一个会话**（避免坏上下文传染），让模型按这里的步骤修。
文件都在应用的私有目录里；如果需要改引擎文件，就改这里写的路径，别猜。

## 1. 引擎日志读取报错 / 引擎起不来
- 看日志：`files/logs/engine.log`（新应用包名 files 目录下）
- 常见根因与修法：
  - `SyntaxError: Identifier 'xxx' has already been declared` → 某插件 JS 里重复声明，删掉重复那行（例：`js/packages/plugin-guard/continuation.js` 的 `let scheduled`）
  - `assertPositiveInteger` / `BasicCompactionConfig: ... must be a positive integer` → `cordis.patch.yml` 的 `compaction-basic` 配置非法（`headroomTokens: 0` 不合法，改 ≥1 或删掉该项）
  - `failed to import: ...` → 插件文件坏了/语法错，按报错文件路径打开修
  - `pending (waiting for service: compaction)` → compaction-basic 没加载成功，先修它
- 修完：重启应用（或 `am force-stop` 包名后再打开）

## 2. 上下文超限（CONTEXT_WINDOW_EXCEEDED）
- 当前会话发 `/compact`（真压缩）；或
- 会话日志太大：裁剪 `files/dsh-home/sessions/<hash>/<会话id>/session.v4.jsonl.zstd`
  （zstd 多帧，解压→保留 header + 最近 80% 行→每行一帧压缩写回；先备份 `.full.bak.zstd`）

## 3. 额度不足 / 余额不够（insufficient balance / quota / 402）
- 到 DeepSeek 开放平台充值；或
- 设置→模型服务：换一个可用 Key / 服务商；再检查「账号与余额」页

## 4. 401 / 403（Key 无效 / 无权限）
- 设置→模型服务：重新填 API Key，或用账号登录重新授权
- GitHub 推送 401：PAT 过期（去 GitHub Settings→Developer settings 重新生成，勾 repo+workflow）

## 5. 网络超时 / 连不上
- 切换 Wi-Fi/移动数据重试；代理设置检查；下载失败用 `download` 工具重试

## 6. 工具报错
- 工具报错是英文原文（不翻译）；按报错文本处理（权限、路径、参数）

## 7. 插件加载失败
- 扩展页→安全模式启动（暂停全部插件）→ 逐个启用排查；或看 engine.log 的 failed to import
