import { test, expect } from '@playwright/test'

async function aligned(controls) {
  const boxes = await controls.evaluateAll(nodes => nodes.map(node => {
    const { top, height } = node.getBoundingClientRect()
    return [Math.round(top), height]
  }))
  expect(boxes.length).toBeGreaterThan(1)
  for (const box of boxes) expect(box).toEqual([boxes[0][0], 40])
}

test('table filters and new table fields align, partition marker follows the mode', async ({page}) => {
  await page.route('**/api/session', route => route.fulfill({json:{mode:'prod', sampleSql:''}}))
  await page.route('**/api/table-admin?*', route => route.fulfill({json:{databases:['dws'],tables:[],total:0}}))
  await page.goto('/#tables')
  await expect(page.locator('.table-filters')).toBeVisible()
  await aligned(page.locator('.table-filters .source-control, .table-filters input[type=search]:visible, .table-filters > button'))
  await page.getByRole('button', {name:'＋ 新建表'}).click()
  const dialog = page.locator('.tm dialog.creating')
  await expect(dialog).toBeVisible()
  await aligned(dialog.locator('.settings').first().locator('.source-control, input:visible'))
  await aligned(dialog.locator('.settings').nth(1).locator('input, select'))
  const mode = dialog.getByLabel('分区方式')
  await mode.selectOption('none')
  await expect(dialog.locator('label').filter({hasText:'分区字段'}).locator('.required-mark')).toHaveCount(0)
  await mode.selectOption('daily')
  await expect(dialog.locator('label').filter({hasText:'分区字段'}).locator('.required-mark')).toHaveCount(1)
})

test('domain required markers stay red and aligned during validation', async ({page}) => {
  await page.goto('/#domains')
  await page.getByRole('button', {name:'＋ 新增主题域'}).click()
  const form = page.locator('form:has(#domain-code-hint)')
  await expect(form.locator('.required-mark')).toHaveCount(4)
  for (const label of await form.locator('label:has(input[required])').all()) {
    const marker = await label.locator('.required-mark').evaluate(el => {
      const style = getComputedStyle(el, '::before')
      return { color: style.color, content: style.content }
    })
    expect(marker.color).toBe('rgb(180, 35, 24)')
    expect(marker.content).toContain('*')
  }
  await form.getByRole('button', {name:'保存主题域'}).click()
  await aligned(form.locator('.code-fields input, .code-fields select'))
  await expect(form.locator('label:has(textarea) .required-mark')).toHaveCount(0)
})
