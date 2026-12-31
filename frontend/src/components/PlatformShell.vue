<script setup>
import { traditional, toggleLanguage } from '../language'
import { computed, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue'

const props = defineProps({ view: String, titles: Object, mode: String })
const emit = defineEmits(['navigate'])
const sections = [
  { name: '工作台', pages: ['overview'], icon: 'M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z' },
  { name: '数据开发', pages: ['jobs','tables','query','custom','backfill','releases'], icon: 'M7 7l-5 5 5 5 M17 7l5 5-5 5 M14 4l-4 16' },
  { name: '运维中心', pages: ['runs','backfillRuns','schedule'], icon: 'M3 13h4l3-8 4 14 3-8 2 2h3' },
  { name: '指标中心', pages: ['catalog','metrics','domains'], icon: 'M3 3v18h18 M8 16v-5 M13 16V5 M18 16V8' },
  { name: '资产中心', pages: ['assets','datasets','lineage'], icon: 'M3 6a9 3.5 0 1 0 18 0a9 3.5 0 1 0-18 0v12a9 3.5 0 0 0 18 0V6 M3 12a9 3.5 0 0 0 18 0' },
  { name: '系统管理', pages: ['tags','audit'], icon: 'M3 6h4m4 0h10 M3 12h10m4 0h4 M3 18h4m4 0h10 M7 6a2 2 0 1 0 4 0a2 2 0 1 0-4 0 M13 12a2 2 0 1 0 4 0a2 2 0 1 0-4 0 M7 18a2 2 0 1 0 4 0a2 2 0 1 0-4 0' },
]
const tab = computed(() => ['editor','history'].includes(props.view) ? 'jobs' : props.view)
const current = computed(() => sections.find(section => section.pages.includes(tab.value)))
const recent = reactive({})
const tabs = ref(null)
watch(tab, async page => {
  recent[current.value.name] = page
  await nextTick()
  tabs.value?.querySelector('[aria-current]')?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
}, { immediate: true })

const mobile = window.matchMedia('(max-width: 720px)')
const narrow = ref(mobile.matches)
const compact = ref(false)
const drawer = ref(false)
const sidebar = ref(null)
const toggle = ref(null)
function resize() {
  narrow.value = mobile.matches
  drawer.value = false
}
onMounted(() => mobile.addEventListener('change', resize))
onUnmounted(() => mobile.removeEventListener('change', resize))
async function toggleMenu() {
  if (!narrow.value) { compact.value = !compact.value; return }
  drawer.value = !drawer.value
  await nextTick()
  if (drawer.value) sidebar.value.querySelector('.active').focus()
  else toggle.value.focus()
}
function open(section) {
  if (drawer.value) toggleMenu()
  if (current.value !== section) emit('navigate', recent[section.name] || section.pages[0])
}
</script>

<template>
  <div class="platform" :class="{ compact: compact && !narrow, expanded: drawer }" @keydown.esc="drawer && toggleMenu()">
    <div v-if="drawer" class="shade" @click="toggleMenu"></div>
    <aside id="sidebar" ref="sidebar" :inert="narrow && !drawer">
      <div class="identity">
        <img src="/must.png" alt="MUST 校徽" width="44" height="44">
        <div><strong>MUST</strong><span>数据开发平台</span></div>
        <button v-if="drawer" aria-label="关闭导航" @click="toggleMenu">×</button>
      </div>
      <nav aria-label="平台模块">
        <button v-for="section in sections" :key="section.name" :title="$zh(section.name)" :aria-label="$zh(section.name)"
          :class="{ active: current === section }" :aria-current="current === section ? 'true' : undefined" @click="open(section)">
          <svg viewBox="0 0 24 24" aria-hidden="true"><path :d="section.icon"/></svg>
          <span>{{ $zh(section.name) }}</span>
        </button>
      </nav>
    </aside>
    <div class="workspace" :inert="drawer">
      <header>
        <button ref="toggle" aria-controls="sidebar" :aria-expanded="narrow ? drawer : !compact"
          :aria-label="narrow ? '打开导航' : compact ? '展开导航' : '收起导航'" @click="toggleMenu">
          <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 5h18M3 12h18M3 19h18"/></svg>
        </button>
        <span>{{ $zh(current.name) }}</span><span class="divider">/</span><strong>{{ $zh(titles[view]) }}</strong>
        <span v-if="mode" class="environment" :class="{ prod: mode !== 'demo' }">{{ mode === 'demo' ? 'DEMO' : 'PROD' }}</span>
        <button class="language" type="button" translate="no" @click="toggleLanguage"
          :aria-label="traditional ? '切换到简体中文' : '切換到繁體中文'">
          {{ traditional ? '简体' : '繁體' }}
        </button>
      </header>
      <nav ref="tabs" aria-label="功能导航">
        <button v-for="page in current.pages" :key="page" :aria-current="tab === page ? 'page' : undefined"
          @click="emit('navigate', page)">{{ $zh(titles[page]) }}</button>
      </nav>
      <slot />
    </div>
  </div>
</template>

<style scoped>
.platform { --rail: 208px; min-height: 100vh; }
.compact { --rail: 72px; }
aside { position: fixed; inset: 0 auto 0 0; width: var(--rail); display: flex; flex-direction: column; background: white; border-right: 1px solid var(--line); z-index: 5; overflow-y: auto; }
.identity { display: flex; gap: 12px; align-items: center; padding: 20px; border-bottom: 1px solid var(--line); color: #17365d; }
.identity img { object-fit: contain; }
.identity strong { display: block; font: 750 21px/24px Arial,sans-serif; letter-spacing: 1px; }
.identity span { font-size: 13px; font-weight: 600; letter-spacing: 1px; }
button { border: none; display: flex; align-items: center; justify-content: center; color: #475569; background: transparent; }
button:hover { background: #f3f7fc; color: var(--blue); }
button:focus-visible { outline-offset: -3px; }
svg { width: 20px; height: 20px; fill: none; stroke: currentColor; stroke-width: 1.75; stroke-linecap: round; stroke-linejoin: round; }
aside nav { display: flex; flex: 1; flex-direction: column; gap: 6px; padding: 20px 12px; }
aside nav button { justify-content: flex-start; gap: 14px; padding: 0 16px; min-height: 46px; }
aside nav button:last-child { margin-top: auto; }
aside .active { color: var(--blue); background: #eaf1fb; font-weight: 600; box-shadow: inset 3px 0 var(--blue); }
.compact .identity { padding-inline: 0; justify-content: center; }
.compact .identity div, .compact aside nav span { display: none; }
.compact aside nav button { padding: 0; justify-content: center; }
.workspace { margin-left: var(--rail); }
header, .workspace nav { background: white; border-bottom: 1px solid var(--line); display: flex; align-items: center; }
header { gap: 12px; height: 62px; padding: 0 32px 0 22px; color: #667085; font-size: 13px; }
header button, .identity button { padding: 9px; }
header strong { color: #1d2939; }
.divider { color: #a9b5c5; }
header strong { margin-right: auto; }
header .language { flex: none; padding: 5px 9px; color: #2455a4; border: 1px solid #d5dfef; border-radius: 5px; font-size: 13px; }
.environment { color: var(--blue); background: #eaf1fb; border-radius: 5px; padding: 5px 10px; font: bold 11px Arial,sans-serif; letter-spacing: .6px; }
.prod { color: #16614e; background: #e5f6ef; }
.workspace nav { gap: 28px; padding: 0 32px; overflow-x: auto; }
.workspace nav button { height: 49px; padding: 0 2px; border-radius: 0; }
.workspace nav [aria-current] { color: var(--blue); font-weight: 600; box-shadow: inset 0 -3px var(--blue); }
@media(max-width: 720px) {
  .platform { --rail: 0px; }
  aside { display: none; width: min(260px, 90vw); }
  .expanded aside { display: flex; }
  .identity button { margin-left: auto; font-size: 20px; }
  .shade { position: fixed; inset: 0; z-index: 4; background: #10223b55; }
  header { height: 54px; gap: 7px; padding: 0 12px 0 4px; }
  header strong { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  header > span { white-space: nowrap; }
  .workspace nav { gap: 20px; padding: 0 14px; }
}
</style>
