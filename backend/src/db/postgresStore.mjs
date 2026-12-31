import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const MIGRATION_001_PATH = path.resolve(__dirname, '../../migrations/001_initial_postgres.sql');
const MIGRATION_002_PATH = path.resolve(__dirname, '../../migrations/002_guest_abuse_controls_postgres.sql');

export class PostgresStore {
  constructor(databaseUrl) {
    this.databaseUrl = databaseUrl;
    this.pool = null;
  }

  async ensurePool() {
    if (this.pool) return this.pool;
    let pg;
    try {
      pg = await import('pg');
    } catch {
      throw new Error(
        'PostgreSQL DATABASE_URL is configured, but the "pg" package is not installed. Run "npm install" inside backend/.',
      );
    }
    const { Pool } = pg.default ?? pg;
    this.pool = new Pool({
      connectionString: this.databaseUrl,
      max: 10,
      idleTimeoutMillis: 30_000,
    });
    return this.pool;
  }

  async withTransaction(fn) {
    const pool = await this.ensurePool();
    const client = await pool.connect();
    try {
      await client.query('BEGIN');
      const result = await fn(client);
      await client.query('COMMIT');
      return result;
    } catch (err) {
      try {
        await client.query('ROLLBACK');
      } catch {
        // Ignore rollback failure
      }
      throw err;
    } finally {
      client.release();
    }
  }

  async migrate() {
    const pool = await this.ensurePool();
    const sql001 = fs.readFileSync(MIGRATION_001_PATH, 'utf8');
    await pool.query(sql001);
    await pool.query(
      `INSERT INTO schema_migrations (version, name, applied_at)
       VALUES (1, '001_initial_postgres', $1)
       ON CONFLICT (version) DO NOTHING`,
      [Date.now()],
    );

    const sql002 = fs.readFileSync(MIGRATION_002_PATH, 'utf8');
    await pool.query(sql002);
    await pool.query(
      `INSERT INTO schema_migrations (version, name, applied_at)
       VALUES (2, '002_guest_abuse_controls_postgres', $1)
       ON CONFLICT (version) DO NOTHING`,
      [Date.now()],
    );
  }

  async createUser({ id, username, passwordHash, now }) {
    const pool = await this.ensurePool();
    try {
      await pool.query(
        `INSERT INTO users (id, username, username_lower, password_hash, created_at)
         VALUES ($1, $2, $3, $4, $5)`,
        [id, username, username.toLowerCase(), passwordHash, now],
      );
      return { conflict: false, user: { id, username, createdAt: now } };
    } catch (err) {
      if (err?.code === '23505') {
        return { conflict: true };
      }
      throw err;
    }
  }

  async findUserByUsername(username) {
    const pool = await this.ensurePool();
    const res = await pool.query(
      `SELECT id, username, password_hash, created_at
       FROM users WHERE username_lower = $1`,
      [username.toLowerCase()],
    );
    const row = res.rows[0];
    if (!row) return null;
    return {
      id: row.id,
      username: row.username,
      passwordHash: row.password_hash,
      createdAt: Number(row.created_at),
    };
  }

  async findUserById(userId) {
    const pool = await this.ensurePool();
    const res = await pool.query(`SELECT id, username, created_at FROM users WHERE id = $1`, [userId]);
    const row = res.rows[0];
    if (!row) return null;
    return {
      id: row.id,
      username: row.username,
      createdAt: Number(row.created_at),
    };
  }

  async createGuestAndSession({
    guestId,
    installIdHash,
    networkSignalHash = null,
    sessionId,
    refreshTokenHash,
    refreshFamilyId,
    guestExpiresAt,
    sessionExpiresAt,
    now,
  }) {
    return this.withTransaction(async (client) => {
      await client.query(
        `INSERT INTO guest_sessions (id, install_id_hash, network_signal_hash, created_at, expires_at, revoked_at)
         VALUES ($1, $2, $3, $4, $5, NULL)`,
        [guestId, installIdHash, networkSignalHash, now, guestExpiresAt],
      );
      await client.query(
        `INSERT INTO auth_sessions
           (id, subject_type, user_id, guest_id, refresh_token_hash, refresh_family_id, replaced_by_session_id, created_at, expires_at, revoked_at, last_seen_at)
         VALUES ($1, 'guest', NULL, $2, $3, $4, NULL, $5, $6, NULL, $7)`,
        [sessionId, guestId, refreshTokenHash, refreshFamilyId, now, sessionExpiresAt, now],
      );
      return { guestId, sessionId, refreshFamilyId };
    });
  }

