import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { fileURLToPath } from 'node:url';
import { mapSourceCooldownRow, mergeSourceCooldownState } from '../upstream/sourceCooldownRegistry.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const MIGRATION_001_PATH = path.resolve(__dirname, '../../migrations/001_initial_sqlite.sql');
const MIGRATION_002_PATH = path.resolve(__dirname, '../../migrations/002_guest_abuse_controls_sqlite.sql');
const MIGRATION_003_PATH = path.resolve(__dirname, '../../migrations/003_token_reservations_sqlite.sql');
const MIGRATION_004_PATH = path.resolve(__dirname, '../../migrations/004_free_routing_and_cooldowns_sqlite.sql');

export class SqliteStore {
  constructor(sqlitePath = ':memory:') {
    if (sqlitePath !== ':memory:') {
      fs.mkdirSync(path.dirname(sqlitePath), { recursive: true });
    }
    this.db = new DatabaseSync(sqlitePath);
    this.db.exec('PRAGMA foreign_keys = ON;');
    this.db.exec('PRAGMA journal_mode = WAL;');
    this.db.exec('PRAGMA busy_timeout = 5000;');
  }

  async migrate() {
    const sql001 = fs.readFileSync(MIGRATION_001_PATH, 'utf8');
    this.db.exec(sql001);
    this.db
      .prepare(
        `INSERT OR IGNORE INTO schema_migrations (version, name, applied_at)
         VALUES (1, '001_initial_sqlite', ?)`,
      )
      .run(Date.now());

    const guestCols = this.db.prepare('PRAGMA table_info(guest_sessions)').all();
    if (!guestCols.some((col) => col.name === 'network_signal_hash')) {
      this.db.exec('ALTER TABLE guest_sessions ADD COLUMN network_signal_hash TEXT;');
    }

    const sql002 = fs.readFileSync(MIGRATION_002_PATH, 'utf8');
    this.db.exec(sql002);
    this.db
      .prepare(
        `INSERT OR IGNORE INTO schema_migrations (version, name, applied_at)
         VALUES (2, '002_guest_abuse_controls_sqlite', ?)`,
      )
      .run(Date.now());

    const ledgerCols = this.db.prepare('PRAGMA table_info(daily_usage_ledger)').all();
    if (!ledgerCols.some((col) => col.name === 'reserved_tokens')) {
      this.db.exec('ALTER TABLE daily_usage_ledger ADD COLUMN reserved_tokens INTEGER NOT NULL DEFAULT 0;');
    }

    const sql003 = fs.readFileSync(MIGRATION_003_PATH, 'utf8');
    this.db.exec(sql003);
    this.db
      .prepare(
        `INSERT OR IGNORE INTO schema_migrations (version, name, applied_at)
         VALUES (3, '003_token_reservations_sqlite', ?)`,
      )
      .run(Date.now());

    // Migration 004: preserve existing rows as UNKNOWN billing attribution (never backfill as FREE)
    const reservationCols = this.db.prepare('PRAGMA table_info(quota_reservations)').all();
    if (!reservationCols.some((col) => col.name === 'source_id')) {
      this.db.exec('ALTER TABLE quota_reservations ADD COLUMN source_id TEXT;');
    }
    if (!reservationCols.some((col) => col.name === 'resolved_model_id')) {
      this.db.exec('ALTER TABLE quota_reservations ADD COLUMN resolved_model_id TEXT;');
    }
    if (!reservationCols.some((col) => col.name === 'billing_tier')) {
      this.db.exec(
        "ALTER TABLE quota_reservations ADD COLUMN billing_tier TEXT NOT NULL DEFAULT 'UNKNOWN' CHECK (billing_tier IN ('FREE', 'PAID', 'UNKNOWN'));",
      );
    }
    if (!reservationCols.some((col) => col.name === 'billing_mode')) {
      this.db.exec(
        "ALTER TABLE quota_reservations ADD COLUMN billing_mode TEXT NOT NULL DEFAULT 'UNKNOWN' CHECK (billing_mode IN ('FREE_ONLY', 'ALLOW_PAID', 'UNKNOWN'));",
      );
    }

    const messageCols = this.db.prepare('PRAGMA table_info(messages)').all();
    if (!messageCols.some((col) => col.name === 'source_id')) {
      this.db.exec('ALTER TABLE messages ADD COLUMN source_id TEXT;');
    }
    if (!messageCols.some((col) => col.name === 'billing_tier')) {
      this.db.exec(
        "ALTER TABLE messages ADD COLUMN billing_tier TEXT NOT NULL DEFAULT 'UNKNOWN' CHECK (billing_tier IN ('FREE', 'PAID', 'UNKNOWN'));",
      );
    }

    const sql004 = fs.readFileSync(MIGRATION_004_PATH, 'utf8');
    this.db.exec(sql004);
    this.db
      .prepare(
        `INSERT OR IGNORE INTO schema_migrations (version, name, applied_at)
         VALUES (4, '004_free_routing_and_cooldowns_sqlite', ?)`,
      )
      .run(Date.now());
  }

