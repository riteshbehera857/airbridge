import { defineConfig } from 'vitest/config';

export default defineConfig({
  resolve: {
    alias: {
      // Tests run in Node, so the Workers-only base class is replaced with an
      // in-memory equivalent that just stores ctx and env.
      'cloudflare:workers': new URL('./test/cloudflare-workers.mock.ts', import.meta.url).pathname,
    },
  },
  test: {
    include: ['test/**/*.test.ts'],
  },
});
