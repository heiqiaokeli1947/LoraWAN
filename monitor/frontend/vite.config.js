import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// Older mobile WebViews ignore @container. Reuse the compact styles at the
// equivalent viewport width, including those in lazy-loaded Vue components.
const mobileFallback = {
  postcssPlugin: 'mobile-viewport-fallback',
  Once(root, { postcss }) {
    root.walkAtRules('container', rule => {
      const query = rule.params.match(/\(max-width:\s*\d+px\)$/)
      if (!query || rule.params.includes('min-width')) return
      const fallback = postcss.atRule({ name: 'supports', params: 'not (container-type: inline-size)' })
      fallback.append(rule.clone({ name: 'media', params: query[0] }))
      rule.after(fallback)
    })
  }
}

export default defineConfig({
  plugins: [vue()],
  css: { postcss: { plugins: [mobileFallback] } },
  server: { proxy: { '/api': 'http://localhost:8095' } }
})
