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

const VALID_PG_SSL_MODES = new Set(['auto', 'disable', 'require', 'verify-full', 'no-verify']);
const VALID_URL_SSL_MODES = new Set([
  'disable',
  'allow',
  'prefer',
  'require',
  'verify-ca',
  'verify-full',
  'no-verify',
]);
const VALID_URL_SSL_VALUES = new Set(['true', '1', 'false', '0', 'no-verify']);
const VALID_USE_LIBPQ_COMPAT_VALUES = new Set(['true', 'false']);
const VALID_SSL_NEGOTIATION_VALUES = new Set(['postgres', 'direct']);
const STRIPPED_SSL_QUERY_KEYS = new Set([
  'ssl',
  'sslmode',
  'sslcert',
  'sslkey',
  'sslrootcert',
  'uselibpqcompat',
]);
const WEAKENING_URL_SSL_MODES = new Set(['disable', 'allow', 'prefer', 'no-verify']);
const WEAKENING_URL_SSL_VALUES = new Set(['0', 'false', 'no-verify']);
const STRICT_URL_SSL_MODES = new Set(['require', 'verify-full', 'verify-ca']);
const STRICT_URL_SSL_VALUES = new Set(['true', '1']);

function collectDatabaseUrlSecrets(databaseUrl) {
  if (typeof databaseUrl !== 'string' || !databaseUrl.trim()) return [];
  const secrets = [databaseUrl.trim()];
  try {
    const parsed = new URL(databaseUrl.trim());
    if (parsed.password) {
      secrets.push(parsed.password, decodeURIComponent(parsed.password));
    }
  } catch {
    // Ignore malformed URL during secret collection
  }
  return [...new Set(secrets)].filter((item) => typeof item === 'string' && item.length >= 6);
}

const VALID_DNS_LABEL_REGEX = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/;

function normalizeHost(rawHost) {
  return String(rawHost ?? '')
    .trim()
    .toLowerCase()
    .replace(/^\[|\]$/g, '')
    .replace(/\.$/, '');
}

function isValidDnsHostname(host) {
  if (!host || host.length > 253) return false;
  const labels = host.split('.');
  return labels.every((label) => VALID_DNS_LABEL_REGEX.test(label));
}

function parseIpv6Groups(rawIp) {
  const ip = String(rawIp ?? '').trim().toLowerCase();
  if (!ip || ip.includes('%') || !net.isIPv6(ip)) {
    return null;
  }
  const doubleColonCount = ip.split('::').length - 1;
  if (doubleColonCount > 1) return null;

  const parseSegmentList = (seg) => {
    if (!seg) return [];
    const parts = seg.split(':');
    const out = [];
    for (let i = 0; i < parts.length; i += 1) {
      const part = parts[i];
      if (part.includes('.')) {
        if (i !== parts.length - 1 || !net.isIPv4(part)) return null;
        const octets = part.split('.').map((n) => Number.parseInt(n, 10));
        out.push((octets[0] << 8) | octets[1], (octets[2] << 8) | octets[3]);
      } else {
        if (!/^[0-9a-f]{1,4}$/.test(part)) return null;
        out.push(Number.parseInt(part, 16));
      }
    }
    return out;
  };

  if (doubleColonCount === 1) {
    const [headRaw, tailRaw] = ip.split('::');
    if (headRaw.includes('.') && tailRaw) return null;
    const head = parseSegmentList(headRaw);
    const tail = parseSegmentList(tailRaw);
    if (!head || !tail) return null;
    const missing = 8 - (head.length + tail.length);
    if (missing < 1) return null;
    return [...head, ...new Array(missing).fill(0), ...tail];
  }

  const groups = parseSegmentList(ip);
  if (!groups || groups.length !== 8) return null;
  return groups;
}

function classifyIpv4Octets(a, b) {
  if (a === 127) return 'loopback'; // 127.0.0.0/8
  if (
    a === 10 || // RFC 1918 10.0.0.0/8
    (a === 172 && b >= 16 && b <= 31) || // RFC 1918 172.16.0.0/12
    (a === 192 && b === 168) // RFC 1918 192.168.0.0/16
  ) {
    return 'private-ip';
  }
  // 0.0.0.0/8 (unspecified), 169.254.0.0/16 (link-local/metadata), 100.64.0.0/10 (CGNAT), and public IPs fail closed.
  return 'external';
}

