import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import tls from 'node:tls';
import { fileURLToPath } from 'node:url';
import { loadConfig } from '../src/config.mjs';
import { createStore } from '../src/db/createStore.mjs';
import {
  PostgresStore,
  assertEffectiveClientSsl,
  buildPgPoolConfig,
  classifyPgHost,
  normalizeTrustedPgInternalHosts,
  resolvePgSslOption,
} from '../src/db/postgresStore.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const RENDER_YAML_PATH = path.resolve(__dirname, '../render.yaml');
const ENV_EXAMPLE_PATH = path.resolve(__dirname, '../.env.example');

let realPgModule = null;
try {
  const imported = await import('pg');
  realPgModule = imported.default ?? imported;
} catch {
  realPgModule = null;
}

const REQUIRE_REAL_PG = process.env.SYPHER_REQUIRE_REAL_PG === '1';
if (REQUIRE_REAL_PG && !realPgModule) {
  throw new Error('SYPHER_REQUIRE_REAL_PG=1 is set, but the "pg" package could not be imported.');
}

function parseRenderEnvEntries(yamlText) {
  const entries = new Map();
  let currentKey = null;
  for (const rawLine of yamlText.split(/\r?\n/)) {
    const trimmed = rawLine.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const keyMatch = rawLine.match(/^\s*-\s*key:\s*([A-Z0-9_]+)\s*$/);
    if (keyMatch) {
      currentKey = keyMatch[1];
      entries.set(currentKey, {});
      continue;
    }
    if (currentKey) {
      const propMatch = rawLine.match(/^\s{8}(value|sync|generateValue):\s*(.+?)\s*$/);
      if (propMatch) {
        const [, prop, val] = propMatch;
        entries.get(currentKey)[prop] = val.replace(/^"(.*)"$/, '$1');
      } else if (/^\S/.test(rawLine) || /^\s{2}-\s*type:/.test(rawLine)) {
        currentKey = null;
      }
    }
  }
  return entries;
}

