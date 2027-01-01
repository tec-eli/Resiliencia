import type {SidebarsConfig} from '@docusaurus/plugin-content-docs';

// This runs in Node.js - Don't use client-side code here (browser APIs, JSX...)

/**
 * Creating a sidebar enables you to:
 - create an ordered group of docs
 - render a sidebar for each doc of that group
 - provide next/previous navigation

 The sidebars can be generated from the filesystem, or explicitly defined here.

 Create as many sidebars as you want.
 */
const sidebars: SidebarsConfig = {
  guidesSidebar: [
    'intro',
    'policy-composition',
    'testing-manual-clock',
    'metrics-micrometer',
    {
      type: 'category',
      label: 'Migration guides',
      collapsible: false,
      items: ['migration/beta-1-to-beta-2'],
    },
  ],
  patternsSidebar: [
    {
      type: 'category',
      label: 'Patterns',
      collapsible: false,
      items: [
        'patterns/retry',
        'patterns/timeout',
        'patterns/circuit-breaker',
        'patterns/bulkhead',
        'patterns/rate-limiter',
      ],
    },
  ],
};

export default sidebars;
