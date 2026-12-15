import { test, expect } from '@playwright/test'

test('query results come from API and writes are rejected', async ({ page }) => {
  const errors = []
  page.on('pageerror', e => errors.push(e.message))
  await page.goto('/')
  await expect(page.getByRole('heading', { name: 'Job 管理', exact: true })).toBeVisible()
  await page.getByRole('button', { name: 'SQL 查询', exact: true }).click()
  await page.getByLabel('查询 SQL', { exact: true }).fill('SELECT 1 AS answer')
  await page.getByRole('button', { name: '执行查询', exact: true }).click()
  await expect(page.getByRole('columnheader', { name: 'answer' })).toBeVisible()
  await expect(page.getByRole('cell', { name: '1', exact: true })).toBeVisible()
  await page.getByLabel('查询 SQL', { exact: true }).fill('DELETE FROM ods.business_events')
  await page.getByRole('button', { name: '执行查询', exact: true }).click()
  await expect(page.getByRole('alert')).toContainText('SELECT')
  expect(errors).toEqual([])
})

test('editing requires validation, trial and explicit confirmation before publishing', async ({ page }) => {
  await page.goto('/')
  await page.getByRole('button', { name: '编辑', exact: true }).first().click()
  await expect(page.getByRole('heading', { name: '编辑 Job', exact: true })).toBeVisible()
  const publish = page.getByRole('button', { name: '发布', exact: true })
  await expect(publish).toBeDisabled()
  await page.getByLabel('开始时间（可选）', { exact: true }).fill('')
  await page.getByRole('button', { name: '验证', exact: true }).click()
  await expect(page.getByRole('button', { name: '试跑查询', exact: true })).toBeEnabled()
  await page.getByRole('button', { name: '试跑查询', exact: true }).click()
  await expect(page.getByRole('heading', { name: '试跑结果', exact: true })).toBeVisible()
  await expect(publish).toBeDisabled()
  await page.getByRole('checkbox', { name: '我已核对查询结果，确认发布此版本' }).check()
  await page.getByLabel('发布备注（可选）').fill('浏览器测试发布')
  await publish.click()
  await expect(page.getByRole('heading', { name: '发布记录', exact: true })).toBeVisible()
  await expect(page.locator('main article').first().getByText('发布备注：浏览器测试发布', { exact: true })).toBeVisible()
  await expect(page.locator('main article').first().locator('.badge').first()).toHaveText('成功', { timeout: 15000 })
})

test('tag create, popup references and deletion are independent of the prototype', async ({ page }) => {
  await page.goto('/')
  await page.getByRole('button', { name: '系统管理', exact: true }).click()
  const name = `浏览器标签-${Date.now()}`
  await page.getByPlaceholder('输入新的文字标签').fill(name)
  await page.getByRole('button', { name: '新增标签', exact: true }).click()
  await page.getByPlaceholder('输入标签名称', { exact: true }).fill(name)
  await page.getByRole('button', { name: '查看引用 Job', exact: true }).click()
  await expect(page.getByRole('dialog')).toBeVisible()
  await expect(page.getByText('暂无匹配的引用 Job。')).toBeVisible()
  await page.getByRole('button', { name: '关闭', exact: true }).click()
  await page.getByRole('button', { name: '删除', exact: true }).click()
  await page.getByRole('dialog').getByRole('button', { name: '确认删除' }).click()
  await expect(page.getByText('没有符合条件的标签。')).toBeVisible()
})

test('backfill uses preview and keeps individual dates', async ({ page }) => {
  await page.goto('/')
  await page.getByRole('button', { name: '回填', exact: true }).first().click()
  await page.getByRole('combobox', { name: '执行方式', exact: true }).selectOption('BATCH')
  await page.getByLabel('每批天数', { exact: true }).fill('3')
  await page.getByRole('button', { name: '验证并预览' }).click()
  await expect(page.getByRole('heading', { name: '确认分区覆盖范围' })).toBeVisible()
  await expect(page.getByText(/1 个 Job ×/)).toBeVisible()
  await page.getByRole('checkbox', { name: '我已确认全部 Job、目标表、SQL 和日期覆盖范围' }).check()
  await page.getByRole('button', { name: /确认提交回填/ }).click()
  await expect(page.getByRole('heading', { name: '回填记录', exact: true })).toBeVisible()
  await expect(page.locator('main article').first().locator('.badge').first()).toHaveText('成功', { timeout: 15000 })
})

