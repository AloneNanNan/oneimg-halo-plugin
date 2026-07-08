import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';

export default defineConfig({
  plugins: [vue()],
  build: {
    lib: {
      entry: 'src/index.ts',
      name: 'oneimg',
      formats: ['iife'],
      fileName: () => 'main.js',
    },
    rollupOptions: {
      external: ['vue', '@halo-dev/ui-shared'],
      output: {
        globals: {
          vue: 'Vue',
          '@halo-dev/ui-shared': 'HaloUiShared',
        },
      },
    },
    outDir: 'dist',
  },
});
