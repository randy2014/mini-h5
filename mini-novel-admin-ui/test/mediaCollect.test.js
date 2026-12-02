import test from 'node:test'
import assert from 'node:assert/strict'
import {
  buildConvertPayload,
  buildParsePayload,
  canSelectVideo,
  formatDuration,
  isHttpUrl,
  jobItemStatusMeta,
  jobProgress,
  jobStatusMeta,
  selectableVideos
} from '../src/utils/mediaCollect.js'

const validVideo = {
  type: 'VIDEO',
  title: '剧名第1集',
  videoUrl: 'https://cdn.example.com/1.m3u8',
  referer: 'https://site.example.com/duanju/1/',
  episode: 1,
  headers: { 'x-cdn-auth': 'token' }
}

test('isHttpUrl：仅接受带主机的 http(s) 地址', () => {
  assert.equal(isHttpUrl('https://example.com/page'), true)
  assert.equal(isHttpUrl('http://localhost:8080/video.mp4'), true)
  assert.equal(isHttpUrl('HTTP://EXAMPLE.COM'), true)
  assert.equal(isHttpUrl('  https://example.com/x  '), true)
  assert.equal(isHttpUrl('ftp://example.com/a.jpg'), false)
  assert.equal(isHttpUrl('javascript:alert(1)'), false)
  assert.equal(isHttpUrl('example.com/page'), false)
  assert.equal(isHttpUrl('//example.com/page'), false)
  assert.equal(isHttpUrl('http://'), false)
  assert.equal(isHttpUrl('https://example.com:notaport/'), false)
  assert.equal(isHttpUrl(''), false)
  assert.equal(isHttpUrl('   '), false)
  assert.equal(isHttpUrl(null), false)
  assert.equal(isHttpUrl(undefined), false)
})

test('buildParsePayload：空 / 非 http(s) / trim 后的合法地址', () => {
  for (const url of ['', '   ', null, undefined]) {
    const result = buildParsePayload(url)
    assert.equal(result.ok, false, `url=${String(url)}`)
    assert.equal(result.error, '请输入要解析的地址')
    assert.equal(result.payload, null)
  }
  for (const url of ['ftp://a.com/x', 'example.com/x', 'javascript:alert(1)', 'http://']) {
    const result = buildParsePayload(url)
    assert.equal(result.ok, false, url)
    assert.equal(result.error, '地址必须是 http(s) 链接')
    assert.equal(result.payload, null)
  }
  assert.deepEqual(buildParsePayload('  https://91crdjai.com/  '), {
    ok: true,
    error: null,
    payload: { url: 'https://91crdjai.com/' }
  })
})

test('jobStatusMeta：五种任务状态 + 大小写 / 未知兜底', () => {
  assert.deepEqual(jobStatusMeta('PENDING'), { label: '等待', type: 'info' })
  assert.deepEqual(jobStatusMeta('RUNNING'), { label: '转化中', type: 'primary' })
  assert.deepEqual(jobStatusMeta('SUCCESS'), { label: '成功', type: 'success' })
  assert.deepEqual(jobStatusMeta('PARTIAL'), { label: '部分成功', type: 'warning' })
  assert.deepEqual(jobStatusMeta('FAILED'), { label: '失败', type: 'danger' })
  assert.deepEqual(jobStatusMeta(' success '), { label: '成功', type: 'success' })
  assert.deepEqual(jobStatusMeta('CANCELLED'), { label: '未知', type: 'info' })
  assert.deepEqual(jobStatusMeta(null), { label: '未知', type: 'info' })
  assert.deepEqual(jobStatusMeta(undefined), { label: '未知', type: 'info' })
})

test('jobItemStatusMeta：四种条目状态 + 未知兜底', () => {
  assert.deepEqual(jobItemStatusMeta('PENDING'), { label: '等待', type: 'info' })
  assert.deepEqual(jobItemStatusMeta('RUNNING'), { label: '下载中', type: 'primary' })
  assert.deepEqual(jobItemStatusMeta('READY'), { label: '已入库', type: 'success' })
  assert.deepEqual(jobItemStatusMeta('FAILED'), { label: '失败', type: 'danger' })
  assert.deepEqual(jobItemStatusMeta('ready'), { label: '已入库', type: 'success' })
  assert.deepEqual(jobItemStatusMeta('SKIPPED'), { label: '未知', type: 'info' })
  assert.deepEqual(jobItemStatusMeta(null), { label: '未知', type: 'info' })
})

