import { zh } from './language'
import { createApp } from 'vue'
import App from './App.vue'
import './style.css'

// 创建 Vue 应用并挂载到入口节点，加载平台主页面。
const app = createApp(App)
app.config.globalProperties.$zh = zh
app.mount('#app')
