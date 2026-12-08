import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'

// 本机和生产都通过同源 URL 调 API，令牌不会随可配置的绝对 URL 发往第三方。
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'LEDGER_')
  const target = env.LEDGER_BACKEND_ORIGIN || 'http://127.0.0.1:8217'
  return {
    base: '/workbench/',
    plugins: [vue()],
    server: {
      host: '127.0.0.1',
      port: 5173,
      strictPort: true,
      proxy: Object.fromEntries(['/v1/', '/v2/', '/review/config', '/review/exchange']
        .map(path => [path, { target, changeOrigin: true }]))
    }
  }
})