function generateSelfSignedCertPair() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'sypher-pg-tls-'));
  const keyPath = path.join(tmpDir, 'server.key');
  const certPath = path.join(tmpDir, 'server.crt');
  try {
    execFileSync(
      'openssl',
      [
        'req',
        '-x509',
        '-newkey',
        'rsa:2048',
        '-nodes',
        '-keyout',
        keyPath,
        '-out',
        certPath,
        '-days',
        '1',
        '-subj',
        '/CN=127.0.0.1',
        '-addext',
        'subjectAltName=IP:127.0.0.1,DNS:localhost',
      ],
      { stdio: 'ignore' },
    );
    return {
      key: fs.readFileSync(keyPath),
      cert: fs.readFileSync(certPath),
    };
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

async function startFakePgTlsServer({ key, cert }) {
  const observed = {
    sslRequestCount: 0,
    cleartextStartupCount: 0,
    tlsErrorCodes: [],
  };
  const server = net.createServer((socket) => {
    socket.once('data', (chunk) => {
      // PostgreSQL SSLRequest packet: Int32(8), Int32(80877103) = 0x04d2162f
      const isSslRequest =
        chunk.length === 8 && chunk.readInt32BE(0) === 8 && chunk.readInt32BE(4) === 80877103;
      if (!isSslRequest) {
        observed.cleartextStartupCount += 1;
        socket.end();
        return;
      }
      observed.sslRequestCount += 1;
      socket.write('S', () => {
        const tlsSocket = new tls.TLSSocket(socket, {
          isServer: true,
          key,
          cert,
        });
        tlsSocket.on('error', (err) => {
          observed.tlsErrorCodes.push(err?.code || err?.message || 'tls_error');
        });
        tlsSocket.on('data', () => {
          tlsSocket.end();
        });
      });
    });
    socket.on('error', () => {});
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const addr = server.address();
  return {
    port: addr.port,
    observed,
    async close() {
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

test('Phase 13A: backend/render.yaml is Neon-compatible, avoids expiring Render Postgres, and enforces FREE_ONLY defaults', () => {
  const yaml = fs.readFileSync(RENDER_YAML_PATH, 'utf8');
  const envEntries = parseRenderEnvEntries(yaml);

  assert.equal(/^\s*databases:\s*$/m.test(yaml), false, 'render.yaml must not provision Render databases');
  assert.equal(yaml.includes('sypher-cloud-db'), false, 'render.yaml must not bind sypher-cloud-db');
  assert.equal(yaml.includes('fromDatabase:'), false, 'render.yaml must not use fromDatabase');

  assert.deepEqual(envEntries.get('DATABASE_URL'), { sync: 'false' });
  assert.deepEqual(envEntries.get('SYPHER_PG_SSL_MODE'), { value: 'require' });
  assert.deepEqual(envEntries.get('SYPHER_DATABASE_STATEMENT_TIMEOUT_MS'), { value: '30000' });
  assert.deepEqual(envEntries.get('NODE_ENV'), { value: 'production' });
  assert.deepEqual(envEntries.get('SYPHER_TRUST_PROXY'), { value: 'true' });
  assert.deepEqual(envEntries.get('SYPHER_TRUST_PROXY_HOPS'), { value: '1' });
  assert.deepEqual(envEntries.get('SYPHER_ACCESS_TOKEN_SECRET'), { generateValue: 'true' });
  assert.deepEqual(envEntries.get('SYPHER_ABUSE_HMAC_SECRET'), { generateValue: 'true' });
  assert.deepEqual(envEntries.get('SYPHER_BILLING_MODE'), { value: 'FREE_ONLY' });

  assert.deepEqual(envEntries.get('SYPHER_GROQ_FREE_PLAN_CONFIRMED'), { value: 'false' });
  assert.deepEqual(envEntries.get('SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED'), { value: 'false' });
  assert.deepEqual(envEntries.get('SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED'), { value: 'false' });
  assert.deepEqual(envEntries.get('SYPHER_CLOUDFLARE_OVERAGE_PROTECTED'), { value: 'false' });
  assert.equal(envEntries.has('OPENAI_API_KEY'), false);
  assert.equal(envEntries.has('ANTHROPIC_API_KEY'), false);

  assert.match(yaml, /buildCommand:\s*npm install --omit=dev --ignore-scripts && node -e "import\('pg'\)/);
  assert.match(yaml, /preDeployCommand:\s*node src\/migrate\.mjs/);
  assert.match(yaml, /startCommand:\s*node src\/index\.mjs/);
  assert.match(yaml, /healthCheckPath:\s*\/health/);
});

test('Phase 13A: backend/.env.example preserves safe FREE_ONLY defaults and documents variable classifications', () => {
  const envExample = fs.readFileSync(ENV_EXAMPLE_PATH, 'utf8');
  assert.match(envExample, /\[REQUIRED/);
  assert.match(envExample, /\[OPERATOR-CONFIRMED\]/);
  assert.match(envExample, /\[OPTIONAL/);
  assert.match(envExample, /^SYPHER_BILLING_MODE=FREE_ONLY$/m);
  assert.match(envExample, /^SYPHER_GROQ_FREE_PLAN_CONFIRMED=false$/m);
  assert.match(envExample, /^SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED=false$/m);
  assert.match(envExample, /^SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED=false$/m);
  assert.match(envExample, /^SYPHER_CLOUDFLARE_OVERAGE_PROTECTED=false$/m);
  assert.match(envExample, /^SYPHER_TRUST_PROXY=false$/m);
});

test('Phase 13A: Render + Neon production config cannot silently enable paid or unconfirmed inference and enforces verified Neon TLS', () => {
  const neonDirectUrl =
    'postgresql://neondb_owner:example_pw@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb?sslmode=require';
  const neonDirectNoQuery =
    'postgresql://neondb_owner:example_pw@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb';

  assert.deepEqual(resolvePgSslOption(neonDirectUrl, 'require'), { rejectUnauthorized: true });
  assert.deepEqual(resolvePgSslOption(neonDirectNoQuery, 'require'), { rejectUnauthorized: true });
  assert.deepEqual(resolvePgSslOption(neonDirectUrl, 'auto'), { rejectUnauthorized: true });
  assert.deepEqual(resolvePgSslOption(neonDirectNoQuery, 'auto'), { rejectUnauthorized: true });

  assert.throws(
    () => loadConfig({ NODE_ENV: 'production', DATABASE_URL: neonDirectUrl }),
    /SYPHER_ACCESS_TOKEN_SECRET is required in production/,
  );

  const cfg = loadConfig({
    NODE_ENV: 'production',
    DATABASE_URL: neonDirectUrl,
    SYPHER_PG_SSL_MODE: 'require',
    SYPHER_TRUST_PROXY: 'true',
    SYPHER_TRUST_PROXY_HOPS: '1',
    SYPHER_ACCESS_TOKEN_SECRET: 'test-only-render-neon-secret-at-least-32-characters',
    SYPHER_ABUSE_HMAC_SECRET: 'test-only-abuse-hmac-secret-at-least-32-characters',
    SYPHER_BILLING_MODE: 'FREE_ONLY',
    SYPHER_GROQ_FREE_PLAN_CONFIRMED: 'false',
    SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED: 'false',
    SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED: 'false',
    SYPHER_CLOUDFLARE_OVERAGE_PROTECTED: 'false',
    OPENAI_API_KEY: 'sk-test-blocked-in-free-only',
    ANTHROPIC_API_KEY: 'sk-ant-test-blocked-in-free-only',
    GROQ_API_KEY: 'gsk-test-unconfirmed',
    GEMINI_API_KEY: 'AIza-test-unconfirmed',
    CLOUDFLARE_ACCOUNT_ID: 'cf_test_account_1234',
    CLOUDFLARE_API_TOKEN: 'cf_test_token_12345',
  });

  assert.equal(cfg.billingMode, 'FREE_ONLY');
  assert.equal(cfg.pgSslMode, 'require');
  assert.equal(cfg.trustProxy, true);
  assert.equal(cfg.trustProxyHops, 1);
  assert.equal(cfg.upstream.openai, null);
  assert.equal(cfg.upstream.anthropic, null);
  assert.equal(cfg.upstream.groq, null);
  assert.equal(cfg.upstream.gemini, null);
  assert.equal(cfg.upstream.cloudflare, null);
  assert.equal(cfg.upstream.openrouter, null);
  assert.deepEqual(
    cfg.billingStatus.blockedSources.map((s) => s.sourceId).sort(),
    ['anthropic', 'cloudflare', 'gemini', 'groq', 'openai'],
  );
});

test('Phase 13B: PostgresStore controlled Pool seam preserves credentials/params, strips SSL overrides, enforces require/verify-full, preserves local dev, and fails safely on invalid/weak external SSL', async () => {
  const capturePoolConfig = async (databaseUrl, sslMode) => {
    let captured = null;
    const store = new PostgresStore(databaseUrl, {
      sslMode,
      statementTimeoutMs: 25_000,
      createPool: async (poolConfig) => {
        captured = poolConfig;
        return { end: async () => {} };
      },
    });
    await store.ensurePool();
    await store.close();
    return captured;
  };

  // 1. Neon URL with ?sslmode=require + special encoded password + legitimate Neon/PG params
  const neonRich =
    'postgresql://neondb_owner:p%40ss%2Bw%2Fw%3Ad%231@ep-cool-forest-123456.us-east-2.aws.neon.tech:5432/neondb?sslmode=require&options=endpoint%3Dep-cool-forest-123456&channel_binding=require&application_name=Sypher%20Cloud';
  for (const mode of ['auto', 'require', 'verify-full']) {
    const cfg = await capturePoolConfig(neonRich, mode);
    assert.deepEqual(cfg.ssl, { rejectUnauthorized: true });
    assert.equal(cfg.statement_timeout, 25_000);
    const parsedOut = new URL(cfg.connectionString);
    assert.equal(parsedOut.searchParams.has('sslmode'), false);
    assert.equal(parsedOut.username, 'neondb_owner');
    assert.equal(parsedOut.password, 'p@ss+w/w:d#1'.replace(/@/g, '%40').replace(/\+/g, '%2B').replace(/\//g, '%2F').replace(/:/g, '%3A').replace(/#/g, '%23'));
    assert.equal(parsedOut.hostname, 'ep-cool-forest-123456.us-east-2.aws.neon.tech');
    assert.equal(parsedOut.pathname, '/neondb');
    assert.equal(parsedOut.searchParams.get('options'), 'endpoint=ep-cool-forest-123456');
    assert.equal(parsedOut.searchParams.get('channel_binding'), 'require');
    assert.equal(parsedOut.searchParams.get('application_name'), 'Sypher Cloud');
  }

  // 2. Neon URL without sslmode
  const neonBare =
    'postgresql://neondb_owner:secret_pw@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb';
  for (const mode of ['auto', 'require', 'verify-full']) {
    const cfg = await capturePoolConfig(neonBare, mode);
    assert.deepEqual(cfg.ssl, { rejectUnauthorized: true });
  }

  // 3. Conflicting SSL URL parameters cannot override explicit require or verify-full
  const conflictingSuffixes = [
    '?sslmode=disable',
    '?sslmode=no-verify',
    '?sslmode=allow',
    '?sslmode=prefer',
    '?ssl=0',
    '?ssl=false',
    '?ssl=no-verify',
    '?sslmode=require&uselibpqcompat=true',
    '?SSLMODE=DISABLE&USELIBPQCOMPAT=true',
  ];
  for (const suffix of conflictingSuffixes) {
    for (const mode of ['require', 'verify-full']) {
      const cfg = await capturePoolConfig(`${neonBare}${suffix}`, mode);
      assert.deepEqual(cfg.ssl, { rejectUnauthorized: true }, `${mode} + ${suffix}`);
      const parsedOut = new URL(cfg.connectionString);
      for (const k of parsedOut.searchParams.keys()) {
        assert.equal(
          ['ssl', 'sslmode', 'uselibpqcompat'].includes(k.toLowerCase()),
          false,
          `Expected stripped SSL query param ${k}`,
        );
      }
    }
  }

  // 4. Local development configuration remains intentional
  for (const localUrl of [
    'postgresql://user:pass@localhost:5432/sypher_cloud',
    'postgresql://user:pass@127.0.0.1:5432/sypher_cloud',
    'postgresql://user:pass@[::1]:5432/sypher_cloud',
    'postgresql:///sypher_cloud?host=/var/run/postgresql',
    'socket:/var/run/postgresql/?db=sypher_cloud',
    '/var/run/postgresql sypher_cloud',
  ]) {
    const autoCfg = await capturePoolConfig(localUrl, 'auto');
    assert.equal(autoCfg.ssl, false, `local auto should disable TLS: ${localUrl}`);
    const reqCfg = await capturePoolConfig(localUrl, 'require');
    assert.deepEqual(reqCfg.ssl, { rejectUnauthorized: true }, `local require should enforce TLS: ${localUrl}`);
  }

  // 5. Invalid or unsupported SSL configs fail safely without leaking passwords
  const sensitivePw = 'SuperSecretPgPassword987!';
  const badCases = [
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb`, 'invalid-mode'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb`, 'prefer'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslmode=bogus`, 'require'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?ssl=maybe`, 'require'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?uselibpqcompat=maybe`, 'require'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslnegotiation=fast`, 'require'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslrootcert=/etc/passwd`, 'require'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslmode=require&sslmode=disable`, 'require'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslnegotiation=direct`, 'disable'],
    // External host in auto mode cannot disable or weaken TLS verification
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslmode=disable`, 'auto'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslmode=no-verify`, 'auto'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslmode=allow`, 'auto'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslmode=prefer`, 'auto'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?ssl=0`, 'auto'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?ssl=no-verify`, 'auto'],
    [`postgresql://u:${sensitivePw}@ep-cool.aws.neon.tech/neondb?sslmode=require&uselibpqcompat=true`, 'auto'],
    // Host-confusion tricks rejected
    [`postgresql://u:${sensitivePw}@127.0.0.1:5432/db?host=ep-evil.neon.tech&sslmode=no-verify`, 'auto'],
    [`postgresql://u:${sensitivePw}@127.0.0.1:5432/db?hostaddr=198.51.100.10&sslmode=no-verify`, 'auto'],
    ['http://ep-cool.aws.neon.tech/neondb', 'require'],
    ['not-a-valid-postgres-url', 'require'],
    ['', 'require'],
  ];

  for (const [badUrl, badMode] of badCases) {
    let caught = null;
    try {
      await capturePoolConfig(badUrl, badMode);
    } catch (err) {
      caught = err;
    }
    assert.ok(caught instanceof Error, `Expected failure for (${badUrl}, ${badMode})`);
    assert.equal(caught.message.includes(sensitivePw), false, 'Error leaked database password');
  }

  // 6. Client effective SSL verification guard catches any future pg weakening
  assert.throws(
    () =>
      assertEffectiveClientSsl(
        {
          connectionParameters: { ssl: {} },
          ssl: {},
          connection: { ssl: {} },
        },
        { rejectUnauthorized: true },
      ),
    /lost certificate verification/,
  );
  assert.throws(
    () =>
      assertEffectiveClientSsl(
        {
          connectionParameters: { ssl: { rejectUnauthorized: false } },
          ssl: { rejectUnauthorized: false },
          connection: { ssl: { rejectUnauthorized: false } },
        },
        { rejectUnauthorized: true },
      ),
    /lost certificate verification/,
  );
  assert.throws(
    () =>
      assertEffectiveClientSsl(
        {
          connectionParameters: { ssl: { rejectUnauthorized: true, checkServerIdentity: () => {} } },
          ssl: { rejectUnauthorized: true, checkServerIdentity: () => {} },
          connection: { ssl: { rejectUnauthorized: true, checkServerIdentity: () => {} } },
        },
        { rejectUnauthorized: true },
      ),
    /lost certificate verification/,
  );
});

test('Phase 13B.1: production external PostgreSQL rejects disable/no-verify at config & startup, requires verified TLS for require/verify-full/auto, and preserves local dev', async () => {
  const secretPw = 'ProdOnlyDbSecret_987!';
  const prodBaseEnv = {
    NODE_ENV: 'production',
    SYPHER_ACCESS_TOKEN_SECRET: 'test-only-phase13b1-secret-at-least-32-chars',
    SYPHER_ABUSE_HMAC_SECRET: 'test-only-phase13b1-hmac-at-least-32-characters',
    SYPHER_BILLING_MODE: 'FREE_ONLY',
  };

  const externalUrls = [
    `postgresql://neondb_owner:${secretPw}@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb?sslmode=require`,
    `postgresql://neondb_owner:${secretPw}@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb`,
    `postgresql://u:${secretPw}@dpg-123.oregon-postgres.render.com:5432/sypher`,
    `postgresql://u:${secretPw}@db.project.supabase.co:5432/postgres`,
    `postgresql://u:${secretPw}@db.example.com:5432/sypher`,
    `postgresql://u:${secretPw}@198.51.100.10:5432/sypher`,
    'postgresql:///sypher?host=ep-evil.neon.tech',
    `postgresql://u:${secretPw}@127.0.0.1:5432/sypher?hostaddr=198.51.100.10`,
  ];

  // Conflicting authority host + ?host= trick is rejected outright by loadConfig
  assert.throws(
    () =>
      loadConfig({
        ...prodBaseEnv,
        DATABASE_URL: `postgresql://u:${secretPw}@127.0.0.1:5432/sypher?host=ep-evil.neon.tech`,
        SYPHER_PG_SSL_MODE: 'require',
      }),
    (err) =>
      err instanceof Error &&
      /Conflicting authority host/.test(err.message) &&
      !err.message.includes(secretPw),
  );

  // 1. In production + external host, disable and no-verify must fail fast across loadConfig, createStore, PostgresStore, buildPgPoolConfig, and resolvePgSslOption
  for (const url of externalUrls) {
    for (const forbiddenMode of ['disable', 'no-verify']) {
      assert.throws(
        () =>
          loadConfig({
            ...prodBaseEnv,
            DATABASE_URL: url,
            SYPHER_PG_SSL_MODE: forbiddenMode,
          }),
        (err) =>
          err instanceof Error &&
          err.message.includes(forbiddenMode) &&
          /production/i.test(err.message) &&
          !err.message.includes(secretPw),
        `loadConfig must reject ${forbiddenMode} in production for ${url}`,
      );

      assert.throws(
        () => resolvePgSslOption(url, forbiddenMode, { nodeEnv: 'production' }),
        (err) =>
          err instanceof Error &&
          err.message.includes(forbiddenMode) &&
          !err.message.includes(secretPw),
      );

      assert.throws(
        () => buildPgPoolConfig(url, { sslMode: forbiddenMode, nodeEnv: 'production' }),
        (err) =>
          err instanceof Error &&
          err.message.includes(forbiddenMode) &&
          !err.message.includes(secretPw),
      );

      assert.throws(
        () =>
          new PostgresStore(url, {
            sslMode: forbiddenMode,
            nodeEnv: 'production',
            createPool: async () => ({ end: async () => {} }),
          }),
        (err) =>
          err instanceof Error &&
          err.message.includes(forbiddenMode) &&
          !err.message.includes(secretPw),
      );

      assert.throws(
        () =>
          createStore({
            nodeEnv: 'production',
            databaseUrl: url,
            pgSslMode: forbiddenMode,
            databaseStatementTimeoutMs: 30_000,
          }),
        (err) =>
          err instanceof Error &&
          err.message.includes(forbiddenMode) &&
          !err.message.includes(secretPw),
      );
    }

    // auto with weakening URL params in production must fail closed rather than silently rewriting
    for (const weakSuffix of [
      'sslmode=disable',
      'sslmode=no-verify',
      'sslmode=allow',
      'sslmode=prefer',
      'ssl=0',
      'ssl=no-verify',
      'sslmode=require&uselibpqcompat=true',
    ]) {
      const baseWithoutQuery = url.split('?')[0];
      const existingQuery =
        url.includes('?') && !url.includes('sslmode=') ? `${url.split('?')[1]}&` : '';
      const weakenedUrl = `${baseWithoutQuery}?${existingQuery}${weakSuffix}`;
      assert.throws(
        () =>
          loadConfig({
            ...prodBaseEnv,
            DATABASE_URL: weakenedUrl,
            SYPHER_PG_SSL_MODE: 'auto',
          }),
        (err) => err instanceof Error && !err.message.includes(secretPw),
        `loadConfig must fail closed for auto + ${weakSuffix}`,
      );
    }

    // require, verify-full, auto (and unset SYPHER_PG_SSL_MODE -> auto) must succeed with verified TLS
    for (const mode of ['require', 'verify-full', 'auto', undefined]) {
      const cfg = loadConfig({
        ...prodBaseEnv,
        DATABASE_URL: url,
        ...(mode ? { SYPHER_PG_SSL_MODE: mode } : {}),
      });
      assert.equal(cfg.nodeEnv, 'production');
      assert.equal(cfg.pgSslMode, mode ?? 'auto');
      assert.deepEqual(
        resolvePgSslOption(cfg.databaseUrl, cfg.pgSslMode, { nodeEnv: cfg.nodeEnv }),
        { rejectUnauthorized: true },
      );

      let capturedPoolCfg = null;
      const store = new PostgresStore(cfg.databaseUrl, {
        sslMode: cfg.pgSslMode,
        statementTimeoutMs: cfg.databaseStatementTimeoutMs,
        nodeEnv: cfg.nodeEnv,
        createPool: async (poolCfg) => {
          capturedPoolCfg = poolCfg;
          return { end: async () => {} };
        },
      });
      await store.ensurePool();
      await store.close();
      assert.deepEqual(capturedPoolCfg.ssl, { rejectUnauthorized: true });
    }
  }

  // 2. Startup entrypoints fail before accepting requests or binding a port
  const neonUrl = `postgresql://neondb_owner:${secretPw}@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb?sslmode=require`;
  const backendDir = path.resolve(__dirname, '..');
  for (const entrypoint of ['src/index.mjs', 'src/migrate.mjs']) {
    for (const forbiddenMode of ['disable', 'no-verify']) {
      const res = spawnSync(process.execPath, [entrypoint], {
        cwd: backendDir,
        env: {
          ...process.env,
          ...prodBaseEnv,
          PORT: '0',
          DATABASE_URL: neonUrl,
          SYPHER_PG_SSL_MODE: forbiddenMode,
        },
        encoding: 'utf8',
        timeout: 15_000,
      });
      assert.notEqual(res.status, 0, `${entrypoint} should exit non-zero for ${forbiddenMode}`);
      assert.match(res.stderr, new RegExp(forbiddenMode));
      assert.match(res.stderr, /production/i);
      assert.equal(res.stderr.includes(secretPw), false, `${entrypoint} leaked password to stderr`);
      assert.doesNotMatch(res.stdout, /Listening on http:/i);
    }
  }

  // 3. Local SQLite and local PostgreSQL development workflows remain compatible
  const prodSqliteCfg = loadConfig({ ...prodBaseEnv });
  assert.equal(prodSqliteCfg.databaseUrl, null);
  assert.equal(prodSqliteCfg.pgSslMode, 'auto');

  for (const localPgUrl of [
    'postgresql://user:pass@localhost:5432/sypher_cloud',
    'postgresql://user:pass@127.0.0.1:5432/sypher_cloud',
    'postgresql://user:pass@[::1]:5432/sypher_cloud',
    'postgresql:///sypher_cloud?host=/var/run/postgresql',
  ]) {
    const prodLocalCfg = loadConfig({
      ...prodBaseEnv,
      DATABASE_URL: localPgUrl,
      SYPHER_PG_SSL_MODE: 'auto',
    });
    assert.equal(
      resolvePgSslOption(prodLocalCfg.databaseUrl, prodLocalCfg.pgSslMode, {
        nodeEnv: prodLocalCfg.nodeEnv,
      }),
      false,
    );

    const devLocalCfg = loadConfig({
      NODE_ENV: 'development',
      DATABASE_URL: localPgUrl,
      SYPHER_PG_SSL_MODE: 'auto',
    });
    assert.equal(
      resolvePgSslOption(devLocalCfg.databaseUrl, devLocalCfg.pgSslMode, {
        nodeEnv: devLocalCfg.nodeEnv,
      }),
      false,
    );
  }

  // Non-production dev/test still preserves explicit modes for controlled testing
  const devExternalDisableCfg = loadConfig({
    NODE_ENV: 'development',
    DATABASE_URL: externalUrls[0],
    SYPHER_PG_SSL_MODE: 'disable',
  });
  assert.equal(
    resolvePgSslOption(devExternalDisableCfg.databaseUrl, devExternalDisableCfg.pgSslMode, {
      nodeEnv: devExternalDisableCfg.nodeEnv,
    }),
    false,
  );
  const testExternalNoVerifyCfg = loadConfig({
    NODE_ENV: 'test',
    DATABASE_URL: externalUrls[0],
    SYPHER_PG_SSL_MODE: 'no-verify',
  });
  assert.deepEqual(
    resolvePgSslOption(testExternalNoVerifyCfg.databaseUrl, testExternalNoVerifyCfg.pgSslMode, {
      nodeEnv: testExternalNoVerifyCfg.nodeEnv,
    }),
    { rejectUnauthorized: false },
  );
});

test('Phase 13B.2: ambiguous single-label hosts, suffixes, IPv4/IPv6 edge cases, and hostaddr overrides fail closed unless explicitly allowlisted', async () => {
  const secretPw = 'Phase13B2_SecretDbPw!99';
  const prodBaseEnv = {
    NODE_ENV: 'production',
    SYPHER_ACCESS_TOKEN_SECRET: 'test-only-phase13b2-secret-at-least-32-chars',
    SYPHER_ABUSE_HMAC_SECRET: 'test-only-phase13b2-hmac-at-least-32-characters',
    SYPHER_BILLING_MODE: 'FREE_ONLY',
  };

  // 1. Ambiguous single-label hosts, suffix hosts (.internal/.local), and untrusted special IPs MUST fail closed by default
  const ambiguousOrUntrustedHosts = [
    `postgresql://u:${secretPw}@postgres:5432/sypher`,
    `postgresql://u:${secretPw}@db:5432/sypher`,
    `postgresql://u:${secretPw}@dpg-internal:5432/sypher`,
    `postgresql://u:${secretPw}@pg-prod:5432/sypher`,
    `postgresql://u:${secretPw}@2130706433:5432/sypher`,
    `postgresql://u:${secretPw}@0x7f000001:5432/sypher`,
    'postgresql:///sypher?host=postgres',
    `postgresql://u:${secretPw}@postgres.internal:5432/sypher`,
    `postgresql://u:${secretPw}@db.railway.internal:5432/sypher`,
    `postgresql://u:${secretPw}@db.local:5432/sypher`,
    `postgresql://u:${secretPw}@evil.local:5432/sypher`,
    `postgresql://u:${secretPw}@.localhost:5432/sypher`,
    `postgresql://u:${secretPw}@localhost..:5432/sypher`,
    `postgresql://u:${secretPw}@0.0.0.0:5432/sypher`,
    `postgresql://u:${secretPw}@[::]:5432/sypher`,
    `postgresql://u:${secretPw}@[::ffff:0.0.0.0]:5432/sypher`,
    `postgresql://u:${secretPw}@169.254.169.254:5432/sypher`,
    `postgresql://u:${secretPw}@[::ffff:169.254.169.254]:5432/sypher`,
    `postgresql://u:${secretPw}@100.64.0.1:5432/sypher`,
    `postgresql://u:${secretPw}@[fe80::1]:5432/sypher`,
    `postgresql://u:${secretPw}@[2001:db8::1]:5432/sypher`,
    `postgresql://u:${secretPw}@[::ffff:198.51.100.10]:5432/sypher`,
    `postgresql://u:${secretPw}@[::ffff:c633:640a]:5432/sypher`,
    `postgresql://u:${secretPw}@198.51.100.10:5432/sypher`,
    `postgresql://u:${secretPw}@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb?hostaddr=127.0.0.1`,
    `postgresql://u:${secretPw}@postgres:5432/sypher?hostaddr=127.0.0.1`,
    `postgresql://u:${secretPw}@127.0.0.1:5432/sypher?hostaddr=198.51.100.10`,
    `postgresql://u:${secretPw}@localhost:5432/sypher?hostaddr=169.254.169.254`,
    `postgresql://u:${secretPw}@localhost:5432/sypher?hostaddr=fe80::1`,
    'postgresql:///sypher?hostaddr=198.51.100.10',
  ];

  for (const url of ambiguousOrUntrustedHosts) {
    for (const forbidden of ['disable', 'no-verify']) {
      assert.throws(
        () =>
          loadConfig({
            ...prodBaseEnv,
            DATABASE_URL: url,
            SYPHER_PG_SSL_MODE: forbidden,
          }),
        (err) =>
          err instanceof Error &&
          err.message.includes(forbidden) &&
          !err.message.includes(secretPw),
        `Expected ${forbidden} rejection in production for ${url}`,
      );
      assert.throws(
        () =>
          new PostgresStore(url, {
            sslMode: forbidden,
            nodeEnv: 'production',
            createPool: async () => ({ end: async () => {} }),
          }),
        (err) => err instanceof Error && !err.message.includes(secretPw),
      );
    }

    assert.deepEqual(
      resolvePgSslOption(url, 'auto', { nodeEnv: 'production' }),
      { rejectUnauthorized: true },
      `auto must require verified TLS for ${url}`,
    );
    const cfg = loadConfig({
      ...prodBaseEnv,
      DATABASE_URL: url,
      SYPHER_PG_SSL_MODE: 'auto',
    });
    assert.equal(cfg.pgSslMode, 'auto');
    const poolCfg = buildPgPoolConfig(cfg.databaseUrl, {
      sslMode: cfg.pgSslMode,
      nodeEnv: cfg.nodeEnv,
      trustedInternalHosts: cfg.pgTrustedInternalHosts,
    });
    assert.deepEqual(poolCfg.ssl, { rejectUnauthorized: true });
  }

  // Startup entrypoints (src/index.mjs & src/migrate.mjs) fail before opening a socket on single-label production host with disable/no-verify
  const backendDir = path.resolve(__dirname, '..');
  for (const entrypoint of ['src/index.mjs', 'src/migrate.mjs']) {
    for (const forbidden of ['disable', 'no-verify']) {
      const res = spawnSync(process.execPath, [entrypoint], {
        cwd: backendDir,
        env: {
          ...process.env,
          ...prodBaseEnv,
          PORT: '0',
          DATABASE_URL: `postgresql://u:${secretPw}@postgres:5432/sypher`,
          SYPHER_PG_SSL_MODE: forbidden,
        },
        encoding: 'utf8',
        timeout: 15_000,
      });
      assert.notEqual(res.status, 0);
      assert.match(res.stderr, new RegExp(forbidden));
      assert.equal(res.stderr.includes(secretPw), false);
      assert.doesNotMatch(res.stdout, /Listening on http:/i);
    }
  }

  // 2. Narrow exact-host allowlist (SYPHER_PG_TRUSTED_INTERNAL_HOSTS)
  const trustedCfg = loadConfig({
    ...prodBaseEnv,
    DATABASE_URL: `postgresql://u:${secretPw}@dpg-abc123-a:5432/sypher`,
    SYPHER_PG_SSL_MODE: 'disable',
    SYPHER_PG_TRUSTED_INTERNAL_HOSTS: 'dpg-abc123-a, postgres.internal',
  });
  assert.deepEqual(trustedCfg.pgTrustedInternalHosts, ['dpg-abc123-a', 'postgres.internal']);
  assert.equal(
    resolvePgSslOption(trustedCfg.databaseUrl, 'disable', {
      nodeEnv: 'production',
      trustedInternalHosts: trustedCfg.pgTrustedInternalHosts,
    }),
    false,
  );
  assert.equal(
    resolvePgSslOption(`postgresql://u:${secretPw}@POSTGRES.INTERNAL.:5432/sypher`, 'auto', {
      nodeEnv: 'production',
      trustedInternalHosts: trustedCfg.pgTrustedInternalHosts,
    }),
    undefined,
  );
  // Exact-match only: siblings, suffixes, and subdomains remain external
  for (const nonExact of [
    `postgresql://u:${secretPw}@dpg-abc123-b:5432/sypher`,
    `postgresql://u:${secretPw}@dpg-abc123-a.oregon-postgres.render.com:5432/sypher`,
    `postgresql://u:${secretPw}@other.internal:5432/sypher`,
    `postgresql://u:${secretPw}@sub.postgres.internal:5432/sypher`,
    `postgresql://u:${secretPw}@dpg-abc123-a:5432/sypher?hostaddr=198.51.100.10`,
  ]) {
    assert.throws(
      () =>
        loadConfig({
          ...prodBaseEnv,
          DATABASE_URL: nonExact,
          SYPHER_PG_SSL_MODE: 'disable',
          SYPHER_PG_TRUSTED_INTERNAL_HOSTS: 'dpg-abc123-a, postgres.internal',
        }),
      (err) => err instanceof Error && !err.message.includes(secretPw),
      `Allowlist must NOT match ${nonExact}`,
    );
  }

  // Wildcards, suffixes, IPs, numeric aliases, and public domains are rejected from the allowlist
  for (const badAllowlist of [
    '*',
    '*.internal',
    '.internal',
    'dpg-*',
    'postgres,,db',
    ',postgres',
    '198.51.100.10',
    '127.0.0.1',
    '::1',
    '2130706433',
    '0x7f000001',
    'ep-cool.aws.neon.tech',
    'db.example.com',
    'db.local',
    'postgres:5432',
    'https://postgres',
    'postgres/db',
    'postgres..',
  ]) {
    assert.throws(
      () => normalizeTrustedPgInternalHosts(badAllowlist),
      Error,
      `Expected allowlist rejection for ${badAllowlist}`,
    );
    assert.throws(
      () =>
        loadConfig({
          ...prodBaseEnv,
          SYPHER_PG_TRUSTED_INTERNAL_HOSTS: badAllowlist,
        }),
      Error,
    );
  }

  // 3. Loopback, Unix sockets, private IPv4/IPv6, and IPv4-mapped IPv6 classifications
  for (const loopbackUrl of [
    'postgresql://u:p@localhost:5432/sypher',
    'postgresql://u:p@localhost.:5432/sypher',
    'postgresql://u:p@db.localhost:5432/sypher',
    'postgresql://u:p@127.0.0.1:5432/sypher',
    'postgresql://u:p@127.2.3.4:5432/sypher',
    'postgresql://u:p@[::1]:5432/sypher',
    'postgresql://u:p@[0:0:0:0:0:0:0:1]:5432/sypher',
    'postgresql://u:p@[::ffff:127.0.0.1]:5432/sypher',
    'postgresql://u:p@[::ffff:7f00:1]:5432/sypher',
    'postgresql://u:p@[0:0:0:0:0:ffff:127.0.0.1]:5432/sypher',
    'postgresql:///sypher',
    'postgresql:///sypher?host=/var/run/postgresql',
    'postgresql:///sypher?hostaddr=127.0.0.1',
    'postgresql:///sypher?hostaddr=::ffff:127.0.0.1',
    'socket:/var/run/postgresql/?db=sypher',
    '/var/run/postgresql sypher',
  ]) {
    assert.equal(
      resolvePgSslOption(loopbackUrl, 'auto', { nodeEnv: 'production' }),
      false,
      `Loopback/socket auto mode failed for ${loopbackUrl}`,
    );
    assert.equal(
      resolvePgSslOption(loopbackUrl, 'auto', { nodeEnv: 'development' }),
      false,
    );
  }

  for (const [host, expectedClass, opts] of [
    ['10.0.0.5', 'private-ip', undefined],
    ['172.16.0.5', 'private-ip', undefined],
    ['172.31.255.254', 'private-ip', undefined],
    ['172.15.0.1', 'external', undefined],
    ['172.32.0.1', 'external', undefined],
    ['192.168.1.50', 'private-ip', undefined],
    ['fc00::1', 'private-ip', undefined],
    ['fd12:3456:789a::1', 'private-ip', undefined],
    ['::ffff:10.0.0.5', 'private-ip', undefined],
    ['::ffff:a00:5', 'private-ip', undefined],
    ['::ffff:172.16.5.4', 'private-ip', undefined],
    ['::ffff:192.168.1.50', 'private-ip', undefined],
    ['::ffff:127.0.0.1', 'loopback', undefined],
    ['::ffff:7f00:1', 'loopback', undefined],
    ['fe80::1', 'external', undefined],
    ['fe80::1%eth0', 'external', undefined],
    ['169.254.169.254', 'external', undefined],
    ['100.64.0.1', 'external', undefined],
    ['0.0.0.0', 'external', undefined],
    ['::', 'external', undefined],
    ['postgres', 'external', undefined],
    ['postgres', 'trusted-internal-allowlist', { trustedInternalHosts: ['postgres'] }],
  ]) {
    assert.equal(
      classifyPgHost(host, opts).classification,
      expectedClass,
      `classifyPgHost('${host}') mismatch`,
    );
  }

  // 4. Malformed / conflicting host & hostaddr tricks fail safely without password leakage
  for (const badHostUrl of [
    `postgresql://u:${secretPw}@localhost:5432/db?host=`,
    `postgresql://u:${secretPw}@localhost:5432/db?hostaddr=`,
    `postgresql://u:${secretPw}@localhost:5432/db?host=ep-evil.neon.tech`,
    `postgresql://u:${secretPw}@localhost:5432/db?host=localhost&host=ep-evil.neon.tech`,
    `postgresql://u:${secretPw}@localhost:5432/db?hostaddr=127.0.0.1&hostaddr=198.51.100.10`,
    `postgresql://u:${secretPw}@localhost:5432/db?hostaddr=not-an-ip`,
    `postgresql://u:${secretPw}@localhost:5432/db?hostaddr=fe80::1%25eth0`,
    `socket:/var/run/postgresql/?db=sypher&host=localhost`,
    `socket:/var/run/postgresql/?db=sypher&hostaddr=127.0.0.1`,
    `postgresql:///sypher?host=/var/run/postgresql&hostaddr=127.0.0.1`,
  ]) {
    assert.throws(
      () => buildPgPoolConfig(badHostUrl, { sslMode: 'require', nodeEnv: 'production' }),
      (err) => err instanceof Error && !err.message.includes(secretPw),
      `Expected rejection for ${badHostUrl}`,
    );
  }
});

if (realPgModule || REQUIRE_REAL_PG) {
  test('Phase 13B (real pg.Pool + pg.Client): effective Client/Connection SSL preserves rejectUnauthorized:true and rejects PGSSLMODE or connectionString downgrades', async () => {
    const prevPgSslMode = process.env.PGSSLMODE;
    process.env.PGSSLMODE = 'no-verify';

    const warnings = [];
    const onWarning = (w) => warnings.push(String(w?.message ?? w));
    process.on('warning', onWarning);

    try {
      const testUrls = [
        {
          label: 'Neon with ?sslmode=require + ?options + ?channel_binding',
          url: 'postgresql://neondb_owner:p%40ss%2Bw%2Fw%3Ad%231@ep-cool-forest-123456.us-east-2.aws.neon.tech:5432/neondb?sslmode=require&options=endpoint%3Dep-cool&channel_binding=require&application_name=Sypher%20Cloud',
          modes: ['auto', 'require', 'verify-full'],
        },
        {
          label: 'Neon without sslmode',
          url: 'postgresql://neondb_owner:p%40ss%2Bw%2Fw%3Ad%231@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb',
          modes: ['auto', 'require', 'verify-full'],
        },
        {
          label: 'Neon with conflicting ?sslmode=require&uselibpqcompat=true',
          url: 'postgresql://neondb_owner:p%40ss%2Bw%2Fw%3Ad%231@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb?sslmode=require&uselibpqcompat=true',
          modes: ['require', 'verify-full'],
        },
        {
          label: 'Neon with conflicting ?sslmode=no-verify',
          url: 'postgresql://neondb_owner:p%40ss%2Bw%2Fw%3Ad%231@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb?sslmode=no-verify',
          modes: ['require', 'verify-full'],
        },
        {
          label: 'Neon with conflicting ?sslmode=disable&ssl=0',
          url: 'postgresql://neondb_owner:p%40ss%2Bw%2Fw%3Ad%231@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb?sslmode=disable&ssl=0',
          modes: ['require', 'verify-full'],
        },
      ];

      for (const tc of testUrls) {
        for (const mode of tc.modes) {
          const store = new PostgresStore(tc.url, { sslMode: mode });
          const pool = await store.ensurePool();
          try {
            const client = new pool.Client(pool.options);
            assert.deepEqual(
              client.connectionParameters.ssl,
              { rejectUnauthorized: true },
              `${tc.label} (${mode}) connectionParameters.ssl`,
            );
            assert.deepEqual(
              client.ssl,
              { rejectUnauthorized: true },
              `${tc.label} (${mode}) client.ssl`,
            );
            assert.deepEqual(
              client.connection.ssl,
              { rejectUnauthorized: true },
              `${tc.label} (${mode}) client.connection.ssl`,
            );
            assert.equal(client.password, 'p@ss+w/w:d#1');
            assert.equal(client.user, 'neondb_owner');
            assert.equal(client.host, 'ep-cool-forest-123456.us-east-2.aws.neon.tech');
            assert.equal(client.database, 'neondb');
            assert.equal(client.connectionParameters.statement_timeout, 30_000);
          } finally {
            await store.close();
          }
        }
      }

      // Local dev IPv4 / IPv6 / Unix socket via real pg.Pool
      for (const localUrl of [
        'postgresql://user:pass@127.0.0.1:5432/sypher_cloud',
        'postgresql://user:pass@[::1]:5432/sypher_cloud',
        'postgresql:///sypher_cloud?host=/var/run/postgresql',
      ]) {
        const localStore = new PostgresStore(localUrl, { sslMode: 'auto' });
        const pool = await localStore.ensurePool();
        try {
          const client = new pool.Client(pool.options);
          assert.equal(client.connectionParameters.ssl, false);
          assert.equal(client.ssl, false);
          assert.equal(client.connection.ssl, false);
        } finally {
          await localStore.close();
        }
      }

      assert.equal(
        warnings.some((msg) => msg.includes('SECURITY WARNING: The SSL modes')),
        false,
        `Unexpected pg-connection-string deprecation warning: ${warnings.join('; ')}`,
      );
    } finally {
      process.off('warning', onWarning);
      if (prevPgSslMode === undefined) {
        delete process.env.PGSSLMODE;
      } else {
        process.env.PGSSLMODE = prevPgSslMode;
      }
    }
  });

  test('Phase 13B (wire-level TLS verification): real pg.Pool rejects untrusted certificates even with conflicting SSL URL parameters', async () => {
    const certPair = generateSelfSignedCertPair();
    const fakePg = await startFakePgTlsServer(certPair);

    try {
      // Even with ?sslmode=disable, ?sslmode=no-verify, or ?sslmode=require&uselibpqcompat=true,
      // explicit require / verify-full connects over TLS and rejects the untrusted self-signed cert.
      for (const [mode, suffix] of [
        ['require', '?sslmode=disable'],
        ['require', '?sslmode=no-verify'],
        ['require', '?sslmode=require&uselibpqcompat=true'],
        ['verify-full', '?sslmode=require&uselibpqcompat=true'],
        ['verify-full', '?ssl=0'],
        ['require', ''],
      ]) {
        const store = new PostgresStore(
          `postgresql://sypher:testpw@127.0.0.1:${fakePg.port}/sypher_test${suffix}`,
          { sslMode: mode },
        );
        try {
          const pool = await store.ensurePool();
          await assert.rejects(
            () => pool.query('SELECT 1'),
            (err) =>
              err instanceof Error &&
              /self[- ]signed certificate|DEPTH_ZERO_SELF_SIGNED_CERT|SELF_SIGNED_CERT_IN_CHAIN/i.test(
                `${err.code ?? ''} ${err.message}`,
              ),
            `Expected TLS cert verification rejection for ${mode} ${suffix}`,
          );
        } finally {
          await store.close();
        }
      }

      assert.equal(fakePg.observed.sslRequestCount, 6);
      assert.equal(fakePg.observed.cleartextStartupCount, 0);

      // Local dev auto mode without sslmode intentionally connects without TLS
      const localAutoStore = new PostgresStore(
        `postgresql://sypher:testpw@127.0.0.1:${fakePg.port}/sypher_test`,
        { sslMode: 'auto' },
      );
      try {
        const pool = await localAutoStore.ensurePool();
        await assert.rejects(() => pool.query('SELECT 1'), /Connection terminated/);
      } finally {
        await localAutoStore.close();
      }
      assert.equal(fakePg.observed.cleartextStartupCount, 1);
    } finally {
      await fakePg.close();
    }
  });

  test('Phase 13B.1 (real pg.Pool + pg.Client): production external Neon URL resolves verified TLS for require/verify-full/auto and blocks disable/no-verify', async () => {
    const prodUrl =
      'postgresql://neondb_owner:realpg_test_pw@ep-cool-forest-123456.us-east-2.aws.neon.tech/neondb?sslmode=require';
    for (const forbidden of ['disable', 'no-verify']) {
      assert.throws(
        () => new PostgresStore(prodUrl, { sslMode: forbidden, nodeEnv: 'production' }),
        new RegExp(forbidden),
      );
    }

    for (const mode of ['require', 'verify-full', 'auto']) {
      const cfg = loadConfig({
        NODE_ENV: 'production',
        SYPHER_ACCESS_TOKEN_SECRET: 'test-only-phase13b1-realpg-secret-32-chars',
        DATABASE_URL: prodUrl,
        SYPHER_PG_SSL_MODE: mode,
      });
      const store = new PostgresStore(cfg.databaseUrl, {
        sslMode: cfg.pgSslMode,
        statementTimeoutMs: cfg.databaseStatementTimeoutMs,
        nodeEnv: cfg.nodeEnv,
      });
      try {
        const pool = await store.ensurePool();
        const client = new pool.Client(pool.options);
        assert.deepEqual(client.connectionParameters.ssl, { rejectUnauthorized: true });
        assert.deepEqual(client.ssl, { rejectUnauthorized: true });
        assert.deepEqual(client.connection.ssl, { rejectUnauthorized: true });
      } finally {
        await store.close();
      }
    }
  });

  test('Phase 13B.2 (real pg.Pool + pg.Client): unallowlisted single-label and .internal hosts require verified TLS in production and allowlisted exact host opts in cleanly', async () => {
    for (const ambiguousUrl of [
      'postgresql://u:realpg_13b2_pw@postgres:5432/sypher',
      'postgresql://u:realpg_13b2_pw@dpg-internal:5432/sypher',
      'postgresql://u:realpg_13b2_pw@postgres.internal:5432/sypher',
      'postgresql://u:realpg_13b2_pw@[fe80::1]:5432/sypher',
      'postgresql://u:realpg_13b2_pw@169.254.169.254:5432/sypher',
    ]) {
      for (const forbidden of ['disable', 'no-verify']) {
        assert.throws(
          () =>
            loadConfig({
              NODE_ENV: 'production',
              SYPHER_ACCESS_TOKEN_SECRET: 'test-only-phase13b2-realpg-secret-32-chars',
              DATABASE_URL: ambiguousUrl,
              SYPHER_PG_SSL_MODE: forbidden,
            }),
          new RegExp(forbidden),
        );
      }

      const cfg = loadConfig({
        NODE_ENV: 'production',
        SYPHER_ACCESS_TOKEN_SECRET: 'test-only-phase13b2-realpg-secret-32-chars',
        DATABASE_URL: ambiguousUrl,
        SYPHER_PG_SSL_MODE: 'auto',
      });
      const store = new PostgresStore(cfg.databaseUrl, {
        sslMode: cfg.pgSslMode,
        statementTimeoutMs: cfg.databaseStatementTimeoutMs,
        nodeEnv: cfg.nodeEnv,
        trustedInternalHosts: cfg.pgTrustedInternalHosts,
      });
      try {
        const pool = await store.ensurePool();
        const client = new pool.Client(pool.options);
        assert.deepEqual(client.connectionParameters.ssl, { rejectUnauthorized: true });
        assert.deepEqual(client.ssl, { rejectUnauthorized: true });
        assert.deepEqual(client.connection.ssl, { rejectUnauthorized: true });
      } finally {
        await store.close();
      }
    }

    // Explicit exact allowlist permits internal non-TLS in auto mode ONLY for exact host
    const allowCfg = loadConfig({
      NODE_ENV: 'production',
      SYPHER_ACCESS_TOKEN_SECRET: 'test-only-phase13b2-realpg-secret-32-chars',
      DATABASE_URL: 'postgresql://u:realpg_13b2_pw@postgres:5432/sypher',
      SYPHER_PG_SSL_MODE: 'auto',
      SYPHER_PG_TRUSTED_INTERNAL_HOSTS: 'postgres',
    });
    const allowStore = createStore(allowCfg);
    try {
      const pool = await allowStore.ensurePool();
      assert.equal(Object.hasOwn(pool.options, 'ssl'), false);
    } finally {
      await allowStore.close();
    }
  });
}
