import { test, expect } from '@playwright/test'

// Only run against an isolated demo instance. Exercise the production UI with the real H2-backed API.
test('domain configuration persists through the API', async ({ page }) => {
  test.skip(process.env.DOMAIN_H2_TEST !== '1', 'Requires isolated demo H2')
  await page.route('**/api/session', async route => {
    const response = await route.fetch()
    const session = await response.json()
    if (session.mode !== 'demo') return route.abort()
    await route.fulfill({ response, json: { ...session, mode: 'prod' } })
  })
  const click = name => page.getByRole('button', { name, exact: true }).click()
  const open = async () => {
    await page.goto('/')
    await click('指标中心')
    await click('主题域管理')
  }
  const code = 'DOM' + Date.now()
  await open()
  await click('＋ 新增主题域')
  await click('保存主题域')
  await expect(page.getByText('请填写主题域名称')).toBeVisible()
  for (const [label, value] of Object.entries({
    主题域名称: '科研' + code, 编码: code.toLowerCase(), 主责部门: '科研处', 负责人: '陈老师',
  })) await page.getByLabel(label, { exact: true }).fill(value)
  await click('保存主题域')
  const row = page.locator('tr').filter({ hasText: code })
  await expect(row).toContainText('启用')
  await row.getByText('编辑').click()
  await page.getByLabel('编码', { exact: true }).fill('1RES')
  await click('保存主题域')
  await expect(page.getByRole('alert')).toContainText('英文字母开头')
  await page.getByLabel('编码', { exact: true }).fill(code + '_new')
  await page.getByRole('combobox', { name: '状态', exact: true }).selectOption({ label: '停用' })
  await click('保存主题域')
  await expect(row).toContainText('停用')
  await open()
  await page.getByLabel('搜索主题域').fill(code + '_NEW')
  await expect(row).toContainText('停用')
  await page.getByLabel('主题域状态').selectOption({label:'启用'})
  await expect(row).toHaveCount(0)
})

test('domain search resets the page and the home page avoids loading Doris columns', async ({page}) => {
  test.skip(process.env.DOMAIN_H2_TEST !== '1', 'Requires isolated demo H2')
  const session = await (await page.request.get('/api/session')).json()
  expect(session.mode).toBe('demo')
  const calls = []
  page.on('request', request => calls.push(new URL(request.url()).pathname))
  for (let i=0; i<21; i++) {
    const result = await page.request.post('/api/metric-domains', {
      headers: { [session.csrfHeader]: session.csrfToken },
      data: {name:'分页验收'+i, code:'PAGE_'+i, dept:'科研处', owner:'李', desc:'', enabled:true},
    })
    expect(result.ok(), await result.text()).toBeTruthy()
  }
  await page.goto('/?metadata=api')
  const click = name => page.getByRole('button',{name,exact:true}).click()
  await click('指标中心')
  await click('主题域管理')
  const search = page.getByLabel('搜索主题域')
  await search.fill('分页验收')
  const rows = page.locator('.gridcard tbody tr')
  await expect(rows).toHaveCount(20)
  await click('下一页')
  await expect(rows).toHaveCount(1)
  await expect(rows).toContainText(['分页验收20'])
  await search.fill('PAGE_0')
  await expect(rows).toContainText(['分页验收0'])
  expect(calls).not.toContain('/api/tables')
  expect(calls).not.toContain('/api/metrics/catalog')
  expect(calls).not.toContain('/api/datasets')
})
