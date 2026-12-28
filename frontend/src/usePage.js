import { ref, watch, onScopeDispose } from 'vue'
import { api } from './api'

// A late response must not replace a newer search or page.
export function usePage(path, filters, error, enabled = () => true) {
  const items = ref([]), page = ref(1), total = ref(0), loading = ref(false)
  let generation = 0, timer
  async function load(next = page.value) {
    clearTimeout(timer)
    if (!enabled()) return
    const token = ++generation
    loading.value = true
    try {
      const data = await api(path + '?' + new URLSearchParams({ ...filters(), page: next }))
      if (token !== generation) return
      const last = Math.max(1, Math.ceil(data.total / 20))
      if (next > last) return load(last)
      items.value = data.items
      total.value = data.total
      page.value = next
    } catch (e) {
      if (token === generation) error.value = e.message
    } finally {
      if (token === generation) loading.value = false
    }
  }
  watch(filters, () => {
    generation++
    clearTimeout(timer)
    loading.value = false
    if (!enabled()) return
    items.value = []
    total.value = 0
    loading.value = true
    timer = setTimeout(() => load(1), 300)
  }, { flush: 'sync' })
  onScopeDispose(() => { generation++; clearTimeout(timer) })
  return { items, page, total, load, loading }
}
