const USERNAME_REGEX = /^[a-zA-Z0-9][a-zA-Z0-9._-]{2,31}$/;
const VALID_ROLES = new Set(['system', 'user', 'assistant', 'error']);
const VALID_CHAT_REQUEST_ROLES = new Set(['system', 'user', 'assistant']);
const VALID_STATUSES = new Set(['COMPLETED', 'CANCELLED', 'FAILED', 'STREAMING', 'PENDING']);

export class ValidationError extends Error {
  constructor(code, message, status = 400) {
    super(message);
    this.code = code;
    this.status = status;
  }
}

export function validateUsername(raw) {
  if (typeof raw !== 'string') {
    throw new ValidationError('INVALID_USERNAME', 'Username is required.');
  }
  const trimmed = raw.trim();
  if (!USERNAME_REGEX.test(trimmed)) {
    throw new ValidationError(
      'INVALID_USERNAME',
      'Username must be 3–32 characters using letters, numbers, dots, hyphens, or underscores.',
    );
  }
  return trimmed;
}

export function validatePassword(raw) {
  if (typeof raw !== 'string' || raw.length < 8 || raw.length > 128) {
    throw new ValidationError(
      'INVALID_PASSWORD',
      'Password must be between 8 and 128 characters.',
    );
  }
  return raw;
}

export function validateInstallId(raw) {
  if (raw === undefined || raw === null || raw === '') {
    return null;
  }
  if (typeof raw !== 'string' || raw.length < 8 || raw.length > 128 || !/^[a-zA-Z0-9_-]+$/.test(raw)) {
    throw new ValidationError('INVALID_INSTALL_ID', 'Invalid client install identifier.');
  }
  return raw;
}

export function validateId(raw, fieldName = 'id') {
  if (typeof raw !== 'string' || raw.length < 1 || raw.length > 128 || !/^[a-zA-Z0-9._:-]+$/.test(raw)) {
    throw new ValidationError('INVALID_ID', `Invalid ${fieldName}.`);
  }
  return raw;
}

export function validateTitle(raw, maxChars = 120) {
  if (typeof raw !== 'string') {
    throw new ValidationError('INVALID_TITLE', 'Conversation title is required.');
  }
  const cleaned = raw.replace(/[\u0000-\u001F\u007F]/g, ' ').replace(/\s+/g, ' ').trim();
  if (!cleaned) {
    throw new ValidationError('INVALID_TITLE', 'Conversation title cannot be empty.');
  }
  return cleaned.slice(0, maxChars);
}

