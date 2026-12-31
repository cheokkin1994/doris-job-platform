<script setup>
import { computed, ref } from 'vue'

const props = defineProps({ sources: Array, disabled: Boolean, database: Boolean, all: Boolean })
const label = computed(() => props.database ? '数据库' : '关联表')
const searchLabel = computed(() => props.database ? '搜索库名' : '搜索库名或表名')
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
    <span v-if="!all" class="required-mark">{{ $zh(label) }}</span>
    <button class="source-control" type="button" :aria-label="$zh(label)" aria-haspopup="dialog" :disabled="disabled" @click="open">
      {{ selected || (all ? '全部数据库' : database ? '请选择数据库' : '搜索库表或视图') }}{{ selected && !sources.includes(selected) ? '（不可见）' : '' }}
    </button>
    <dialog ref="dialog" :aria-label="'选择' + $zh(label)" class="pad">
      <div class="section-head">
        <h2>选择{{ $zh(label) }}</h2>
        <button type="button" @click="dialog.close()">取消</button>
      </div>
      <input type="search" autofocus v-model="query" :aria-label="$zh(searchLabel)" :placeholder="$zh(searchLabel)"
        @keydown.enter.prevent="matches.length === 1 && choose(matches[0])" />
      <div class="results">
        <button v-if="all && !query.trim()" type="button" :aria-pressed="!selected" @click="choose('')">全部数据库</button>
        <button v-for="s in matches" :key="s" type="button" :aria-pressed="s === selected" @click="choose(s)">{{ s }}</button>
        <p v-if="!matches.length" class="empty">没有匹配的{{ database ? '数据库' : '表或视图' }}</p>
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
