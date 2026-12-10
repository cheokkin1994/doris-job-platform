import { test, expect } from '@playwright/test'

test('job actions lock the row while pending and update it without a reload', async ({ page }) => {
  const job = { id: '23', name: '管理测试', status: 'RUNNING', version: 1, target: 'dws.summary', tags: [], versions: [] }
  const actions = []
  let operation
  let failures = 0
  await page.route('**/api/session', route => route.fulfill({ json: { mode: 'demo', sampleSql: '', csrfHeader: 'X-CSRF-TOKEN', csrfToken: 'test' } }))
  await page.route(/\/api\/(tags|tables|databases)$/, route => route.fulfill({ json: [] }))
  await page.route('**/api/browse/jobs?*', route => {
    const pendingAction = operation?.status === 'RUNNING' ? operation : null
    const items = job.status === 'DELETED' ? [] : [{ ...job, pendingAction }]
    return route.fulfill({ json: { items, total: items.length } })
  })
  await page.route('**/api/jobs/23/actions', route => {
    const { action } = route.request().postDataJSON()
    actions.push(action)
    operation = { id: String(actions.length), name: job.name, type: action, status: 'RUNNING' }
    return route.fulfill({ json: operation })
  })
  await page.route('**/api/browse/operation/*', route => {
    if (operation.type === 'DELETE' && failures++ === 0) return route.fulfill({ status: 503, json: { message: '暂时无法查询' } })
    return route.fulfill({ json: operation })
  })

  await page.goto('/')
  const card = page.locator('article').filter({ hasText: job.name })
  const dialog = page.getByRole('dialog')
  await card.getByRole('button', { name: '暂停', exact: true }).click()
  await dialog.getByRole('button', { name: '确认', exact: true }).click()
  await expect(card.getByText('暂停处理中')).toBeVisible()
  await expect(card.getByRole('button', { name: '暂停', exact: true })).toBeDisabled()
  await expect(card.getByRole('button', { name: '删除', exact: true })).toBeDisabled()

  // An in-flight operation is recovered from the server after a page reload.
  await page.reload()
  await expect(card.getByText('暂停处理中')).toBeVisible()
  await expect(card.getByRole('button', { name: '暂停', exact: true })).toBeDisabled()
  job.status = 'PAUSED'
  operation.status = 'SUCCEEDED'
  await expect(card.getByText('已暂停', { exact: true })).toBeVisible()
  await card.getByRole('button', { name: '恢复', exact: true }).click()
  await dialog.getByRole('button', { name: '确认', exact: true }).click()
  await expect(card.getByText('恢复处理中')).toBeVisible()
  job.status = 'RUNNING'
  operation.status = 'SUCCEEDED'
  await expect(card.getByRole('button', { name: '暂停', exact: true })).toBeEnabled()

  await card.getByRole('button', { name: '删除', exact: true }).click()
  await dialog.getByLabel('输入完整 Job 名称以确认').fill(job.name)
  await dialog.getByRole('button', { name: '确认删除', exact: true }).click()
  await expect(card.getByText('删除处理中')).toBeVisible()
  await expect(card.getByRole('button', { name: '删除', exact: true })).toBeDisabled()
  job.status = 'DELETED'
  operation.status = 'SUCCEEDED'
  await expect(card).toHaveCount(0)
  await expect(page.getByText(job.name + ' 已删除。', { exact: true })).toBeVisible()
  expect(actions).toEqual(['PAUSE', 'RESUME', 'DELETE'])
  expect(failures).toBe(2)
})
