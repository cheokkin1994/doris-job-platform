import { test, expect } from '@playwright/test'

test('module navigation remembers tabs and keeps job detail under development', async ({ page }) => {
  await page.goto('/')
  const button = name => page.getByRole('button', { name, exact: true })
  const current = page.getByRole('navigation', { name: '功能导航' }).locator('[aria-current]')
  await expect(page).toHaveTitle('MUST 数据开发平台')
  await expect(page.locator('main article').first()).toBeVisible()
  await expect(page.getByAltText('MUST 校徽')).toHaveJSProperty('naturalWidth', 315)
  await button('新增 Job').click()
  await expect(current).toHaveText('Job 管理')
  await button('返回列表').click()
  await button('收起导航').click()
  await expect(page.locator('.identity strong')).toBeHidden()
  await expect(page.getByAltText('MUST 校徽')).toBeVisible()
  for (const [section, tabs] of [
    ['数据开发', ['自定义任务', 'Job 管理']],
    ['指标中心', ['指标目录', '指标管理', '主题域管理']],
    ['资产中心', ['数据目录', '数据集管理', '数据血缘']],
    ['运维中心', ['任务调度']],
  ]) {
    await button(section).click()
    for (const tab of tabs) {
      await button(tab).click()
      await expect(current).toHaveText(tab)
      if (['自定义任务', '任务调度'].includes(tab)) await expect(page.locator('main')).toBeEmpty()
      else await expect(page.locator('main h1')).toContainText(tab)
    }
  }
  await button('展开导航').click()
  await button('资产中心').click()
  await expect(current).toHaveText('数据血缘')
  await button('工作台').click()
  await expect(current).toHaveText('本日概览')
  await button('系统管理').click()
  await button('操作记录').click()
  await expect(current).toHaveText('操作记录')
  await button('数据开发').click()
  await expect(current).toHaveText('Job 管理')
})

test('mobile navigation opens and closes without overflowing', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/')
  await expect(page.locator('main article').first()).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
  await page.getByLabel('打开导航').click()
  await page.getByRole('button', { name: '指标中心' }).click()
  await expect(page.locator('aside')).toBeHidden()
  await expect(page.locator('main h1')).toContainText('指标目录')
})

test('login shows emblem and allows password visibility toggle', async ({ page }) => {
  await page.goto('/login.html')
  await expect(page.getByAltText('MUST 校徽')).toHaveJSProperty('naturalWidth', 315)
  await expect(page.locator('#submit')).toBeEnabled()
  await page.getByRole('button', { name: '显示密码' }).click()
  await expect(page.locator('#password')).toHaveAttribute('type', 'text')
})

test('task popup keeps filter geometry stable and topic selectors share a centered arrow', async ({ page }) => {
  await page.goto('/?metadata=api')
  const button = name => page.getByRole('button', { name, exact: true })
  await button('运维中心').click()
  const task = page.getByPlaceholder('搜索任务名称或目标表')
  await expect(task).toBeVisible()
  const controls = page.locator('.record-filters input, .record-filters select')
  const measure = () => controls.evaluateAll(nodes => nodes.map(n => {
    const {top, height, width} = n.getBoundingClientRect()
    return [top, height, width]
  }))
  for (const width of [1440, 960, 390]) {
    await page.setViewportSize({width, height: 920})
    const before = await measure()
    expect(before.every(([,height]) => height === 40)).toBeTruthy()
    await task.click()
    await expect(button('全部任务')).toBeVisible()
    expect(await measure()).toEqual(before)
    await task.press('Escape')
    await expect(button('全部任务')).toBeHidden()
  }
  await page.setViewportSize({width:1440,height:920})
  await task.click()
  await page.locator('.record-filters').getByPlaceholder('Job 名称或目标表').click()
  await expect(button('全部任务')).toBeHidden()
  await button('指标中心').click()
  await button('指标管理').click()
  const filter = page.getByLabel('筛选主题域')
  await expect(filter).toHaveCSS('height','40px')
  await expect(filter).toHaveCSS('background-position-y','50%')
  await button('＋ 新增指标').click()
  const picker = button('选择主题域')
  await expect(picker).toHaveCSS('background-position-y','50%')
  await expect(picker).toHaveCSS('height','40px')
  await picker.click()
  await expect(page.getByLabel('主题域排序')).toHaveCSS('background-position-y','50%')
})

test('script choice persists across login and the workspace without rewriting input', async ({page}) => {
  await page.goto('/login.html')
  const language = page.locator('#language')
  await expect(page.locator('.brand small')).toHaveText('数据开发平台')
  await page.locator('[name=username]').fill('开发账号')
  await language.click()
  await expect(page.locator('.brand small')).toHaveText('數據開發平台')
  await expect(page.locator('[name=username]')).toHaveValue('开发账号')
  await expect(page.locator('#submit')).toHaveText('登入')
  await page.goto('/')
  await expect(page).toHaveTitle('MUST 數據開發平台')
  await expect(page.locator('.identity span')).toHaveText('數據開發平台')
  await expect(page.getByRole('button',{ name:'數據開發', exact:true })).toBeVisible()
  await page.getByRole('button',{ name:'SQL 查詢', exact:true }).click()
  const sql = page.locator('textarea').first()
  const query = "SELECT '简体数据开发' AS label"
  await sql.fill(query)
  await page.locator('header .language').click()
  await expect(page).toHaveTitle('MUST 数据开发平台')
  await expect(sql).toHaveValue(query)
  await expect(page.locator('html')).toHaveAttribute('lang','zh-CN')
  await page.reload()
  await expect(page.locator('.identity span')).toHaveText('数据开发平台')
})
