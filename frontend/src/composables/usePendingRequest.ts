import { ref } from 'vue'

// 浏览器禁用会话存储时，关闭再打开同一页的对话框仍沿用原请求。
const fallback = new Map<string, string>()

export function usePendingRequest(key: string) {
  const pending = ref(fallback.get(key) ?? '')
  if (!fallback.has(key)) {
    try {
      pending.value = sessionStorage.getItem(key) ?? ''
    } catch {
      // 当前页面首次提交。
    }
  }

  function remember(value: string) {
    pending.value = value
    try {
      if (value) sessionStorage.setItem(key, value)
      else sessionStorage.removeItem(key)
      fallback.delete(key)
    } catch {
      if (value) fallback.set(key, value)
      else fallback.delete(key)
    }
  }
  return { pending, remember }
}
