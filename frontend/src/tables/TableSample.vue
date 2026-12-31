<script setup>
import { ref, computed } from 'vue'
import { api } from '../api'
const props = defineProps({ target: String, columns: Array })
const dates = computed(() => props.columns.filter((c) => /^DATE(V2)?$/i.test(c.type)))
const date = ref(dates.value.find((c) => c.name.toLowerCase() === 'dt')?.name || '')
const mode = ref(date.value ? 'LATEST' : 'ALL'),
  start = ref(''),
  end = ref('')
const selected = ref(props.columns.slice(0, 20).map((c) => c.name))
const busy = ref(false),
  error = ref(''),
  result = ref(null)
function selectFields(all) {
  selected.value = all ? props.columns.map(f => f.name) : []
  result.value = null
}
async function run() {
  error.value = ''
  result.value = null
  if (!selected.value.length || selected.value.length > 50) {
    error.value = '请选择 1 至 50 个字段'
    return
  }
  busy.value = true
  try {
    result.value = await api('/datasets/preview', {
      method: 'POST',
      body: {
        source: props.target,
        previewFields: selected.value,
        partition: {
          column: date.value || null,
          mode: mode.value,
          start: start.value || null,
          end: end.value || null,
        },
      },
    })
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <form @submit.prevent="run" @change="result = null">
    <fieldset :disabled="busy">
      <div class="options">
        <label
          >分区字段<select v-model="date" @change="mode = date ? 'LATEST' : 'ALL'">
            <option value="">无分区</option>
            <option v-for="f in dates">{{ f.name }}</option>
          </select></label
        >
        <label v-if="date"
          >读取范围<select v-model="mode">
            <option value="LATEST">最新分区</option>
            <option value="DAY">指定日期</option>
            <option value="RANGE">日期范围</option>
            <option value="ALL">无限制</option>
          </select></label
        >
        <label v-if="['DAY', 'RANGE'].includes(mode)"
          ><span class="required-mark">日期</span><input required type="date" v-model="start"
        /></label>
        <label v-if="mode === 'RANGE'"
          ><span class="required-mark">结束日期</span><input required type="date" v-model="end" :min="start"
        /></label>
        <button class="primary">{{ busy ? '读取中…' : '预览 20 行' }}</button>
      </div>
      <details>
        <summary>预览字段 · 已选 {{ selected.length }} / {{ columns.length }}</summary>
        <div class="options">
          <button type="button" :disabled="columns.length > 50" @click="selectFields(true)">全选</button>
          <button type="button" @click="selectFields(false)">取消全选</button>
          <label v-for="f in columns"
            ><input type="checkbox" v-model="selected" :value="f.name" />{{ f.name }}</label
          >
        </div>
      </details>
    </fieldset>
  </form>
  <p v-if="error" role="alert" class="error">{{ $zh(error) }}</p>
  <template v-if="result">
    <p v-if="result.first">实际日期 {{ result.first }} {{ result.last ? '至 ' + result.last : '' }}</p>
    <div v-if="result.rows.length" class="sample">
      <table>
        <thead>
          <tr>
            <th v-for="f in result.selected">{{ f }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in result.rows">
            <td v-for="v in row">{{ v ?? 'NULL' }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-else>当前范围没有数据</p>
  </template>
</template>
<style scoped>
fieldset {
  min-width: 0;
  padding: 0;
  border: 0;
}
.options {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  align-items: end;
  margin: 14px 0;
}
input[type='checkbox'] {
  width: auto;
}
.sample {
  overflow: auto;
  max-height: 55vh;
}
summary {
  cursor: pointer;
  color: #2455a4;
  margin-bottom: 12px;
}
</style>