test('failure example exposes raw log and date/status filters', async ({ page }) => {
  await page.goto('/')
  await page.getByRole('button', { name: '运维中心' }).click()
  await page.getByRole('navigation', { name: '功能导航' }).getByRole('button', { name: '回填记录', exact: true }).click()
  const example = page.locator('main article').filter({ hasText: '示例数据：回填失败' })
  await example.getByText('日期明细与完整执行日志').click()
  await expect(example.getByText(/示例 Doris 返回/).first()).toBeVisible()
  await example.getByRole('combobox', { name: '执行状态', exact: true }).selectOption('FAILED')
  await expect(example.locator('.step')).toHaveCount(1)
  await example.getByLabel('搜索调度／业务日期', { exact: true }).fill('1900-01')
  await expect(example.getByText('没有匹配的业务日期。')).toBeVisible()
  await page.screenshot({ path: 'test-results/execution-records.png', fullPage: true })
})


// 列表、记录详情及回填日期分别由浏览接口返回。
async function mockRecord(page, op) {
  await page.route('**/api/browse/records?*', route => {
    const section = new URL(route.request().url()).searchParams.get('section')
    const items = section === (op.type === 'BACKFILL' ? 'backfillRuns' : 'runs') ? [op] : []
    return route.fulfill({ json: { items, total: items.length } })
  })
  await page.route('**/api/browse/operation/' + op.id, route => route.fulfill({ json: op }))
  await page.route('**/api/browse/backfill/' + op.id + '/dates?*', route =>
    route.fulfill({ json: { items: op.payload.steps, total: op.payload.steps.length } }))
}

test('whole backfill can stop pending dates and reload the in-flight result', async ({ page }) => {
  const op = {
    id: '900001', type: 'BACKFILL', name: '停止与重载测试', target: 'dws_test.daily_summary',
    status: 'RUNNING', createdAt: '2026-11-25T10:00:00', tags: [],
    payload: { backfill: { mode: 'BATCH', batchSize: 1 }, steps: [
      { date: '2026-11-23', partition: 'p20261123', label: 'bf_ui_first', status: 'RUNNING', attempt: 1, sql: 'SELECT 1' },
      { date: '2026-11-24', partition: 'p20261124', label: 'bf_ui_second', status: 'QUEUED', attempt: 1, sql: 'SELECT 2' },
    ] },
  }
  let stopped = false, reloaded = false, finish = false
  await mockRecord(page, op)
  await page.route('**/api/operations/900001/stop', route => {
    expect(route.request().method()).toBe('POST')
    stopped = true
    op.payload.stopRequested = true
    op.payload.steps[1].status = 'STOPPED'
    return route.fulfill({ json: op })
  })
  await page.route('**/api/operations/900001/refresh', route => {
    expect(route.request().method()).toBe('POST')
    if (!finish) return route.fulfill({ json: op })
    reloaded = true
    op.status = 'STOPPED'
    op.payload.summaryStatus = 'STOPPED'
    op.payload.steps[0].status = 'SUCCEEDED'
    return route.fulfill({ json: { operation: op, steps: [] } })
  })
  await page.goto('/')
  await page.getByRole('button', { name: '运维中心' }).click()
  await page.getByRole('navigation', { name: '功能导航' }).getByRole('button', { name: '回填记录', exact: true }).click()
  const record = page.locator('main article').filter({ hasText: '停止与重载测试' })
  await record.getByText('日期明细与完整执行日志', { exact: true }).click()
  await record.getByRole('button', { name: '停止后续下发', exact: true }).click()
  await record.getByRole('button', { name: '重载', exact: true }).click()
  await expect(record.getByRole('button', { name: '停止后续下发', exact: true })).toHaveCount(0)
  await expect(record.getByText('已停止后续下发，已下发日期按 Doris 结果更新', { exact: false })).toBeVisible()
  finish = true
  await record.getByRole('button', { name: '重载', exact: true }).click()
  await expect(record.locator('.step').first().locator('.badge')).toHaveText('成功')
  await expect(record.locator('.step').last().locator('.badge')).toHaveText('已停止')
  await expect(record.locator('.badge').first()).toHaveText('已停止')
  expect(stopped).toBe(true)
  expect(reloaded).toBe(true)
})

