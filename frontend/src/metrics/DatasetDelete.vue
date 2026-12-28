<script setup>
import { ref } from 'vue'

const props = defineProps({ check: Function, remove: Function })
const dialog = ref(null)
const row = ref(null)
const busy = ref(false)
const error = ref('')
const blockers = ref([])

async function open(dataset) {
  if (busy.value) return
  row.value = dataset
  error.value = ''
  blockers.value = []
  busy.value = true
  dialog.value.showModal()
  try {
    blockers.value = await props.check(dataset)
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}

async function confirmDelete() {
  if (busy.value || error.value || blockers.value.length) return
  busy.value = true
  try {
    await props.remove(row.value)
    dialog.value.close()
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}
defineExpose({ open })
</script>

<template>
  <dialog ref="dialog" aria-labelledby="delete-dataset-title" @cancel="busy && $event.preventDefault()">
    <template v-if="row">
      <h2 id="delete-dataset-title">{{ blockers.length ? '无法删除数据集' : '删除数据集' }}</h2>
      <p><strong>{{ row.name }}</strong> · {{ row.code }}</p>
      <p>关联表 {{ row.source }}</p>
      <p v-if="error" class="alert error" role="alert">{{ $zh(error) }}</p>
      <p v-else-if="busy" role="status">正在处理…</p>
      <template v-else-if="blockers.length">
        <p>请先解除以下指标的引用。</p>
        <ul><li v-for="item in blockers" :key="item">{{ item }}</li></ul>
      </template>
      <p v-else>删除后，引用此数据集的草稿和已停用指标需重新选择数据集才能发布。历史版本保留，Doris 中的表和数据不受影响。</p>
      <div class="actions">
        <button autofocus :disabled="busy" @click="dialog.close()">{{ blockers.length || error ? '关闭' : '取消' }}</button>
        <button v-if="!error && !blockers.length" :disabled="busy" class="primary" @click="confirmDelete">确认删除</button>
      </div>
    </template>
  </dialog>
</template>

<style scoped>
dialog { width: min(460px, 92vw); padding: 24px; color: #1d2939; border: 1px solid #e2e8f0; border-radius: 12px; overflow-wrap: anywhere; }
dialog::backdrop { background: #17365d55; }
h2 { color: #17365d; margin: 0 0 18px; font-size: 18px; }
p, li { line-height: 1.65; margin: 6px 0; }
ul { max-height: 32vh; overflow: auto; padding-left: 20px; }
.actions { justify-content: flex-end; margin-top: 22px; }
</style>
