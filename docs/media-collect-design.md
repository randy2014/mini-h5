# 多媒体采集（视频解释器）

> 状态：**已实现**（2026-11）｜入口：后台管理 →「📥 多媒体采集」`/admin/media-collect`
> 关联：[`media-pool-design.md`](media-pool-design.md)（素材入库 / 转码 / 草稿发布规则）
> 口径：**不新增数据库表**。输入网址 → 解析出视频列表 → 人工多选 → 后台下载/转码 → 在多媒体池子生成**一条草稿**。

## 1. 需求与流程

```text
[输入网址 / 短剧列表页 / 播放页 / 直链]
        │ 解析（服务端抓页面 / 站点取流接口）
        ▼
[短剧卡片列表] --查看剧集--> [视频列表（每集标题/时长/可下载地址）]
        │                              │ 人工多选 + 一条草稿标题
        └──────────────┬───────────────┘
                       ▼
         [后台异步下载（HLS→mp4 / 直链）]
                       ▼
         [既有视频管线：ffprobe + H.264 转码 + 封面帧]
                       ▼
         [多媒体池子「草稿」：一条内容挂多个视频，人工再发布]
```

- 解析结果、勾选状态和转化进度都**不落库**；转化任务只保存在进程内存（刷新页面可用 jobId 恢复，服务重启即丢失）。
- 最终产物仍走既有 `media_asset` / `media_post`：素材入库、草稿创建、发布规则完全复用多媒体池子。

## 2. 站点适配（91crdjai.com 及镜像）

站点结构（2026-11 实测，详见 `video-downloader/README.md`）：

- 列表/首页卡片：`<a class="card" href="/duanju/{id}-{slug}/" data-track-item-name="剧名">`；
  章节路径还有 `/manju/`、`/zhenrenju/`、`/shipin/`。
- 播放页：`/{section}/{id}-{slug}/{集号}/`，HTML 里的 `current.src` 为空，**页面没有 m3u8**。
- 播放页内嵌 `<script id="playInitialData" type="application/json">`：
  - `title`：剧名；
  - `eps[]`：全集（`n` 集号、`durationSeconds`）；
  - `playbackEndpoint`：取流接口模板（`__EP__` 集号占位）；
  - `cdnM3u8Enabled/cdnOtherEnabled + cdnAuthKey/cdnAuthValue`：需要时透传的 CDN 鉴权头。
- 真实地址由 `POST /api/videos/{id}/episodes/{集号}/playback`（带 `Referer` 播放页）返回
  `data.streams.main`（HLS m3u8，`auth_key` 约 2 小时过期）。

解析策略：

1. 列表页（`/`、`/duanju/`、`/duanju/page/2/`、`/page/2/` 等）→ 提取短剧卡片（标题、封面、详情 URL），返回 `kind=SERIES`。
2. 详情页/播放页 → 打开第 1 集播放页，解析 `playInitialData`，对每一集调用取流接口（并发 4），
   返回 `kind=VIDEOS` 的视频列表；单集取流失败只标记该条失败，不影响其它集。
3. 页面改版 / 无 `playInitialData` → 兜底扫描页面里的 m3u8/mp4 直链。
4. 非 91 站点 → 通用解析：直接媒体直链单条返回；普通页面扫描 `<video>/<source>/og:video/内嵌 m3u8`。
5. 解析失败（Cloudflare 拦截、404、结构变化）→ 返回明确错误，由前端提示。

## 3. 接口（Admin，无库表）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/admin/media/collect/parse` | body `{url}`；同步解析，返回 `ParseResult` |
| POST | `/admin/media/collect/convert` | body `{title, operatorId, items[]}`；创建内存任务并立即返回 |
| GET | `/admin/media/collect/jobs/{id}` | 查任务进度/结果 |
| GET | `/admin/media/collect/jobs?limit=10` | 最近任务（内存，最多 30 条） |
| DELETE | `/admin/media/collect/jobs/{id}` | 关闭任务记录（不影响已生成素材/草稿） |

### ParseResult

```json
{
  "pageTitle": "剧名或页面标题",
  "site": "91成人短剧",
  "kind": "SERIES | VIDEOS",
  "seriesUrl": "https://.../duanju/123-slug/",
  "note": "识别到 N 部短剧 / 取流失败提示 / 空态说明",
  "items": [
    {
      "type": "SERIES | VIDEO",
      "title": "剧名 / 剧名第1集",
      "cover": "https://...jpg",
      "pageUrl": "https://.../duanju/123-slug/1/",
      "videoUrl": "https://...m3u8",
      "episode": 1,
      "durationSeconds": 123,
      "referer": "https://.../",
      "headers": {"x-cdn-auth": "..."},
      "error": "该集不存在或不可播放"
    }
  ]
}
```

### Job