test('scheduled retry history shows three retries at one-minute intervals and can stop', async ({ page }) => {
  const op = {
    id: '900002', type: 'TASK_RETRY', name: '定时自动重跑测试', target: 'dws.daily_summary',
    status: 'RUNNING', version: 1, createdAt: '2026-11-26T10:00:00', tags: [],
    payload: { sourceNativeId: '100', sourceTaskId: '101', maxAttempts: 3, delaySeconds: 60,
      attempts: [
        { number: 1, name: 'platform_retry_900002_1', nativeId: '201', status: 'FAILED', error: '首次重跑失败', ddl: 'CREATE JOB retry_1 ON SCHEDULE AT CURRENT_TIMESTAMP DO INSERT INTO dws.daily_summary SELECT 1;', nativeFields: { Status: 'FAILED' } },
        { number: 2, name: 'platform_retry_900002_2', nativeId: '202', status: 'RUNNING', ddl: 'CREATE JOB retry_2 ON SCHEDULE AT CURRENT_TIMESTAMP DO INSERT INTO dws.daily_summary SELECT 1;', nativeFields: { Status: 'RUNNING' } },
      ],
    },
  }
  await mockRecord(page, op)
  await page.route('**/api/operations/900002/stop', route => {
    expect(route.request().method()).toBe('POST')
    op.payload.stopRequested = true
    return route.fulfill({ json: op })
  })
  let finish = false
  await page.route('**/api/operations/900002/refresh', route => {
    if (!finish) return route.fulfill({ json: op })
    op.status = 'SUCCEEDED'; op.payload.attempts[1].status = 'SUCCEEDED'
    return route.fulfill({ json: { operation: op, steps: [] } })
  })
  await page.goto('/')
  await page.getByRole('button', { name: '运维中心' }).click()
  await page.getByRole('combobox', { name: '类型', exact: true }).selectOption('TASK_RETRY')
  const record = page.locator('main article').filter({ hasText: '定时自动重跑测试' })
  await record.getByText('自动重跑明细', { exact: true }).click()
  await expect(record.getByText(/最多重跑 3 次 · 间隔 60 秒/)).toBeVisible()
  await expect(record.getByRole('heading', { name: '第 1 次重跑' })).toBeVisible()
  await expect(record.getByText('首次重跑失败', { exact: true })).toBeVisible()
  await record.getByRole('button', { name: '停止自动重跑', exact: true }).click()
  await record.getByRole('button', { name: '重载', exact: true }).click()
  await expect(record.getByRole('button', { name: '停止自动重跑', exact: true })).toHaveCount(0)
  await expect(record.getByText('已停止后续自动重跑，已提交的重跑按 Doris 结果更新。')).toBeVisible()
  finish = true
  await record.getByRole('button', { name: '重载', exact: true }).click()
  await expect(record.locator('.badge').first()).toHaveText('成功')
  await expect(record.locator('.step').last().locator('.badge')).toHaveText('成功')
  await page.screenshot({ path: 'test-results/job-auto-retry.png', fullPage: true })
})

