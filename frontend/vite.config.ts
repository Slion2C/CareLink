import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

export default defineConfig({
  plugins: [vue()],
  css: {
    preprocessorOptions: {
      scss: {
        api: 'modern-compiler',
      },
    },
  },
  resolve: {
    alias: [
      { find: '@', replacement: fileURLToPath(new URL('./src', import.meta.url)) },
      {
        find: /^element-plus$/,
        replacement: fileURLToPath(new URL('./src/plugins/elementPlus.ts', import.meta.url)),
      },
      { find: /^echarts$/, replacement: 'echarts/core' },
    ],
  },
  server: {
    port: 5173,
    host: true,
    proxy: {
      '/api': {
        target: 'http://localhost:8082',
        changeOrigin: true,
      },
      '/internal': {
        target: 'http://localhost:8082',
        changeOrigin: true,
      },
    },
  },
  build: {
    target: 'es2020',
    cssCodeSplit: true,
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (!id.includes('node_modules')) return
          if (id.includes('element-plus') || id.includes('@element-plus')) return 'vendor-element-plus'
          if (id.includes('echarts') || id.includes('zrender')) return 'vendor-echarts'
          if (id.includes('/vue/') || id.includes('\\vue\\') || id.includes('vue-router') || id.includes('pinia') || id.includes('@vueuse')) return 'vendor-vue'
          if (id.includes('axios') || id.includes('dayjs')) return 'vendor-utils'
        },
      },
    },
  },
})
