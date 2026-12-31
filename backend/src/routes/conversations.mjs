import crypto from 'node:crypto';
import { HttpError, readJsonBody, requireAuth, sendJson } from '../httpHelpers.mjs';
import { validateId, validateStoredMessageInput, validateTitle, ValidationError } from '../security/validation.mjs';

export async function handleListConversations(req, res, { store, config, url }) {
  const auth = await requireAuth(req, store, config, { allowGuest: false });
  const rawLimit = Number.parseInt(url.searchParams.get('limit') ?? '20', 10);
  const limit = Number.isFinite(rawLimit) ? Math.min(Math.max(1, rawLimit), 50) : 20;

  let cursorUpdatedAt = null;
  let cursorId = null;
  const cursor = url.searchParams.get('cursor');
  if (cursor) {
    const colon = cursor.indexOf(':');
    if (colon <= 0) {
      throw new ValidationError('INVALID_CURSOR', 'Invalid pagination cursor.');
    }
    const ts = Number.parseInt(cursor.slice(0, colon), 10);
    const id = validateId(cursor.slice(colon + 1), 'cursor');
    if (!Number.isFinite(ts)) {
      throw new ValidationError('INVALID_CURSOR', 'Invalid pagination cursor.');
    }
    cursorUpdatedAt = ts;
    cursorId = id;
  }

  const result = await store.listConversations({
    userId: auth.userId,
    limit,
    cursorUpdatedAt,
    cursorId,
  });

  return sendJson(res, 200, result);
}

export async function handleCreateConversation(req, res, { store, config }) {
  const auth = await requireAuth(req, store, config, { allowGuest: false });
  const body = await readJsonBody(req, config.limits.authBodyBytes);

  const id = body?.id !== undefined && body?.id !== null ? validateId(body.id, 'id') : crypto.randomUUID();
  const title =
    body?.title !== undefined && body?.title !== null && String(body.title).trim() !== ''
      ? validateTitle(body.title, config.limits.maxTitleChars)
      : 'New Chat';
  const activeModelId =
    typeof body?.activeModelId === 'string' && body.activeModelId.trim()
      ? body.activeModelId.trim().slice(0, 160)
      : null;

  const existing = await store.getConversationForUser({ conversationId: id, userId: auth.userId });
  if (existing) {
    return sendJson(res, 200, { conversation: existing });
  }

  const conversation = await store.createConversation({
    id,
    userId: auth.userId,
    title,
    activeModelId,
    now: Date.now(),
  });
  return sendJson(res, 201, { conversation });
}

export async function handleGetConversationMessages(req, res, { store, config, conversationId, url }) {
  const auth = await requireAuth(req, store, config, { allowGuest: false });
  const id = validateId(conversationId, 'conversationId');
  const rawLimit = Number.parseInt(url.searchParams.get('limit') ?? '50', 10);
  const limit = Number.isFinite(rawLimit) ? Math.min(Math.max(1, rawLimit), 100) : 50;

  let beforeSeq = null;
  const cursor = url.searchParams.get('cursor');
  if (cursor !== null && cursor !== '') {
    const parsed = Number.parseInt(cursor, 10);
    if (!Number.isFinite(parsed) || parsed <= 0) {
      throw new ValidationError('INVALID_CURSOR', 'Invalid message pagination cursor.');
    }
    beforeSeq = parsed;
  }

  const result = await store.listMessagesForConversation({
    conversationId: id,
    userId: auth.userId,
    limit,
    beforeSeq,
  });
  if (!result) {
    throw new HttpError(404, 'CONVERSATION_NOT_FOUND', 'Conversation not found.');
  }
  return sendJson(res, 200, result);
}

