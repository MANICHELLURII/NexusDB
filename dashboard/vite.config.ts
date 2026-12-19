import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

const target = process.env.NEXUS_API_ORIGIN ?? 'http://127.0.0.1:8080';
if (!/^http:\/\/127\.0\.0\.1:\d+$/.test(target)) {
  throw new Error('NEXUS_API_ORIGIN must be an HTTP loopback address with a port');
}
const proxy = Object.fromEntries(['/api', '/actuator', '/internal/admin/storage'].map(path => [path, target]));

export default defineConfig({
  plugins: [react()],
  server: { host: '127.0.0.1', strictPort: true, proxy },
  preview: { host: '127.0.0.1', strictPort: true, proxy },
  test: { include: ['src/**/*.test.ts'] },
});