test('formatDuration：mm:ss / HH:mm:ss 与非法值', () => {
  assert.equal(formatDuration(125), '02:05')
  assert.equal(formatDuration(59), '00:59')
  assert.equal(formatDuration(60), '01:00')
  assert.equal(formatDuration(3599), '59:59')
  assert.equal(formatDuration(3600), '01:00:00')
  assert.equal(formatDuration(3723), '01:02:03')
  assert.equal(formatDuration(36000), '10:00:00')
  assert.equal(formatDuration('125'), '02:05')
  // 向下取整，避免展示比实际更长的时长
  assert.equal(formatDuration(125.99), '02:05')
  for (const value of [0, -1, -3600, null, undefined, '', 'abc', NaN, Infinity]) {
    assert.equal(formatDuration(value), '-', `value=${String(value)}`)
  }
})

test('canSelectVideo：VIDEO + videoUrl + 无 error 才可勾选', () => {
  assert.equal(canSelectVideo(validVideo), true)
  assert.equal(canSelectVideo({ ...validVideo, type: 'video' }), true)
  assert.equal(canSelectVideo({ ...validVideo, videoUrl: '  https://cdn.example.com/1.m3u8  ' }), true)
  assert.equal(canSelectVideo({ ...validVideo, error: '   ' }), true)
  assert.equal(canSelectVideo({ ...validVideo, type: 'SERIES' }), false)
  assert.equal(canSelectVideo({ ...validVideo, videoUrl: '' }), false)
  assert.equal(canSelectVideo({ ...validVideo, videoUrl: '   ' }), false)
  assert.equal(canSelectVideo({ ...validVideo, error: '该集不存在或不可播放' }), false)
  assert.equal(canSelectVideo(null), false)
  assert.equal(canSelectVideo(undefined), false)
})

test('selectableVideos：只保留可勾选视频，不改动原数组', () => {
  const items = [
    validVideo,
    { type: 'VIDEO', title: '坏集', videoUrl: 'https://cdn.example.com/2.m3u8', error: '该集不存在' },
    { type: 'SERIES', title: '剧集', pageUrl: 'https://site.example.com/duanju/1/' },
    { type: 'VIDEO', title: '直链', videoUrl: 'https://cdn.example.com/3.mp4' }
  ]
  const selected = selectableVideos(items)
  assert.equal(selected.length, 2)
  assert.deepEqual(selected.map((item) => item.title), ['剧名第1集', '直链'])
  assert.equal(items.length, 4)
  assert.deepEqual(selectableVideos(null), [])
  assert.deepEqual(selectableVideos(undefined), [])
})

test('buildConvertPayload：草稿标题为空时报错', () => {
  for (const title of ['', '   ', null, undefined]) {
    const result = buildConvertPayload(title, [validVideo], 1)
    assert.equal(result.ok, false, `title=${String(title)}`)
    assert.equal(result.error, '请填写草稿标题')
    assert.equal(result.payload, null)
  }
})

test('buildConvertPayload：没有可转化视频时报错', () => {
  const cases = [
    [],
    null,
    undefined,
    [{ type: 'SERIES', videoUrl: 'https://cdn.example.com/1.m3u8' }],
    [{ type: 'VIDEO', videoUrl: '' }],
    [{ type: 'VIDEO', videoUrl: 'https://cdn.example.com/1.m3u8', error: '该集不存在' }]
  ]
  for (const items of cases) {
    const result = buildConvertPayload('剧名', items, 1)
    assert.equal(result.ok, false, `items=${JSON.stringify(items)}`)
    assert.equal(result.error, '请选择要转化的视频')
    assert.equal(result.payload, null)
  }
})

