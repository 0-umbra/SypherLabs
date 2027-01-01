import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { apiJson, startTestCloudServer } from './helpers.mjs';

test('saved conversations enforce strict user isolation, CRUD, pagination, and idempotent import', async () => {
  const srv = await startTestCloudServer();
  try {
    const alice = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'alice_chat', password: 'PasswordAlice123!' },
    });
    const bob = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'bob_chat', password: 'PasswordBob123!' },
    });
    const aliceToken = alice.json.accessToken;
    const bobToken = bob.json.accessToken;

    // Create 3 conversations for Alice
    const cIds = [];
    for (let i = 1; i <= 3; i++) {
      const created = await apiJson(srv.baseUrl, '/v1/conversations', {
        method: 'POST',
        token: aliceToken,
        body: { title: `Thread ${i}`, activeModelId: 'claude-sonnet-4' },
      });
      assert.equal(created.status, 201);
      cIds.push(created.json.conversation.id);
      await new Promise((r) => setTimeout(r, 5));
    }

    // Upsert 5 ordered messages into Thread 3
    const batch = [];
    for (let m = 1; m <= 5; m++) {
      batch.push({
        id: `msg-${m}`,
        role: m % 2 === 1 ? 'user' : 'assistant',
        content: `Message content #${m}`,
        status: 'COMPLETED',
        statusLabel: m % 2 === 1 ? 'You' : 'claude-sonnet-4 · Completed',
        modelId: 'claude-sonnet-4',
        providerId: 'sypher-cloud',
        inputTokens: m % 2 === 0 ? 10 : null,
        outputTokens: m % 2 === 0 ? 20 : null,
        totalTokens: m % 2 === 0 ? 30 : null,
        timestampEpochMs: 1_700_000_000_000 + m * 1000,
      });
    }
    const upserted = await apiJson(srv.baseUrl, `/v1/conversations/${cIds[2]}/messages`, {
      method: 'POST',
      token: aliceToken,
      body: { messages: batch },
    });
    assert.equal(upserted.status, 200);
    assert.equal(upserted.json.messages.length, 5);

    // Paginate Alice's conversations (limit=2 -> page 1 of 2, page 2 of 1)
    const convPage1 = await apiJson(srv.baseUrl, '/v1/conversations?limit=2', { token: aliceToken });
    assert.equal(convPage1.status, 200);
    assert.equal(convPage1.json.conversations.length, 2);
    assert.equal(convPage1.json.hasMore, true);

    const convPage2 = await apiJson(
      srv.baseUrl,
      `/v1/conversations?limit=2&cursor=${encodeURIComponent(convPage1.json.nextCursor)}`,
      { token: aliceToken },
    );
    assert.equal(convPage2.status, 200);
    assert.equal(convPage2.json.conversations.length, 1);
    assert.equal(convPage2.json.hasMore, false);

    // Paginate Alice's messages (limit=2 -> latest 2 first, then older 2)
    const msgPage1 = await apiJson(srv.baseUrl, `/v1/conversations/${cIds[2]}/messages?limit=2`, {
      token: aliceToken,
    });
    assert.equal(msgPage1.status, 200);
    assert.deepEqual(
      msgPage1.json.messages.map((m) => m.id),
      ['msg-4', 'msg-5'],
    );
    assert.equal(msgPage1.json.hasMore, true);

    const msgPage2 = await apiJson(
      srv.baseUrl,
      `/v1/conversations/${cIds[2]}/messages?limit=2&cursor=${msgPage1.json.nextCursor}`,
      { token: aliceToken },
    );
    assert.equal(msgPage2.status, 200);
    assert.deepEqual(
      msgPage2.json.messages.map((m) => m.id),
      ['msg-2', 'msg-3'],
    );

    // Strict isolation: Bob sees 0 conversations and gets 404 on every operation against Alice's chat
    const bobList = await apiJson(srv.baseUrl, '/v1/conversations', { token: bobToken });
    assert.equal(bobList.json.conversations.length, 0);

    const bobRead = await apiJson(srv.baseUrl, `/v1/conversations/${cIds[2]}/messages`, { token: bobToken });
    assert.equal(bobRead.status, 404);

    const bobRename = await apiJson(srv.baseUrl, `/v1/conversations/${cIds[2]}`, {
      method: 'PATCH',
      token: bobToken,
      body: { title: 'Hijacked' },
    });
    assert.equal(bobRename.status, 404);

    const bobDelete = await apiJson(srv.baseUrl, `/v1/conversations/${cIds[2]}`, {
      method: 'DELETE',
      token: bobToken,
    });
    assert.equal(bobDelete.status, 404);

    // Alice renames & deletes cleanly
    const renamed = await apiJson(srv.baseUrl, `/v1/conversations/${cIds[0]}`, {
      method: 'PATCH',
      token: aliceToken,
      body: { title: 'Renamed Thread' },
    });
    assert.equal(renamed.status, 200);
    assert.equal(renamed.json.conversation.title, 'Renamed Thread');

    const deleted = await apiJson(srv.baseUrl, `/v1/conversations/${cIds[0]}`, {
      method: 'DELETE',
      token: aliceToken,
    });
    assert.equal(deleted.status, 200);

    // Guest-to-account import preserves order, roles, timestamps, metadata, and deduplicates retries
    const importPayload = {
      importBatchId: 'guest-batch-001',
      title: 'Guest Audit Session',
      activeModelId: 'gemini-2.5-flash',
      messages: [
        {
          id: 'g-1',
          role: 'user',
          content: 'Check migration safety',
          status: 'COMPLETED',
          statusLabel: 'You',
          modelId: 'gemini-2.5-flash',
          timestampEpochMs: 1_700_100_000_001,
        },
        {
          id: 'g-2',
          role: 'assistant',
          content: 'Migration preserves order and timestamps.',
          status: 'COMPLETED',
          statusLabel: 'gemini-2.5-flash · Completed',
          modelId: 'gemini-2.5-flash',
          inputTokens: 12,
          outputTokens: 18,
          totalTokens: 30,
          timestampEpochMs: 1_700_100_000_002,
        },
      ],
    };

    const imp1 = await apiJson(srv.baseUrl, '/v1/conversations/import', {
      method: 'POST',
      token: aliceToken,
      body: importPayload,
    });
    assert.equal(imp1.status, 201);
    assert.equal(imp1.json.deduplicated, false);
    assert.equal(imp1.json.conversation.messageCount, 2);

    // Retry same importBatchId -> zero duplicates created
    const imp2 = await apiJson(srv.baseUrl, '/v1/conversations/import', {
      method: 'POST',
      token: aliceToken,
      body: importPayload,
    });
    assert.equal(imp2.status, 200);
    assert.equal(imp2.json.deduplicated, true);
    assert.equal(imp2.json.conversation.id, imp1.json.conversation.id);

    const importedMsgs = await apiJson(
      srv.baseUrl,
      `/v1/conversations/${imp1.json.conversation.id}/messages`,
      { token: aliceToken },
    );
    assert.equal(importedMsgs.json.messages.length, 2);
    assert.equal(importedMsgs.json.messages[0].timestampEpochMs, 1_700_100_000_001);
    assert.equal(importedMsgs.json.messages[1].totalTokens, 30);
  } finally {
    await srv.close();
  }
});

