import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'

export default defineConfig({
  plugins: [react(), tailwindcss()],
  // Names this build: what the browser kept from another build is not read back (api/persistence.ts).
  define: { __BUILD_ID__: JSON.stringify(`${process.env.npm_package_version ?? '0'}-${Date.now().toString(36)}`) },
  server: {
    port: 5173,
    // ws: the watch-room socket lives under /api too
    proxy: { '/api': { target: 'http://localhost:8787', changeOrigin: true, ws: true } },
  },
  preview: { port: 4173 },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    sourcemap: false,
    chunkSizeWarningLimit: 700,
  },
})