  async issueGuestSessionWithLimits({
    guestId,
    installIdHash,
    networkSignalHash,
    sessionId,
    refreshTokenHash,
    refreshFamilyId,
    guestExpiresAt,
    sessionExpiresAt,
    hourKey,
    dayKey,
    hourlyLimit,
    dailyLimit,
    now,
  }) {
    return this.withTransaction(async (client) => {
      // Insert in deterministic window_type order ('day' < 'hour') to prevent lock inversion
      await client.query(
        `INSERT INTO guest_issuance_ledger (signal_hash, window_type, window_key, issuance_count, updated_at)
         VALUES ($1, 'day', $2, 0, $3)
         ON CONFLICT (signal_hash, window_type, window_key) DO NOTHING`,
        [networkSignalHash, dayKey, now],
      );
      await client.query(
        `INSERT INTO guest_issuance_ledger (signal_hash, window_type, window_key, issuance_count, updated_at)
         VALUES ($1, 'hour', $2, 0, $3)
         ON CONFLICT (signal_hash, window_type, window_key) DO NOTHING`,
        [networkSignalHash, hourKey, now],
      );

      const res = await client.query(
        `SELECT window_type, issuance_count
         FROM guest_issuance_ledger
         WHERE signal_hash = $1
           AND ((window_type = 'day' AND window_key = $2) OR (window_type = 'hour' AND window_key = $3))
         ORDER BY window_type ASC, window_key ASC
         FOR UPDATE`,
        [networkSignalHash, dayKey, hourKey],
      );

      let dayCount = 0;
      let hourCount = 0;
      for (const row of res.rows) {
        if (row.window_type === 'day') dayCount = Number(row.issuance_count);
        if (row.window_type === 'hour') hourCount = Number(row.issuance_count);
      }

      if (dayCount >= dailyLimit) {
        return {
          allowed: false,
          reason: 'GUEST_ISSUANCE_LIMIT_EXCEEDED',
          window: 'day',
          count: dayCount,
          limit: dailyLimit,
        };
      }
      if (hourCount >= hourlyLimit) {
        return {
          allowed: false,
          reason: 'GUEST_ISSUANCE_LIMIT_EXCEEDED',
          window: 'hour',
          count: hourCount,
          limit: hourlyLimit,
        };
      }

      await client.query(
        `UPDATE guest_issuance_ledger
         SET issuance_count = issuance_count + 1, updated_at = $1
         WHERE signal_hash = $2
           AND ((window_type = 'day' AND window_key = $3) OR (window_type = 'hour' AND window_key = $4))`,
        [now, networkSignalHash, dayKey, hourKey],
      );

      await client.query(
        `DELETE FROM guest_issuance_ledger WHERE signal_hash = $1 AND updated_at < $2`,
        [networkSignalHash, now - 3 * 86_400_000],
      );

      await client.query(
        `INSERT INTO guest_sessions (id, install_id_hash, network_signal_hash, created_at, expires_at, revoked_at)
         VALUES ($1, $2, $3, $4, $5, NULL)`,
        [guestId, installIdHash, networkSignalHash, now, guestExpiresAt],
      );

      await client.query(
        `INSERT INTO auth_sessions
           (id, subject_type, user_id, guest_id, refresh_token_hash, refresh_family_id, replaced_by_session_id, created_at, expires_at, revoked_at, last_seen_at)
         VALUES ($1, 'guest', NULL, $2, $3, $4, NULL, $5, $6, NULL, $7)`,
        [sessionId, guestId, refreshTokenHash, refreshFamilyId, now, sessionExpiresAt, now],
      );

      return { allowed: true, guestId, sessionId, refreshFamilyId };
    });
  }