function classifyIpAddress(rawIp) {
  const ip = normalizeHost(rawIp);
  if (!ip) return 'external';
  if (net.isIPv4(ip)) {
    const [a, b] = ip.split('.').map((part) => Number.parseInt(part, 10));
    return classifyIpv4Octets(a, b);
  }
  const groups = parseIpv6Groups(ip);
  if (!groups) return 'external';

  // ::1 (IPv6 loopback)
  if (
    groups[0] === 0 &&
    groups[1] === 0 &&
    groups[2] === 0 &&
    groups[3] === 0 &&
    groups[4] === 0 &&
    groups[5] === 0 &&
    groups[6] === 0 &&
    groups[7] === 1
  ) {
    return 'loopback';
  }

  // ::ffff:0:0/96 (IPv4-mapped IPv6, including Node URL canonicalized hex form ::ffff:7f00:1)
  if (
    groups[0] === 0 &&
    groups[1] === 0 &&
    groups[2] === 0 &&
    groups[3] === 0 &&
    groups[4] === 0 &&
    groups[5] === 0xffff
  ) {
    const a = (groups[6] >> 8) & 0xff;
    const b = groups[6] & 0xff;
    return classifyIpv4Octets(a, b);
  }

  // fc00::/7 (RFC 4193 IPv6 Unique Local Addresses)
  if ((groups[0] & 0xfe00) === 0xfc00) {
    return 'private-ip';
  }

  // :: (unspecified), fe80::/10 (link-local), and global unicast/multicast fail closed.
  return 'external';
}

function isLocalhostDnsName(host) {
  if (!host) return false;
  if (host === 'localhost') return true;
  if (!host.endsWith('.localhost')) return false;
  return isValidDnsHostname(host);
}

