import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createStore } from '../server/store.js';

test('store.observeCall backfills empty caller number on idle and delayed CallLog event', () => {
  const dir = mkdtempSync(join(tmpdir(), 'phonelink-callnum-'));
  const store = createStore(join(dir, 'state.db'));
  try {
    const now = Date.now();
    // Call 1: ringing with empty number -> ended with empty number -> delayed backfill arrives
    store.observeCall('line-1', {
      state: 'ringing',
      number: '',
      at: now,
      phase: 'incoming',
      foreground: 'idle',
      subscriptionId: 1,
    });
    store.observeCall('line-1', {
      state: 'idle',
      number: '',
      at: now + 5000,
      phase: 'idle',
      foreground: 'idle',
      subscriptionId: 1,
    });
    store.observeCall('line-1', {
      state: 'idle',
      number: '+8613800138000',
      at: now + 6000,
      phase: 'idle',
      foreground: 'idle',
      subscriptionId: 1,
    });

    let calls = store.listCalls('line-1', { limit: 10 }).calls;
    assert.equal(calls.length, 1);
    assert.equal(calls[0].number, '+8613800138000');

    // Call 2: delayed backfill must NOT overwrite an already-populated number
    store.observeCall('line-1', {
      state: 'idle',
      number: '+8613900139000',
      at: now + 7000,
      phase: 'idle',
      foreground: 'idle',
      subscriptionId: 1,
    });
    calls = store.listCalls('line-1', { limit: 10 }).calls;
    assert.equal(calls[0].number, '+8613800138000');

    // Call 3: ringing empty -> idle immediately carries number
    store.observeCall('line-1', {
      state: 'ringing',
      number: '',
      at: now + 8000,
      phase: 'incoming',
      foreground: 'idle',
      subscriptionId: 1,
    });
    store.observeCall('line-1', {
      state: 'idle',
      number: '10086',
      at: now + 9000,
      phase: 'idle',
      foreground: 'idle',
      subscriptionId: 1,
    });
    calls = store.listCalls('line-1', { limit: 10 }).calls;
    assert.equal(calls.length, 2);
    assert.equal(calls[0].number, '10086');
    assert.equal(calls[1].number, '+8613800138000');
  } finally {
    store.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
