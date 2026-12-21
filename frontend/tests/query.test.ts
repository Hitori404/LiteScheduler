import { mount, flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import { it, expect, vi } from 'vitest'
import { useQuery } from '@/composables/useQuery'
import { formatTime } from '@/utils/time'

it('新筛选忽略慢响应，后台停止刷新，恢复失败仍显示上次成功时间', async () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-12-20T16:00:01Z'))
  const filter = ref('排队')
  let respond!: (s: string) => void
  let result = '成功'
  const visibility = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false)
  const view = mount({
    template: '<p>{{ data }}{{ error }}{{ formatTime(updatedAt) }}</p>',
    setup() {
      return { ...useQuery(async () => {
        if (filter.value === '排队') return new Promise<string>(resolve => { respond = resolve })
        if (!result) throw new Error('刷新失败')
        return result
      }, 3000, () => filter.value), formatTime }
    }
  })
  try {
    await flushPromises()
    filter.value = '完成'
    await flushPromises()
    respond('等待')
    await flushPromises()
    expect(view.text()).toBe('成功2026-12-21 00:00:01')
    visibility.mockReturnValue(true)
    document.dispatchEvent(new Event('visibilitychange'))
    result = '失败'
    await vi.advanceTimersByTimeAsync(6000)
    expect(view.text()).toBe('成功2026-12-21 00:00:01')
    result = ''
    visibility.mockReturnValue(false)
    document.dispatchEvent(new Event('visibilitychange'))
    await flushPromises()
    expect(view.text()).toBe('成功刷新失败2026-12-21 00:00:01')
    result = '失败'
    await vi.advanceTimersByTimeAsync(3000)
    expect(view.text()).toBe('失败2026-12-21 00:00:10')
  } finally {
    view.unmount()
    visibility.mockRestore()
    vi.useRealTimers()
  }
})