  async createUserSession({ userId, sessionId, refreshTokenHash, refreshFamilyId, expiresAt, now }) {
    const pool = await this.ensurePool();
    await pool.query(
      `INSERT INTO auth_sessions
         (id, subject_type, user_id, guest_id, refresh_token_hash, refresh_family_id, replaced_by_session_id, created_at, expires_at, revoked_at, last_seen_at)
       VALUES ($1, 'user', $2, NULL, $3, $4, NULL, $5, $6, NULL, $7)`,
      [sessionId, userId, refreshTokenHash, refreshFamilyId, now, expiresAt, now],
    );
    return { sessionId, refreshFamilyId };
  }

  async getSessionById(sessionId) {
    const pool = await this.ensurePool();
    const res = await pool.query(
      `SELECT s.id, s.subject_type, s.user_id, s.guest_id, s.refresh_family_id,
              s.created_at, s.expires_at, s.revoked_at, u.username,
              g.revoked_at AS guest_revoked_at, g.expires_at AS guest_expires_at,
              g.network_signal_hash AS guest_network_signal_hash
       FROM auth_sessions s
       LEFT JOIN users u ON u.id = s.user_id
       LEFT JOIN guest_sessions g ON g.id = s.guest_id
       WHERE s.id = $1`,
      [sessionId],
    );
    const row = res.rows[0];
    if (!row) return null;
    return {
      id: row.id,
      subjectType: row.subject_type,
      userId: row.user_id ?? null,
      guestId: row.guest_id ?? null,
      username: row.username ?? null,
      refreshFamilyId: row.refresh_family_id,
      createdAt: Number(row.created_at),
      expiresAt: Number(row.expires_at),
      revokedAt: row.revoked_at != null ? Number(row.revoked_at) : null,
      guestRevokedAt: row.guest_revoked_at != null ? Number(row.guest_revoked_at) : null,
      guestExpiresAt: row.guest_expires_at != null ? Number(row.guest_expires_at) : null,
      guestNetworkSignalHash: row.guest_network_signal_hash ?? null,
    };
  }

  async rotateRefreshSession({
    refreshTokenHash,
    nextSessionId,
    nextRefreshTokenHash,
    userExpiresAt,
    guestExpiresAt,
    nextExpiresAt,
    now,
  }) {
    return this.withTransaction(async (client) => {
      const res = await client.query(
        `SELECT s.*, u.username,
                g.revoked_at AS guest_revoked_at,
                g.expires_at AS guest_expires_at
         FROM auth_sessions s
         LEFT JOIN users u ON u.id = s.user_id
         LEFT JOIN guest_sessions g ON g.id = s.guest_id
         WHERE s.refresh_token_hash = $1
         FOR UPDATE OF s`,
        [refreshTokenHash],
      );
      const current = res.rows[0];
      if (!current) return { outcome: 'NOT_FOUND' };

      if (
        current.revoked_at !== null ||
        (current.subject_type === 'guest' && current.guest_revoked_at !== null)
      ) {
        await client.query(
          `UPDATE auth_sessions SET revoked_at = $1
           WHERE refresh_family_id = $2 AND revoked_at IS NULL`,
          [now, current.refresh_family_id],
        );
        if (current.guest_id) {
          await client.query(
            `UPDATE guest_sessions SET revoked_at = $1 WHERE id = $2 AND revoked_at IS NULL`,
            [now, current.guest_id],
          );
        }
        return { outcome: 'REUSE_REVOKED' };
      }

      if (
        Number(current.expires_at) <= now ||
        (current.subject_type === 'guest' &&
          current.guest_expires_at !== null &&
          Number(current.guest_expires_at) <= now)
      ) {
        await client.query(`UPDATE auth_sessions SET revoked_at = $1 WHERE id = $2`, [now, current.id]);
        return { outcome: 'EXPIRED' };
      }

      const resolvedExpiresAt =
        current.subject_type === 'user'
          ? (userExpiresAt ?? nextExpiresAt)
          : (guestExpiresAt ?? nextExpiresAt);

      await client.query(
        `UPDATE auth_sessions
         SET revoked_at = $1, replaced_by_session_id = $2, last_seen_at = $3
         WHERE id = $4`,
        [now, nextSessionId, now, current.id],
      );

      await client.query(
        `INSERT INTO auth_sessions
           (id, subject_type, user_id, guest_id, refresh_token_hash, refresh_family_id, replaced_by_session_id, created_at, expires_at, revoked_at, last_seen_at)
         VALUES ($1, $2, $3, $4, $5, $6, NULL, $7, $8, NULL, $9)`,
        [
          nextSessionId,
          current.subject_type,
          current.user_id,
          current.guest_id,
          nextRefreshTokenHash,
          current.refresh_family_id,
          now,
          resolvedExpiresAt,
          now,
        ],
      );

      if (current.subject_type === 'guest' && current.guest_id) {
        await client.query(
          `UPDATE guest_sessions SET expires_at = $1 WHERE id = $2`,
          [resolvedExpiresAt, current.guest_id],
        );
      }

      return {
        outcome: 'ROTATED',
        session: {
          id: nextSessionId,
          subjectType: current.subject_type,
          userId: current.user_id ?? null,
          guestId: current.guest_id ?? null,
          username: current.username ?? null,
          refreshFamilyId: current.refresh_family_id,
          expiresAt: resolvedExpiresAt,
        },
      };
    });
  }

