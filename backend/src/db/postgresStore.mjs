import crypto from 'node:crypto';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { sanitizeMessage } from '../security/sanitize.mjs';
import { mapSourceCooldownRow, mergeSourceCooldownState } from '../upstream/sourceCooldownRegistry.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const MIGRATION_001_PATH = path.resolve(__dirname, '../../migrations/001_initial_postgres.sql');
const MIGRATION_002_PATH = path.resolve(__dirname, '../../migrations/002_guest_abuse_controls_postgres.sql');
const MIGRATION_003_PATH = path.resolve(__dirname, '../../migrations/003_token_reservations_postgres.sql');
const MIGRATION_004_PATH = path.resolve(__dirname, '../../migrations/004_free_routing_and_cooldowns_postgres.sql');

function isPrivateOrInternalPostgresHost(hostname) {
  const host = hostname.toLowerCase();
  if (host === '127.0.0.1' || host === 'localhost' || host === '::1') return true;
  if (!host.includes('.')) return true; // single-label internal Docker/Render hostnames (e.g. dpg-xxxx-a, postgres)
  if (host.endsWith('.internal') || host.endsWith('.local')) return true;
  if (net.isIPv4(host)) {
    const [a, b] = host.split('.').map((part) => Number.parseInt(part, 10));
    if (a === 10 || a === 127 || (a === 192 && b === 168) || (a === 172 && b >= 16 && b <= 31)) {
      return true;
    }
  }
  return false;
}

export function resolvePgSslOption(databaseUrl, sslMode = 'auto') {
  const mode = (sslMode || 'auto').trim().toLowerCase();
  if (mode === 'disable') return false;
  if (mode === 'no-verify') return { rejectUnauthorized: false };
  if (mode === 'require' || mode === 'verify-full') return { rejectUnauthorized: true };

  let parsed = null;
  try {
    parsed = new URL(databaseUrl);
  } catch {
    return undefined;
  }
  const urlSslMode = parsed.searchParams.get('sslmode')?.toLowerCase() ?? '';
  if (urlSslMode === 'disable') return false;
  if (urlSslMode === 'no-verify' || urlSslMode === 'allow') return { rejectUnauthorized: false };
  if (urlSslMode === 'require' || urlSslMode === 'verify-full' || urlSslMode === 'verify-ca') {
    return { rejectUnauthorized: true };
  }
  const host = parsed.hostname.toLowerCase();
  if (host === '127.0.0.1' || host === 'localhost' || host === '::1') {
    return false;
  }
  if (!isPrivateOrInternalPostgresHost(host)) {
    return { rejectUnauthorized: true };
  }
  return undefined;
}

export class PostgresStore {
  constructor(databaseUrl, { sslMode = 'auto', statementTimeoutMs = 30_000 } = {}) {
    this.databaseUrl = databaseUrl;
    this.sslMode = sslMode;
    this.statementTimeoutMs = statementTimeoutMs;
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
    const ssl = resolvePgSslOption(this.databaseUrl, this.sslMode);
    this.pool = new Pool({
      connectionString: this.databaseUrl,
      max: 10,
      idleTimeoutMillis: 30_000,
      connectionTimeoutMillis: 10_000,
      statement_timeout: this.statementTimeoutMs,
      ...(ssl !== undefined ? { ssl } : {}),
    });
    this.pool.on('error', (err) => {
      console.error(
        '[sypher-cloud] PostgreSQL pool idle client error:',
        err?.code || sanitizeMessage(err?.message ?? 'unknown', []),
      );
    });
    return this.pool;
  }

