<script setup>
import { ref, watch, onUnmounted } from 'vue'
import { api } from '../api'

const props = defineProps({ modelValue: String })
const emit = defineEmits(['update:modelValue'])
const query = ref(''), choices = ref([]), page = ref(1), total = ref(0)
const open = ref(false), error = ref(''), loading = ref(false)
const inputBox = ref(null), list = ref(null)
const size = 20
let timer, generation = 0

function close() {
  generation++
  clearTimeout(timer)
  open.value = false
  if (!props.modelValue) query.value = ''
}
onUnmounted(close)

async function search(number = 1) {
  const current = ++generation
  loading.value = true
  error.value = ''
  try {
    const params = new URLSearchParams({ page: number, size, search: query.value, status: 'ALL' })
    const result = await api('/browse/jobs?' + params)
    if (current !== generation) return
    choices.value = result.items
    page.value = number
    total.value = result.total
    if (list.value) list.value.scrollTop = 0
  } catch (e) {
    if (current === generation) error.value = e.message
  } finally {
    if (current === generation) loading.value = false
  }
}
function show() {
  if (open.value) return
  open.value = true
  search()
}
function input() {
  emit('update:modelValue', '')
  open.value = loading.value = true
  generation++
  clearTimeout(timer)
  timer = setTimeout(search, 250)
}
function choose(job) {
  close()
  emit('update:modelValue', job ? String(job.id) : '')
  query.value = job?.name || ''
}
function escape() {
  inputBox.value.focus()
  close()
}
watch(() => props.modelValue, value => {
  if (!value && !open.value) query.value = ''
  else if (value && !query.value) query.value = 'Job ' + value
}, { immediate: true })
</script>

<template>
  <div class="job-picker" @focusout="!$event.currentTarget.contains($event.relatedTarget) && close()"
    @keydown.esc.stop.prevent="escape">
    <label>任务
      <input ref="inputBox" v-model="query" placeholder="搜索任务名称或目标表" autocomplete="off"
        :aria-expanded="open" :aria-controls="open ? 'job-options' : undefined"
        @input="input" @focus="show" @click="show" />
    </label>
    <div v-if="open" id="job-options" class="job-popup" @mousedown.prevent>
      <div class="bar">
        <button @click="choose(null)">全部任务</button>
        <button @click="close">收起</button>
      </div>
      <div class="results" ref="list">
        <p v-if="loading" role="status">正在搜索…</p>
        <p v-else-if="error" class="error">{{ $zh(error) }}</p>
        <p v-else-if="!choices.length">没有匹配的任务</p>
        <button v-else v-for="job in choices" :key="job.id" :aria-pressed="String(job.id) === modelValue"
          @click="choose(job)">
          {{ job.name }}<small>{{ job.target }}</small>
        </button>
      </div>
      <div class="bar pagination" v-if="total > size && !error">
        <button :disabled="loading || page <= 1" @click="search(page-1)">上一页</button>
        <span>{{ page }} / {{ Math.ceil(total / size) }}</span>
        <button :disabled="loading || page*size >= total" @click="search(page+1)">下一页</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.job-picker { position: relative; min-width: 0; }
.job-popup {
  position: absolute;
  top: calc(100% + 6px);
  inset-inline: 0;
  z-index: 3;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: white;
  box-shadow: 0 8px 24px #17365d20;
  font-size: 13px;
}
.bar { display: flex; justify-content: space-between; align-items: center; padding: 4px; border-bottom: 1px solid var(--line); }
.pagination { border-top: 1px solid var(--line); border-bottom: 0; }
.results { max-height: min(280px, 40vh); overflow: auto; padding: 4px; }
button { border: 0; padding: 7px 9px; min-height: 32px; white-space: normal; }
.bar button { color: var(--blue); font-size: 12px; }
.results button { display: block; width: 100%; text-align: left; overflow-wrap: anywhere; }
.results button[aria-pressed=true], .results button:hover { color: var(--blue); background: #eaf1fb; }
small { display: block; margin-top: 3px; color: #667085; font-size: 12px; }
p { padding: 0 10px; }
</style>
