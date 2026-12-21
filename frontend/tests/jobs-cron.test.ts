import { afterEach, expect, it } from 'vitest'
import { enableAutoUnmount, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import ElementPlus from 'element-plus'
import Cron from '../src/views/jobs/Cron.vue'

enableAutoUnmount(afterEach)

it('输入六段 Cron 即时说明触发规则，清空或错误后移除旧说明', async () => {
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/cron', component: Cron }] })
  await router.push('/cron')
  const view = mount(Cron, { global: { plugins: [router, ElementPlus] } })
  const input = view.get('input[aria-label="Cron 表达式"]')
  const feedback = () => view.get('[aria-live="polite"]').text()
  for (const [value, description] of [
    ['0 * * * * *', '每分钟的第 0 秒触发'],
    ['0 */5 * * * *', '每 5 分钟的第 0 秒触发一次'],
    ['0 0 8 * * *', '每天 08:00 触发'],
    ['0 30 9 * * MON-FRI', '每周一至周五 09:30 触发'],
    ['0 0 8 * *', '当前为 5 段'],
    ['0 60 * * * *', '分字段'],
    ['0 0 0 L * ?', '保存时由服务端校验'],
    ['0 0 7,9 * * MON,WED', '周一、周三'],
    ['', '请输入 Cron 表达式'],
  ]) {
    await input.setValue(value)
    expect(feedback()).toContain(description)
    if (!value || value === '0 0 8 * *') expect(feedback()).not.toContain('触发')
  }
})