  async revokeSessionFamily(familyId, now) {
    await this.withTransaction(async (client) => {
      await client.query(
        `UPDATE auth_sessions SET revoked_at = $1
         WHERE refresh_family_id = $2 AND revoked_at IS NULL`,
        [now, familyId],
      );
      await client.query(
        `UPDATE guest_sessions SET revoked_at = $1
         WHERE revoked_at IS NULL
           AND id IN (
             SELECT DISTINCT guest_id
             FROM auth_sessions
             WHERE refresh_family_id = $2 AND guest_id IS NOT NULL
           )`,
        [now, familyId],
      );
    });
  }

  async createConversation({ id, userId, title, activeModelId, importBatchId = null, now }) {
    const pool = await this.ensurePool();
    await pool.query(
      `INSERT INTO conversations (id, user_id, title, active_model_id, import_batch_id, created_at, updated_at)
       VALUES ($1, $2, $3, $4, $5, $6, $7)`,
      [id, userId, title, activeModelId ?? null, importBatchId, now, now],
    );
    return this.getConversationForUser({ conversationId: id, userId });
  }

  async getConversationForUser({ conversationId, userId }) {
    const pool = await this.ensurePool();
    const res = await pool.query(
      `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
              (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
              (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
       FROM conversations c
       WHERE c.id = $1 AND c.user_id = $2`,
      [conversationId, userId],
    );
    return res.rows[0] ? mapConversationRow(res.rows[0]) : null;
  }

  async listConversations({ userId, limit = 20, cursorUpdatedAt = null, cursorId = null }) {
    const pool = await this.ensurePool();
    const safeLimit = Math.min(Math.max(1, limit), 50);
    const res =
      cursorUpdatedAt != null && cursorId != null
        ? await pool.query(
            `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
                    (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
                    (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
             FROM conversations c
             WHERE c.user_id = $1 AND (c.updated_at < $2 OR (c.updated_at = $2 AND c.id < $3))
             ORDER BY c.updated_at DESC, c.id DESC
             LIMIT $4`,
            [userId, cursorUpdatedAt, cursorId, safeLimit + 1],
          )
        : await pool.query(
            `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
                    (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
                    (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
             FROM conversations c
             WHERE c.user_id = $1
             ORDER BY c.updated_at DESC, c.id DESC
             LIMIT $2`,
            [userId, safeLimit + 1],
          );

    const hasMore = res.rows.length > safeLimit;
    const items = res.rows.slice(0, safeLimit).map(mapConversationRow);
    const tail = items[items.length - 1] ?? null;
    return {
      conversations: items,
      hasMore,
      nextCursor: hasMore && tail ? `${tail.updatedAtEpochMs}:${tail.id}` : null,
    };
  }

  async renameConversationForUser({ conversationId, userId, title, now }) {
    const pool = await this.ensurePool();
    const res = await pool.query(
      `UPDATE conversations SET title = $1, updated_at = $2
       WHERE id = $3 AND user_id = $4`,
      [title, now, conversationId, userId],
    );
    if (res.rowCount === 0) return null;
    return this.getConversationForUser({ conversationId, userId });
  }

  async deleteConversationForUser({ conversationId, userId }) {
    const pool = await this.ensurePool();
    const res = await pool.query(
      `DELETE FROM conversations WHERE id = $1 AND user_id = $2`,
      [conversationId, userId],
    );
    return (res.rowCount ?? 0) > 0;
  }

