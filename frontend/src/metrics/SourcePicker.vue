<script setup>
import { computed, ref } from 'vue'

const props = defineProps({ sources: Array, disabled: Boolean })
const selected = defineModel()
const emit = defineEmits(['change'])
const dialog = ref(null)
const query = ref('')
const matches = computed(() => {
  const term = query.value.trim().toLowerCase()
  return props.sources.filter(s => s.toLowerCase().includes(term))
})
function open() {
  query.value = ''
  dialog.value.showModal()
}
function choose(source) {
  dialog.value.close()
  if (source === selected.value) return
  selected.value = source
  emit('change', source)
}
</script>

<template>
  <div class="picker">
    <span><b>*</b> 关联表</span>
    <button class="source-control" type="button" aria-label="关联表" aria-haspopup="dialog" :disabled="disabled" @click="open">
      {{ selected || '搜索库表或视图' }}{{ selected && !sources.includes(selected) ? '（不可见）' : '' }}
    </button>
    <dialog ref="dialog" aria-label="选择关联表" class="pad">
      <div class="section-head">
        <h2>选择关联表</h2>
        <button type="button" @click="dialog.close()">取消</button>
      </div>
      <input type="search" autofocus v-model="query" aria-label="搜索库名或表名" placeholder="搜索库名或表名"
        @keydown.enter.prevent="matches.length === 1 && choose(matches[0])" />
      <div class="results">
        <button v-for="s in matches" :key="s" type="button" :aria-pressed="s === selected" @click="choose(s)">{{ s }}</button>
        <p v-if="!matches.length" class="empty">没有匹配的表或视图</p>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.picker { display: grid; gap: 6px; min-width: 0; font-size: 13px; }
b { color: #b42318; }
dialog { width: min(540px, 94vw); }
input { width: 100%; margin: 12px 0; }
.results { display: grid; gap: 4px; max-height: 45vh; overflow: auto; }
.picker > button, .results button { justify-content: space-between; text-align: left; white-space: normal; overflow-wrap: anywhere; }
button[aria-pressed=true] { background: #eaf1fb; color: #17365d; }
</style>
