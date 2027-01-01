import { loadConfig } from './config.mjs';
import { createSypherCloudServer } from './server.mjs';

const config = loadConfig(process.env);
const app = await createSypherCloudServer(config);
const addr = await app.listen();

if (config.ephemeralSecret) {
  console.warn(
    '[sypher-cloud] Using ephemeral development signing secret (set SYPHER_ACCESS_TOKEN_SECRET in production).',
  );
}
if (config.nodeEnv === 'production' && !config.databaseUrl) {
  console.warn(
    '[sypher-cloud] WARNING: NODE_ENV=production without DATABASE_URL uses local SQLite. Ephemeral container filesystems lose users, conversations, and quotas on restart.',
  );
}
for (const warning of config.billingStatus?.warnings ?? []) {
  console.warn(`[sypher-cloud] Billing guard: ${warning}`);
}
const providers = app.catalogService.configuredProviderNames();
console.log(
  `[sypher-cloud] Listening on http://${addr.host}:${addr.port} | billingMode=${
    config.billingMode
  } | driver=${
    config.databaseUrl ? 'postgres' : 'sqlite'
  } | configuredProviders=${providers.length > 0 ? providers.join(',') : 'none'}`,
);

let shuttingDown = false;
const shutdown = async () => {
  if (shuttingDown) return;
  shuttingDown = true;
  try {
    await app.close();
  } catch (err) {
    console.error('[sypher-cloud] Error during shutdown:', err?.code || err?.message || 'unknown');
  }
  process.exit(0);
};
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