export function normalizeTrustedPgInternalHosts(value) {
  if (value === undefined || value === null || value === '') {
    return new Set();
  }
  let rawItems;
  if (typeof value === 'string') {
    const trimmed = value.trim();
    if (!trimmed) return new Set();
    rawItems = trimmed.split(',');
  } else if (value instanceof Set || Array.isArray(value)) {
    rawItems = [...value];
  } else {
    throw new Error(
      'SYPHER_PG_TRUSTED_INTERNAL_HOSTS must be a comma-separated string, array, or Set.',
    );
  }

  const out = new Set();
  for (const rawItem of rawItems) {
    const item = String(rawItem ?? '').trim().toLowerCase();
    if (!item) {
      throw new Error('SYPHER_PG_TRUSTED_INTERNAL_HOSTS must not contain empty host entries.');
    }
    if (item.includes('*')) {
      throw new Error(
        'Wildcards are not permitted in SYPHER_PG_TRUSTED_INTERNAL_HOSTS; specify exact hostnames only.',
      );
    }
    if (item.startsWith('.')) {
      throw new Error(
        'Suffix patterns are not permitted in SYPHER_PG_TRUSTED_INTERNAL_HOSTS; specify exact hostnames only.',
      );
    }
    if (/[\s/:?#[\]@%\\]/.test(item) || /[\x00-\x1f\x7f]/.test(item)) {
      throw new Error(
        `Invalid hostname entry '${item}' in SYPHER_PG_TRUSTED_INTERNAL_HOSTS.`,
      );
    }
    const host = item.endsWith('.') ? item.slice(0, -1) : item;
    if (
      net.isIP(host) ||
      /^\d+$/.test(host) ||
      /^0x[0-9a-f]+$/i.test(host) ||
      /^[0-9.]+$/.test(host)
    ) {
      throw new Error(
        `IP literals and numeric aliases are not permitted in SYPHER_PG_TRUSTED_INTERNAL_HOSTS ('${host}').`,
      );
    }
    if (!isValidDnsHostname(host)) {
      throw new Error(
        `Invalid hostname '${host}' in SYPHER_PG_TRUSTED_INTERNAL_HOSTS.`,
      );
    }
    const labels = host.split('.');
    const isSingleLabel = labels.length === 1;
    const isExactInternalFqdn = labels.length >= 2 && labels[labels.length - 1] === 'internal';
    if (!isSingleLabel && !isExactInternalFqdn) {
      throw new Error(
        `SYPHER_PG_TRUSTED_INTERNAL_HOSTS only permits exact single-label hostnames or exact '.internal' hostnames (rejected '${host}').`,
      );
    }
    out.add(host);
  }
  return out;
}

function classifySinglePgTarget({ effectiveHost, isUnixSocket, trustedSet }) {
  if (isUnixSocket) {
    return { classification: 'unix-socket', isLoopback: true, isPrivateOrInternal: true };
  }
  const host = normalizeHost(effectiveHost);
  if (!host) {
    // Empty host in postgresql:///db resolves to local Unix socket / localhost in pg.
    return { classification: 'loopback', isLoopback: true, isPrivateOrInternal: true };
  }
  if (isLocalhostDnsName(host)) {
    return { classification: 'loopback', isLoopback: true, isPrivateOrInternal: true };
  }
  if (net.isIP(host)) {
    const ipClass = classifyIpAddress(host);
    if (ipClass === 'loopback') {
      return { classification: 'loopback', isLoopback: true, isPrivateOrInternal: true };
    }
    if (ipClass === 'private-ip') {
      return { classification: 'private-ip', isLoopback: false, isPrivateOrInternal: true };
    }
    return { classification: 'external', isLoopback: false, isPrivateOrInternal: false };
  }
  if (trustedSet.has(host)) {
    return {
      classification: 'trusted-internal-allowlist',
      isLoopback: false,
      isPrivateOrInternal: true,
    };
  }
  // Unallowlisted single-label hostnames, .internal/.local suffixes, non-canonical numeric aliases,
  // and public DNS names all fail closed as external.
  return { classification: 'external', isLoopback: false, isPrivateOrInternal: false };
}

export function classifyPgHost(
  effectiveHost,
  { isUnixSocket = false, hostaddr = '', trustedInternalHosts = '' } = {},
) {
  const trustedSet =
    trustedInternalHosts instanceof Set
      ? trustedInternalHosts
      : normalizeTrustedPgInternalHosts(trustedInternalHosts);

  const hostResult = classifySinglePgTarget({ effectiveHost, isUnixSocket, trustedSet });

  if (!hostaddr) {
    return hostResult;
  }

  const addrClass = classifyIpAddress(hostaddr);
  if (addrClass === 'external') {
    return { classification: 'external', isLoopback: false, isPrivateOrInternal: false };
  }

  if (!hostResult.isPrivateOrInternal) {
    // Never let a loopback/private hostaddr disguise an external or unallowlisted effectiveHost.
    return { classification: 'external', isLoopback: false, isPrivateOrInternal: false };
  }

  if (addrClass === 'loopback' && hostResult.isLoopback) {
    return { classification: hostResult.classification, isLoopback: true, isPrivateOrInternal: true };
  }

  return {
    classification:
      addrClass === 'private-ip' ? 'private-ip' : hostResult.classification,
    isLoopback: false,
    isPrivateOrInternal: true,
  };
}

function isPrivateOrInternalPostgresHost(
  effectiveHost,
  isUnixSocket = false,
  hostaddr = '',
  trustedInternalHosts = '',
) {
  return classifyPgHost(effectiveHost, { isUnixSocket, hostaddr, trustedInternalHosts })
    .isPrivateOrInternal;
}

export function normalizePgSslMode(sslMode = 'auto') {
  if (sslMode === undefined || sslMode === null || String(sslMode).trim() === '') {
    return 'auto';
  }
  const mode = String(sslMode).trim().toLowerCase();
  if (!VALID_PG_SSL_MODES.has(mode)) {
    throw new Error(
      `Invalid SYPHER_PG_SSL_MODE '${mode}'. Expected one of: auto, disable, require, verify-full, no-verify.`,
    );
  }
  return mode;
}

function inspectPgConnectionString(
  databaseUrl,
  { trustedInternalHosts = process.env.SYPHER_PG_TRUSTED_INTERNAL_HOSTS ?? '' } = {},
) {
  const trustedSet =
    trustedInternalHosts instanceof Set
      ? trustedInternalHosts
      : normalizeTrustedPgInternalHosts(trustedInternalHosts);

  if (typeof databaseUrl !== 'string' || !databaseUrl.trim()) {
    throw new Error('PostgreSQL DATABASE_URL must be a non-empty string.');
  }
  const trimmed = databaseUrl.trim();
  if (trimmed.startsWith('/')) {
    const [socketPath] = trimmed.split(' ');
    return {
      isUnixSocket: true,
      isLoopback: true,
      isPrivateOrInternal: true,
      hostClassification: 'unix-socket',
      effectiveHost: socketPath,
      hostaddr: '',
      sslParams: {},
      parsed: null,
      sanitizedUrl: trimmed,
    };
  }

  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    throw new Error('Invalid PostgreSQL DATABASE_URL.');
  }

  if (
    parsed.protocol !== 'postgres:' &&
    parsed.protocol !== 'postgresql:' &&
    parsed.protocol !== 'socket:'
  ) {
    throw new Error(`Unsupported PostgreSQL connection protocol '${parsed.protocol}'.`);
  }

  const sslParams = {};
  const seenHosts = [];
  const seenHostAddrs = [];

  for (const [rawKey, rawVal] of parsed.searchParams.entries()) {
    const keyLower = rawKey.toLowerCase();
    const valTrimmed = rawVal.trim();
    const valLower = valTrimmed.toLowerCase();

    if (keyLower === 'sslcert' || keyLower === 'sslkey' || keyLower === 'sslrootcert') {
      throw new Error(
        `Unsupported PostgreSQL URL parameter '${keyLower}'; filesystem certificate paths in DATABASE_URL are not permitted.`,
      );
    }

    if (STRIPPED_SSL_QUERY_KEYS.has(keyLower) || keyLower === 'sslnegotiation') {
      if (Object.hasOwn(sslParams, keyLower) && sslParams[keyLower] !== valLower) {
        throw new Error(
          `Conflicting duplicate '${keyLower}' parameters in PostgreSQL DATABASE_URL.`,
        );
      }
      if (keyLower === 'ssl' && !VALID_URL_SSL_VALUES.has(valLower)) {
        throw new Error(`Unsupported PostgreSQL URL parameter ssl='${valLower}'.`);
      }
      if (keyLower === 'sslmode' && !VALID_URL_SSL_MODES.has(valLower)) {
        throw new Error(`Unsupported PostgreSQL URL parameter sslmode='${valLower}'.`);
      }
      if (keyLower === 'uselibpqcompat' && !VALID_USE_LIBPQ_COMPAT_VALUES.has(valLower)) {
        throw new Error(`Unsupported PostgreSQL URL parameter uselibpqcompat='${valLower}'.`);
      }
      if (keyLower === 'sslnegotiation' && !VALID_SSL_NEGOTIATION_VALUES.has(valLower)) {
        throw new Error(`Unsupported PostgreSQL URL parameter sslnegotiation='${valLower}'.`);
      }
      sslParams[keyLower] = valLower;
    } else if (keyLower === 'host') {
      if (!valTrimmed) {
        throw new Error("Invalid empty 'host' query parameter in PostgreSQL DATABASE_URL.");
      }
      seenHosts.push(valTrimmed);
    } else if (keyLower === 'hostaddr') {
      if (!valTrimmed) {
        throw new Error("Invalid empty 'hostaddr' query parameter in PostgreSQL DATABASE_URL.");
      }
      seenHostAddrs.push(valTrimmed);
    }
  }

  if (new Set(seenHosts).size > 1) {
    throw new Error("Conflicting duplicate 'host' parameters in PostgreSQL DATABASE_URL.");
  }
  if (new Set(seenHostAddrs).size > 1) {
    throw new Error("Conflicting duplicate 'hostaddr' parameters in PostgreSQL DATABASE_URL.");
  }

  const queryHost = seenHosts[seenHosts.length - 1] ?? '';
  const hostaddr = seenHostAddrs[seenHostAddrs.length - 1] ?? '';
  if (
    hostaddr &&
    (hostaddr.includes('%') || !net.isIP(normalizeHost(hostaddr)) || /[\x00-\x20\x7f]/.test(hostaddr))
  ) {
    throw new Error("Invalid PostgreSQL URL parameter 'hostaddr'.");
  }

  const authorityHost = parsed.hostname.replace(/^\[|\]$/g, '');
  let decodedAuthorityHost = authorityHost;
  try {
    decodedAuthorityHost = decodeURIComponent(authorityHost);
  } catch {
    throw new Error('Invalid PostgreSQL DATABASE_URL hostname encoding.');
  }

  if (parsed.protocol === 'socket:' && (queryHost || hostaddr)) {
    throw new Error("Conflicting 'socket:' URL protocol and 'host'/'hostaddr' query parameters.");
  }

  if (
    decodedAuthorityHost &&
    queryHost &&
    normalizeHost(decodedAuthorityHost) !== normalizeHost(queryHost)
  ) {
    throw new Error("Conflicting authority host and 'host' query parameter in PostgreSQL DATABASE_URL.");
  }

  const effectiveHost =
    parsed.protocol === 'socket:' ? decodeURI(parsed.pathname) : queryHost || decodedAuthorityHost;

  if (/[\x00-\x1f\x7f]/.test(effectiveHost)) {
    throw new Error('Invalid control characters in PostgreSQL DATABASE_URL host.');
  }

  if (parsed.protocol !== 'socket:' && !effectiveHost && !parsed.pathname.slice(1)) {
    throw new Error('Invalid PostgreSQL DATABASE_URL: missing host or database target.');
  }

  const isUnixSocket = parsed.protocol === 'socket:' || effectiveHost.startsWith('/');
  if (isUnixSocket && hostaddr) {
    throw new Error("Conflicting Unix socket target and 'hostaddr' parameter in PostgreSQL DATABASE_URL.");
  }

  const hostClass = classifyPgHost(effectiveHost, {
    isUnixSocket,
    hostaddr,
    trustedInternalHosts: trustedSet,
  });

  const sanitized = new URL(parsed.toString());
  for (const key of [...sanitized.searchParams.keys()]) {
    if (STRIPPED_SSL_QUERY_KEYS.has(key.toLowerCase())) {
      sanitized.searchParams.delete(key);
    }
  }

  return {
    isUnixSocket,
    isLoopback: hostClass.isLoopback,
    isPrivateOrInternal: hostClass.isPrivateOrInternal,
    hostClassification: hostClass.classification,
    effectiveHost,
    hostaddr,
    sslParams,
    parsed,
    sanitizedUrl: sanitized.toString(),
  };
}

