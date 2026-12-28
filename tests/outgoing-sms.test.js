import test from 'node:test';
import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import WebSocket from 'ws';
import { createApp } from '../server/index.js';
import { createStore, formatSmsResultError } from '../server/store.js';

const API_TOKEN = 'a'.repeat(64);
const HOST_TOKEN = 'b'.repeat(64);

function makeConfig(dir) {
  return {
    version: 1,
    server: { host: '127.0.0.1', port: 0 },
    admin: { username: 'admin', passwordHash: null, configured: false },
    auth: { apiToken: API_TOKEN },
    telephony: {
      stateDbPath: join(dir, 'phonelink.db'),
      requestTimeoutMs: 5000,
      maxAudioSeconds: 600,
      offlineNoticeDelayMs: 60000,
      iceServers: [],
    },
    hosts: [
      {
        id: 'demo',
        name: 'Demo Phone',
        token: HOST_TOKEN,
        profiles: [
          {
            id: 'sim1',
            label: '主卡',
            phoneNumber: '+8613800000001',
            iccid: '89000000000000000001',
            slot: 0,
          },
        ],
      },
    ],
  };
}

async function waitForConnected(app, hostId, expected = true) {
  const deadline = Date.now() + 4000;
  while (Date.now() < deadline) {
    if (app.hostManager.getHostState(hostId).connected === expected) return;
    await new Promise(r => setTimeout(r, 25));
  }
  throw new Error(`host ${hostId} did not reach connected=${expected} in time`);
}

async function waitForCondition(predicate, timeoutMs = 3000, label = 'condition') {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const val = predicate();
    if (val) return val;
    await new Promise(r => setTimeout(r, 20));
  }
  throw new Error(`Timed out waiting for ${label}`);
}

test('formatSmsResultError maps Android SmsManager codes and prioritizes explicit error', () => {
  assert.equal(formatSmsResultError(0), '托管机系统拦截或取消发送');
  assert.equal(formatSmsResultError(1), '运营商或系统发送失败(错误码1)');
  assert.equal(formatSmsResultError(2), '蜂窝射频已关闭');
  assert.equal(formatSmsResultError(3), 'PDU无效');
  assert.equal(formatSmsResultError(4), '当前无蜂窝服务');
  assert.equal(formatSmsResultError(5), '发送频率超限');
  assert.match(formatSmsResultError(99), /99/);
  assert.equal(formatSmsResultError(0, '被系统安全弹窗拒绝'), '被系统安全弹窗拒绝');
});