  withTransaction(fn) {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const result = fn();
      this.db.exec('COMMIT');
      return result;
    } catch (err) {
      try {
        this.db.exec('ROLLBACK');
      } catch {
        // Ignore rollback failure when transaction already aborted
      }
      throw err;
    }
  }

  async createUser({ id, username, passwordHash, now }) {
    const usernameLower = username.toLowerCase();
    try {
      this.db
        .prepare(
          `INSERT INTO users (id, username, username_lower, password_hash, created_at)
           VALUES (?, ?, ?, ?, ?)`,
        )
        .run(id, username, usernameLower, passwordHash, now);
      return { conflict: false, user: { id, username, createdAt: now } };
    } catch (err) {
      if (String(err?.message ?? '').includes('UNIQUE')) {
        return { conflict: true };
      }
      throw err;
    }
  }

  async findUserByUsername(username) {
    const row = this.db
      .prepare(
        `SELECT id, username, password_hash, created_at
         FROM users WHERE username_lower = ?`,
      )
      .get(username.toLowerCase());
    if (!row) return null;
    return {
      id: row.id,
      username: row.username,
      passwordHash: row.password_hash,
      createdAt: Number(row.created_at),
    };
  }

  async findUserById(userId) {
    const row = this.db
      .prepare(`SELECT id, username, created_at FROM users WHERE id = ?`)
      .get(userId);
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
    return this.withTransaction(() => {
      this.db
        .prepare(
          `INSERT INTO guest_sessions (id, install_id_hash, network_signal_hash, created_at, expires_at, revoked_at)
           VALUES (?, ?, ?, ?, ?, NULL)`,
        )
        .run(guestId, installIdHash, networkSignalHash, now, guestExpiresAt);

      this.db
        .prepare(
          `INSERT INTO auth_sessions
             (id, subject_type, user_id, guest_id, refresh_token_hash, refresh_family_id, replaced_by_session_id, created_at, expires_at, revoked_at, last_seen_at)
           VALUES (?, 'guest', NULL, ?, ?, ?, NULL, ?, ?, NULL, ?)`,
        )
        .run(sessionId, guestId, refreshTokenHash, refreshFamilyId, now, sessionExpiresAt, now);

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
    return this.withTransaction(() => {
      const upsertStmt = this.db.prepare(
        `INSERT OR IGNORE INTO guest_issuance_ledger (signal_hash, window_type, window_key, issuance_count, updated_at)
         VALUES (?, ?, ?, 0, ?)`,
      );
      upsertStmt.run(networkSignalHash, 'day', dayKey, now);
      upsertStmt.run(networkSignalHash, 'hour', hourKey, now);

      const dayRow = this.db
        .prepare(
          `SELECT issuance_count FROM guest_issuance_ledger
           WHERE signal_hash = ? AND window_type = 'day' AND window_key = ?`,
        )
        .get(networkSignalHash, dayKey);
      const hourRow = this.db
        .prepare(
          `SELECT issuance_count FROM guest_issuance_ledger
           WHERE signal_hash = ? AND window_type = 'hour' AND window_key = ?`,
        )
        .get(networkSignalHash, hourKey);

      const dayCount = Number(dayRow?.issuance_count ?? 0);
      const hourCount = Number(hourRow?.issuance_count ?? 0);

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

      const incStmt = this.db.prepare(
        `UPDATE guest_issuance_ledger
         SET issuance_count = issuance_count + 1, updated_at = ?
         WHERE signal_hash = ? AND window_type = ? AND window_key = ?`,
      );
      incStmt.run(now, networkSignalHash, 'day', dayKey);
      incStmt.run(now, networkSignalHash, 'hour', hourKey);

      this.db
        .prepare(`DELETE FROM guest_issuance_ledger WHERE updated_at < ?`)
        .run(now - 3 * 86_400_000);

      this.db
        .prepare(
          `INSERT INTO guest_sessions (id, install_id_hash, network_signal_hash, created_at, expires_at, revoked_at)
           VALUES (?, ?, ?, ?, ?, NULL)`,
        )
        .run(guestId, installIdHash, networkSignalHash, now, guestExpiresAt);

      this.db
        .prepare(
          `INSERT INTO auth_sessions
             (id, subject_type, user_id, guest_id, refresh_token_hash, refresh_family_id, replaced_by_session_id, created_at, expires_at, revoked_at, last_seen_at)
           VALUES (?, 'guest', NULL, ?, ?, ?, NULL, ?, ?, NULL, ?)`,
        )
        .run(sessionId, guestId, refreshTokenHash, refreshFamilyId, now, sessionExpiresAt, now);

      return { allowed: true, guestId, sessionId, refreshFamilyId };
    });
  }

  async createUserSession({
    userId,
    sessionId,
    refreshTokenHash,
    refreshFamilyId,
    expiresAt,
    now,
  }) {
    this.db
      .prepare(
        `INSERT INTO auth_sessions
           (id, subject_type, user_id, guest_id, refresh_token_hash, refresh_family_id, replaced_by_session_id, created_at, expires_at, revoked_at, last_seen_at)
         VALUES (?, 'user', ?, NULL, ?, ?, NULL, ?, ?, NULL, ?)`,
      )
      .run(sessionId, userId, refreshTokenHash, refreshFamilyId, now, expiresAt, now);
    return { sessionId, refreshFamilyId };
  }

  async getSessionById(sessionId) {
    const row = this.db
      .prepare(
        `SELECT s.id, s.subject_type, s.user_id, s.guest_id, s.refresh_family_id,
                s.created_at, s.expires_at, s.revoked_at, u.username,
                g.revoked_at AS guest_revoked_at, g.expires_at AS guest_expires_at,
                g.network_signal_hash AS guest_network_signal_hash
         FROM auth_sessions s
         LEFT JOIN users u ON u.id = s.user_id
         LEFT JOIN guest_sessions g ON g.id = s.guest_id
         WHERE s.id = ?`,
      )
      .get(sessionId);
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
    return this.withTransaction(() => {
      const current = this.db
        .prepare(
          `SELECT s.*, u.username,
                  g.revoked_at AS guest_revoked_at,
                  g.expires_at AS guest_expires_at
           FROM auth_sessions s
           LEFT JOIN users u ON u.id = s.user_id
           LEFT JOIN guest_sessions g ON g.id = s.guest_id
           WHERE s.refresh_token_hash = ?`,
        )
        .get(refreshTokenHash);

      if (!current) {
        return { outcome: 'NOT_FOUND' };
      }

      if (
        current.revoked_at !== null ||
        (current.subject_type === 'guest' && current.guest_revoked_at !== null)
      ) {
        // Refresh token replay or revoked guest detected -> revoke entire token family immediately
        this.db
          .prepare(
            `UPDATE auth_sessions SET revoked_at = ?
             WHERE refresh_family_id = ? AND revoked_at IS NULL`,
          )
          .run(now, current.refresh_family_id);
        if (current.guest_id) {
          this.db
            .prepare(`UPDATE guest_sessions SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL`)
            .run(now, current.guest_id);
        }
        return { outcome: 'REUSE_REVOKED' };
      }

      if (
        Number(current.expires_at) <= now ||
        (current.subject_type === 'guest' &&
          current.guest_expires_at !== null &&
          Number(current.guest_expires_at) <= now)
      ) {
        this.db
          .prepare(`UPDATE auth_sessions SET revoked_at = ? WHERE id = ?`)
          .run(now, current.id);
        return { outcome: 'EXPIRED' };
      }

      const resolvedExpiresAt =
        current.subject_type === 'user'
          ? (userExpiresAt ?? nextExpiresAt)
          : (guestExpiresAt ?? nextExpiresAt);

      this.db
        .prepare(
          `UPDATE auth_sessions
           SET revoked_at = ?, replaced_by_session_id = ?, last_seen_at = ?
           WHERE id = ?`,
        )
        .run(now, nextSessionId, now, current.id);

      this.db
        .prepare(
          `INSERT INTO auth_sessions
             (id, subject_type, user_id, guest_id, refresh_token_hash, refresh_family_id, replaced_by_session_id, created_at, expires_at, revoked_at, last_seen_at)
           VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?, NULL, ?)`,
        )
        .run(
          nextSessionId,
          current.subject_type,
          current.user_id,
          current.guest_id,
          nextRefreshTokenHash,
          current.refresh_family_id,
          now,
          resolvedExpiresAt,
          now,
        );

      if (current.subject_type === 'guest' && current.guest_id) {
        this.db
          .prepare(`UPDATE guest_sessions SET expires_at = ? WHERE id = ?`)
          .run(resolvedExpiresAt, current.guest_id);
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
    this.withTransaction(() => {
      this.db
        .prepare(
          `UPDATE auth_sessions SET revoked_at = ?
           WHERE refresh_family_id = ? AND revoked_at IS NULL`,
        )
        .run(now, familyId);
      this.db
        .prepare(
          `UPDATE guest_sessions SET revoked_at = ?
           WHERE revoked_at IS NULL
             AND id IN (
               SELECT DISTINCT guest_id
               FROM auth_sessions
               WHERE refresh_family_id = ? AND guest_id IS NOT NULL
             )`,
        )
        .run(now, familyId);
    });
  }

  async createConversation({ id, userId, title, activeModelId, importBatchId = null, now }) {
    this.db
      .prepare(
        `INSERT INTO conversations (id, user_id, title, active_model_id, import_batch_id, created_at, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(id, userId, title, activeModelId ?? null, importBatchId, now, now);
    return this.getConversationForUser({ conversationId: id, userId });
  }

  async getConversationForUser({ conversationId, userId }) {
    const row = this.db
      .prepare(
        `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
                (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
                (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
         FROM conversations c
         WHERE c.id = ? AND c.user_id = ?`,
      )
      .get(conversationId, userId);
    if (!row) return null;
    return mapConversationRow(row);
  }

  async listConversations({ userId, limit = 20, cursorUpdatedAt = null, cursorId = null }) {
    const safeLimit = Math.min(Math.max(1, limit), 50);
    const rows =
      cursorUpdatedAt != null && cursorId != null
        ? this.db
            .prepare(
              `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
                      (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
                      (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
               FROM conversations c
               WHERE c.user_id = ? AND (c.updated_at < ? OR (c.updated_at = ? AND c.id < ?))
               ORDER BY c.updated_at DESC, c.id DESC
               LIMIT ?`,
            )
            .all(userId, cursorUpdatedAt, cursorUpdatedAt, cursorId, safeLimit + 1)
        : this.db
            .prepare(
              `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
                      (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
                      (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
               FROM conversations c
               WHERE c.user_id = ?
               ORDER BY c.updated_at DESC, c.id DESC
               LIMIT ?`,
            )
            .all(userId, safeLimit + 1);

    const hasMore = rows.length > safeLimit;
    const items = rows.slice(0, safeLimit).map(mapConversationRow);
    const tail = items[items.length - 1] ?? null;
    return {
      conversations: items,
      hasMore,
      nextCursor: hasMore && tail ? `${tail.updatedAtEpochMs}:${tail.id}` : null,
    };
  }

  async renameConversationForUser({ conversationId, userId, title, now }) {
    const info = this.db
      .prepare(
        `UPDATE conversations SET title = ?, updated_at = ?
         WHERE id = ? AND user_id = ?`,
      )
      .run(title, now, conversationId, userId);
    if (info.changes === 0) return null;
    return this.getConversationForUser({ conversationId, userId });
  }

  async deleteConversationForUser({ conversationId, userId }) {
    const info = this.db
      .prepare(`DELETE FROM conversations WHERE id = ? AND user_id = ?`)
      .run(conversationId, userId);
    return info.changes > 0;
  }

  async listMessagesForConversation({ conversationId, userId, limit = 50, beforeSeq = null }) {
    const conv = await this.getConversationForUser({ conversationId, userId });
    if (!conv) return null;

    const safeLimit = Math.min(Math.max(1, limit), 100);
    const rows =
      beforeSeq != null
        ? this.db
            .prepare(
              `SELECT * FROM messages
               WHERE conversation_id = ? AND user_id = ? AND seq < ?
               ORDER BY seq DESC
               LIMIT ?`,
            )
            .all(conversationId, userId, beforeSeq, safeLimit + 1)
        : this.db
            .prepare(
              `SELECT * FROM messages
               WHERE conversation_id = ? AND user_id = ?
               ORDER BY seq DESC
               LIMIT ?`,
            )
            .all(conversationId, userId, safeLimit + 1);

    const hasMore = rows.length > safeLimit;
    const chronological = rows.slice(0, safeLimit).reverse().map(mapMessageRow);
    const earliestSeq = chronological.length > 0 ? chronological[0].seq : null;

    return {
      conversation: conv,
      messages: chronological,
      hasMore,
      nextCursor: hasMore && earliestSeq != null ? String(earliestSeq) : null,
    };
  }

  async upsertMessages({ conversationId, userId, messages, activeModelId = null, now }) {
    return this.withTransaction(() => {
      const conv = this.db
        .prepare(`SELECT id FROM conversations WHERE id = ? AND user_id = ?`)
        .get(conversationId, userId);
      if (!conv) return null;

      const maxRow = this.db
        .prepare(`SELECT COALESCE(MAX(seq), 0) AS max_seq FROM messages WHERE conversation_id = ?`)
        .get(conversationId);
      let nextSeq = Number(maxRow?.max_seq ?? 0) + 1;

      const insertStmt = this.db.prepare(
        `INSERT INTO messages (
           id, conversation_id, user_id, client_message_id, seq, role, content, status, status_label,
           model_id, provider_id, source_id, billing_tier, error_detail, retryable, input_tokens, output_tokens, total_tokens, created_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(conversation_id, client_message_id) DO UPDATE SET
           role = excluded.role,
           content = excluded.content,
           status = excluded.status,
           status_label = excluded.status_label,
           model_id = excluded.model_id,
           provider_id = excluded.provider_id,
           source_id = COALESCE(excluded.source_id, messages.source_id),
           billing_tier = CASE
             WHEN excluded.billing_tier = 'UNKNOWN' THEN messages.billing_tier
             ELSE excluded.billing_tier
           END,
           error_detail = excluded.error_detail,
           retryable = excluded.retryable,
           input_tokens = excluded.input_tokens,
           output_tokens = excluded.output_tokens,
           total_tokens = excluded.total_tokens`,
      );

      for (const msg of messages) {
        const existing = this.db
          .prepare(`SELECT seq FROM messages WHERE conversation_id = ? AND client_message_id = ?`)
          .get(conversationId, msg.clientMessageId);
        const assignedSeq = existing ? Number(existing.seq) : nextSeq++;

        insertStmt.run(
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
          msg.retryable ? 1 : 0,
          msg.inputTokens,
          msg.outputTokens,
          msg.totalTokens,
          msg.createdAt,
        );
      }

      this.db
        .prepare(
          `UPDATE conversations
           SET updated_at = ?, active_model_id = COALESCE(?, active_model_id)
           WHERE id = ? AND user_id = ?`,
        )
        .run(now, activeModelId, conversationId, userId);

      const saved = this.db
        .prepare(
          `SELECT * FROM messages WHERE conversation_id = ? AND user_id = ? ORDER BY seq ASC`,
        )
        .all(conversationId, userId)
        .map(mapMessageRow);

      return saved;
    });
  }

  async importConversation({ userId, importBatchId, title, activeModelId, messages, now }) {
    return this.withTransaction(() => {
      if (importBatchId) {
        const existing = this.db
          .prepare(
            `SELECT id FROM conversations WHERE user_id = ? AND import_batch_id = ?`,
          )
          .get(userId, importBatchId);
        if (existing) {
          const conv = this.db
            .prepare(
              `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
                      (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
                      (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
               FROM conversations c WHERE c.id = ? AND c.user_id = ?`,
            )
            .get(existing.id, userId);
          return {
            deduplicated: true,
            conversation: mapConversationRow(conv),
          };
        }
      }

      const conversationId = crypto.randomUUID();
      this.db
        .prepare(
          `INSERT INTO conversations (id, user_id, title, active_model_id, import_batch_id, created_at, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?)`,
        )
        .run(conversationId, userId, title, activeModelId ?? null, importBatchId ?? null, now, now);

      const insertStmt = this.db.prepare(
        `INSERT INTO messages (
           id, conversation_id, user_id, client_message_id, seq, role, content, status, status_label,
           model_id, provider_id, source_id, billing_tier, error_detail, retryable, input_tokens, output_tokens, total_tokens, created_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(conversation_id, client_message_id) DO NOTHING`,
      );

      let seq = 1;
      for (const msg of messages) {
        insertStmt.run(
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
          msg.retryable ? 1 : 0,
          msg.inputTokens,
          msg.outputTokens,
          msg.totalTokens,
          msg.createdAt,
        );
      }

      const convRow = this.db
        .prepare(
          `SELECT c.id, c.user_id, c.title, c.active_model_id, c.created_at, c.updated_at,
                  (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count,
                  (SELECT m.content FROM messages m WHERE m.conversation_id = c.id ORDER BY m.seq DESC LIMIT 1) AS last_preview
           FROM conversations c WHERE c.id = ? AND c.user_id = ?`,
        )
        .get(conversationId, userId);

      return {
        deduplicated: false,
        conversation: mapConversationRow(convRow),
      };
    });
  }

  async getDailyUsage({ subjectKey, dayUtc }) {
    const row = this.db
      .prepare(
        `SELECT requests_count, tokens_count, reserved_tokens
         FROM daily_usage_ledger
         WHERE subject_key = ? AND day_utc = ?`,
      )
      .get(subjectKey, dayUtc);
    return {
      requestsCount: Number(row?.requests_count ?? 0),
      tokensCount: Number(row?.tokens_count ?? 0),
      reservedTokensCount: Number(row?.reserved_tokens ?? 0),
    };
  }

  async getQuotaReservation(reservationId) {
    const row = this.db
      .prepare(`SELECT * FROM quota_reservations WHERE id = ?`)
      .get(reservationId);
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
    return this.withTransaction(() => {
      const existing = this.db
        .prepare(`SELECT id FROM quota_reservations WHERE id = ?`)
        .get(reservationId);
      if (existing) {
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
      const insertLedgerStmt = this.db.prepare(
        `INSERT OR IGNORE INTO daily_usage_ledger (subject_key, day_utc, requests_count, tokens_count, reserved_tokens, updated_at)
         VALUES (?, ?, 0, 0, 0, ?)`,
      );
      const selectLedgerStmt = this.db.prepare(
        `SELECT requests_count, tokens_count, reserved_tokens
         FROM daily_usage_ledger
         WHERE subject_key = ? AND day_utc = ?`,
      );

      const byKey = new Map();
      for (const key of keysSorted) {
        insertLedgerStmt.run(key, dayUtc, now);
        const row = selectLedgerStmt.get(key, dayUtc);
        byKey.set(key, {
          requestsCount: Number(row.requests_count),
          tokensCount: Number(row.tokens_count),
          reservedTokensCount: Number(row.reserved_tokens ?? 0),
        });
      }

      for (const target of targets) {
        const cur = byKey.get(target.key);
        target.requestsCount = cur.requestsCount;
        target.tokensCount = cur.tokensCount;
        target.reservedTokensCount = cur.reservedTokensCount;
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

      const updateLedgerStmt = this.db.prepare(
        `UPDATE daily_usage_ledger
         SET requests_count = requests_count + 1,
             reserved_tokens = reserved_tokens + ?,
             updated_at = ?
         WHERE subject_key = ? AND day_utc = ?`,
      );
      for (const key of keysSorted) {
        updateLedgerStmt.run(safeReserve, now, key, dayUtc);
      }

      this.db
        .prepare(
          `INSERT INTO quota_reservations
             (id, primary_subject_key, secondary_subject_key, day_utc, reserved_requests, reserved_tokens, actual_tokens, status, outcome_reason, source_id, resolved_model_id, billing_tier, billing_mode, created_at, finalized_at)
           VALUES (?, ?, ?, ?, 1, ?, NULL, 'RESERVED', NULL, ?, ?, ?, ?, ?, NULL)`,
        )
        .run(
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
    return this.withTransaction(() => {
      const resRow = this.db
        .prepare(`SELECT * FROM quota_reservations WHERE id = ?`)
        .get(reservationId);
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

      const reservedTok = Number(resRow.reserved_tokens);
      const committedTok = refundRequest ? 0 : Math.max(0, Math.trunc(actualTokens));
      const reqDelta = refundRequest ? Number(resRow.reserved_requests) : 0;
      const nextStatus = refundRequest ? 'REFUNDED' : 'FINALIZED';

      const insertLedgerStmt = this.db.prepare(
        `INSERT OR IGNORE INTO daily_usage_ledger (subject_key, day_utc, requests_count, tokens_count, reserved_tokens, updated_at)
         VALUES (?, ?, 0, 0, 0, ?)`,
      );
      const updateLedgerStmt = this.db.prepare(
        `UPDATE daily_usage_ledger
         SET requests_count = MAX(0, requests_count - ?),
             reserved_tokens = MAX(0, reserved_tokens - ?),
             tokens_count = tokens_count + ?,
             updated_at = ?
         WHERE subject_key = ? AND day_utc = ?`,
      );
      for (const key of keysSorted) {
        insertLedgerStmt.run(key, resRow.day_utc, now);
        updateLedgerStmt.run(reqDelta, reservedTok, committedTok, now, key, resRow.day_utc);
      }

      this.db
        .prepare(
          `UPDATE quota_reservations
           SET status = ?,
               actual_tokens = ?,
               outcome_reason = ?,
               source_id = COALESCE(?, source_id),
               resolved_model_id = COALESCE(?, resolved_model_id),
               billing_tier = COALESCE(?, billing_tier),
               finalized_at = ?
           WHERE id = ? AND status = 'RESERVED'`,
        )
        .run(
          nextStatus,
          committedTok,
          outcomeReason,
          sourceId ?? null,
          resolvedModelId ?? null,
          billingTier ?? null,
          now,
          reservationId,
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
    return this.withTransaction(() => {
      const stale = this.db
        .prepare(
          `SELECT * FROM quota_reservations
           WHERE status = 'RESERVED' AND created_at <= ?
           ORDER BY id ASC`,
        )
        .all(staleBeforeMs);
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
      const updateLedgerStmt = this.db.prepare(
        `UPDATE daily_usage_ledger
         SET reserved_tokens = MAX(0, reserved_tokens - ?),
             tokens_count = tokens_count + ?,
             updated_at = ?
         WHERE subject_key = ? AND day_utc = ?`,
      );
      for (const entry of sortedDeltas) {
        updateLedgerStmt.run(entry.tokens, entry.tokens, now, entry.key, entry.dayUtc);
      }

      const updateResStmt = this.db.prepare(
        `UPDATE quota_reservations
         SET status = 'FINALIZED',
             actual_tokens = reserved_tokens,
             outcome_reason = 'ORPHANED_STALE_RESERVATION',
             finalized_at = ?
         WHERE id = ? AND status = 'RESERVED'`,
      );
      for (const row of stale) {
        updateResStmt.run(now, row.id);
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
    const keys = [subjectKey];
    if (secondarySubjectKey && secondarySubjectKey !== subjectKey) {
      keys.push(secondarySubjectKey);
    }
    const keysSorted = keys.sort();
    const delta = Math.trunc(tokensDelta);
    this.withTransaction(() => {
      const insertStmt = this.db.prepare(
        `INSERT OR IGNORE INTO daily_usage_ledger (subject_key, day_utc, requests_count, tokens_count, reserved_tokens, updated_at)
         VALUES (?, ?, 0, 0, 0, ?)`,
      );
      const updateStmt = this.db.prepare(
        `UPDATE daily_usage_ledger
         SET tokens_count = tokens_count + ?, updated_at = ?
         WHERE subject_key = ? AND day_utc = ?`,
      );
      for (const key of keysSorted) {
        insertStmt.run(key, dayUtc, now);
        updateStmt.run(delta, now, key, dayUtc);
      }
    });
  }

  async refundDailyRequest({ subjectKey, secondarySubjectKey = null, dayUtc, now }) {
    const keys = [subjectKey];
    if (secondarySubjectKey && secondarySubjectKey !== subjectKey) {
      keys.push(secondarySubjectKey);
    }
    const keysSorted = keys.sort();
    this.withTransaction(() => {
      const stmt = this.db.prepare(
        `UPDATE daily_usage_ledger
         SET requests_count = MAX(0, requests_count - 1), updated_at = ?
         WHERE subject_key = ? AND day_utc = ?`,
      );
      for (const key of keysSorted) {
        stmt.run(now, key, dayUtc);
      }
    });
  }

  async getAllSourceCooldowns({ now = Date.now() } = {}) {
    const rows = this.db
      .prepare(`SELECT * FROM upstream_source_state`)
      .all();
    return rows.map(mapSourceCooldownRow);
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
    return this.withTransaction(() => {
      const existingRaw = this.db
        .prepare(`SELECT * FROM upstream_source_state WHERE scope_key = ?`)
        .get(scopeKey);
      const existingMapped = existingRaw ? mapSourceCooldownRow(existingRaw) : null;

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

      this.db
        .prepare(
          `INSERT INTO upstream_source_state (
             scope_key, source_id, model_id, availability_state, cooldown_until_epoch_ms,
             cooldown_reason, daily_requests_remaining, daily_window_day_utc, billing_blocked,
             last_http_status, updated_at
           ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(scope_key) DO UPDATE SET
             source_id = excluded.source_id,
             model_id = excluded.model_id,
             availability_state = excluded.availability_state,
             cooldown_until_epoch_ms = excluded.cooldown_until_epoch_ms,
             cooldown_reason = excluded.cooldown_reason,
             daily_requests_remaining = excluded.daily_requests_remaining,
             daily_window_day_utc = excluded.daily_window_day_utc,
             billing_blocked = excluded.billing_blocked,
             last_http_status = excluded.last_http_status,
             updated_at = excluded.updated_at`,
        )
        .run(
          row.scopeKey,
          row.sourceId,
          row.modelId ?? null,
          row.availabilityState,
          row.cooldownUntilEpochMs ?? null,
          row.cooldownReason ?? null,
          row.dailyRequestsRemaining ?? null,
          row.dailyWindowDayUtc ?? null,
          row.billingBlocked ? 1 : 0,
          row.lastHttpStatus ?? null,
          row.updatedAt,
        );

      return row;
    });
  }

  async clearSourceCooldown({ scopeKey }) {
    this.db.prepare(`DELETE FROM upstream_source_state WHERE scope_key = ?`).run(scopeKey);
  }

  async ping() {
    try {
      const row = this.db.prepare('SELECT 1 AS ok').get();
      return Number(row?.ok) === 1;
    } catch {
      return false;
    }
  }

  async close() {
    this.db.close();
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
