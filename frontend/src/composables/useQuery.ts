import { onMounted, onUnmounted, ref, shallowReactive, shallowRef, toValue, watch, watchEffect, type Ref } from 'vue'
import { errorText } from '@/api/http'

interface QueryStatus {
  loading: Ref<boolean>
  error: Ref<string>
  updatedAt: Ref<string>
  refresh: () => Promise<void>
}

export const activeQueries = shallowReactive(new Set<QueryStatus>())

export function useQuery<T>(load: (signal: AbortSignal) => Promise<T>, intervalMs: number | (() => number) = 0, key?: () => unknown) {
  const data = shallowRef<T>()
  const loading = ref(false)
  const error = ref('')
  const updatedAt = ref('')
  const visible = ref(!document.hidden)
  let current: AbortController | undefined
  let disposed = false

  function cancel() {
    current?.abort()
    loading.value = false
  }

  async function refresh() {
    if (disposed || !visible.value) return
    cancel()
    current = new AbortController()
    const { signal } = current
    loading.value = true
    try {
      const result = await load(signal)
      if (signal.aborted) return
      data.value = result
      error.value = ''
      updatedAt.value = new Date().toISOString()
    } catch (err) {
      if (!signal.aborted) error.value = errorText(err)
    } finally {
      if (!signal.aborted) loading.value = false
    }
  }

  function visibilityChanged() {
    visible.value = !document.hidden
    if (visible.value) void refresh()
    else cancel()
  }

  const state = { data, loading, error, updatedAt, refresh }
  onMounted(() => {
    activeQueries.add(state)
    document.addEventListener('visibilitychange', visibilityChanged)
    if (key) watch(key, () => {
      data.value = undefined
      error.value = ''
      updatedAt.value = ''
      void refresh()
    }, { deep: true })
    void refresh()
    watchEffect(onCleanup => {
      const delay = toValue(intervalMs)
      if (!visible.value || delay <= 0) return
      const timer = window.setInterval(() => {
        if (!loading.value) void refresh()
      }, delay)
      onCleanup(() => window.clearInterval(timer))
    })
  })
  onUnmounted(() => {
    disposed = true
    activeQueries.delete(state)
    document.removeEventListener('visibilitychange', visibilityChanged)
    cancel()
  })

  return state
}