test('startup converges stale (>2min) sending outgoing SMS orphans to failed while preserving recent ones', () => {
  const dir = mkdtempSync(join(tmpdir(), 'phonelink-orphan-'));
  const dbPath = join(dir, 'orphan.db');
  try {
    const store1 = createStore(dbPath);
    const now = Date.now();
    const stale = store1.createOutgoingSms(
      'demo',
      {
        commandId: 'cmd-stale',
        number: '+8613900139000',
        body: 'Stale message before restart',
        date: now - 3 * 60 * 1000,
        subscriptionId: 1,
      },
      { localNumber: '+8613800000001', localIccid: '89000000000000000001', localLabel: '主卡', localProfileId: 'sim1' }
    );
    const recent = store1.createOutgoingSms(
      'demo',
      {
        commandId: 'cmd-recent',
        number: '+8613900139000',
        body: 'Fresh sending message',
        date: now - 10 * 1000,
        subscriptionId: 1,
      },
      { localNumber: '+8613800000001', localIccid: '89000000000000000001', localLabel: '主卡', localProfileId: 'sim1' }
    );
    assert.equal(stale.sendStatus, 'sending');
    assert.equal(recent.sendStatus, 'sending');
    store1.close();

    const store2 = createStore(dbPath);
    const staleAfter = store2.getSmsById('demo', stale.id);
    const recentAfter = store2.getSmsById('demo', recent.id);
    assert.equal(staleAfter.sendStatus, 'failed');
    assert.equal(staleAfter.sendError, '服务重启前未收到托管机发送回执');
    assert.equal(recentAfter.sendStatus, 'sending');
    assert.equal(recentAfter.sendError, '');

    // Verify raw data JSON was also updated
    store2.close();
    const rawDb = new DatabaseSync(dbPath);
    const rawRow = rawDb.prepare('SELECT data, send_status, send_error FROM sms WHERE host_id = ? AND id = ?').get('demo', stale.id);
    const parsedData = JSON.parse(rawRow.data);
    assert.equal(rawRow.send_status, 'failed');
    assert.equal(parsedData.sendStatus, 'failed');
    assert.equal(parsedData.sendError, '服务重启前未收到托管机发送回执');
    rawDb.close();
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('type=2 provider sync merges idempotently into outgoing SMS, upgrades sending/failed to sent, preserves delivered, and accepts native phone SMS', () => {
  const dir = mkdtempSync(join(tmpdir(), 'phonelink-out-merge-'));
  try {
    const store = createStore(join(dir, 'merge.db'));
    const t0 = 1720000000000;
    const attr = {
      localNumber: '+8613800000001',
      localIccid: '89000000000000000001',
      localLabel: '主卡',
      localProfileId: 'sim1',
    };

    // 1. Outgoing SMS in 'sending' state merges with provider type=2 row (different number formatting, 5s later)
    const out1 = store.createOutgoingSms(
      'demo',
      { commandId: 'cmd-1', number: '13900139000', body: '你好世界', date: t0, subscriptionId: 1 },
      attr
    );
    assert.equal(out1.id, 1);
    assert.equal(out1.deviceSmsId, null);
    assert.equal(out1.sendStatus, 'sending');

    const merge1 = store.upsertSms(
      'demo',
      { id: 101, number: '+86 139-0013-9000', body: '你好世界', date: t0 + 5000, type: 2, subscriptionId: 1 },
      attr
    );
    assert.equal(merge1.isNewIncoming, false);
    assert.equal(merge1.isUpdated, true);
    assert.equal(merge1.message.id, 1);
    assert.equal(merge1.message.deviceSmsId, 101);
    assert.equal(merge1.message.sendStatus, 'sent');
    assert.equal(merge1.message.sendError, '');
    assert.equal(store.listSms('demo').messages.length, 1);

    // Re-syncing provider id=101 must be strictly idempotent
    const resync1 = store.upsertSms(
      'demo',
      { id: 101, number: '+86 139-0013-9000', body: '你好世界', date: t0 + 5000, type: 2, subscriptionId: 1 },
      attr
    );
    assert.equal(resync1.isUpdated, false);
    assert.equal(resync1.message.id, 1);
    assert.equal(store.listSms('demo').messages.length, 1);

    // 2. Outgoing SMS timed out as 'failed', then user confirmed on phone ROM and provider synced type=2 within 15min -> upgrades to 'sent' and clears error
    const out2 = store.createOutgoingSms(
      'demo',
      { commandId: 'cmd-2', number: '+8613900139000', body: '延迟确认的短信', date: t0 + 60_000, subscriptionId: 1 },
      attr
    );
    const failed2 = store.markOutgoingSmsFailed('demo', 'cmd-2', '托管机超时未返回发送回执', { onlyIfSending: true });
    assert.equal(failed2.sendStatus, 'failed');

    const merge2 = store.upsertSms(
      'demo',
      { id: 102, number: '13900139000', body: '延迟确认的短信', date: t0 + 180_000, type: 2, subscriptionId: 1 },
      attr
    );
    assert.equal(merge2.isUpdated, true);
    assert.equal(merge2.message.id, out2.id);
    assert.equal(merge2.message.deviceSmsId, 102);
    assert.equal(merge2.message.sendStatus, 'sent');
    assert.equal(merge2.message.sendError, '');
    assert.equal(store.listSms('demo').messages.length, 2);

    // 3. Outgoing SMS already 'delivered' keeps 'delivered' when provider row arrives later
    const out3 = store.createOutgoingSms(
      'demo',
      { commandId: 'cmd-3', number: '10086', body: 'CXLL', date: t0 + 300_000, subscriptionId: 1 },
      attr
    );
    store.applySmsStatusReceipt('demo', { id: 'cmd-3', part: 0, parts: 1, resultCode: -1, phase: 'sent' });
    store.applySmsStatusReceipt('demo', { id: 'cmd-3', part: 0, parts: 1, resultCode: -1, deliveryStatus: 0, phase: 'delivered' });
    const merge3 = store.upsertSms(
      'demo',
      { id: 103, number: '10086', body: 'CXLL', date: t0 + 302_000, type: 2, subscriptionId: 1 },
      attr
    );
    assert.equal(merge3.message.id, out3.id);
    assert.equal(merge3.message.deviceSmsId, 103);
    assert.equal(merge3.message.sendStatus, 'delivered');
    assert.equal(store.listSms('demo').messages.length, 3);

    // 4. Native phone-sent type=2 SMS (no matching pending outgoing row) inserts normally as 'sent'
    const nativeSent = store.upsertSms(
      'demo',
      { id: 104, number: '10010', body: 'Sent directly on spare phone', date: t0 + 400_000, type: 2, subscriptionId: 1 },
      attr
    );
    assert.equal(nativeSent.isNewIncoming, false);
    assert.equal(nativeSent.isNewOutgoing, true);
    assert.equal(nativeSent.message.sendStatus, 'sent');
    assert.equal(store.listSms('demo').messages.length, 4);

    store.close();
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('E2E outgoing SMS lifecycle: immediate sending persistence, multi-part sent/delivered/failed, dispatch failure, receipt timeout, and provider dedup', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'phonelink-out-e2e-'));
  const app = createApp(makeConfig(dir), { enableWebRtc: false, smsSendTimeoutMs: 120 });
  await app.start();
  const port = app.server.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;
  const authHeaders = { Authorization: `Bearer ${API_TOKEN}`, 'Content-Type': 'application/json' };

  let sendBehavior = 'multipart2'; // 'multipart2' | 'fail_rpc' | 'timeout'
  const receivedSendCommands = [];

  const hostWs = new WebSocket(`ws://127.0.0.1:${port}/ws/host`);
  await new Promise(resolve => hostWs.once('open', resolve));
  hostWs.on('message', raw => {
    const msg = JSON.parse(raw.toString());
    if (msg.t !== 'request') return;
    if (msg.op === 'status') {
      hostWs.send(
        JSON.stringify({
          v: 2,
          t: 'result',
          id: msg.id,
          ok: true,
          data: {
            call: { state: 'idle', number: '', at: Date.now(), phase: 'idle', precise: true, foreground: 'idle' },
            subscriptions: [
              {
                id: 1,
                slot: 0,
                label: '主卡',
                active: true,
                iccid: '89000000000000000001',
                phoneNumber: '+8613800000001',
                phoneAccountId: '1',
                cellularState: 'in_service',
              },
            ],
            highestSmsId: 0,
          },
        })
      );
    } else if (msg.op === 'history') {
      hostWs.send(JSON.stringify({ v: 2, t: 'result', id: msg.id, ok: true, data: { messages: [], nextId: 0 } }));
    } else if (msg.op === 'send') {
      receivedSendCommands.push(msg);
      if (sendBehavior === 'fail_rpc') {
        hostWs.send(JSON.stringify({ v: 2, t: 'result', id: msg.id, ok: false, error: 'SIM卡忙，无法提交' }));
      } else if (sendBehavior === 'multipart2') {
        hostWs.send(JSON.stringify({ v: 2, t: 'result', id: msg.id, ok: true, data: { accepted: true, parts: 2, subscriptionId: 1 } }));
      } else {
        hostWs.send(JSON.stringify({ v: 2, t: 'result', id: msg.id, ok: true, data: { accepted: true, parts: 1, subscriptionId: 1 } }));
      }
    }
  });
  hostWs.send(JSON.stringify({ v: 2, t: 'auth', hostId: 'demo', token: HOST_TOKEN }));

  const clientEvents = [];
  const clientWs = new WebSocket(`ws://127.0.0.1:${port}/ws/client`);
  await new Promise(resolve => clientWs.once('open', resolve));
  const readyDone = new Promise(resolve => {
    clientWs.on('message', raw => {
      const msg = JSON.parse(raw.toString());
      clientEvents.push(msg);
      if (msg.t === 'ready') resolve();
    });
  });
  clientWs.send(JSON.stringify({ t: 'auth', token: API_TOKEN }));
  await readyDone;

  try {
    await waitForConnected(app, 'demo', true);

    // --- Scenario 1: Multi-part (2 parts) sending -> sent -> delivered + provider dedup ---
    sendBehavior = 'multipart2';
    const send1Res = await fetch(`${baseUrl}/api/hosts/demo/sms`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ id: 'cmd-multi-1', number: '+8613900139000', body: '这是一条两段长短信', profileId: 'sim1' }),
    }).then(r => r.json());
    assert.equal(send1Res.ok, true);

    const sms1Sending = await waitForCondition(
      () => clientEvents.find(e => e.t === 'sms' && e.message.commandId === 'cmd-multi-1' && e.message.sendStatus === 'sending'),
      1000,
      'initial sending broadcast'
    );
    assert.equal(sms1Sending.message.type, 2);
    assert.equal(sms1Sending.message.localProfileId, 'sim1');
    const sms1Id = sms1Sending.message.id;

    // Part 0 sent -> still 'sending' (needs both parts)
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms_status',
        eventId: 'st-1-0',
        data: { id: 'cmd-multi-1', part: 0, parts: 2, resultCode: -1, phase: 'sent' },
      })
    );
    // Duplicate part 0 receipt must NOT prematurely mark 'sent'
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms_status',
        eventId: 'st-1-0-dup',
        data: { id: 'cmd-multi-1', part: 0, parts: 2, resultCode: -1, phase: 'sent' },
      })
    );
    await new Promise(r => setTimeout(r, 60));
    assert.equal(app.hostManager.getSms('demo', sms1Id).sendStatus, 'sending');

    // Part 1 sent -> now transitions to 'sent'
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms_status',
        eventId: 'st-1-1',
        data: { id: 'cmd-multi-1', part: 1, parts: 2, resultCode: -1, phase: 'sent' },
      })
    );
    await waitForCondition(
      () => clientEvents.find(e => e.t === 'sms' && e.message.id === sms1Id && e.message.sendStatus === 'sent'),
      1000,
      'sent broadcast'
    );

    // Delivered for part 0 & part 1 -> transitions to 'delivered'
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms_status',
        eventId: 'dlv-1-0',
        data: { id: 'cmd-multi-1', part: 0, parts: 2, resultCode: -1, deliveryStatus: 0, phase: 'delivered' },
      })
    );
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms_status',
        eventId: 'dlv-1-1',
        data: { id: 'cmd-multi-1', part: 1, parts: 2, resultCode: -1, deliveryStatus: 0, phase: 'delivered' },
      })
    );
    await waitForCondition(
      () => clientEvents.find(e => e.t === 'sms' && e.message.id === sms1Id && e.message.sendStatus === 'delivered'),
      1000,
      'delivered broadcast'
    );

    // Provider writes type=2 to content://sms shortly after -> must merge without duplicating or downgrading
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms',
        eventId: 'prov-sent-1',
        data: { id: 501, number: '13900139000', body: '这是一条两段长短信', date: Date.now(), type: 2, subscriptionId: 1 },
      })
    );
    await new Promise(r => setTimeout(r, 60));
    const listAfter1 = await fetch(`${baseUrl}/api/hosts/demo/sms`, { headers: authHeaders }).then(r => r.json());
    assert.equal(listAfter1.messages.length, 1);
    assert.equal(listAfter1.messages[0].id, sms1Id);
    assert.equal(listAfter1.messages[0].deviceSmsId, 501);
    assert.equal(listAfter1.messages[0].sendStatus, 'delivered');

    // --- Scenario 2: Multi-part partial failure immediately marks failed with readable reason ---
    await fetch(`${baseUrl}/api/hosts/demo/sms`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ id: 'cmd-multi-fail', number: '+8613900139000', body: '第二段失败测试', profileId: 'sim1' }),
    });
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms_status',
        eventId: 'st-2-0',
        data: { id: 'cmd-multi-fail', part: 0, parts: 2, resultCode: -1, phase: 'sent' },
      })
    );
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms_status',
        eventId: 'st-2-1',
        data: { id: 'cmd-multi-fail', part: 1, parts: 2, resultCode: 4, phase: 'sent' },
      })
    );
    const failedEvent = await waitForCondition(
      () => clientEvents.find(e => e.t === 'sms' && e.message.commandId === 'cmd-multi-fail' && e.message.sendStatus === 'failed'),
      1000,
      'part failure broadcast'
    );
    assert.equal(failedEvent.message.sendError, '当前无蜂窝服务');

    // --- Scenario 2b: Explicit error field in sms_status overrides default code text ---
    sendBehavior = 'timeout';
    await fetch(`${baseUrl}/api/hosts/demo/sms`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ id: 'cmd-explicit-err', number: '+8613900139000', body: '自定义报错测试', profileId: 'sim1' }),
    });
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms_status',
        eventId: 'st-exp-0',
        data: { id: 'cmd-explicit-err', part: 0, parts: 1, resultCode: 0, phase: 'sent', error: '被系统安全弹窗拒绝' },
      })
    );
    const explicitErrEvent = await waitForCondition(
      () => clientEvents.find(e => e.t === 'sms' && e.message.commandId === 'cmd-explicit-err' && e.message.sendStatus === 'failed'),
      1000,
      'explicit error broadcast'
    );
    assert.equal(explicitErrEvent.message.sendError, '被系统安全弹窗拒绝');

    // --- Scenario 3: Host dispatch RPC throws error -> immediately persisted as failed ---
    sendBehavior = 'fail_rpc';
    const failRpcRes = await fetch(`${baseUrl}/api/hosts/demo/sms`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ id: 'cmd-rpc-fail', number: '+8613900139000', body: 'RPC报错测试', profileId: 'sim1' }),
    });
    assert.equal(failRpcRes.status, 400);
    const rpcFailEvent = await waitForCondition(
      () => clientEvents.find(e => e.t === 'sms' && e.message.commandId === 'cmd-rpc-fail' && e.message.sendStatus === 'failed'),
      1000,
      'rpc failure broadcast'
    );
    assert.equal(rpcFailEvent.message.sendError, 'SIM卡忙，无法提交');

    // --- Scenario 4: No sms_status within timeout -> auto failed; then delayed provider type=2 upgrades back to sent ---
    sendBehavior = 'timeout';
    const timeoutSendRes = await fetch(`${baseUrl}/api/hosts/demo/sms`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ id: 'cmd-timeout-1', number: '+8613900139000', body: '弹窗挂起后超时再确认', profileId: 'sim1' }),
    }).then(r => r.json());
    assert.equal(timeoutSendRes.ok, true);

    const timeoutFailEvent = await waitForCondition(
      () => clientEvents.find(e => e.t === 'sms' && e.message.commandId === 'cmd-timeout-1' && e.message.sendStatus === 'failed'),
      1500,
      'timeout failure broadcast'
    );
    assert.match(timeoutFailEvent.message.sendError, /超时未返回发送回执/);
    const timeoutSmsId = timeoutFailEvent.message.id;

    // Delayed provider write arrives after user taps allow on phone
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms',
        eventId: 'prov-timeout-recover',
        data: { id: 502, number: '13900139000', body: '弹窗挂起后超时再确认', date: Date.now(), type: 2, subscriptionId: 1 },
      })
    );
    const recoveredEvent = await waitForCondition(
      () => clientEvents.find(e => e.t === 'sms' && e.message.id === timeoutSmsId && e.message.sendStatus === 'sent'),
      1000,
      'provider recovery upgrade broadcast'
    );
    assert.equal(recoveredEvent.message.deviceSmsId, 502);
    assert.equal(recoveredEvent.message.sendError, '');

    // --- Scenario 5: Native spare-phone type=2 SMS broadcasts { t: 'sms' } without triggering incoming alert ---
    hostWs.send(
      JSON.stringify({
        v: 2,
        t: 'event',
        event: 'sms',
        eventId: 'native-phone-sent',
        data: { id: 503, number: '10086', body: '本机原生发出', date: Date.now(), type: 2, subscriptionId: 1 },
      })
    );
    const nativeEvent = await waitForCondition(
      () => clientEvents.find(e => e.t === 'sms' && e.message.body === '本机原生发出'),
      1000,
      'native type=2 broadcast'
    );
    assert.equal(nativeEvent.message.sendStatus, 'sent');

    // No incoming SMS alerts should have been emitted for any outgoing messages
    const smsAlerts = clientEvents.filter(e => e.t === 'alert' && e.kind === 'sms');
    assert.equal(smsAlerts.length, 0);

    // Final count: 6 distinct outgoing messages (no duplicates)
    const finalList = await fetch(`${baseUrl}/api/hosts/demo/sms`, { headers: authHeaders }).then(r => r.json());
    assert.equal(finalList.messages.length, 6);
  } finally {
    hostWs.close();
    clientWs.close();
    await app.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
