<script setup>
import { computed, ref } from 'vue'

const props = defineProps({ tags: Array })
const selected = defineModel({default: () => []})
const dialog = ref(null)
const term = ref('')
const choices = ref([])
const allowed = tag => tag.enabled && tag.scope !== 'JOB'
const names = computed(() => props.tags.filter(t => selected.value.includes(t.id)).map(t => t.name).join('、'))
const options = computed(() => props.tags.filter(t =>
  (allowed(t) || selected.value.includes(t.id)) &&
  t.name.toLowerCase().includes(term.value.trim().toLowerCase())
))
function open() {
  term.value = ''
  choices.value = [...selected.value]
  dialog.value.showModal()
}
function apply() {
  selected.value = [...choices.value]
  dialog.value.close()
}
</script>
<template>
  <div class="metric-tags">
    标签
    <button type="button" class="source-control trigger" aria-label="选择指标标签" aria-haspopup="dialog"
      :title="names" @click="open">{{ names || '选择标签（可多选）' }}</button>
    <dialog ref="dialog" class="pad" aria-label="选择指标标签">
      <div class="bar"><h2>选择指标标签</h2><button type="button" @click="dialog.close()">取消</button></div>
      <input type="search" v-model="term" autofocus aria-label="搜索指标标签" placeholder="搜索标签名称" />
      <div class="tag-options">
        <label v-for="t in options" :key="t.id">
          <input type="checkbox" v-model="choices" :value="t.id" />
          {{ t.name }}
          <small>{{ !allowed(t) ? '仅可保留原关联' : t.scope === 'METRIC' ? '指标专属' : '通用' }}</small>
        </label>
        <p v-if="!options.length" class="empty">{{ term ? '没有匹配的标签' : '暂无可用标签，请在系统管理中新增' }}</p>
      </div>
      <div class="bar">
        <button type="button" class="link" @click="choices = []">清空选择</button>
        <button type="button" class="primary" @click="apply">确定（{{ choices.length }}）</button>
      </div>
    </dialog>
  </div>
</template>
<style scoped>
.metric-tags {display:grid; gap:8px; font-size:12px; font-weight:500; line-height:18px; color:#475569; min-width:0}
.trigger {display:block; text-align:left; overflow:hidden; white-space:nowrap; text-overflow:ellipsis; height:40px}
dialog {width:min(460px,94vw)}
input[type=search] {margin:16px 0 8px}
.tag-options {max-height:45vh; overflow:auto; margin-bottom:16px}
.tag-options label {display:flex;flex-direction:row;align-items:center;gap:10px;padding:10px 4px;cursor:pointer;overflow-wrap:anywhere}
.tag-options input {width:16px;min-height:16px;flex:none}
small {margin-left:auto;color:#526784;white-space:nowrap}
</style>