test('SQLite file persistence survives server restart cleanly', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'sypher-cloud-db-'));
  const sqlitePath = path.join(dir, 'persist.sqlite');
  const secret = 'fixed-test-secret-with-more-than-thirty-two-bytes-12345';

  let srv = await startTestCloudServer({ sqlitePath, accessTokenSecret: secret });
  let convId;
  try {
    const reg = await apiJson(srv.baseUrl, '/v1/auth/register', {
      method: 'POST',
      body: { username: 'persist_user', password: 'PersistPassword!99' },
    });
    const conv = await apiJson(srv.baseUrl, '/v1/conversations', {
      method: 'POST',
      token: reg.json.accessToken,
      body: { title: 'Durable Chat' },
    });
    convId = conv.json.conversation.id;
    await apiJson(srv.baseUrl, `/v1/conversations/${convId}/messages`, {
      method: 'POST',
      token: reg.json.accessToken,
      body: {
        messages: [
          {
            id: 'p-1',
            role: 'user',
            content: 'Survive restart',
            status: 'COMPLETED',
            timestampEpochMs: 1_700_200_000_000,
          },
        ],
      },
    });
  } finally {
    await srv.close();
  }

  srv = await startTestCloudServer({ sqlitePath, accessTokenSecret: secret });
  try {
    const login = await apiJson(srv.baseUrl, '/v1/auth/login', {
      method: 'POST',
      body: { username: 'persist_user', password: 'PersistPassword!99' },
    });
    assert.equal(login.status, 200);
    const msgs = await apiJson(srv.baseUrl, `/v1/conversations/${convId}/messages`, {
      token: login.json.accessToken,
    });
    assert.equal(msgs.status, 200);
    assert.equal(msgs.json.messages.length, 1);
    assert.equal(msgs.json.messages[0].content, 'Survive restart');

    // Verify upsertMessages updates role on conflict when retrying an error turn in-place
    const upsertFailed = await apiJson(srv.baseUrl, `/v1/conversations/${convId}/messages`, {
      method: 'POST',
      token: login.json.accessToken,
      body: {
        messages: [
          {
            id: 'a-retry-1',
            role: 'error',
            content: 'Upstream temporary failure.',
            status: 'FAILED',
            statusLabel: 'model · Retry',
            retryable: true,
            timestampEpochMs: 1_700_200_000_010,
          },
        ],
      },
    });
    assert.equal(upsertFailed.status, 200);

    const upsertRetried = await apiJson(srv.baseUrl, `/v1/conversations/${convId}/messages`, {
      method: 'POST',
      token: login.json.accessToken,
      body: {
        messages: [
          {
            id: 'a-retry-1',
            role: 'assistant',
            content: 'Recovered response after retry.',
            status: 'COMPLETED',
            statusLabel: 'model · Completed',
            retryable: false,
            timestampEpochMs: 1_700_200_000_020,
          },
        ],
      },
    });
    assert.equal(upsertRetried.status, 200);
    const retriedMsg = upsertRetried.json.messages.find((m) => m.id === 'a-retry-1');
    assert.equal(retriedMsg.role, 'assistant');
    assert.equal(retriedMsg.status, 'COMPLETED');
    assert.equal(retriedMsg.content, 'Recovered response after retry.');
  } finally {
    await srv.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