function resolvePgSslOptionFromInfo(
  info,
  sslMode = 'auto',
  nodeEnv = process.env.NODE_ENV ?? 'development',
) {
  const mode = normalizePgSslMode(sslMode);
  const isProduction = String(nodeEnv ?? 'development').trim().toLowerCase() === 'production';
  const { sslParams, isLoopback, isPrivateOrInternal } = info;

  if (mode === 'disable') {
    if (isProduction && !isPrivateOrInternal) {
      throw new Error(
        "Refusing insecure SYPHER_PG_SSL_MODE='disable' for external PostgreSQL host in production; verified TLS ('require', 'verify-full', or 'auto') is required.",
      );
    }
    if (sslParams.sslnegotiation === 'direct') {
      throw new Error(
        "PostgreSQL URL parameter 'sslnegotiation=direct' conflicts with SYPHER_PG_SSL_MODE=disable.",
      );
    }
    return false;
  }
  if (mode === 'no-verify') {
    if (isProduction && !isPrivateOrInternal) {
      throw new Error(
        "Refusing unverified SYPHER_PG_SSL_MODE='no-verify' for external PostgreSQL host in production; verified TLS ('require', 'verify-full', or 'auto') is required.",
      );
    }
    return { rejectUnauthorized: false };
  }
  if (mode === 'require' || mode === 'verify-full') {
    return { rejectUnauthorized: true };
  }

  // mode === 'auto'
  const urlSslMode = sslParams.sslmode ?? '';
  const urlSsl = sslParams.ssl ?? '';
  const useLibpqCompat = sslParams.uselibpqcompat === 'true';

  const hasWeakeningParam =
    WEAKENING_URL_SSL_MODES.has(urlSslMode) ||
    WEAKENING_URL_SSL_VALUES.has(urlSsl) ||
    useLibpqCompat;

  const hasStrictTlsParam =
    !useLibpqCompat &&
    (STRICT_URL_SSL_MODES.has(urlSslMode) || STRICT_URL_SSL_VALUES.has(urlSsl));

  if (!isPrivateOrInternal) {
    if (hasWeakeningParam) {
      throw new Error(
        "External PostgreSQL connection string cannot disable or weaken TLS verification in 'auto' mode.",
      );
    }
    return { rejectUnauthorized: true };
  }

  if (isLoopback) {
    if (hasStrictTlsParam) return { rejectUnauthorized: true };
    if (
      urlSslMode === 'no-verify' ||
      urlSsl === 'no-verify' ||
      (useLibpqCompat && (urlSslMode === 'require' || urlSslMode === 'prefer'))
    ) {
      return { rejectUnauthorized: false };
    }
    if (
      urlSslMode === 'disable' ||
      urlSslMode === 'allow' ||
      urlSslMode === 'prefer' ||
      urlSsl === '0' ||
      urlSsl === 'false'
    ) {
      if (sslParams.sslnegotiation === 'direct') {
        throw new Error(
          "PostgreSQL URL parameter 'sslnegotiation=direct' conflicts with disabled TLS.",
        );
      }
      return false;
    }
    if (sslParams.sslnegotiation === 'direct') {
      return { rejectUnauthorized: true };
    }
    return false;
  }

  // Private IP literal (RFC 1918 / RFC 4193 IPv6 ULA) or explicitly allowlisted exact internal host
  if (hasStrictTlsParam) return { rejectUnauthorized: true };
  if (urlSslMode === 'disable' || urlSsl === '0' || urlSsl === 'false') {
    if (sslParams.sslnegotiation === 'direct') {
      throw new Error(
        "PostgreSQL URL parameter 'sslnegotiation=direct' conflicts with disabled TLS.",
      );
    }
    return false;
  }
  if (
    urlSslMode === 'no-verify' ||
    urlSslMode === 'allow' ||
    urlSsl === 'no-verify' ||
    (useLibpqCompat && (urlSslMode === 'require' || urlSslMode === 'prefer'))
  ) {
    return { rejectUnauthorized: false };
  }
  if (sslParams.sslnegotiation === 'direct') {
    return { rejectUnauthorized: true };
  }
  return undefined;
}

