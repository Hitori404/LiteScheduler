import { fileURLToPath } from 'node:url'
import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  resolve: { alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) } },
  server: {
    host: '127.0.0.1',
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:8090',
        changeOrigin: true,
        configure(proxy) {
          proxy.on('proxyRes', response => {
            response.headers['cache-control'] = 'no-store'
          })
        }
      }
    }
  },
  test: {
    environment: 'jsdom',
    include: ['tests/**/*.{spec,test}.ts'],
    exclude: ['tests/e2e/**']
  }
})
