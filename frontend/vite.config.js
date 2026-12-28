import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// The dev server runs on http://localhost:5173 - the origin allowed by the
// backend CORS configuration (CORS_ALLOWED_ORIGINS). strictPort makes a busy
// port fail loudly instead of silently moving to 5174, which CORS would block.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    strictPort: true,
  },
  preview: {
    port: 4173,
    strictPort: true,
  },
});