export function resolvePgSslOption(
  databaseUrl,
  sslMode = 'auto',
  {
    nodeEnv = process.env.NODE_ENV ?? 'development',
    trustedInternalHosts = process.env.SYPHER_PG_TRUSTED_INTERNAL_HOSTS ?? '',
  } = {},
) {
  const info = inspectPgConnectionString(databaseUrl, { trustedInternalHosts });
  return resolvePgSslOptionFromInfo(info, sslMode, nodeEnv);
}

export function buildPgPoolConfig(
  databaseUrl,
  {
    sslMode = 'auto',
    statementTimeoutMs = 30_000,
    nodeEnv = process.env.NODE_ENV ?? 'development',
    trustedInternalHosts = process.env.SYPHER_PG_TRUSTED_INTERNAL_HOSTS ?? '',
  } = {},
) {
  const info = inspectPgConnectionString(databaseUrl, { trustedInternalHosts });
  const ssl = resolvePgSslOptionFromInfo(info, sslMode, nodeEnv);
  let connectionString = info.sanitizedUrl;

  if (ssl === false && info.parsed && info.sslParams.sslnegotiation) {
    const cleaned = new URL(connectionString);
    for (const key of [...cleaned.searchParams.keys()]) {
      if (key.toLowerCase() === 'sslnegotiation') {
        cleaned.searchParams.delete(key);
      }
    }
    connectionString = cleaned.toString();
  }

  return {
    connectionString,
    max: 10,
    idleTimeoutMillis: 30_000,
    connectionTimeoutMillis: 10_000,
    statement_timeout: statementTimeoutMs,
    ...(ssl !== undefined ? { ssl } : {}),
  };
}

