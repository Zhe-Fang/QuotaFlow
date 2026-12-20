import { describe, expect, it } from 'vitest';
import { createDemoHandler } from './demoMock';

describe('demoMock interactive handler', () => {
  it('returns wallets and supports stateful top-up', async () => {
    const handler = createDemoHandler();
    const initialRes = await handler('/api/billing/wallets');
    const initial = await initialRes!.json();
    const beforeBalance = initial.data[0].redisBalanceMicroUsd;

    const topupRes = await handler('/api/billing/wallets/1/topup', {
      method: 'POST',
      body: JSON.stringify({ amountMicroUsd: 500_000 }),
    });
    const updated = await topupRes!.json();
    expect(updated.data.redisBalanceMicroUsd).toBe(beforeBalance + 500_000);
  });

  it('handles JSON chat completion, failover, rollback, and SSE streaming', async () => {
    const handler = createDemoHandler();

    const jsonRes = await handler('/v1/chat/completions', {
      method: 'POST',
      body: JSON.stringify({ model: 'gpt-6.1-sol', messages: [{ role: 'user', content: 'hello' }] }),
    });
    expect(jsonRes!.status).toBe(200);
    expect(jsonRes!.headers.get('X-QuotaFlow-Channel')).toBe('mock-primary');

    const failRes = await handler('/v1/chat/completions', {
      method: 'POST',
      body: JSON.stringify({ model: 'gpt-6.1-sol', messages: [{ role: 'user', content: '[SIMULATE_PRIMARY_FAIL] test' }] }),
    });
    expect(failRes!.status).toBe(200);
    expect(failRes!.headers.get('X-QuotaFlow-Channel')).toBe('mock-backup');

    const allFailRes = await handler('/v1/chat/completions', {
      method: 'POST',
      body: JSON.stringify({ model: 'gpt-6.1-sol', messages: [{ role: 'user', content: '[SIMULATE_ALL_FAIL] test' }] }),
    });
    expect(allFailRes!.status).toBe(502);

    const sseRes = await handler('/v1/chat/completions', {
      method: 'POST',
      body: JSON.stringify({ model: 'gpt-6.1-sol', stream: true, messages: [{ role: 'user', content: 'stream' }] }),
    });
    expect(sseRes!.status).toBe(200);
    expect(sseRes!.headers.get('Content-Type')).toContain('text/event-stream');
    const sseText = await sseRes!.text();
    expect(sseText).toContain('chat.completion.chunk');
    expect(sseText).toContain('data: [DONE]');
  });
});
