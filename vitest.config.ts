import { defineConfig } from 'vitest/config';

/**
 * Frontend contract tests run headless: node by default, jsdom for the few
 * files that render components (declared per file with @vitest-environment).
 */
export default defineConfig({
  test: {
    include: ['src/**/*.test.{ts,tsx}'],
    environment: 'node',
    restoreMocks: true,
  },
});
