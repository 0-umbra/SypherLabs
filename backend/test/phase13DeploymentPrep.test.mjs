import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadConfig } from '../src/config.mjs';
import { resolvePgSslOption } from '../src/db/postgresStore.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const RENDER_YAML_PATH = path.resolve(__dirname, '../render.yaml');
const ENV_EXAMPLE_PATH = path.resolve(__dirname, '../.env.example');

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

test('Phase 13A: backend/render.yaml is Neon-compatible, avoids expiring Render Postgres, and enforces FREE_ONLY defaults', () => {
  const yaml = fs.readFileSync(RENDER_YAML_PATH, 'utf8');
  const envEntries = parseRenderEnvEntries(yaml);

  // Must NOT provision Render Free 30-day Postgres
  assert.equal(/^\s*databases:\s*$/m.test(yaml), false, 'render.yaml must not provision Render databases');
  assert.equal(yaml.includes('sypher-cloud-db'), false, 'render.yaml must not bind sypher-cloud-db');
  assert.equal(yaml.includes('fromDatabase:'), false, 'render.yaml must not use fromDatabase');

  // Neon external DATABASE_URL + strict TLS + proxy + secrets
  assert.deepEqual(envEntries.get('DATABASE_URL'), { sync: 'false' });
  assert.deepEqual(envEntries.get('SYPHER_PG_SSL_MODE'), { value: 'require' });
  assert.deepEqual(envEntries.get('SYPHER_DATABASE_STATEMENT_TIMEOUT_MS'), { value: '30000' });
  assert.deepEqual(envEntries.get('NODE_ENV'), { value: 'production' });
  assert.deepEqual(envEntries.get('SYPHER_TRUST_PROXY'), { value: 'true' });
  assert.deepEqual(envEntries.get('SYPHER_TRUST_PROXY_HOPS'), { value: '1' });
  assert.deepEqual(envEntries.get('SYPHER_ACCESS_TOKEN_SECRET'), { generateValue: 'true' });
  assert.deepEqual(envEntries.get('SYPHER_ABUSE_HMAC_SECRET'), { generateValue: 'true' });
  assert.deepEqual(envEntries.get('SYPHER_BILLING_MODE'), { value: 'FREE_ONLY' });

  // Unverified providers remain disabled by default and paid providers are omitted
  assert.deepEqual(envEntries.get('SYPHER_GROQ_FREE_PLAN_CONFIRMED'), { value: 'false' });
  assert.deepEqual(envEntries.get('SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED'), { value: 'false' });
  assert.deepEqual(envEntries.get('SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED'), { value: 'false' });
  assert.deepEqual(envEntries.get('SYPHER_CLOUDFLARE_OVERAGE_PROTECTED'), { value: 'false' });
  assert.equal(envEntries.has('OPENAI_API_KEY'), false);
  assert.equal(envEntries.has('ANTHROPIC_API_KEY'), false);

  // Build & runtime lifecycle commands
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

  // Production fails closed without >=32 char secret
  assert.throws(
    () => loadConfig({ NODE_ENV: 'production', DATABASE_URL: neonDirectUrl }),
    /SYPHER_ACCESS_TOKEN_SECRET is required in production/,
  );

  // Even if paid keys and unconfirmed free keys exist alongside Render Blueprint defaults,
  // FREE_ONLY disables all of them cleanly.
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
