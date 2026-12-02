<template>
  <div ref="pageRef" class="media-collect">
    <!-- 解析入口 -->
    <el-card shadow="never" class="parse-card">
      <div class="parse-row">
        <el-input v-model="inputUrl" class="url-input" clearable
                  placeholder="粘贴短剧页 / 视频页 / 直链，如 https://91crdjai.com/"
                  @keyup.enter="parseFromInput" />
        <el-button type="primary" :loading="parsing" @click="parseFromInput">解析</el-button>
      </div>
      <div class="parse-hint">仅支持公网 http(s)；短剧列表会展示卡片，进入剧集后可多选视频转化</div>
      <el-alert v-if="parseError" class="parse-error" type="error" :closable="false" show-icon
                :title="parseError" />
    </el-card>

    <!-- 解析结果 -->
    <el-card v-if="result" shadow="never" class="result-card">
      <!-- 短剧列表：SERIES 卡片 -->
      <template v-if="isSeries">
        <div class="source-info">
          <div class="source-main">
            <div class="source-title">{{ result.pageTitle || '未命名短剧列表' }}</div>
            <div class="source-meta">
              <el-tag v-if="result.site" size="small" type="info">{{ result.site }}</el-tag>
              <span v-if="result.note" class="source-note">{{ result.note }}</span>
            </div>
            <a v-if="result.seriesUrl" class="source-link" :href="result.seriesUrl" target="_blank"
               rel="noopener noreferrer">{{ result.seriesUrl }}</a>
          </div>
          <span class="source-count">{{ resultItems.length }} 部</span>
        </div>

        <div v-if="resultItems.length" class="series-grid">
          <el-card v-for="item in resultItems" :key="item.key" shadow="hover" class="series-card"
                   :body-style="{ padding: '10px' }">
            <div class="series-cover">
              <el-image v-if="item.cover" :src="item.cover" fit="cover" class="series-img">
                <template #error>
                  <div class="cover-fallback"><el-icon><Picture /></el-icon></div>
                </template>
              </el-image>
              <div v-else class="cover-fallback"><el-icon><Picture /></el-icon></div>
            </div>
            <div class="series-title" :title="item.title">{{ item.title || '未命名短剧' }}</div>
            <el-tooltip :content="item.pageUrl || '-'" placement="top" :show-after="300">
              <div class="series-url">{{ item.pageUrl || '-' }}</div>
            </el-tooltip>
            <div v-if="item.error" class="item-error" :title="item.error">{{ item.error }}</div>
            <el-button type="primary" plain size="small" class="series-btn"
                       :disabled="parsing || !item.pageUrl" @click="openSeries(item)">查看剧集</el-button>
          </el-card>
        </div>
        <el-empty v-else :description="result.note || '没有解析到短剧卡片，试试直接粘贴剧集页或视频直链'" />
      </template>

      <!-- 剧集视频：多选转化 -->
      <template v-else>
        <div class="source-info video-source">
          <el-button v-if="seriesParent" link type="primary" class="back-btn"
                     @click="backToSeries">← 返回列表</el-button>
          <div class="source-main">
            <div class="source-title">{{ result.pageTitle || '未命名剧集' }}</div>
            <div class="source-meta">
              <el-tag v-if="result.site" size="small" type="info">{{ result.site }}</el-tag>
              <a v-if="result.seriesUrl" class="source-link inline" :href="result.seriesUrl" target="_blank"
                 rel="noopener noreferrer">{{ result.seriesUrl }}</a>
              <span v-if="result.note" class="source-note">{{ result.note }}</span>
            </div>
          </div>
          <span class="source-count">可下载 {{ selectableCount }} / {{ resultItems.length }}</span>
        </div>

        <template v-if="resultItems.length">
          <div class="video-toolbar">
            <el-button size="small" :disabled="!selectableCount" @click="selectAllVideos">全选</el-button>
            <el-button size="small" :disabled="!selectedCount" @click="clearSelection">清空</el-button>
            <span class="selection-count">已选 {{ selectedCount }}</span>
            <div class="draft-field">
              <span class="draft-label">草稿标题</span>
              <el-input v-model="draftTitle" maxlength="120" show-word-limit placeholder="草稿标题"
                        class="draft-input" />
            </div>
            <el-button type="primary" :loading="converting" :disabled="!selectedCount || converting"
                       @click="convertSelected">转化选中（{{ selectedCount }}）</el-button>
          </div>

          <el-table ref="videoTableRef" :data="resultItems" row-key="key" class="video-table"
                    @selection-change="handleSelectionChange">
            <el-table-column type="selection" width="46" :selectable="canSelectVideo" />
            <el-table-column label="封面" width="78">
              <template #default="{ row }">
                <el-image v-if="row.cover" :src="row.cover" fit="cover" class="row-cover">
                  <template #error>
                    <div class="row-cover-fallback"><el-icon><Picture /></el-icon></div>
                  </template>
                </el-image>
                <div v-else class="row-cover-fallback"><el-icon><Picture /></el-icon></div>
              </template>
            </el-table-column>
            <el-table-column label="集数" width="66">
              <template #default="{ row }">{{ row.episode == null ? '-' : row.episode }}</template>
            </el-table-column>
            <el-table-column label="标题" min-width="170">
              <template #default="{ row }">
                <el-tooltip :content="row.title || '-'" placement="top" :show-after="300">
                  <span class="cell-ellipsis">{{ row.title || '-' }}</span>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column label="时长" width="82">
              <template #default="{ row }">{{ formatDuration(row.durationSeconds) }}</template>
            </el-table-column>
            <el-table-column label="来源页 / 视频地址" min-width="260">
              <template #default="{ row }">
                <el-tooltip :content="row.videoUrl || row.pageUrl || '-'" placement="top" :show-after="300">
                  <div class="cell-ellipsis url-main">{{ row.videoUrl || row.pageUrl || '-' }}</div>
                </el-tooltip>
                <div v-if="row.pageUrl" class="url-sub">
                  <el-tooltip :content="row.pageUrl" placement="top" :show-after="300">
                    <span class="cell-ellipsis">{{ row.pageUrl }}</span>
                  </el-tooltip>
                  <a class="url-open" :href="row.pageUrl" target="_blank" rel="noopener noreferrer">打开</a>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="190">
              <template #default="{ row }">
                <el-tooltip v-if="row.error" :content="row.error" placement="top" :show-after="300">
                  <span class="item-error">{{ row.error }}</span>
                </el-tooltip>
                <el-tag v-else-if="canSelectVideo(row)" size="small" type="success">可下载</el-tag>
                <span v-else class="muted">-</span>
              </template>
            </el-table-column>
          </el-table>
        </template>
        <el-empty v-else :description="result.note || '没有解析到视频，试试直接粘贴视频直链或换一个页面'" />
      </template>
    </el-card>

    <!-- 正在转化中的任务列表：支持同时发起多个批次 -->
    <el-card v-if="activeJobs.length" shadow="never" class="jobs-card">
      <div class="jobs-head">
        <div class="jobs-title">
          <span class="section-title">正在转化（{{ activeJobs.length }}）</span>
          <span class="jobs-hint">可同时发起多个批次，任务会排队/并行处理</span>
        </div>
        <el-button link type="primary" :loading="jobsLoading" @click="refreshJobs()">刷新</el-button>
      </div>
      <el-table :data="activeJobs" size="small" row-key="id" class="jobs-table">
        <el-table-column label="草稿标题" min-width="170">
          <template #default="{ row }">
            <el-tooltip :content="row.title || '-'" placement="top" :show-after="300">
              <span class="cell-ellipsis">{{ row.title || '-' }}</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="92">
          <template #default="{ row }">
            <el-tag size="small" :type="jobStatusMeta(row.status).type">{{ jobStatusMeta(row.status).label }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="进度" width="170">
          <template #default="{ row }">
            <el-progress :percentage="jobProgress(row).percent" :stroke-width="4" :show-text="false" />
            <span class="jobs-progress">
              {{ jobProgress(row).done }} / {{ jobProgress(row).total }}
              <span v-if="jobProgress(row).failed"> · 失败 {{ jobProgress(row).failed }}</span>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="当前" min-width="150">
          <template #default="{ row }">
            <el-tooltip v-if="row.current" :content="row.current" placement="top" :show-after="300">
              <span class="cell-ellipsis">{{ row.current }}</span>
            </el-tooltip>
            <span v-else class="muted">等待下载</span>
          </template>
        </el-table-column>
        <el-table-column label="创建时间" width="140">
          <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="92">
          <template #default="{ row }">
            <el-button link type="primary" :disabled="job?.id === row.id" @click="viewJob(row)">
              {{ job?.id === row.id ? '查看中' : '查看' }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 转化进度（内存 Job，当前查看的一个） -->
    <el-card v-if="job" shadow="never" class="job-card">
      <div class="job-head">
        <div class="job-title">
          <span class="section-title">{{ job.title || '转化进度' }}</span>
          <el-tag size="small" :type="jobStatusMeta(job.status).type">{{ jobStatusMeta(job.status).label }}</el-tag>
        </div>
        <div class="job-actions">
          <el-button v-if="jobActive && jobPollPaused" link type="primary" @click="resumeJobPolling">刷新状态</el-button>
          <el-button v-if="jobFinished" link type="primary" :loading="jobClosing" @click="closeJob">关闭</el-button>
        </div>
      </div>
      <el-progress :percentage="jobPercent" :status="jobProgressStatus" :stroke-width="10" />
      <div class="job-meta">
        <span>已处理 {{ jobProcessed }} / {{ jobTotal }}</span>
        <span v-if="jobFailed">失败 {{ jobFailed }}</span>
        <span v-if="jobActive && job.current" class="job-current">当前：{{ job.current }}</span>
      </div>
      <el-alert v-if="job.status === 'FAILED'" class="job-error" type="error" :closable="false" show-icon
                :title="job.error || '转化失败'" />
      <div v-if="jobFinished && job.postId && (job.status === 'SUCCESS' || job.status === 'PARTIAL')"
           class="job-draft">
        <router-link class="draft-link" to="/admin/media-pool">已生成草稿 #{{ job.postId }}</router-link>
        <span v-if="job.status === 'PARTIAL'" class="muted">（{{ jobFailed }} 个视频失败）</span>
      </div>
      <el-table v-if="job.items && job.items.length" :data="job.items" size="small" class="job-item-table">
        <el-table-column label="标题" min-width="220">
          <template #default="{ row }">{{ row.title || '-' }}</template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag size="small" :type="jobItemStatusMeta(row.status).type">
              {{ jobItemStatusMeta(row.status).label }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="失败原因" min-width="240">
          <template #default="{ row }">
            <el-tooltip v-if="row.error" :content="row.error" placement="top" :show-after="300">
              <span class="cell-ellipsis item-error">{{ row.error }}</span>
            </el-tooltip>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Picture } from '@element-plus/icons-vue';
import { adminApi, adminLongApi } from '../services/http';
import {
  buildConvertPayload,
  buildParsePayload,
  canSelectVideo,
  formatDuration,
  jobItemStatusMeta,
  jobProgress,
  jobStatusMeta,
  selectableVideos
} from '../utils/mediaCollect';

/** 只记住最近一个 job id，不保存列表 */
const JOB_STORAGE_KEY = 'mini_media_collect_job';
const JOB_POLL_MS = 2000;
/** 连续轮询失败 3 次后暂停，避免每 2 秒弹一次错误 */
const JOB_POLL_MAX_FAILURES = 3;
const TITLE_MAX_LENGTH = 120;
/** 与后端单次转化上限一致 */
const MAX_CONVERT_VIDEOS = 100;

const pageRef = ref(null);
const inputUrl = ref('');
const parsing = ref(false);
const parseError = ref('');

const result = ref(null);
/** 从 SERIES 卡片进入 VIDEO 时保留上一页，供「← 返回列表」还原 */
const seriesParent = ref(null);
const selectedRows = ref([]);
const draftTitle = ref('');
const converting = ref(false);
const videoTableRef = ref(null);

const job = ref(null);
const jobClosing = ref(false);
const jobPollPaused = ref(false);

/** 正在转化中的任务列表（来自 GET /media/collect/jobs，内存任务） */
const jobs = ref([]);
const jobsLoading = ref(false);
const activeJobs = computed(() => jobs.value.filter((item) => isActiveStatus(item?.status)));

let jobTimer = null;
let jobPollBusy = false;
let jobPollFailures = 0;
let jobsTimer = null;
let jobsBusy = false;
let destroyed = false;

const resultItems = computed(() => (Array.isArray(result.value?.items) ? result.value.items : []));
const isSeries = computed(() => result.value?.kind === 'SERIES');
const selectableCount = computed(() => selectableVideos(resultItems.value).length);
const selectedCount = computed(() => selectedRows.value.length);

const jobActive = computed(() => isActiveStatus(job.value?.status));
const jobFinished = computed(() => Boolean(job.value) && !jobActive.value);
const jobTotal = computed(() => {
  const total = Number(job.value?.total);
  if (Number.isFinite(total) && total > 0) return total;
  return Array.isArray(job.value?.items) ? job.value.items.length : 0;
});
const failedItemCount = computed(() => (
  Array.isArray(job.value?.items)
    ? job.value.items.filter((item) => String(item?.status || '').toUpperCase() === 'FAILED').length
    : 0
));
const jobFailed = computed(() => {
  const failed = Number(job.value?.failed);
  if (Number.isFinite(failed) && failed >= 0) return Math.max(failed, failedItemCount.value);
  return failedItemCount.value;
});
/**
 * 已处理条数：优先数条目状态（READY + FAILED），
 * 因为后端 done 可能已经包含失败条数，再用 done+failed 会重复计数。
 */
const jobProcessed = computed(() => {
  if (Array.isArray(job.value?.items) && job.value.items.length) {
    const ready = job.value.items.filter(
      (item) => String(item?.status || '').toUpperCase() === 'READY'
    ).length;
    return ready + failedItemCount.value;
  }
  const done = Number(job.value?.done);
  return Math.max(0, (Number.isFinite(done) ? done : 0) + jobFailed.value);
});
const jobPercent = computed(() => {
  if (!jobTotal.value) return jobActive.value ? 0 : 100;
  return Math.min(100, Math.max(0, Math.round((jobProcessed.value / jobTotal.value) * 100)));
});
const jobProgressStatus = computed(() => {
  const status = String(job.value?.status || '').toUpperCase();
  if (status === 'SUCCESS') return 'success';
  if (status === 'PARTIAL') return 'warning';
  if (status === 'FAILED') return 'exception';
  return undefined;
});

function isActiveStatus(status) {
  const key = String(status || '').toUpperCase();
  return key === 'PENDING' || key === 'RUNNING';
}

function currentOperatorId() {
  const value = Number(localStorage.getItem('mini_admin_operator_id'));
  return Number.isInteger(value) && value > 0 ? value : 1;
}

function numberOrNull(value) {
  if (value === null || value === undefined || value === '') return null;
  const number = Number(value);
  return Number.isFinite(number) ? number : null;
}

function normalizeParseResult(data) {
  if (!data || typeof data !== 'object') throw new Error('解析结果为空');
  const rawItems = Array.isArray(data.items) ? data.items : [];
  const kind = data.kind === 'SERIES' || data.kind === 'VIDEOS'
    ? data.kind
    : (rawItems.some((item) => String(item?.type || '').toUpperCase() === 'VIDEO') ? 'VIDEOS' : 'SERIES');
  const items = rawItems.map((item, index) => ({
    key: `item-${index}`,
    type: String(item?.type || (kind === 'SERIES' ? 'SERIES' : 'VIDEO')).toUpperCase(),
    title: String(item?.title == null ? '' : item.title),
    cover: String(item?.cover == null ? '' : item.cover),
    pageUrl: String(item?.pageUrl == null ? '' : item.pageUrl),
    videoUrl: String(item?.videoUrl == null ? '' : item.videoUrl),
    episode: numberOrNull(item?.episode),
    durationSeconds: numberOrNull(item?.durationSeconds),
    referer: String(item?.referer == null ? '' : item.referer),
    headers: item?.headers && typeof item.headers === 'object' ? item.headers : undefined,
    error: String(item?.error == null ? '' : item.error)
  }));
  return {
    pageTitle: String(data.pageTitle == null ? '' : data.pageTitle).trim(),
    site: String(data.site == null ? '' : data.site).trim(),
    seriesUrl: String(data.seriesUrl == null ? '' : data.seriesUrl).trim(),
    note: String(data.note == null ? '' : data.note).trim(),
    kind,
    items
  };
}

async function runParse(rawUrl, { fromSeries = false } = {}) {
  if (parsing.value) return;
  const check = buildParsePayload(rawUrl);
  if (!check.ok) {
    ElMessage.error(check.error);
    return;
  }
  // 进入剧集前先快照当前列表页；解析失败时仍停留在列表页
  const parent = fromSeries && result.value
    ? { result: result.value, inputUrl: inputUrl.value }
    : null;
  parsing.value = true;
  parseError.value = '';
  try {
    const data = await adminLongApi.post('/media/collect/parse', { url: check.payload.url });
    const normalized = normalizeParseResult(data);
    result.value = normalized;
    seriesParent.value = parent;
    inputUrl.value = check.payload.url;
    draftTitle.value = normalized.pageTitle.slice(0, TITLE_MAX_LENGTH);
    selectedRows.value = [];
    if (normalized.kind === 'VIDEOS') {
      await selectAllVideos();
      if (normalized.items.length) {
        ElMessage.success(`解析到 ${normalized.items.length} 个视频，已默认全选可下载项`);
      } else {
        ElMessage.info(normalized.note || '没有解析到视频');
      }
    } else if (normalized.items.length) {
      ElMessage.success(`解析到 ${normalized.items.length} 部短剧`);
    } else {
      ElMessage.info(normalized.note || '没有解析到短剧卡片');
    }
  } catch (error) {
    parseError.value = error?.message || '解析失败，请检查链接或稍后重试';
    ElMessage.error(parseError.value);
  } finally {
    parsing.value = false;
  }
}

function parseFromInput() {
  if (parsing.value) return;
  runParse(inputUrl.value);
}

function openSeries(item) {
  if (parsing.value || !item?.pageUrl) return;
  runParse(item.pageUrl, { fromSeries: true });
}

function backToSeries() {
  const parent = seriesParent.value;
  if (!parent) return;
  result.value = parent.result;
  inputUrl.value = parent.inputUrl;
  seriesParent.value = null;
  parseError.value = '';
  selectedRows.value = [];
  draftTitle.value = '';
  videoTableRef.value?.clearSelection?.();
}

async function selectAllVideos() {
  await nextTick();
  const table = videoTableRef.value;
  if (!table) return;
  table.clearSelection();
  const all = selectableVideos(resultItems.value);
  const rows = all.slice(0, MAX_CONVERT_VIDEOS);
  for (const row of rows) {
    table.toggleRowSelection(row, true);
  }
  if (all.length > MAX_CONVERT_VIDEOS) {
    ElMessage.info(`单次最多转化 ${MAX_CONVERT_VIDEOS} 个视频，已选择前 ${MAX_CONVERT_VIDEOS} 个`);
  }
}

function clearSelection() {
  videoTableRef.value?.clearSelection();
  selectedRows.value = [];
}

function handleSelectionChange(rows) {
  selectedRows.value = Array.isArray(rows) ? rows : [];
}

async function convertSelected() {
  if (converting.value) return;
  const check = buildConvertPayload(draftTitle.value, selectedRows.value, currentOperatorId());
  if (!check.ok) {
    ElMessage.error(check.error);
    return;
  }
  const count = check.payload.items.length;
  try {
    await ElMessageBox.confirm(
      `将下载 ${count} 个视频并生成一条草稿，视频转码需要时间，确认继续？`,
      '转化选中',
      { type: 'warning', confirmButtonText: '开始转化', cancelButtonText: '取消' }
    );
  } catch {
    return;
  }
  converting.value = true;
  try {
    const created = await adminApi.post('/media/collect/convert', check.payload);
    if (!created || !created.id) throw new Error('创建转化进度失败，请重试');
    job.value = created;
    jobPollPaused.value = false;
    jobPollFailures = 0;
    localStorage.setItem(JOB_STORAGE_KEY, created.id);
    ElMessage.success('已开始下载并转码，可在下方查看进度');
    await refreshJobs({ silent: true });
    syncJobPolling();
  } catch (error) {
    ElMessage.error(error?.message || '提交转化失败');
  } finally {
    converting.value = false;
  }
}

function fmtTime(value) {
  if (!value) return '-';
  return String(value).replace('T', ' ').slice(0, 16);
}

function stopJobsPolling() {
  if (jobsTimer) {
    clearInterval(jobsTimer);
    jobsTimer = null;
  }
}

function syncJobsPolling() {
  if (destroyed || document.hidden || !activeJobs.value.length) {
    stopJobsPolling();
    return;
  }
  if (!jobsTimer) jobsTimer = setInterval(() => refreshJobs({ silent: true }), 3000);
}

/** 刷新正在转化中的任务列表（GET /media/collect/jobs，最多 20 条）。 */
async function refreshJobs({ silent = false } = {}) {
  if (jobsBusy) return;
  jobsBusy = true;
  if (!silent) jobsLoading.value = true;
  try {
    const list = await adminApi.get('/media/collect/jobs', { params: { limit: 20 } });
    jobs.value = Array.isArray(list) ? list : [];
  } catch {
    // adminApi 已统一提示；保留上一次列表，下一轮继续刷新
  } finally {
    jobsBusy = false;
    jobsLoading.value = false;
    syncJobsPolling();
  }
}

function viewJob(row) {
  if (!row?.id || job.value?.id === row.id) return;
  job.value = row;
  jobPollPaused.value = false;
  jobPollFailures = 0;
  localStorage.setItem(JOB_STORAGE_KEY, row.id);
  syncJobPolling();
}

function stopJobPolling() {
  if (jobTimer) {
    clearInterval(jobTimer);
    jobTimer = null;
  }
}

function syncJobPolling() {
  if (destroyed || document.hidden || jobPollPaused.value || !jobActive.value) {
    stopJobPolling();
    return;
  }
  if (!jobTimer) jobTimer = setInterval(pollJob, JOB_POLL_MS);
}

function resumeJobPolling() {
  jobPollPaused.value = false;
  jobPollFailures = 0;
  syncJobPolling();
}

function isNotFoundError(error) {
  if (error?.response?.status === 404) return true;
  return /404|not found|不存在/i.test(String(error?.message || ''));
}

function clearJobState() {
  job.value = null;
  jobPollPaused.value = false;
  localStorage.removeItem(JOB_STORAGE_KEY);
  stopJobPolling();
}

async function closeJob() {
  if (!job.value || jobClosing.value) return;
  const id = job.value.id;
  jobClosing.value = true;
  try {
    await adminApi.delete(`/media/collect/jobs/${id}`);
  } catch (error) {
    if (!isNotFoundError(error)) {
      ElMessage.error(error?.message || '关闭失败，请重试');
      return;
    }
  } finally {
    jobClosing.value = false;
  }
  clearJobState();
  jobs.value = jobs.value.filter((item) => item.id !== id);
  syncJobsPolling();
}

function notifyJobFinished(next) {
  const status = String(next?.status || '').toUpperCase();
  if (status === 'SUCCESS' || status === 'PARTIAL') {
    const draft = next?.postId ? ` #${next.postId}` : '';
    if (status === 'PARTIAL') {
      ElMessage.success(`转化完成（${next?.failed || 0} 个失败），已生成草稿${draft}`);
    } else {
      ElMessage.success(`转化完成，已生成草稿${draft}`);
    }
  } else if (status === 'FAILED') {
    ElMessage.error(next?.error || '转化失败');
  }
}

async function pollJob() {
  if (jobPollBusy || jobPollPaused.value || document.hidden) return;
  const id = job.value?.id;
  if (!id || !jobActive.value) {
    stopJobPolling();
    return;
  }
  jobPollBusy = true;
  try {
    const next = await adminApi.get(`/media/collect/jobs/${id}`);
    if (destroyed || job.value?.id !== id) return;
    const wasActive = jobActive.value;
    job.value = next;
    jobPollFailures = 0;
    if (wasActive && !isActiveStatus(next?.status)) {
      notifyJobFinished(next);
      refreshJobs({ silent: true });
    }
  } catch (error) {
    if (destroyed) return;
    if (isNotFoundError(error)) {
      clearJobState();
      return;
    }
    jobPollFailures += 1;
    if (jobPollFailures >= JOB_POLL_MAX_FAILURES) {
      jobPollPaused.value = true;
      stopJobPolling();
    }
  } finally {
    jobPollBusy = false;
    syncJobPolling();
  }
}

async function restoreJob() {
  const id = localStorage.getItem(JOB_STORAGE_KEY);
  if (!id) return;
  try {
    const stored = await adminApi.get(`/media/collect/jobs/${id}`);
    if (destroyed) return;
    if (!stored || !stored.id) {
      localStorage.removeItem(JOB_STORAGE_KEY);
      return;
    }
    job.value = stored;
    jobPollPaused.value = false;
    jobPollFailures = 0;
    syncJobPolling();
  } catch (error) {
    if (isNotFoundError(error)) localStorage.removeItem(JOB_STORAGE_KEY);
  }
}

function onVisibilityChange() {
  if (document.hidden) {
    stopJobPolling();
    stopJobsPolling();
  } else {
    jobPollPaused.value = false;
    jobPollFailures = 0;
    syncJobPolling();
    syncJobsPolling();
  }
}

onMounted(() => {
  document.addEventListener('visibilitychange', onVisibilityChange);
  restoreJob();
  refreshJobs({ silent: true });
});

onUnmounted(() => {
  destroyed = true;
  document.removeEventListener('visibilitychange', onVisibilityChange);
  stopJobPolling();
  stopJobsPolling();
});
</script>

<style scoped>
.media-collect { display: flex; flex-direction: column; gap: 16px; }
.parse-card, .result-card, .jobs-card, .job-card { border-radius: 10px; }
.parse-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.url-input { flex: 1; min-width: 360px; }
.parse-hint { margin-top: 8px; color: var(--muted); font-size: 12px; }
.parse-error { margin-top: 12px; }

.source-info { display: flex; align-items: flex-start; gap: 16px; min-width: 0; }
.video-source { align-items: center; }
.source-main { flex: 1; min-width: 0; }
.source-title { color: var(--text); font-size: 14px; font-weight: 600; line-height: 1.4; }
.source-meta { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-top: 6px; }
.source-note { color: var(--muted); font-size: 12px; line-height: 1.5; }
.source-link { display: block; margin-top: 4px; overflow: hidden; color: var(--brand); font-size: 12px; text-decoration: none; text-overflow: ellipsis; white-space: nowrap; }
.source-link.inline { display: inline-block; max-width: 520px; margin-top: 0; }
.source-link:hover { text-decoration: underline; }
.source-count { flex: 0 0 auto; color: var(--muted); font-size: 12px; white-space: nowrap; }
.back-btn { flex: 0 0 auto; margin-right: 4px; }

.series-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(180px, 1fr)); gap: 12px; margin-top: 16px; }
.series-card { border-radius: 8px; }
.series-cover { width: 100%; height: 150px; overflow: hidden; border-radius: 6px; background: #eef1f5; }
.series-img { display: block; width: 100%; height: 100%; }
.cover-fallback { display: flex; align-items: center; justify-content: center; width: 100%; height: 100%; background: #eef1f5; color: #a8b3c0; font-size: 22px; }
.series-title { margin-top: 8px; overflow: hidden; color: var(--text); font-size: 13px; font-weight: 600; line-height: 1.4; text-overflow: ellipsis; white-space: nowrap; }
.series-url { margin-top: 4px; overflow: hidden; color: var(--muted); font-size: 11px; text-overflow: ellipsis; white-space: nowrap; }
.series-btn { width: 100%; margin-top: 8px; }
.item-error { display: block; overflow: hidden; color: var(--danger); font-size: 12px; text-overflow: ellipsis; white-space: nowrap; }

.video-toolbar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin: 16px 0 12px; }
.selection-count { color: var(--muted); font-size: 12px; }
.draft-field { display: flex; align-items: center; gap: 8px; margin-left: auto; }
.draft-label { color: var(--muted); font-size: 12px; white-space: nowrap; }
.draft-input { width: 280px; }
.video-table { width: 100%; }
.row-cover, .row-cover-fallback { width: 58px; height: 40px; border-radius: 6px; }
.row-cover { display: block; }
.row-cover-fallback { display: flex; align-items: center; justify-content: center; background: #eef1f5; color: #a8b3c0; font-size: 16px; }
.cell-ellipsis { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.url-main { color: var(--text); }
.url-sub { display: flex; align-items: center; gap: 8px; min-width: 0; margin-top: 2px; }
.url-sub .cell-ellipsis { flex: 1; min-width: 0; color: var(--muted); font-size: 11px; }
.url-open { flex: 0 0 auto; color: var(--brand); font-size: 11px; text-decoration: none; }
.url-open:hover { text-decoration: underline; }
.muted { color: var(--muted); font-size: 12px; }

.jobs-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 10px; }
.jobs-title { display: flex; align-items: baseline; gap: 10px; min-width: 0; }
.jobs-hint { color: var(--muted); font-size: 12px; }
.jobs-table { width: 100%; }
.jobs-progress { display: block; margin-top: 4px; color: var(--muted); font-size: 11px; }

.job-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 12px; }
.job-title { display: flex; align-items: center; gap: 8px; min-width: 0; }
.section-title { overflow: hidden; color: var(--text); font-size: 13px; font-weight: 600; text-overflow: ellipsis; white-space: nowrap; }
.job-actions { display: flex; align-items: center; gap: 8px; flex: 0 0 auto; }
.job-meta { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; margin-top: 8px; color: var(--muted); font-size: 12px; }
.job-current { overflow: hidden; max-width: 420px; text-overflow: ellipsis; white-space: nowrap; }
.job-error { margin-top: 12px; }
.job-draft { display: flex; align-items: center; gap: 8px; margin-top: 12px; }
.draft-link { color: var(--brand); font-size: 13px; font-weight: 600; text-decoration: none; }
.draft-link:hover { text-decoration: underline; }
.job-item-table { margin-top: 12px; }
</style>