export async function handleUpsertConversationMessages(req, res, { store, config, conversationId }) {
  const auth = await requireAuth(req, store, config, { allowGuest: false });
  const id = validateId(conversationId, 'conversationId');
  const body = await readJsonBody(req, config.limits.importBodyBytes);

  if (!Array.isArray(body?.messages) || body.messages.length === 0) {
    throw new ValidationError('INVALID_MESSAGES', 'A non-empty messages array is required.');
  }
  if (body.messages.length > config.limits.maxImportMessages) {
    throw new ValidationError(
      'TOO_MANY_MESSAGES',
      `Batch cannot exceed ${config.limits.maxImportMessages} messages.`,
      413,
    );
  }

  const normalized = body.messages.map((m, idx) => validateStoredMessageInput(m, idx, config.limits));
  const activeModelId =
    typeof body?.activeModelId === 'string' && body.activeModelId.trim()
      ? body.activeModelId.trim().slice(0, 160)
      : null;

  const saved = await store.upsertMessages({
    conversationId: id,
    userId: auth.userId,
    messages: normalized,
    activeModelId,
    now: Date.now(),
  });
  if (!saved) {
    throw new HttpError(404, 'CONVERSATION_NOT_FOUND', 'Conversation not found.');
  }
  return sendJson(res, 200, { messages: saved });
}

export async function handleRenameConversation(req, res, { store, config, conversationId }) {
  const auth = await requireAuth(req, store, config, { allowGuest: false });
  const id = validateId(conversationId, 'conversationId');
  const body = await readJsonBody(req, config.limits.authBodyBytes);
  const title = validateTitle(body?.title, config.limits.maxTitleChars);

  const updated = await store.renameConversationForUser({
    conversationId: id,
    userId: auth.userId,
    title,
    now: Date.now(),
  });
  if (!updated) {
    throw new HttpError(404, 'CONVERSATION_NOT_FOUND', 'Conversation not found.');
  }
  return sendJson(res, 200, { conversation: updated });
}

export async function handleDeleteConversation(req, res, { store, config, conversationId }) {
  const auth = await requireAuth(req, store, config, { allowGuest: false });
  const id = validateId(conversationId, 'conversationId');

  const deleted = await store.deleteConversationForUser({
    conversationId: id,
    userId: auth.userId,
  });
  if (!deleted) {
    throw new HttpError(404, 'CONVERSATION_NOT_FOUND', 'Conversation not found.');
  }
  return sendJson(res, 200, { deleted: true, conversationId: id });
}

export async function handleImportConversation(req, res, { store, config }) {
  const auth = await requireAuth(req, store, config, { allowGuest: false });
  const body = await readJsonBody(req, config.limits.importBodyBytes);

  if (!Array.isArray(body?.messages) || body.messages.length === 0) {
    throw new ValidationError('INVALID_MESSAGES', 'At least one message is required to save conversation.');
  }
  if (body.messages.length > config.limits.maxImportMessages) {
    throw new ValidationError(
      'TOO_MANY_MESSAGES',
      `Imported conversation cannot exceed ${config.limits.maxImportMessages} messages.`,
      413,
    );
  }

  const importBatchId =
    body?.importBatchId !== undefined && body?.importBatchId !== null
      ? validateId(body.importBatchId, 'importBatchId')
      : null;

  const title =
    body?.title !== undefined && body?.title !== null && String(body.title).trim() !== ''
      ? validateTitle(body.title, config.limits.maxTitleChars)
      : deriveDefaultTitle(body.messages);

  const activeModelId =
    typeof body?.activeModelId === 'string' && body.activeModelId.trim()
      ? body.activeModelId.trim().slice(0, 160)
      : null;

  const normalized = body.messages.map((m, idx) => validateStoredMessageInput(m, idx, config.limits));
  const result = await store.importConversation({
    userId: auth.userId,
    importBatchId,
    title,
    activeModelId,
    messages: normalized,
    now: Date.now(),
  });

  return sendJson(res, result.deduplicated ? 200 : 201, result);
}

function deriveDefaultTitle(messages) {
  const firstUser = messages.find((m) => String(m?.role).toLowerCase() === 'user' && typeof m?.content === 'string');
  const raw = firstUser?.content?.replace(/\s+/g, ' ').trim() || 'Imported Chat';
  return raw.length > 60 ? `${raw.slice(0, 57)}...` : raw;
}
