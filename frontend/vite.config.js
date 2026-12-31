import { uiLanguage } from './ui-language.js'
import { readFileSync } from 'node:fs'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [uiLanguage(), vue(), {
    name: 'inline-login-emblem',
    apply: 'build',
    // 未认证时后端只允许访问登录页，校徽及图标须随页面一起返回。
    transformIndexHtml(html, { path }) {
      if (path !== '/login.html') return html
      const emblem = readFileSync(new URL('./public/must.png', import.meta.url))
      return html.replaceAll('/must.png', 'data:image/png;base64,' + emblem.toString('base64'))
    },
  }],
  build: { rollupOptions: { input: ['index.html', 'login.html'] } },
  server: { proxy: { '/api': { target: process.env.API_PROXY_TARGET || 'http://127.0.0.1:8080' } } },
})
