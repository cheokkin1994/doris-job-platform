<script setup>
import { ref, nextTick, onUnmounted } from 'vue'
const dialog = ref(null), input = ref(''), options = ref({})
let resolve
/** 打开确认弹窗并等待用户选择；同一时间只允许一项待确认操作。 */
async function ask(value) {
  if (resolve) return false
  options.value = value; input.value = ''
  const result = new Promise(done => { resolve = done })
  await nextTick(); dialog.value.showModal()
  return result
}
/** 关闭弹窗并返回用户选择，清除待处理回调。 */
function finish(accepted) { dialog.value.close(); const done = resolve; resolve = null; done?.(accepted) }
/** 组件销毁时清理轮询或待确认回调，避免遗留异步工作。 */
onUnmounted(() => resolve?.(false))
defineExpose({ ask })
</script>

<template>
  <dialog ref="dialog" class="confirm-dialog" aria-labelledby="confirm-title" aria-describedby="confirm-description" @cancel.prevent="finish(false)">
    <form @submit.prevent="(!options.match || input === options.match) && finish(true)">
      <div class="confirm-heading"><span class="confirm-icon" :class="{ destructive: options.danger }" aria-hidden="true">{{ options.danger ? '!' : '✓' }}</span><button type="button" class="dialog-close" aria-label="关闭确认窗口" @click="finish(false)">×</button></div>
      <h2 id="confirm-title">{{ $zh(options.title) }}</h2>
      <p class="confirm-name">{{ options.name }}</p>
      <p id="confirm-description" class="confirm-description">{{ $zh(options.description) }}</p>
      <label v-if="options.match" class="confirm-field"><span class="required-mark">输入完整 Job 名称以确认</span><input aria-required="true" v-model="input" autofocus autocomplete="off" :placeholder="options.match" spellcheck="false"></label>
      <div class="confirm-footer"><button type="button" @click="finish(false)">取消</button><button :class="options.danger ? 'destructive-button' : 'primary'" :disabled="!!options.match && input !== options.match">{{ $zh(options.button || '确认') }}</button></div>
    </form>
  </dialog>
</template>

<style>
.confirm-dialog{max-width:460px;padding:28px;border:1px solid #e5e5ef;border-radius:18px;box-shadow:0 24px 90px #16133330}.confirm-dialog::backdrop{background:#16152d66;backdrop-filter:blur(3px)}.confirm-heading{display:flex;justify-content:space-between;align-items:center;margin-bottom:20px}.confirm-icon{display:grid;place-items:center;width:44px;height:44px;border-radius:13px;background:#eaf1fb;color:var(--blue);font-size:23px;font-weight:600}.confirm-icon.destructive{background:#fff0f1;color:#bb3a51}.dialog-close{border:0;background:transparent;min-height:32px;padding:0 8px;font-size:25px;color:#667085}.confirm-dialog h2{font-size:21px;letter-spacing:-.3px}.confirm-name{font-size:14px;font-weight:600;overflow-wrap:anywhere;margin:14px 0 8px}.confirm-description{color:#777e95;font-size:13px;line-height:1.85;margin:0}.confirm-field{margin-top:23px;gap:10px}.confirm-field input{background:white;padding:12px;border-radius:9px}.confirm-footer{display:flex;justify-content:flex-end;gap:10px;margin-top:28px;border-top:1px solid #edf0f6;padding-top:20px}.confirm-footer button{min-width:90px}button.destructive-button{background:#b83750;border-color:#b83750;color:white}button.destructive-button:hover{background:#a72e45;border-color:#a72e45}
</style>
