import { ref, watchEffect } from 'vue'
import words from 'virtual:ui-words'

const key = 'must.ui.language'
export const traditional = ref(false)
try { traditional.value = localStorage.getItem(key) === 'zh-Hant' } catch {}

export function zh(text) {
  if (!traditional.value || typeof text !== 'string') return text
  return text.replace(/[\u3400-\u9fff]+/g, word => words[word] ?? word)
}

export function toggleLanguage() {
  traditional.value = !traditional.value
  try { localStorage.setItem(key, traditional.value ? 'zh-Hant' : 'zh-Hans') } catch {}
}

watchEffect(() => {
  document.documentElement.lang = traditional.value ? 'zh-Hant' : 'zh-CN'
  document.title = zh('MUST 数据开发平台')
})