export function validateChatStreamBody(body, limits) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) {
    throw new ValidationError('INVALID_PAYLOAD', 'JSON request object required.');
  }

  const modelId = typeof body.modelId === 'string' ? body.modelId.trim() : '';
  if (!modelId || modelId.length > 160) {
    throw new ValidationError('INVALID_MODEL', 'A valid modelId is required.');
  }

  if (!Array.isArray(body.messages) || body.messages.length === 0) {
    throw new ValidationError('INVALID_MESSAGES', 'At least one chat message is required.');
  }
  if (body.messages.length > limits.maxMessagesPerChat) {
    throw new ValidationError(
      'TOO_MANY_MESSAGES',
      `Chat context cannot exceed ${limits.maxMessagesPerChat} messages.`,
    );
  }

  const normalizedMessages = body.messages.map((msg, idx) => {
    if (!msg || typeof msg !== 'object') {
      throw new ValidationError('INVALID_MESSAGES', `Invalid message at index ${idx}.`);
    }
    const role = typeof msg.role === 'string' ? msg.role.toLowerCase() : '';
    if (!VALID_CHAT_REQUEST_ROLES.has(role)) {
      throw new ValidationError('INVALID_ROLE', `Unsupported message role '${role}'.`);
    }
    if (typeof msg.content !== 'string' || !msg.content.trim()) {
      throw new ValidationError('EMPTY_MESSAGE', `Message content at index ${idx} cannot be empty.`);
    }
    if (msg.content.length > limits.maxMessageChars) {
      throw new ValidationError(
        'MESSAGE_TOO_LONG',
        `Message at index ${idx} exceeds ${limits.maxMessageChars} characters.`,
        413,
      );
    }
    return {
      role,
      content: msg.content,
    };
  });

  if (!normalizedMessages.some((msg) => msg.role === 'user' || msg.role === 'assistant')) {
    throw new ValidationError(
      'NO_USER_MESSAGES',
      'At least one user or assistant message is required.',
    );
  }

  const conversationId =
    body.conversationId !== undefined && body.conversationId !== null
      ? validateId(body.conversationId, 'conversationId')
      : null;
  const userMessageId =
    body.userMessageId !== undefined && body.userMessageId !== null
      ? validateId(body.userMessageId, 'userMessageId')
      : null;
  const assistantMessageId =
    body.assistantMessageId !== undefined && body.assistantMessageId !== null
      ? validateId(body.assistantMessageId, 'assistantMessageId')
      : null;

  const systemDirective =
    typeof body.systemDirective === 'string' && body.systemDirective.trim()
      ? body.systemDirective.slice(0, 8000)
      : null;

  return {
    modelId,
    messages: normalizedMessages,
    systemDirective,
    conversationId,
    userMessageId,
    assistantMessageId,
  };
}

export function validateStoredMessageInput(msg, index, limits) {
  if (!msg || typeof msg !== 'object') {
    throw new ValidationError('INVALID_MESSAGES', `Invalid message at index ${index}.`);
  }
  const clientMessageId = validateId(msg.id ?? msg.clientMessageId, `messages[${index}].id`);
  const role = typeof msg.role === 'string' ? msg.role.toLowerCase() : '';
  if (!VALID_ROLES.has(role)) {
    throw new ValidationError('INVALID_ROLE', `Unsupported message role at index ${index}.`);
  }
  if (typeof msg.content !== 'string') {
    throw new ValidationError('INVALID_MESSAGES', `Message content must be a string at index ${index}.`);
  }
  if (msg.content.length > limits.maxMessageChars) {
    throw new ValidationError(
      'MESSAGE_TOO_LONG',
      `Message at index ${index} exceeds ${limits.maxMessageChars} characters.`,
      413,
    );
  }
  const status = typeof msg.status === 'string' && VALID_STATUSES.has(msg.status.toUpperCase())
    ? msg.status.toUpperCase()
    : 'COMPLETED';

  const timestampEpochMs =
    typeof msg.timestampEpochMs === 'number' && Number.isFinite(msg.timestampEpochMs) && msg.timestampEpochMs > 0
      ? Math.trunc(msg.timestampEpochMs)
      : Date.now();

  const statusLabel = typeof msg.statusLabel === 'string' && msg.statusLabel.trim()
    ? msg.statusLabel.trim().slice(0, 120)
    : role === 'user'
      ? 'You'
      : 'Assistant';

  const toNullableInt = (val) =>
    typeof val === 'number' && Number.isFinite(val) && val >= 0 ? Math.trunc(val) : null;

  return {
    clientMessageId,
    role,
    content: msg.content,
    status,
    statusLabel,
    modelId: typeof msg.modelId === 'string' ? msg.modelId.slice(0, 160) : null,
    providerId: typeof msg.providerId === 'string' ? msg.providerId.slice(0, 80) : null,
    errorDetail: typeof msg.errorDetail === 'string' ? msg.errorDetail.slice(0, 500) : null,
    retryable: Boolean(msg.retryable),
    inputTokens: toNullableInt(msg.inputTokens),
    outputTokens: toNullableInt(msg.outputTokens),
    totalTokens: toNullableInt(msg.totalTokens),
    createdAt: timestampEpochMs,
  };
}