  async listMessagesForConversation({ conversationId, userId, limit = 50, beforeSeq = null }) {
    const conv = await this.getConversationForUser({ conversationId, userId });
    if (!conv) return null;

    const pool = await this.ensurePool();
    const safeLimit = Math.min(Math.max(1, limit), 100);
    const res =
      beforeSeq != null
        ? await pool.query(
            `SELECT * FROM messages
             WHERE conversation_id = $1 AND user_id = $2 AND seq < $3
             ORDER BY seq DESC
             LIMIT $4`,
            [conversationId, userId, beforeSeq, safeLimit + 1],
          )
        : await pool.query(
            `SELECT * FROM messages
             WHERE conversation_id = $1 AND user_id = $2
             ORDER BY seq DESC
             LIMIT $3`,
            [conversationId, userId, safeLimit + 1],
          );

    const hasMore = res.rows.length > safeLimit;
    const chronological = res.rows.slice(0, safeLimit).reverse().map(mapMessageRow);
    const earliestSeq = chronological.length > 0 ? chronological[0].seq : null;

    return {
      conversation: conv,
      messages: chronological,
      hasMore,
      nextCursor: hasMore && earliestSeq != null ? String(earliestSeq) : null,
    };
  }

  async upsertMessages({ conversationId, userId, messages, activeModelId = null, now }) {
    return this.withTransaction(async (client) => {
      const conv = await client.query(
        `SELECT id FROM conversations WHERE id = $1 AND user_id = $2 FOR UPDATE`,
        [conversationId, userId],
      );
      if (conv.rows.length === 0) return null;

      const maxRes = await client.query(
        `SELECT COALESCE(MAX(seq), 0) AS max_seq FROM messages WHERE conversation_id = $1`,
        [conversationId],
      );
      let nextSeq = Number(maxRes.rows[0]?.max_seq ?? 0) + 1;

      for (const msg of messages) {
        const existing = await client.query(
          `SELECT seq FROM messages WHERE conversation_id = $1 AND client_message_id = $2`,
          [conversationId, msg.clientMessageId],
        );
        const assignedSeq = existing.rows[0] ? Number(existing.rows[0].seq) : nextSeq++;

        await client.query(
          `INSERT INTO messages (
             id, conversation_id, user_id, client_message_id, seq, role, content, status, status_label,
             model_id, provider_id, error_detail, retryable, input_tokens, output_tokens, total_tokens, created_at
           ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17)
           ON CONFLICT(conversation_id, client_message_id) DO UPDATE SET
             content = EXCLUDED.content,
             status = EXCLUDED.status,
             status_label = EXCLUDED.status_label,
             model_id = EXCLUDED.model_id,
             provider_id = EXCLUDED.provider_id,
             error_detail = EXCLUDED.error_detail,
             retryable = EXCLUDED.retryable,
             input_tokens = EXCLUDED.input_tokens,
             output_tokens = EXCLUDED.output_tokens,
             total_tokens = EXCLUDED.total_tokens`,
          [
            crypto.randomUUID(),
            conversationId,
            userId,
            msg.clientMessageId,
            assignedSeq,
            msg.role,
            msg.content,
            msg.status,
            msg.statusLabel,
            msg.modelId,
            msg.providerId,
            msg.errorDetail,
            Boolean(msg.retryable),
            msg.inputTokens,
            msg.outputTokens,
            msg.totalTokens,
            msg.createdAt,
          ],
        );
      }

      await client.query(
        `UPDATE conversations
         SET updated_at = $1, active_model_id = COALESCE($2, active_model_id)
         WHERE id = $3 AND user_id = $4`,
        [now, activeModelId, conversationId, userId],
      );

      const saved = await client.query(
        `SELECT * FROM messages WHERE conversation_id = $1 AND user_id = $2 ORDER BY seq ASC`,
        [conversationId, userId],
      );
      return saved.rows.map(mapMessageRow);
    });
  }

