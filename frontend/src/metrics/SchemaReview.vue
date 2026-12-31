<script setup>
import { ref, computed, watch, nextTick } from 'vue'
import { scenarios, verify, compare, previewRows } from './schema.js'

const props = defineProps({ dataset: Object, scenario: String, records: Array })
const emit = defineEmits(['scenario', 'apply'])
const dialog = ref(null)
const review = ref(null)
const error = ref('')
const notice = ref('')
const result = computed(() => {
  try {
    return verify(props.dataset, props.scenario)
  } catch (e) {
    return { error: e.message }
  }
})
watch(result, () => {
  notice.value = ''
  error.value = ''
})
function inspect(mode) {
  error.value = ''
  notice.value = ''
  try {
    const d = props.dataset
    const { fields, selected } = verify(d, props.scenario)
    if (mode === 'preview') {
      review.value = { fields, rows: previewRows(d, props.scenario), selected }
    } else {
      const diff = compare(d, props.scenario, props.records)
      if (mode === 'verify' || !diff.changes.length) {
        notice.value =
          '来源可读，分区字段有效。' +
          (diff.changes.length ? '发现 ' + diff.changes.length + ' 项变更，请同步表结构。' : '表结构一致。')
        return
      }
      review.value = diff
    }
    nextTick(() => dialog.value.showModal())
  } catch (e) {
    error.value = e.message
  }
}
function apply() {
  if (review.value.blocked) return
  emit('apply', review.value.merged)
  dialog.value.close()
  notice.value = '已更新编辑中的字段配置，请保存数据集。'
}
defineExpose({ inspect })
</script>
<template>
  <div class="panel pad spaced">
    <div class="bar">
      <h2>来源检查</h2>
      <div class="actions">
        <button @click="inspect('verify')">验证来源</button>
        <button @click="inspect('preview')">数据预览</button>
        <button class="primary" @click="inspect('sync')">同步表结构</button>
      </div>
    </div>
    <div class="actions">
      <label class="scenario"
        >模拟来源
        <select :value="scenario" aria-label="模拟来源" @change="emit('scenario', $event.target.value)">
          <option v-for="(label, key) in scenarios" :value="key">{{ $zh(label) }}</option>
        </select>
      </label>
      <span class="hint">仅影响本机同一张样例表，可随时切回原始表结构</span>
    </div>
    <p v-if="result.error" class="error" role="alert">{{ result.error }}</p>
    <p v-else class="hint">
      来源 {{ result.fields.length }} 个字段　·　{{ records.length }} 个引用指标　·　分区
      {{ result.selected.join('、') }}　·　上次同步 {{ dataset.syncedAt || '首次登记' }}
    </p>
    <span v-if="notice" class="pill" role="status">{{ $zh(notice) }}</span>
    <p v-if="error && !result.error" class="error">{{ $zh(error) }}</p>
  </div>
  <dialog @close="review = null" ref="dialog" class="review" aria-labelledby="review-title">
    <template v-if="review">
      <div class="bar">
        <h2 id="review-title">{{ review.rows ? '数据预览' : '表结构变更确认' }}</h2>
        <button @click="dialog.close()">关闭</button>
      </div>
      <code>{{ dataset.source }}</code>
      <template v-if="review.rows">
        <p class="hint">分区 {{ review.selected.join('、') }}　·　最多展示 20 行样例</p>
        <div class="scroll">
          <table>
            <thead>
              <tr>
                <th v-for="f in review.fields">
                  {{ f.label }}<code>{{ f.id }}</code>
                </th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in review.rows">
                <td v-for="f in review.fields">{{ row[f.id] }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
      <template v-else>
        <p>共 {{ review.changes.length }} 项差异。已有字段保留显示名称及用途，新字段默认不开放。</p>
        <div class="scroll">
          <table>
            <thead>
              <tr>
                <th>变更</th>
                <th>字段</th>
                <th>原值</th>
                <th>来源值</th>
                <th>涉及指标</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="c in review.changes">
                <td :class="c.risk ? 'error' : ''">{{ $zh(c.kind) }}</td>
                <td>{{ c.id }}</td>
                <td>{{ c.before ?? '—' }}</td>
                <td>{{ c.after ?? '—' }}</td>
                <td class="affected">{{ c.affected.join('、') || '—' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-if="review.blocked" class="error" role="alert">
          已引用字段将被删除或类型不兼容，无法同步。请先调整引用或恢复来源表。
        </p>
        <div class="actions spaced">
          <button @click="dialog.close()">取消</button
          ><button :disabled="review.blocked" class="primary" @click="apply">确认同步</button>
        </div>
      </template>
    </template>
  </dialog>
</template>
<style scoped>
.scenario {
  display: flex;
  align-items: center;
  white-space: nowrap;
}
.review {
  max-width: 920px;
}
.affected {
  white-space: normal;
  min-width: 180px;
  line-height: 1.7;
}
</style>
