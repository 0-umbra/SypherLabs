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
  await app.close();
  process.exit(0);
};
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