  async importConversation({ userId, importBatchId, title, activeModelId, messages, now }) {
    return this.withTransaction(async (client) => {
      if (importBatchId) {
        const existing = await client.query(
          `SELECT id FROM conversations WHERE user_id = $1 AND import_batch_id = $2`,
          [userId, importBatchId],
        );
        if (existing.rows[0]) {
          const conv = await client.query(
            `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
                    (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
                    (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
             FROM conversations c WHERE c.id = $1 AND c.user_id = $2`,
            [existing.rows[0].id, userId],
          );
          return {
            deduplicated: true,
            conversation: mapConversationRow(conv.rows[0]),
          };
        }
      }

      const conversationId = crypto.randomUUID();
      await client.query(
        `INSERT INTO conversations (id, user_id, title, active_model_id, import_batch_id, created_at, updated_at)
         VALUES ($1, $2, $3, $4, $5, $6, $7)`,
        [conversationId, userId, title, activeModelId ?? null, importBatchId ?? null, now, now],
      );

      let seq = 1;
      for (const msg of messages) {
        await client.query(
          `INSERT INTO messages (
             id, conversation_id, user_id, client_message_id, seq, role, content, status, status_label,
             model_id, provider_id, error_detail, retryable, input_tokens, output_tokens, total_tokens, created_at
           ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17)
           ON CONFLICT(conversation_id, client_message_id) DO NOTHING`,
          [
            crypto.randomUUID(),
            conversationId,
            userId,
            msg.clientMessageId,
            seq++,
            msg.role,
            msg.content,
            msg.status,
            msg.statusLabel,
            msg.modelId,
            msg.providerId,
            msg.errorDetail,
            Boolean(msg.retryable),
            msg.inputTokens,
            msg.outputTokens,
            msg.totalTokens,
            msg.createdAt,
          ],
        );
      }

      const convRow = await client.query(
        `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
                (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
                (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
         FROM conversations c WHERE c.id = $1 AND c.user_id = $2`,
        [conversationId, userId],
      );
      return {
        deduplicated: false,
        conversation: mapConversationRow(convRow.rows[0]),
      };
    });
  }

  async getDailyUsage({ subjectKey, dayUtc }) {
    const pool = await this.ensurePool();
    const res = await pool.query(
      `SELECT requests_count, tokens_count FROM daily_usage_ledger WHERE subject_key = $1 AND day_utc = $2`,
      [subjectKey, dayUtc],
    );
    const row = res.rows[0];
    return {
      requestsCount: Number(row?.requests_count ?? 0),
      tokensCount: Number(row?.tokens_count ?? 0),
    };
  }

  async reserveDailyRequest({
    subjectKey,
    secondarySubject = null,
    dayUtc,
    requestLimit,
    tokenLimit,
    now,
  }) {
    return this.withTransaction(async (client) => {
      const targets = [
        { key: subjectKey, requestLimit, tokenLimit, scope: 'session' },
      ];
      if (secondarySubject && secondarySubject.subjectKey && secondarySubject.subjectKey !== subjectKey) {
        targets.push({
          key: secondarySubject.subjectKey,
          requestLimit: secondarySubject.requestLimit,
          tokenLimit: secondarySubject.tokenLimit,
          scope: 'network',
        });
      }

      const keysSorted = targets.map((t) => t.key).sort();
      for (const key of keysSorted) {
        await client.query(
          `INSERT INTO daily_usage_ledger (subject_key, day_utc, requests_count, tokens_count, updated_at)
           VALUES ($1, $2, 0, 0, $3)
           ON CONFLICT (subject_key, day_utc) DO NOTHING`,
          [key, dayUtc, now],
        );
      }

      const res = await client.query(
        `SELECT subject_key, requests_count, tokens_count
         FROM daily_usage_ledger
         WHERE subject_key = ANY($1::text[]) AND day_utc = $2
         ORDER BY subject_key ASC
         FOR UPDATE`,
        [keysSorted, dayUtc],
      );
      const byKey = new Map(res.rows.map((r) => [r.subject_key, r]));
      for (const target of targets) {
        const row = byKey.get(target.key);
        target.requestsCount = Number(row?.requests_count ?? 0);
        target.tokensCount = Number(row?.tokens_count ?? 0);
      }

      for (const target of targets) {
        if (target.requestsCount >= target.requestLimit) {
          return {
            allowed: false,
            reason:
              target.scope === 'network'
                ? 'GUEST_NETWORK_QUOTA_EXCEEDED'
                : 'DAILY_REQUEST_QUOTA_EXCEEDED',
            scope: target.scope,
            requestsCount: targets[0].requestsCount,
            tokensCount: targets[0].tokensCount,
          };
        }
        if (target.tokensCount >= target.tokenLimit) {
          return {
            allowed: false,
            reason:
              target.scope === 'network'
                ? 'GUEST_NETWORK_TOKEN_QUOTA_EXCEEDED'
                : 'DAILY_TOKEN_QUOTA_EXCEEDED',
            scope: target.scope,
            requestsCount: targets[0].requestsCount,
            tokensCount: targets[0].tokensCount,
          };
        }
      }

      for (const key of keysSorted) {
        await client.query(
          `UPDATE daily_usage_ledger SET requests_count = requests_count + 1, updated_at = $1
           WHERE subject_key = $2 AND day_utc = $3`,
          [now, key, dayUtc],
        );
      }

      return {
        allowed: true,
        requestsCount: targets[0].requestsCount + 1,
        tokensCount: targets[0].tokensCount,
      };
    });
  }