export function assertEffectiveClientSsl(client, expectedSsl) {
  const paramSsl = client?.connectionParameters?.ssl;
  const clientSsl = client?.ssl;
  const connSsl = client?.connection?.ssl;

  if (expectedSsl === undefined) return;

  if (expectedSsl === false) {
    if (paramSsl !== false || clientSsl !== false || connSsl !== false) {
      throw new Error('PostgreSQL client effective SSL configuration unexpectedly enabled TLS.');
    }
    return;
  }

  if (expectedSsl && typeof expectedSsl === 'object' && expectedSsl.rejectUnauthorized === true) {
    const isVerifiedSslObj = (val) =>
      Boolean(
        val &&
          typeof val === 'object' &&
          val.rejectUnauthorized === true &&
          val.checkServerIdentity === undefined,
      );

    if (!isVerifiedSslObj(paramSsl) || !isVerifiedSslObj(clientSsl) || !isVerifiedSslObj(connSsl)) {
      throw new Error(
        'PostgreSQL client effective SSL configuration lost certificate verification.',
      );
    }
    return;
  }

  if (expectedSsl && typeof expectedSsl === 'object' && expectedSsl.rejectUnauthorized === false) {
    if (!paramSsl || typeof paramSsl !== 'object' || paramSsl.rejectUnauthorized !== false) {
      throw new Error('PostgreSQL client effective SSL configuration mismatch.');
    }
  }
}