test('buildConvertPayload：trim 标题、只保留合法视频并整理字段', () => {
  const result = buildConvertPayload('  剧名第1集  ', [
    {
      type: 'VIDEO',
      title: '  剧名第1集  ',
      videoUrl: '  https://cdn.example.com/1.m3u8  ',
      referer: '  https://site.example.com/duanju/1/  ',
      episode: '1',
      headers: { 'x-cdn-auth': 'token', empty: '', blank: null }
    },
    { type: 'SERIES', title: '列表页', pageUrl: 'https://site.example.com/duanju/1/' },
    { type: 'VIDEO', title: '坏集', videoUrl: 'https://cdn.example.com/bad.m3u8', error: '坏集' }
  ], 1)
  assert.equal(result.ok, true)
  assert.equal(result.error, null)
  assert.deepEqual(result.payload, {
    title: '剧名第1集',
    operatorId: 1,
    items: [
      {
        title: '剧名第1集',
        videoUrl: 'https://cdn.example.com/1.m3u8',
        referer: 'https://site.example.com/duanju/1/',
        episode: 1,
        headers: { 'x-cdn-auth': 'token' }
      }
    ]
  })
})

test('buildConvertPayload：按 trim 后的 videoUrl 去重，保留首次出现顺序', () => {
  const result = buildConvertPayload('剧名', [
    { type: 'VIDEO', title: '第1集', videoUrl: 'https://cdn.example.com/1.m3u8' },
    { type: 'VIDEO', title: '第1集重复', videoUrl: '  https://cdn.example.com/1.m3u8  ' },
    { type: 'VIDEO', title: '第2集', videoUrl: 'https://cdn.example.com/2.m3u8' },
    { type: 'VIDEO', title: '第2集重复', videoUrl: 'https://cdn.example.com/2.m3u8' }
  ], 7)
  assert.equal(result.ok, true)
  assert.equal(result.payload.items.length, 2)
  assert.deepEqual(result.payload.items.map((item) => item.title), ['第1集', '第2集'])
  assert.equal(result.payload.operatorId, 7)
})

test('buildConvertPayload：标题超长截断到 120 字', () => {
  const result = buildConvertPayload(`  ${'长'.repeat(130)}  `, [validVideo], 1)
  assert.equal(result.ok, true)
  assert.equal(result.payload.title.length, 120)
  assert.equal(result.payload.title, '长'.repeat(120))
})

test('buildConvertPayload：可选字段缺省 / episode 非正整数 / headers 非对象', () => {
  const result = buildConvertPayload('剧名', [
    { type: 'VIDEO', title: '', videoUrl: 'https://cdn.example.com/1.m3u8', episode: 0, headers: {} },
    { type: 'VIDEO', title: '第2集', videoUrl: 'https://cdn.example.com/2.m3u8', episode: 'abc', headers: 'x-cdn-auth' }
  ], 1)
  assert.equal(result.ok, true)
  assert.deepEqual(result.payload.items, [
    { title: '', videoUrl: 'https://cdn.example.com/1.m3u8', referer: '', episode: null },
    { title: '第2集', videoUrl: 'https://cdn.example.com/2.m3u8', referer: '', episode: null }
  ])
})

test('buildConvertPayload：operatorId 缺省为 1，非法时报错', () => {
  for (const operatorId of [null, undefined, '']) {
    const result = buildConvertPayload('剧名', [validVideo], operatorId)
    assert.equal(result.ok, true)
    assert.equal(result.payload.operatorId, 1)
  }
  const fromString = buildConvertPayload('剧名', [validVideo], '3')
  assert.equal(fromString.ok, true)
  assert.equal(fromString.payload.operatorId, 3)

  for (const operatorId of [0, -1, 1.5, 'abc', true]) {
    const result = buildConvertPayload('剧名', [validVideo], operatorId)
    assert.equal(result.ok, false, `operatorId=${String(operatorId)}`)
    assert.equal(result.error, '操作人无效，请重新登录')
    assert.equal(result.payload, null)
  }
})

test('jobProgress：按条目状态统计 READY + FAILED，不重复计失败', () => {
  assert.deepEqual(jobProgress({
    status: 'RUNNING',
    total: 3,
    failed: 1,
    items: [{ status: 'READY' }, { status: 'FAILED' }, { status: 'PENDING' }]
  }), { done: 2, total: 3, failed: 1, percent: 67 })
})

test('jobProgress：空任务 / 排队中 / 已完成的百分比兜底', () => {
  assert.deepEqual(jobProgress({ status: 'SUCCESS', total: 0, items: [] }),
    { done: 0, total: 0, failed: 0, percent: 100 })
  assert.deepEqual(jobProgress({ status: 'PENDING', items: [{ status: 'PENDING' }] }),
    { done: 0, total: 1, failed: 0, percent: 0 })
  assert.deepEqual(jobProgress(null), { done: 0, total: 0, failed: 0, percent: 100 })
})
