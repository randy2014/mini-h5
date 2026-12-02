/**
 * 多媒体采集 v2：无状态「视频解析器」的公共逻辑（纯函数，便于 node --test 单测）。
 *
 * 口径与后端 /admin/media/collect 接口对齐：
 * - 解析：POST /media/collect/parse { url }，返回 SERIES 卡片或 VIDEOS 列表；
 * - 转化：POST /media/collect/convert { title, operatorId, items[] }，返回内存 Job；
 * - Job 状态：PENDING / RUNNING / SUCCESS / PARTIAL / FAILED；
 * - Job 条目状态：PENDING / RUNNING / READY / FAILED；
 * - 不在数据库留任何解析历史，页面只记住最近一个 Job id。
 */

/** 草稿标题最大长度（与后端统一截断口径一致） */
export const MAX_TITLE_LENGTH = 120;

/** 是否是带主机名的 http(s) 地址。 */
export function isHttpUrl(value) {
  const text = String(value == null ? '' : value).trim();
  if (!text) return false;
  let parsed;
  try {
    parsed = new URL(text);
  } catch {
    return false;
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return false;
  return Boolean(parsed.hostname);
}

/** 解析地址校验；通过时 payload 可直接提交（URL 已 trim）。 */
export function buildParsePayload(url) {
  const cleanUrl = String(url == null ? '' : url).trim();
  if (!cleanUrl) {
    return { ok: false, error: '请输入要解析的地址', payload: null };
  }
  if (!isHttpUrl(cleanUrl)) {
    return { ok: false, error: '地址必须是 http(s) 链接', payload: null };
  }
  return { ok: true, error: null, payload: { url: cleanUrl } };
}

/** 转化任务状态 → 标签文案与 Element Plus 类型。 */
export function jobStatusMeta(status) {
  const key = String(status == null ? '' : status).trim().toUpperCase();
  const map = {
    PENDING: { label: '等待', type: 'info' },
    RUNNING: { label: '转化中', type: 'primary' },
    SUCCESS: { label: '成功', type: 'success' },
    PARTIAL: { label: '部分成功', type: 'warning' },
    FAILED: { label: '失败', type: 'danger' }
  };
  return map[key] || { label: '未知', type: 'info' };
}

/** 转化任务条目状态 → 标签文案与 Element Plus 类型。 */
export function jobItemStatusMeta(status) {
  const key = String(status == null ? '' : status).trim().toUpperCase();
  const map = {
    PENDING: { label: '等待', type: 'info' },
    RUNNING: { label: '下载中', type: 'primary' },
    READY: { label: '已入库', type: 'success' },
    FAILED: { label: '失败', type: 'danger' }
  };
  return map[key] || { label: '未知', type: 'info' };
}

/**
 * 秒数 → 时长文案：
 * - 不足 1 小时：mm:ss（如 125 → "02:05"）；
 * - 满 1 小时：HH:mm:ss（如 3723 → "01:02:03"）；
 * - 空值 / 非正数 / 非法数字：'-'。
 */
export function formatDuration(seconds) {
  if (seconds === null || seconds === undefined || seconds === '') return '-';
  const value = Number(seconds);
  if (!Number.isFinite(value) || value <= 0) return '-';
  const total = Math.floor(value);
  if (total <= 0) return '-';
  const hours = Math.floor(total / 3600);
  const minutes = Math.floor((total % 3600) / 60);
  const secs = total % 60;
  const pad = (n) => String(n).padStart(2, '0');
  return hours > 0
    ? `${pad(hours)}:${pad(minutes)}:${pad(secs)}`
    : `${pad(minutes)}:${pad(secs)}`;
}

/**
 * 单条候选是否可勾选转化：
 * 必须是 VIDEO、有 videoUrl（trim 后非空）、且没有 error 说明。
 */
export function canSelectVideo(item) {
  if (!item || typeof item !== 'object') return false;
  if (String(item.type == null ? '' : item.type).trim().toUpperCase() !== 'VIDEO') return false;
  if (!String(item.videoUrl == null ? '' : item.videoUrl).trim()) return false;
  if (String(item.error == null ? '' : item.error).trim()) return false;
  return true;
}

/** 从解析结果里筛出可勾选的视频。 */
export function selectableVideos(items) {
  if (!Array.isArray(items)) return [];
  return items.filter(canSelectVideo);
}

/**
 * 任务进度（列表与详情共用）：优先按条目状态统计 READY + FAILED，
 * 避免后端 done 已包含失败时重复计数；total 取后端 total，缺失时用 items.length。
 */
export function jobProgress(job) {
  const items = Array.isArray(job?.items) ? job.items : [];
  const failed = items.filter(
    (item) => String(item?.status || '').toUpperCase() === 'FAILED'
  ).length;
  const ready = items.filter(
    (item) => String(item?.status || '').toUpperCase() === 'READY'
  ).length;
  const totalFromJob = Number(job?.total);
  const total = Number.isFinite(totalFromJob) && totalFromJob > 0 ? totalFromJob : items.length;
  const done = Math.min(total, ready + failed);
  const status = String(job?.status || '').toUpperCase();
  const active = status === 'PENDING' || status === 'RUNNING';
  const percent = total > 0 ? Math.min(100, Math.round((done / total) * 100)) : (active ? 0 : 100);
  return { done, total, failed, percent };
}

function toTrimmedTitle(value) {
  return String(value == null ? '' : value).trim();
}

function toEpisode(value) {
  if (value === null || value === undefined || value === '') return null;
  const episode = Number(value);
  return Number.isInteger(episode) && episode > 0 ? episode : null;
}

function toHeaders(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return undefined;
  const headers = {};
  for (const [key, raw] of Object.entries(value)) {
    if (!key || raw === null || raw === undefined || String(raw) === '') continue;
    headers[key] = String(raw);
  }
  return Object.keys(headers).length ? headers : undefined;
}

/**
 * 组装 POST /media/collect/convert 的 body。
 *
 * - 草稿标题 trim 后不能为空，最长截断 120；
 * - 只接收 canSelectVideo 通过的条目；
 * - 按 videoUrl（trim 后）去重，第一次出现的条目生效；
 * - 空选择 / 没有合法视频 → 返回可展示的错误，不产生 payload。
 */
export function buildConvertPayload(title, selectedItems, operatorId) {
  const draftTitle = toTrimmedTitle(title).slice(0, MAX_TITLE_LENGTH).trim();
  if (!draftTitle) {
    return { ok: false, error: '请填写草稿标题', payload: null };
  }

  const list = Array.isArray(selectedItems) ? selectedItems : [];
  const seen = new Set();
  const items = [];
  for (const item of list) {
    if (!canSelectVideo(item)) continue;
    const videoUrl = String(item.videoUrl).trim();
    if (seen.has(videoUrl)) continue;
    seen.add(videoUrl);
    const payloadItem = {
      title: toTrimmedTitle(item.title),
      videoUrl,
      referer: toTrimmedTitle(item.referer),
      episode: toEpisode(item.episode)
    };
    const headers = toHeaders(item.headers);
    if (headers) payloadItem.headers = headers;
    items.push(payloadItem);
  }

  if (!items.length) {
    return { ok: false, error: '请选择要转化的视频', payload: null };
  }

  let resolvedOperatorId = 1;
  if (operatorId !== null && operatorId !== undefined && operatorId !== '') {
    resolvedOperatorId = Number(operatorId);
    if (typeof operatorId === 'boolean' || !Number.isInteger(resolvedOperatorId) || resolvedOperatorId <= 0) {
      return { ok: false, error: '操作人无效，请重新登录', payload: null };
    }
  }

  return {
    ok: true,
    error: null,
    payload: {
      title: draftTitle,
      operatorId: resolvedOperatorId,
      items
    }
  };
}