export class PostgresStore {
  constructor(
    databaseUrl,
    {
      sslMode = 'auto',
      statementTimeoutMs = 30_000,
      nodeEnv = process.env.NODE_ENV ?? 'development',
      trustedInternalHosts = process.env.SYPHER_PG_TRUSTED_INTERNAL_HOSTS ?? '',
      createPool = null,
    } = {},
  ) {
    this.databaseUrl = databaseUrl;
    this.sslMode = sslMode;
    this.statementTimeoutMs = statementTimeoutMs;
    this.nodeEnv = nodeEnv;
    this.trustedInternalHosts = [...normalizeTrustedPgInternalHosts(trustedInternalHosts)];
    this.createPool = createPool;
    this.pool = null;
    buildPgPoolConfig(this.databaseUrl, {
      sslMode: this.sslMode,
      statementTimeoutMs: this.statementTimeoutMs,
      nodeEnv: this.nodeEnv,
      trustedInternalHosts: this.trustedInternalHosts,
    });
  }

  async ensurePool() {
    if (this.pool) return this.pool;
    const poolConfig = buildPgPoolConfig(this.databaseUrl, {
      sslMode: this.sslMode,
      statementTimeoutMs: this.statementTimeoutMs,
      nodeEnv: this.nodeEnv,
      trustedInternalHosts: this.trustedInternalHosts,
    });
    const expectedSsl = Object.hasOwn(poolConfig, 'ssl') ? poolConfig.ssl : undefined;

    if (typeof this.createPool === 'function') {
      this.pool = await this.createPool(poolConfig, { assertEffectiveClientSsl });
    } else {
      let pg;
      try {
        pg = await import('pg');
      } catch {
        throw new Error(
          'PostgreSQL DATABASE_URL is configured, but the "pg" package is not installed. Run "npm install" inside backend/.',
        );
      }
      const pgModule = pg.default ?? pg;
      const { Pool, Client: BaseClient } = pgModule;
      class VerifiedSslClient extends BaseClient {
        constructor(clientConfig) {
          super(clientConfig);
          assertEffectiveClientSsl(this, expectedSsl);
        }
      }
      this.pool = new Pool({
        ...poolConfig,
        Client: VerifiedSslClient,
      });
    }

    const dbSecrets = collectDatabaseUrlSecrets(this.databaseUrl);
    if (typeof this.pool?.on === 'function') {
      this.pool.on('error', (err) => {
        console.error(
          '[sypher-cloud] PostgreSQL pool idle client error:',
          err?.code || sanitizeMessage(err?.message ?? 'unknown', dbSecrets),
        );
      });
    }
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
