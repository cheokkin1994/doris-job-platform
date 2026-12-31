<script setup>
import { computed, ref } from 'vue'

const props = defineProps({ domains: Array, byId: Boolean })
const selected = defineModel()
const emit = defineEmits(['change'])
const dialog = ref(null)
const search = ref('')
const order = ref('created')
const keyOf = d => props.byId ? d.id : d.code
const current = computed(() => props.domains.find(d => keyOf(d) === selected.value))
const results = computed(() => {
  const term = search.value.trim().toLowerCase()
  const rows = props.domains.filter(d => d.enabled && [d.name, d.code].some(v => v.toLowerCase().includes(term)))
  if (order.value !== 'created') {
    rows.sort((a, b) => a[order.value].localeCompare(b[order.value], 'zh-CN', { numeric: true }))
  }
  return rows
})
function open() {
  search.value = ''
  dialog.value.showModal()
}
function choose(code) {
  selected.value = code
  emit('change')
  dialog.value.close()
}
</script>

<template>
  <div class="domain-picker">
    <span class="required-mark">主题域</span>
    <button type="button" class="choice source-control" aria-label="选择主题域" aria-haspopup="dialog" @click="open">
      {{ current?.name || '请选择主题域' }}
    </button>
    <dialog ref="dialog" aria-label="选择主题域">
      <div class="section-head">
        <h2>选择主题域</h2>
        <button type="button" @click="dialog.close()">取消</button>
      </div>
      <div class="tools spaced">
        <input v-model="search" autofocus type="search" aria-label="搜索主题域名称或编码" placeholder="搜索主题域名称或编码" />
        <select v-model="order" aria-label="主题域排序">
          <option value="created">按建立顺序</option>
          <option value="name">按名称排序</option>
          <option value="code">按编码排序</option>
        </select>
      </div>
      <div class="results spaced">
        <button v-for="d in results" :key="d.code" type="button" class="choice"
          :aria-pressed="selected === keyOf(d)" @click="choose(keyOf(d))">
          {{ d.name }} <span>{{ d.code }}</span>
        </button>
        <p v-if="!results.length" class="empty">没有匹配的已启用主题域</p>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.domain-picker { display: grid; gap: 6px; min-width: 0; font-size: 13px; }
dialog { width: min(480px, 94vw); padding: 20px; }
.choice { display: flex; justify-content: space-between; width: 100%; white-space: normal; overflow-wrap: anywhere; }
.domain-picker > .choice { display: block; text-align: left; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.choice span { color: #475569; }
.choice[aria-pressed=true] { background: #eaf1fb; color: #17365d; }
.tools input { flex: 1; min-width: 150px; }
.tools select { width: auto; }
.results { display: grid; gap: 6px; max-height: 45vh; overflow: auto; }
</style>
