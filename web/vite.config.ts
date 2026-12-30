import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  base: '/admin/',
  plugins: [vue()],
  server: {
    proxy: {
      '/admin/api': 'http://localhost:8080',
      '/health/ready': 'http://localhost:8080',
    },
  },
})