```json
{
  "id": "uuid", "title": "剧名", "status": "PENDING|RUNNING|SUCCESS|PARTIAL|FAILED",
  "total": 5, "done": 2, "failed": 0, "current": "剧名第3集",
  "postId": 123, "error": null,
  "items": [
    {"title": "剧名第1集", "status": "PENDING|RUNNING|READY|FAILED", "assetId": 456, "error": null}
  ]
}
```

## 4. 转化管线

```text
POST convert（title + 勾选视频）
  → 生成内存 Job（上限 100 条，按 videoUrl 去重）
  → mediaCollectExecutor（core 2 / max 4 / queue 20；支持多个批次同时转化/排队）
      每条：下载 → 临时 mp4
        · HLS：ffmpeg -headers Referer/UA/CDN -i m3u8 -c copy -movflags +faststart
        · 直链：RemoteMediaFetcher 有界流 → 临时文件
      → MediaAssetProcessService.registerVideo（PROCESSING，异步 H.264 转码 + 封面帧）
  → 全部处理完：MediaPostService.createDraft(title, 成功素材 id 列表)
      → 多媒体池子「草稿」（多视频同帖；发布仍需素材全部 READY）
  → Job 状态 SUCCESS / PARTIAL（部分失败）/ FAILED（无成功素材）
```

- 单条失败不阻断其它；失败原因在 Job item 与页面展示。
- 草稿标题默认取解析页/剧名，可在页面上改写（≤120 字）。
- HLS 下载依赖容器内 ffmpeg（Dockerfile 已安装；安装失败时视频功能降级）。
- `auth_key` 约 2 小时过期：解析后尽快转化；过期失败需重新解析。

## 5. 页面

- 顶部：URL 输入 +「解析」；示例占位含 `https://91crdjai.com/`。
- `SERIES`：短剧卡片（封面/标题/详情 URL），「查看剧集」→ 视频列表；支持「返回列表」。
- `VIDEOS`：视频表格（封面、集数、标题、时长、来源/视频地址、状态），多选（默认全选可下载项），
  填写草稿标题，「转化选中（N）」。
- 转化任务面板：进度条、当前项、逐条状态/失败原因；完成后「已生成草稿 #id」跳多媒体池子。
- **正在转化列表**：页面显示所有 PENDING/RUNNING 任务（标题、状态、进度、当前项、创建时间），
  可同时发起多个批次；点「查看」切换下方任务详情。列表每 3 秒自动刷新，任务完成后自动移出。
- 刷新页面：从 `localStorage` 记住的 jobId 恢复当前查看的任务，同时重新拉取正在转化列表（任务仍在内存时）。

## 6. 安全与限制

- 所有页面/接口/媒体 URL 仅允许公网 http(s)：拒绝 localhost/私网/链路本地/CGNAT/IPv6 ULA，
  重定向逐跳校验（≤3 跳）；页面 ≤5MB、直链视频 ≤300MB、请求超时 60s。
- `playback` 接口 POST 响应 ≤2MB；ffmpeg 下载设置 60s 无数据超时、900s 进程超时。
- 后台功能，沿用现有 Admin 约定；只产出草稿，不自动发布。
- **无库表变更**：任务/进度为进程内存，服务重启丢失；已生成的素材与草稿不受影响。
- HLS 若只有 HEVC 流，当前转码链不支持，该集会提示失败。
- 列表页里的 `/shipin/` 单视频卡片没有 `playInitialData`/集列表，当前解析器会过滤并在提示中说明；请使用 `/duanju/`、`/manju/` 等剧集页。
- 站点 Cloudflare / 登录 / 强反爬时解析可能失败；服务端需能访问目标站点（海外 VPS 通常可直连）。
- HLS 的 m3u8/分片 URL 交给 ffmpeg 拉取，解析阶段已校验播放列表域名，但未逐段做内网校验（后台功能，风险可控）。

## 7. 验收

1. 输入 `https://91crdjai.com/` → 短剧卡片列表；点「查看剧集」→ 视频列表（标题/集数/地址）。
2. 勾选多集 → 填写草稿标题 → 转化；任务面板显示进度，完成后多媒体池子出现**一条草稿**（含多个视频）。
3. 部分集取流/下载失败 → 任务 PARTIAL，成功视频仍生成草稿，失败原因可见。
4. 直接粘贴 m3u8/mp4 直链 → 单条视频，可转化。
5. 页面刷新后任务进度恢复；服务重启后任务不再展示，素材/草稿仍在。
6. **同时批量**：连续发起两个批次，`正在转化` 列表同时出现两条（RUNNING/排队），各自进度独立；
   先完成的批次自动移出列表并生成自己的草稿。
7. 后台 `npm test` / `npm run build` 与后端 `mvn -pl mini-novel-media -am test` 通过。
