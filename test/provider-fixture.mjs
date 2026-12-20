// A deterministic OpenCode provider used only by the isolated smoke test.
// It is never installed into the user's configuration and has no real quota.
const model = {
  id: 'fixture-model', name: 'Local fixture model',
  npm: '@ai-sdk/openai-compatible',
  api: { id: 'fixture-model', url: 'https://fixture.invalid/v1', npm: '@ai-sdk/openai-compatible' },
  limit: { context: 8192, output: 1024 },
};
export default async () => ({
  config(config) {
    config.provider ??= {};
    config.provider['mobile-fixture'] = {
      name: 'Mobile test fixture', npm: '@ai-sdk/openai-compatible',
      api: 'https://fixture.invalid/v1', models: { 'fixture-model': model },
    };
  },
  auth: {
    provider: 'mobile-fixture', methods: [{ type: 'api', label: 'Test key only' }],
    loader: async () => ({
      apiKey: 'TEST_ONLY',
      async fetch(url, init) {
        const payload = JSON.parse(init.body || '{}');
        if (payload.model !== 'fixture-model') throw new Error('Unexpected routed model');
        if (payload.stream) {
          const chunks = [
            { id: 'fixture', object: 'chat.completion.chunk', model: 'fixture-model', choices: [{ index: 0, delta: { role: 'assistant', content: 'MAGPIE_PROVIDER_PLUGIN_OK' }, finish_reason: null }] },
            { id: 'fixture', object: 'chat.completion.chunk', model: 'fixture-model', choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage: { prompt_tokens: 4, completion_tokens: 3, total_tokens: 7 } },
          ];
          return new Response(chunks.map(chunk => 'data: ' + JSON.stringify(chunk) + '\n\n').join('') + 'data: [DONE]\n\n', {
            headers: { 'Content-Type': 'text/event-stream' },
          });
        }
        return Response.json({
          id: 'chatcmpl-mobile-fixture', object: 'chat.completion',
          model: 'fixture-model', created: 1,
          choices: [{ index: 0, message: { role: 'assistant', content: 'MAGPIE_PROVIDER_PLUGIN_OK' }, finish_reason: 'stop' }],
          usage: { prompt_tokens: 4, completion_tokens: 3, total_tokens: 7 },
        });
      },
    }),
  },
  provider: { id: 'mobile-fixture', models: async () => ({ 'fixture-model': model }) },
});