  async addDailyTokens({ subjectKey, secondarySubjectKey = null, dayUtc, tokensDelta, now }) {
    if (!Number.isFinite(tokensDelta) || tokensDelta <= 0) return;
    const delta = Math.trunc(tokensDelta);
    const keys = [subjectKey];
    if (secondarySubjectKey && secondarySubjectKey !== subjectKey) {
      keys.push(secondarySubjectKey);
    }
    const keysSorted = [...keys].sort();
    await this.withTransaction(async (client) => {
      for (const key of keysSorted) {
        await client.query(
          `INSERT INTO daily_usage_ledger (subject_key, day_utc, requests_count, tokens_count, updated_at)
           VALUES ($1, $2, 0, $3, $4)
           ON CONFLICT (subject_key, day_utc) DO UPDATE SET
             tokens_count = daily_usage_ledger.tokens_count + EXCLUDED.tokens_count,
             updated_at = EXCLUDED.updated_at`,
          [key, dayUtc, delta, now],
        );
      }
    });
  }

  async refundDailyRequest({ subjectKey, secondarySubjectKey = null, dayUtc, now }) {
    const keys = [subjectKey];
    if (secondarySubjectKey && secondarySubjectKey !== subjectKey) {
      keys.push(secondarySubjectKey);
    }
    const keysSorted = [...keys].sort();
    await this.withTransaction(async (client) => {
      for (const key of keysSorted) {
        await client.query(
          `UPDATE daily_usage_ledger
           SET requests_count = GREATEST(0, requests_count - 1), updated_at = $1
           WHERE subject_key = $2 AND day_utc = $3`,
          [now, key, dayUtc],
        );
      }
    });
  }

  async close() {
    if (this.pool) {
      await this.pool.end();
      this.pool = null;
    }
  }
}

function mapConversationRow(row) {
  const previewRaw = typeof row.last_preview === 'string' ? row.last_preview.replace(/\s+/g, ' ').trim() : '';
  return {
    id: row.id,
    userId: row.user_id,
    title: row.title,
    activeModelId: row.active_model_id ?? null,
    messageCount: Number(row.message_count ?? 0),
    lastMessagePreview: previewRaw ? previewRaw.slice(0, 100) : null,
    createdAtEpochMs: Number(row.created_at),
    updatedAtEpochMs: Number(row.updated_at),
  };
}

function mapMessageRow(row) {
  return {
    id: row.client_message_id,
    serverId: row.id,
    conversationId: row.conversation_id,
    seq: Number(row.seq),
    role: row.role,
    content: row.content,
    status: row.status,
    statusLabel: row.status_label,
    modelId: row.model_id ?? null,
    providerId: row.provider_id ?? null,
    errorDetail: row.error_detail ?? null,
    retryable: Boolean(row.retryable),
    inputTokens: row.input_tokens != null ? Number(row.input_tokens) : null,
    outputTokens: row.output_tokens != null ? Number(row.output_tokens) : null,
    totalTokens: row.total_tokens != null ? Number(row.total_tokens) : null,
    timestampEpochMs: Number(row.created_at),
  };
}
