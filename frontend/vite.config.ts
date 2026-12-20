import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'node:path';

export default defineConfig(({ mode }) => {
  const isDemo = mode === 'demo';
  return {
    base: isDemo ? '/QuotaFlow/' : '/',
    plugins: [react()],
    build: {
      outDir: isDemo
        ? path.resolve(__dirname, 'dist-demo')
        : path.resolve(__dirname, '../quotaflow-gateway/src/main/resources/static'),
      emptyOutDir: true,
      sourcemap: false,
    },
    server: {
      proxy: {
        '/api': 'http://localhost:8080',
        '/v1': 'http://localhost:8080',
      },
    },
  };
});
