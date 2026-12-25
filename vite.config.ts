import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react-swc';
import path from 'path';
import fs from 'fs';

const appBuildId = process.env.CONVERT_BUILD_ID || String(Date.now());
const appVersion = process.env.CONVERT_APP_VERSION || '2.0.0';

const versionFilePlugin = {
  name: 'convert-version-file',
  apply: 'build' as const,
  closeBundle() {
    const outDir = path.resolve(__dirname, 'build');
    fs.mkdirSync(outDir, { recursive: true });
    fs.writeFileSync(
      path.join(outDir, 'version.json'),
      JSON.stringify({ version: appVersion, buildId: appBuildId, builtAt: new Date().toISOString() }),
    );
  },
};

export default defineConfig({
  plugins: [react(), versionFilePlugin],
  define: {
    __APP_VERSION__: JSON.stringify(appVersion),
    __APP_BUILD_ID__: JSON.stringify(appBuildId),
  },
  resolve: {
    extensions: ['.js', '.jsx', '.ts', '.tsx', '.json'],
    alias: {
      'vaul@1.1.2': 'vaul',
      'recharts@2.15.2': 'recharts',
      'react-resizable-panels@2.1.7': 'react-resizable-panels',
      'react-hook-form@7.55.0': 'react-hook-form',
      'react-day-picker@8.10.1': 'react-day-picker',
      'lucide-react@0.487.0': 'lucide-react',
      'input-otp@1.4.2': 'input-otp',
      'figma:asset/358c3d7b52371e48c9dc5b2ec3f5b14609eb7b5e.png': path.resolve(__dirname, './src/assets/358c3d7b52371e48c9dc5b2ec3f5b14609eb7b5e.png'),
      'figma:asset/28456c23b87e910377ba6ff1bfaf8a2b2f85670a.png': path.resolve(__dirname, './src/assets/28456c23b87e910377ba6ff1bfaf8a2b2f85670a.png'),
      'embla-carousel-react@8.6.0': 'embla-carousel-react',
      'cmdk@1.1.1': 'cmdk',
      'class-variance-authority@0.7.1': 'class-variance-authority',
      '@jsr/supabase__supabase-js@2.49.8': '@jsr/supabase__supabase-js',
      '@jsr/supabase__supabase-js@2': '@jsr/supabase__supabase-js',
      '@': path.resolve(__dirname, './src'),
    },
  },
  build: {
    target: 'esnext',
    outDir: 'build',
  },
  server: {
    port: 3000,
    open: true,
  },
});