  async ping(timeoutMs = 3000) {
    const pool = await this.ensurePool();
    let timer;
    try {
      await Promise.race([
        pool.query('SELECT 1'),
        new Promise((_, reject) => {
          timer = setTimeout(() => reject(new Error('Database ping timeout')), timeoutMs);
        }),
      ]);
      return true;
    } catch {
      return false;
    } finally {
      clearTimeout(timer);
    }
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
    const client = await pool.connect();
    try {
      await client.query(`SELECT pg_advisory_lock(hashtext('sypher_cloud_migrations'))`);
      const sql001 = fs.readFileSync(MIGRATION_001_PATH, 'utf8');
      await client.query(sql001);
      await client.query(
        `INSERT INTO schema_migrations (version, name, applied_at)
         VALUES (1, '001_initial_postgres', $1)
         ON CONFLICT (version) DO NOTHING`,
        [Date.now()],
      );

      const sql002 = fs.readFileSync(MIGRATION_002_PATH, 'utf8');
      await client.query(sql002);
      await client.query(
        `INSERT INTO schema_migrations (version, name, applied_at)
         VALUES (2, '002_guest_abuse_controls_postgres', $1)
         ON CONFLICT (version) DO NOTHING`,
        [Date.now()],
      );

      const sql003 = fs.readFileSync(MIGRATION_003_PATH, 'utf8');
      await client.query(sql003);
      await client.query(
        `INSERT INTO schema_migrations (version, name, applied_at)
         VALUES (3, '003_token_reservations_postgres', $1)
         ON CONFLICT (version) DO NOTHING`,
        [Date.now()],
      );

      const sql004 = fs.readFileSync(MIGRATION_004_PATH, 'utf8');
      await client.query(sql004);
      await client.query(
        `INSERT INTO schema_migrations (version, name, applied_at)
         VALUES (4, '004_free_routing_and_cooldowns_postgres', $1)
         ON CONFLICT (version) DO NOTHING`,
        [Date.now()],
      );
    } finally {
      try {
        await client.query(`SELECT pg_advisory_unlock(hashtext('sypher_cloud_migrations'))`);
      } catch {
        // Ignore unlock error on broken connection; session lock releases on close
      }
      client.release();
    }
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
             model_id, provider_id, source_id, billing_tier, error_detail, retryable, input_tokens, output_tokens, total_tokens, created_at
           ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18, $19)
           ON CONFLICT(conversation_id, client_message_id) DO UPDATE SET
             role = EXCLUDED.role,
             content = EXCLUDED.content,
             status = EXCLUDED.status,
             status_label = EXCLUDED.status_label,
             model_id = EXCLUDED.model_id,
             provider_id = EXCLUDED.provider_id,
             source_id = COALESCE(EXCLUDED.source_id, messages.source_id),
             billing_tier = CASE
               WHEN EXCLUDED.billing_tier = 'UNKNOWN' THEN messages.billing_tier
               ELSE EXCLUDED.billing_tier
             END,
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
            msg.sourceId ?? null,
            msg.billingTier ?? 'UNKNOWN',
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
             model_id, provider_id, source_id, billing_tier, error_detail, retryable, input_tokens, output_tokens, total_tokens, created_at
           ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18, $19)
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
            msg.sourceId ?? null,
            msg.billingTier ?? 'UNKNOWN',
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
      `SELECT requests_count, tokens_count, reserved_tokens
       FROM daily_usage_ledger
       WHERE subject_key = $1 AND day_utc = $2`,
      [subjectKey, dayUtc],
    );
    const row = res.rows[0];
    return {
      requestsCount: Number(row?.requests_count ?? 0),
      tokensCount: Number(row?.tokens_count ?? 0),
      reservedTokensCount: Number(row?.reserved_tokens ?? 0),
    };
  }

  async getQuotaReservation(reservationId) {
    const pool = await this.ensurePool();
    const res = await pool.query(`SELECT * FROM quota_reservations WHERE id = $1`, [reservationId]);
    const row = res.rows[0];
    if (!row) return null;
    return {
      id: row.id,
      primarySubjectKey: row.primary_subject_key,
      secondarySubjectKey: row.secondary_subject_key ?? null,
      dayUtc: row.day_utc,
      reservedRequests: Number(row.reserved_requests),
      reservedTokens: Number(row.reserved_tokens),
      actualTokens: row.actual_tokens != null ? Number(row.actual_tokens) : null,
      status: row.status,
      outcomeReason: row.outcome_reason ?? null,
      sourceId: row.source_id ?? null,
      resolvedModelId: row.resolved_model_id ?? null,
      billingTier: row.billing_tier ?? 'UNKNOWN',
      billingMode: row.billing_mode ?? 'UNKNOWN',
      createdAt: Number(row.created_at),
      finalizedAt: row.finalized_at != null ? Number(row.finalized_at) : null,
    };
  }

  async reserveStreamQuota({
    reservationId,
    primarySubjectKey,
    secondarySubjectKey = null,
    dayUtc,
    requestLimit,
    tokenLimit,
    secondaryRequestLimit = null,
    secondaryTokenLimit = null,
    reservedTokens = 0,
    sourceId = null,
    resolvedModelId = null,
    billingTier = 'UNKNOWN',
    billingMode = 'UNKNOWN',
    now = Date.now(),
  }) {
    const safeReserve = Math.max(0, Math.trunc(reservedTokens));
    return this.withTransaction(async (client) => {
      const existing = await client.query(
        `SELECT id FROM quota_reservations WHERE id = $1`,
        [reservationId],
      );
      if (existing.rows.length > 0) {
        return { allowed: false, reason: 'DUPLICATE_RESERVATION' };
      }

      const targets = [
        { key: primarySubjectKey, requestLimit, tokenLimit, scope: 'session' },
      ];
      if (secondarySubjectKey && secondarySubjectKey !== primarySubjectKey) {
        targets.push({
          key: secondarySubjectKey,
          requestLimit: secondaryRequestLimit ?? requestLimit,
          tokenLimit: secondaryTokenLimit ?? tokenLimit,
          scope: 'network',
        });
      }

      const keysSorted = targets.map((t) => t.key).sort();
      for (const key of keysSorted) {
        await client.query(
          `INSERT INTO daily_usage_ledger (subject_key, day_utc, requests_count, tokens_count, reserved_tokens, updated_at)
           VALUES ($1, $2, 0, 0, 0, $3)
           ON CONFLICT (subject_key, day_utc) DO NOTHING`,
          [key, dayUtc, now],
        );
      }

      const res = await client.query(
        `SELECT subject_key, requests_count, tokens_count, reserved_tokens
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
        target.reservedTokensCount = Number(row?.reserved_tokens ?? 0);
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
            reservedTokensCount: targets[0].reservedTokensCount,
          };
        }
        const effectiveUsed = target.tokensCount + target.reservedTokensCount;
        if (effectiveUsed >= target.tokenLimit || effectiveUsed + safeReserve > target.tokenLimit) {
          return {
            allowed: false,
            reason:
              target.scope === 'network'
                ? 'GUEST_NETWORK_TOKEN_QUOTA_EXCEEDED'
                : 'DAILY_TOKEN_QUOTA_EXCEEDED',
            scope: target.scope,
            requestsCount: targets[0].requestsCount,
            tokensCount: targets[0].tokensCount,
            reservedTokensCount: targets[0].reservedTokensCount,
          };
        }
      }

      for (const key of keysSorted) {
        await client.query(
          `UPDATE daily_usage_ledger
           SET requests_count = requests_count + 1,
               reserved_tokens = reserved_tokens + $1,
               updated_at = $2
           WHERE subject_key = $3 AND day_utc = $4`,
          [safeReserve, now, key, dayUtc],
        );
      }

      await client.query(
        `INSERT INTO quota_reservations
           (id, primary_subject_key, secondary_subject_key, day_utc, reserved_requests, reserved_tokens, actual_tokens, status, outcome_reason, source_id, resolved_model_id, billing_tier, billing_mode, created_at, finalized_at)
         VALUES ($1, $2, $3, $4, 1, $5, NULL, 'RESERVED', NULL, $6, $7, $8, $9, $10, NULL)`,
        [
          reservationId,
          primarySubjectKey,
          secondarySubjectKey && secondarySubjectKey !== primarySubjectKey ? secondarySubjectKey : null,
          dayUtc,
          safeReserve,
          sourceId ?? null,
          resolvedModelId ?? null,
          billingTier ?? 'UNKNOWN',
          billingMode ?? 'UNKNOWN',
          now,
        ],
      );

      return {
        allowed: true,
        reservationId,
        reservedTokens: safeReserve,
        requestsCount: targets[0].requestsCount + 1,
        tokensCount: targets[0].tokensCount,
        reservedTokensCount: targets[0].reservedTokensCount + safeReserve,
      };
    });
  }

  async finalizeStreamQuota({
    reservationId,
    actualTokens = 0,
    outcomeReason = 'COMPLETED',
    refundRequest = false,
    sourceId = null,
    resolvedModelId = null,
    billingTier = null,
    now = Date.now(),
  }) {
    return this.withTransaction(async (client) => {
      const resLookup = await client.query(
        `SELECT * FROM quota_reservations WHERE id = $1 FOR UPDATE`,
        [reservationId],
      );
      const resRow = resLookup.rows[0];
      if (!resRow) {
        return { finalized: false, alreadySettled: false, reason: 'NOT_FOUND' };
      }
      if (resRow.status !== 'RESERVED') {
        return {
          finalized: false,
          alreadySettled: true,
          status: resRow.status,
          outcomeReason: resRow.outcome_reason ?? null,
          actualTokens: resRow.actual_tokens != null ? Number(resRow.actual_tokens) : null,
        };
      }

      const keys = [resRow.primary_subject_key];
      if (resRow.secondary_subject_key && resRow.secondary_subject_key !== resRow.primary_subject_key) {
        keys.push(resRow.secondary_subject_key);
      }
      const keysSorted = keys.sort();

      for (const key of keysSorted) {
        await client.query(
          `INSERT INTO daily_usage_ledger (subject_key, day_utc, requests_count, tokens_count, reserved_tokens, updated_at)
           VALUES ($1, $2, 0, 0, 0, $3)
           ON CONFLICT (subject_key, day_utc) DO NOTHING`,
          [key, resRow.day_utc, now],
        );
      }

      await client.query(
        `SELECT subject_key
         FROM daily_usage_ledger
         WHERE subject_key = ANY($1::text[]) AND day_utc = $2
         ORDER BY subject_key ASC
         FOR UPDATE`,
        [keysSorted, resRow.day_utc],
      );

      const reservedTok = Number(resRow.reserved_tokens);
      const committedTok = refundRequest ? 0 : Math.max(0, Math.trunc(actualTokens));
      const reqDelta = refundRequest ? Number(resRow.reserved_requests) : 0;
      const nextStatus = refundRequest ? 'REFUNDED' : 'FINALIZED';

      for (const key of keysSorted) {
        await client.query(
          `UPDATE daily_usage_ledger
           SET requests_count = GREATEST(0, requests_count - $1),
               reserved_tokens = GREATEST(0, reserved_tokens - $2),
               tokens_count = tokens_count + $3,
               updated_at = $4
           WHERE subject_key = $5 AND day_utc = $6`,
          [reqDelta, reservedTok, committedTok, now, key, resRow.day_utc],
        );
      }

      await client.query(
        `UPDATE quota_reservations
         SET status = $1,
             actual_tokens = $2,
             outcome_reason = $3,
             source_id = COALESCE($4, source_id),
             resolved_model_id = COALESCE($5, resolved_model_id),
             billing_tier = COALESCE($6, billing_tier),
             finalized_at = $7
         WHERE id = $8 AND status = 'RESERVED'`,
        [
          nextStatus,
          committedTok,
          outcomeReason,
          sourceId ?? null,
          resolvedModelId ?? null,
          billingTier ?? null,
          now,
          reservationId,
        ],
      );

      return {
        finalized: true,
        alreadySettled: false,
        status: nextStatus,
        reservedTokens: reservedTok,
        actualTokens: committedTok,
        refundRequest: Boolean(refundRequest),
      };
    });
  }

  async reconcileStaleReservations({ staleBeforeMs, now = Date.now() }) {
    return this.withTransaction(async (client) => {
      const staleRes = await client.query(
        `SELECT * FROM quota_reservations
         WHERE status = 'RESERVED' AND created_at <= $1
         ORDER BY id ASC
         FOR UPDATE SKIP LOCKED`,
        [staleBeforeMs],
      );
      const stale = staleRes.rows;
      if (stale.length === 0) return { reconciledCount: 0 };

      const ledgerDeltas = new Map();
      for (const row of stale) {
        const keys = [row.primary_subject_key];
        if (row.secondary_subject_key && row.secondary_subject_key !== row.primary_subject_key) {
          keys.push(row.secondary_subject_key);
        }
        const tok = Number(row.reserved_tokens);
        for (const key of keys) {
          const mapKey = `${row.day_utc}\u0000${key}`;
          const prev = ledgerDeltas.get(mapKey) ?? { dayUtc: row.day_utc, key, tokens: 0 };
          prev.tokens += tok;
          ledgerDeltas.set(mapKey, prev);
        }
      }

      const sortedDeltas = [...ledgerDeltas.values()].sort(
        (a, b) => a.dayUtc.localeCompare(b.dayUtc) || a.key.localeCompare(b.key),
      );
      for (const entry of sortedDeltas) {
        await client.query(
          `SELECT subject_key
           FROM daily_usage_ledger
           WHERE subject_key = $1 AND day_utc = $2
           FOR UPDATE`,
          [entry.key, entry.dayUtc],
        );
        await client.query(
          `UPDATE daily_usage_ledger
           SET reserved_tokens = GREATEST(0, reserved_tokens - $1),
               tokens_count = tokens_count + $2,
               updated_at = $3
           WHERE subject_key = $4 AND day_utc = $5`,
          [entry.tokens, entry.tokens, now, entry.key, entry.dayUtc],
        );
      }

      for (const row of stale) {
        await client.query(
          `UPDATE quota_reservations
           SET status = 'FINALIZED',
               actual_tokens = reserved_tokens,
               outcome_reason = 'ORPHANED_STALE_RESERVATION',
               finalized_at = $1
           WHERE id = $2 AND status = 'RESERVED'`,
          [now, row.id],
        );
      }

      return { reconciledCount: stale.length };
    });
  }

  async reserveDailyRequest({
    subjectKey,
    secondarySubject = null,
    dayUtc,
    requestLimit,
    tokenLimit,
    now,
  }) {
    const reservationId = crypto.randomUUID();
    return this.reserveStreamQuota({
      reservationId,
      primarySubjectKey: subjectKey,
      secondarySubjectKey: secondarySubject?.subjectKey ?? null,
      dayUtc,
      requestLimit,
      tokenLimit,
      secondaryRequestLimit: secondarySubject?.requestLimit ?? null,
      secondaryTokenLimit: secondarySubject?.tokenLimit ?? null,
      reservedTokens: 0,
      now,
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
          `INSERT INTO daily_usage_ledger (subject_key, day_utc, requests_count, tokens_count, reserved_tokens, updated_at)
           VALUES ($1, $2, 0, $3, 0, $4)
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

  async getAllSourceCooldowns({ now = Date.now() } = {}) {
    const pool = await this.ensurePool();
    const res = await pool.query(`SELECT * FROM upstream_source_state`);
    return res.rows.map(mapSourceCooldownRow);
  }

  async upsertSourceCooldown({
    scopeKey,
    sourceId,
    modelId = null,
    availabilityState,
    cooldownUntilEpochMs = null,
    cooldownReason = null,
    dailyRequestsRemaining = null,
    dailyWindowDayUtc = null,
    billingBlocked = false,
    lastHttpStatus = null,
    updatedAt = Date.now(),
    expectedPrevState = null,
    ifUpdatedAtLte = null,
  }) {
    return this.withTransaction(async (client) => {
      const existingRes = await client.query(
        `SELECT * FROM upstream_source_state WHERE scope_key = $1 FOR UPDATE`,
        [scopeKey],
      );
      const existingMapped = existingRes.rows[0] ? mapSourceCooldownRow(existingRes.rows[0]) : null;

      const { skipWrite, row } = mergeSourceCooldownState(existingMapped, {
        scopeKey,
        sourceId,
        modelId,
        availabilityState,
        cooldownUntilEpochMs,
        cooldownReason,
        dailyRequestsRemaining,
        dailyWindowDayUtc,
        billingBlocked,
        lastHttpStatus,
        updatedAt,
        expectedPrevState,
        ifUpdatedAtLte,
      });

      if (skipWrite || !row) {
        return row;
      }

      await client.query(
        `INSERT INTO upstream_source_state (
           scope_key, source_id, model_id, availability_state, cooldown_until_epoch_ms,
           cooldown_reason, daily_requests_remaining, daily_window_day_utc, billing_blocked,
           last_http_status, updated_at
         ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11)
         ON CONFLICT(scope_key) DO UPDATE SET
           source_id = EXCLUDED.source_id,
           model_id = EXCLUDED.model_id,
           availability_state = EXCLUDED.availability_state,
           cooldown_until_epoch_ms = EXCLUDED.cooldown_until_epoch_ms,
           cooldown_reason = EXCLUDED.cooldown_reason,
           daily_requests_remaining = EXCLUDED.daily_requests_remaining,
           daily_window_day_utc = EXCLUDED.daily_window_day_utc,
           billing_blocked = EXCLUDED.billing_blocked,
           last_http_status = EXCLUDED.last_http_status,
           updated_at = EXCLUDED.updated_at`,
        [
          row.scopeKey,
          row.sourceId,
          row.modelId ?? null,
          row.availabilityState,
          row.cooldownUntilEpochMs ?? null,
          row.cooldownReason ?? null,
          row.dailyRequestsRemaining ?? null,
          row.dailyWindowDayUtc ?? null,
          Boolean(row.billingBlocked),
          row.lastHttpStatus ?? null,
          row.updatedAt,
        ],
      );

      return row;
    });
  }

  async clearSourceCooldown({ scopeKey }) {
    const pool = await this.ensurePool();
    await pool.query(`DELETE FROM upstream_source_state WHERE scope_key = $1`, [scopeKey]);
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
    sourceId: row.source_id ?? null,
    billingTier: row.billing_tier ?? 'UNKNOWN',
    errorDetail: row.error_detail ?? null,
    retryable: Boolean(row.retryable),
    inputTokens: row.input_tokens != null ? Number(row.input_tokens) : null,
    outputTokens: row.output_tokens != null ? Number(row.output_tokens) : null,
    totalTokens: row.total_tokens != null ? Number(row.total_tokens) : null,
    timestampEpochMs: Number(row.created_at),
  };
}