test('backfill failures support single-day and checked-date batch retry', async ({ page }) => {
  const dates = ['2026-11-23', '2026-11-24', '2026-11-25']
  const op = { id: '900003', type: 'BACKFILL', name: '选定日期重试测试', target: 'dws_test.daily_summary', status: 'FAILED', createdAt: '2026-11-26T10:00:00', tags: [],
    payload: { backfill: { mode: 'BATCH', batchSize: 2 }, steps: dates.map((date, index) => ({ date, partition: `p${index}`, label: `bf_${index}`, status: 'FAILED', attempt: 1, sql: 'SELECT 1', error: 'remote failure' })) },
  }
  const submissions = []
  await mockRecord(page, op)
  await page.route('**/api/operations/900003/retry', route => {
    expect(route.request().method()).toBe('POST')
    const body = route.request().postDataJSON()
    submissions.push(body.dates)
    for (const step of op.payload.steps) if (body.dates.includes(step.date)) { step.status = 'SUCCEEDED'; step.attempt++; step.error = null }
    op.status = op.payload.steps.some(step => step.status === 'FAILED') ? 'FAILED' : 'SUCCEEDED'
    op.payload.summaryStatus = op.status === 'FAILED' ? 'PARTIAL_FAILURE' : 'SUCCEEDED'
    return route.fulfill({ json: op })
  })
  await page.goto('/')
  await page.getByRole('button', { name: '运维中心' }).click()
  await page.getByRole('navigation', { name: '功能导航' }).getByRole('button', { name: '回填记录', exact: true }).click()
  const record = page.locator('main article').filter({ hasText: '选定日期重试测试' })
  await record.getByText('日期明细与完整执行日志', { exact: true }).click()
  await expect(record.getByRole('button', { name: '批量重试（0）', exact: true })).toBeDisabled()
  await record.locator('.step').first().getByRole('button', { name: '重试这一天', exact: true }).click()
  await record.getByRole('button', { name: '重载', exact: true }).click()
  await expect(record.locator('.step').first().locator('.badge')).toHaveText('成功')
  await expect(record.locator('.badge').first()).toHaveText('失败')
  await page.getByRole('combobox', { name: '执行结果', exact: true }).selectOption('FAILED')
  await expect(record).toBeVisible()
  await expect(page.getByRole('combobox', { name: '执行结果', exact: true }).getByRole('option', { name: '部分失败', exact: true })).toHaveCount(0)
  await page.getByRole('combobox', { name: '执行结果', exact: true }).selectOption('')
  await expect(record.getByRole('checkbox', { name: `选择重试 ${dates[0]}` })).toHaveCount(0)
  await record.getByRole('checkbox', { name: `选择重试 ${dates[1]}` }).check()
  await record.getByRole('checkbox', { name: `选择重试 ${dates[2]}` }).check()
  await expect(record.getByRole('button', { name: '批量重试（2）', exact: true })).toBeEnabled()
  await page.screenshot({ path: 'test-results/backfill-selected-retry.png', fullPage: true })
  await record.getByRole('button', { name: '批量重试（2）', exact: true }).click()
  await record.getByRole('button', { name: '重载', exact: true }).click()
  await expect(record.locator('.badge').first()).toHaveText('成功')
  expect(submissions).toEqual([[dates[0]], [dates[1], dates[2]]])
})

test('real demo provides visible retry controls and executes selected failures', async ({ page }) => {
  await page.goto('/')
  await page.getByRole('button', { name: '运维中心' }).click()
  await page.getByRole('navigation', { name: '功能导航' }).getByRole('button', { name: '回填记录', exact: true }).click()
  const responsePromise = page.waitForResponse(response => response.url().endsWith('/api/demo/backfill-retry-example') && response.request().method() === 'POST')
  await page.getByRole('button', { name: '创建失败重试演示', exact: true }).click()
  const created = await (await responsePromise).json()
  await expect(page.getByRole('status')).toContainText(`请求 ${created.id}`)
  const record = page.locator('main article').filter({ hasText: '回填失败重试演示' }).first()
  await expect(record.locator('p').first()).toContainText(`请求 ${created.id}`)
  await expect(record.getByRole('heading', { name: '回填失败重试演示 · 历史回填', exact: true })).toBeVisible()
  await record.getByText('日期明细与完整执行日志').click()
  await expect(record.getByRole('button', { name: '重试这一天', exact: true })).toHaveCount(2)
  await expect(record.getByRole('button', { name: '重试全部失败日期', exact: true })).toBeVisible()
  await record.getByRole('button', { name: '重试这一天', exact: true }).first().click()
  await record.getByRole('button', { name: '重载', exact: true }).click()
  await expect(record.getByRole('button', { name: '重试这一天', exact: true })).toHaveCount(1)
  await record.getByRole('button', { name: '选择本页失败日期', exact: true }).click()
  await record.getByRole('button', { name: '批量重试（1）', exact: true }).click()
  await record.getByRole('button', { name: '重载', exact: true }).click()
  await expect(record.locator('.badge').first()).toHaveText('成功', { timeout: 15000 })
  await expect(record.getByRole('button', { name: '重试这一天', exact: true })).toHaveCount(0)
})
